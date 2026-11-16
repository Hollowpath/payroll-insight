-- Overtime foundation (decisions D-35..D-48): persistence only. No endpoint, service or payroll behaviour exists yet.
--
-- * employee_classification: effective-dated occupational classification, append-only. An employee with no row is
--   "undeclared" (never silently treated as standard non-manual). Existing employees are deliberately NOT back-filled.
-- * holiday_calendar_year: Draft/Complete status per calendar year. No row means DRAFT. Completion metadata exists
--   exactly when the year is COMPLETE.
-- * overtime_entry: one manually entered normal-day entry. Immutable apart from its decision (column-level UPDATE grant).

CREATE TABLE employee_classification (
    id              uuid PRIMARY KEY,
    employee_id     uuid         NOT NULL REFERENCES employee (id),
    effective_from  date         NOT NULL,
    classification  varchar(30)  NOT NULL,
    reason          varchar(200) NOT NULL,
    created_at      timestamptz  NOT NULL,
    created_by      uuid,
    CONSTRAINT uq_classification_employee_effective UNIQUE (employee_id, effective_from),
    CONSTRAINT ck_classification_value CHECK (classification IN
        ('STANDARD_NON_MANUAL', 'MANUAL_LABOUR', 'VEHICLE_OPERATOR', 'MANUAL_LABOUR_SUPERVISOR', 'DOMESTIC_EMPLOYEE')),
    CONSTRAINT ck_classification_reason CHECK (length(btrim(reason)) > 0)
);

CREATE TABLE holiday_calendar_year (
    calendar_year  int         PRIMARY KEY,
    status         varchar(10) NOT NULL,
    completed_by   uuid,
    completed_at   timestamptz,
    version        bigint      NOT NULL DEFAULT 0,
    updated_at     timestamptz NOT NULL,
    CONSTRAINT ck_calendar_year_range CHECK (calendar_year BETWEEN 2000 AND 2100),
    CONSTRAINT ck_calendar_year_status CHECK (status IN ('DRAFT', 'COMPLETE')),
    -- Completion metadata is present exactly when the year is Complete, and absent when it is Draft.
    CONSTRAINT ck_calendar_year_completion CHECK (
        (status = 'COMPLETE' AND completed_by IS NOT NULL AND completed_at IS NOT NULL)
        OR (status = 'DRAFT' AND completed_by IS NULL AND completed_at IS NULL)
    )
);

CREATE TABLE overtime_entry (
    id               uuid PRIMARY KEY,
    employee_id      uuid         NOT NULL REFERENCES employee (id),
    work_date        date         NOT NULL,
    -- Whole minutes, at most four hours a day (D-38).
    minutes          int          NOT NULL,
    reason           varchar(500) NOT NULL,
    status           varchar(10)  NOT NULL,
    -- First day of the work date's calendar month: the payroll month and the monthly-limit bucket.
    month_start      date         NOT NULL,
    submitted_by     uuid         NOT NULL,
    submitted_at     timestamptz  NOT NULL,
    decided_by       uuid,
    decided_at       timestamptz,
    decision_reason  varchar(500),
    version          bigint       NOT NULL DEFAULT 0,
    CONSTRAINT ck_overtime_minutes CHECK (minutes BETWEEN 1 AND 240),
    CONSTRAINT ck_overtime_weekday CHECK (extract(isodow FROM work_date) BETWEEN 1 AND 5),
    CONSTRAINT ck_overtime_month CHECK (month_start = date_trunc('month', work_date)::date),
    CONSTRAINT ck_overtime_status CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED')),
    CONSTRAINT ck_overtime_reason CHECK (length(btrim(reason)) > 0),
    CONSTRAINT ck_overtime_decision_shape CHECK (
        (status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL AND decision_reason IS NULL)
        OR (status = 'APPROVED' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)
        -- D-47: a rejection needs a trimmed reason of 1..500 characters; an approval note stays optional.
        OR (status = 'REJECTED' AND decided_by IS NOT NULL AND decided_at IS NOT NULL
            AND decision_reason IS NOT NULL AND decision_reason = btrim(decision_reason)
            AND length(decision_reason) BETWEEN 1 AND 500)
    )
);
-- One live (pending or approved) entry per employee and date; a rejected entry frees the date (D-38, D-44).
CREATE UNIQUE INDEX uq_overtime_live_entry ON overtime_entry (employee_id, work_date)
    WHERE status IN ('PENDING', 'APPROVED');
CREATE INDEX ix_overtime_employee_month ON overtime_entry (employee_id, month_start);
CREATE INDEX ix_overtime_status ON overtime_entry (status, submitted_at);

-- Least privilege, explicit grants only (no default privileges, no DELETE anywhere in this migration).
GRANT SELECT, INSERT ON employee_classification TO hrpayroll_app;
GRANT SELECT, INSERT, UPDATE ON holiday_calendar_year TO hrpayroll_app;
GRANT SELECT, INSERT ON overtime_entry TO hrpayroll_app;
-- Submitted overtime is immutable (D-44): the runtime role may change only the decision columns and the version.
GRANT UPDATE (status, decided_by, decided_at, decision_reason, version) ON overtime_entry TO hrpayroll_app;
