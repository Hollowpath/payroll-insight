-- Payroll Step 4 (planning/PAYROLL_IMPLEMENTATION_PLAN.md, revision 3, section 3.5; D-62, D-64, D-66, D-69):
-- per-employee substitute-holiday entitlements, their append-only scheduling history, and the leave recount support.
--
-- * employee_substitute_holiday: one entitlement per approved annual-leave request and holiday date. The origin holiday
--   is referenced and snapshotted (date, type, month); a referenced holiday cannot be deleted (foreign key; the service
--   gives a clear 409 first). The snapshot is a historical fact and is NOT updated when a statutory replacement row moves
--   in place (a binding holiday can shift it), so the service, not a constraint, keeps one entitlement per leave request
--   and CURRENT holiday date: two holiday rows on one date never grant two days.
-- * employee_substitute_holiday_event: append-only (SELECT, INSERT only) record of every schedule, reschedule and
--   displacement (a binding Federal holiday returning a scheduled day to ENTITLED).
-- * A newly binding holiday can leave a pending or approved leave request with no working day at all, so a request may
--   now hold counted_days = 0. Such a request has NO leave_request_month rows (the service rebuilds them on every recount);
--   a positive day is never invented. The runtime role may therefore delete month rows (to rebuild them), which until now were
--   insert-only; it still cannot update them.

ALTER TABLE leave_request DROP CONSTRAINT ck_leave_counted;
ALTER TABLE leave_request ADD CONSTRAINT ck_leave_counted CHECK (counted_days >= 0);

GRANT DELETE ON leave_request_month TO hrpayroll_app;

CREATE TABLE employee_substitute_holiday (
    id                   uuid         PRIMARY KEY,
    employee_id          uuid         NOT NULL REFERENCES employee (id),
    leave_request_id     uuid         NOT NULL REFERENCES leave_request (id),
    origin_holiday_id    uuid         NOT NULL REFERENCES holiday (id),
    -- Snapshots of the origin holiday when the entitlement was created.
    origin_date          date         NOT NULL,
    origin_holiday_type  varchar(25)  NOT NULL,
    -- The payroll month that cannot be submitted until the entitlement is scheduled.
    origin_month_start   date         NOT NULL,
    status               varchar(10)  NOT NULL,
    scheduled_date       date,
    scheduled_by         uuid,
    scheduled_at         timestamptz,
    created_at           timestamptz  NOT NULL,
    version              bigint       NOT NULL DEFAULT 0,
    CONSTRAINT ck_substitute_status CHECK (status IN ('ENTITLED', 'SCHEDULED')),
    CONSTRAINT ck_substitute_origin_type CHECK (origin_holiday_type IN (
        'MANDATORY', 'SELECTED_SIX', 'ADDITIONAL_FEDERAL', 'OPTIONAL_COMPANY_PAID', 'STATUTORY_SUBSTITUTE')),
    -- A holiday on a Saturday or Sunday is not a working day, so it never creates an entitlement.
    CONSTRAINT ck_substitute_origin_weekday CHECK (extract(isodow FROM origin_date) BETWEEN 1 AND 5),
    CONSTRAINT ck_substitute_origin_month CHECK (origin_month_start = date_trunc('month', origin_date)::date),
    CONSTRAINT ck_substitute_schedule_shape CHECK (
        (status = 'ENTITLED' AND scheduled_date IS NULL AND scheduled_by IS NULL AND scheduled_at IS NULL)
        OR (status = 'SCHEDULED' AND scheduled_date IS NOT NULL AND scheduled_by IS NOT NULL
            AND scheduled_at IS NOT NULL)),
    -- D-66: a Monday-Friday date in the supported year, and never the holiday it stands in for.
    CONSTRAINT ck_substitute_scheduled_date CHECK (scheduled_date IS NULL OR (
        extract(year FROM scheduled_date) = 2026 AND extract(isodow FROM scheduled_date) BETWEEN 1 AND 5
        AND scheduled_date <> origin_date)),
    CONSTRAINT uq_substitute_origin UNIQUE (leave_request_id, origin_holiday_id)
);
-- One scheduled substitute per employee and date.
CREATE UNIQUE INDEX uq_substitute_scheduled_date ON employee_substitute_holiday (employee_id, scheduled_date)
    WHERE scheduled_date IS NOT NULL;
CREATE INDEX ix_substitute_employee ON employee_substitute_holiday (employee_id, status);
CREATE INDEX ix_substitute_origin_month ON employee_substitute_holiday (origin_month_start, status);
CREATE INDEX ix_substitute_origin_holiday ON employee_substitute_holiday (origin_holiday_id);

CREATE TABLE employee_substitute_holiday_event (
    id             uuid         PRIMARY KEY,
    substitute_id  uuid         NOT NULL REFERENCES employee_substitute_holiday (id),
    employee_id    uuid         NOT NULL REFERENCES employee (id),
    event_type     varchar(12)  NOT NULL,
    old_date       date,
    new_date       date,
    -- Only a displacement has a cause: a binding Federal holiday took the scheduled date (D-63).
    cause          varchar(30),
    actor_user_id  uuid         NOT NULL,
    created_at     timestamptz  NOT NULL,
    -- Three honest shapes: a first schedule (no old date), a reschedule (old and new differ) and a displacement, which
    -- UNSCHEDULES (an old date, no new date, and the cause). A displacement is never encoded as a schedule.
    CONSTRAINT ck_substitute_event_type CHECK (
        (event_type = 'SCHEDULED' AND old_date IS NULL AND new_date IS NOT NULL AND cause IS NULL)
        OR (event_type = 'RESCHEDULED' AND old_date IS NOT NULL AND new_date IS NOT NULL AND old_date <> new_date
            AND cause IS NULL)
        OR (event_type = 'DISPLACED' AND old_date IS NOT NULL AND new_date IS NULL
            AND cause IS NOT NULL AND cause = 'BINDING_FEDERAL_HOLIDAY'))
);
CREATE INDEX ix_substitute_event_substitute ON employee_substitute_holiday_event (substitute_id, created_at);

-- Least privilege: entitlements are created and scheduled by the application; only the schedule columns and version can
-- change; the history is append-only. No DELETE anywhere in this migration.
GRANT SELECT, INSERT ON employee_substitute_holiday TO hrpayroll_app;
GRANT UPDATE (status, scheduled_date, scheduled_by, scheduled_at, version) ON employee_substitute_holiday TO hrpayroll_app;
GRANT SELECT, INSERT ON employee_substitute_holiday_event TO hrpayroll_app;
