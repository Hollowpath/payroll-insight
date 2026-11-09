-- Phase 2: company holidays, yearly annual-leave allocations, annual/unpaid leave requests.
-- No payroll tables exist yet; leave_request_month records which payroll month each counted day belongs to so a
-- later payroll phase can attribute days (and enforce month locks) without re-deriving them from a mutable calendar.

CREATE EXTENSION IF NOT EXISTS btree_gist;

CREATE TABLE holiday (
    id            uuid PRIMARY KEY,
    holiday_date  date         NOT NULL,
    name          varchar(100) NOT NULL,
    version       bigint       NOT NULL DEFAULT 0,
    created_at    timestamptz  NOT NULL,
    updated_at    timestamptz  NOT NULL,
    CONSTRAINT uq_holiday_date UNIQUE (holiday_date),
    CONSTRAINT ck_holiday_name CHECK (length(btrim(name)) > 0)
);

-- Current entitlement per employee and calendar year (January-December). Never deleted.
CREATE TABLE annual_leave_allocation (
    id               uuid PRIMARY KEY,
    employee_id      uuid        NOT NULL REFERENCES employee (id),
    leave_year       int         NOT NULL,
    entitlement_days int         NOT NULL,
    version          bigint      NOT NULL DEFAULT 0,
    created_at       timestamptz NOT NULL,
    updated_at       timestamptz NOT NULL,
    CONSTRAINT uq_allocation_employee_year UNIQUE (employee_id, leave_year),
    CONSTRAINT ck_allocation_days CHECK (entitlement_days >= 0 AND entitlement_days <= 366),
    CONSTRAINT ck_allocation_year CHECK (leave_year BETWEEN 2000 AND 2100)
);

-- Append-only history of every assignment/change, with the mandatory reason.
CREATE TABLE annual_leave_allocation_history (
    id                uuid PRIMARY KEY,
    allocation_id     uuid         NOT NULL REFERENCES annual_leave_allocation (id),
    employee_id       uuid         NOT NULL REFERENCES employee (id),
    leave_year        int          NOT NULL,
    previous_days     int,
    new_days          int          NOT NULL,
    reason            varchar(300) NOT NULL,
    changed_by        uuid,
    changed_at        timestamptz  NOT NULL,
    CONSTRAINT ck_alloc_hist_reason CHECK (length(btrim(reason)) > 0)
);
CREATE INDEX ix_alloc_hist_employee_year ON annual_leave_allocation_history (employee_id, leave_year, changed_at);

CREATE TABLE leave_request (
    id               uuid PRIMARY KEY,
    employee_id      uuid         NOT NULL REFERENCES employee (id),
    leave_type       varchar(10)  NOT NULL,
    start_date       date         NOT NULL,
    end_date         date         NOT NULL,
    -- Working days (Mon-Fri minus holidays) fixed at submission; later calendar edits never change it.
    counted_days     int          NOT NULL,
    reason           varchar(500),
    status           varchar(10)  NOT NULL,
    submitted_by     uuid         NOT NULL,
    submitted_at     timestamptz  NOT NULL,
    decided_by       uuid,
    decided_at       timestamptz,
    decision_reason  varchar(500),
    cancelled_at     timestamptz,
    version          bigint       NOT NULL DEFAULT 0,
    CONSTRAINT ck_leave_type CHECK (leave_type IN ('ANNUAL', 'UNPAID')),
    CONSTRAINT ck_leave_status CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'CANCELLED')),
    CONSTRAINT ck_leave_dates CHECK (end_date >= start_date),
    CONSTRAINT ck_leave_counted CHECK (counted_days >= 1),
    -- Annual requests stay inside one calendar year (D-19).
    CONSTRAINT ck_leave_annual_one_year CHECK (leave_type <> 'ANNUAL'
        OR extract(year FROM start_date) = extract(year FROM end_date)),
    CONSTRAINT ck_leave_decision_shape CHECK (
        (status = 'PENDING'   AND decided_by IS NULL AND decided_at IS NULL AND cancelled_at IS NULL)
        OR (status IN ('APPROVED', 'REJECTED') AND decided_by IS NOT NULL AND decided_at IS NOT NULL AND cancelled_at IS NULL)
        OR (status = 'CANCELLED' AND cancelled_at IS NOT NULL AND decided_by IS NULL)
    ),
    -- Backstop for the application's overlap check: one employee cannot hold two overlapping live requests.
    CONSTRAINT ex_leave_no_overlap EXCLUDE USING gist (
        employee_id WITH =, daterange(start_date, end_date, '[]') WITH &&
    ) WHERE (status IN ('PENDING', 'APPROVED'))
);
CREATE INDEX ix_leave_employee ON leave_request (employee_id, start_date);
CREATE INDEX ix_leave_status ON leave_request (status, submitted_at);

-- Which payroll month (first day) each counted day falls in. Fixed at submission; sums to counted_days.
CREATE TABLE leave_request_month (
    request_id    uuid NOT NULL REFERENCES leave_request (id),
    month_start   date NOT NULL,
    counted_days  int  NOT NULL,
    PRIMARY KEY (request_id, month_start),
    CONSTRAINT ck_leave_month_first CHECK (month_start = date_trunc('month', month_start)::date),
    CONSTRAINT ck_leave_month_days CHECK (counted_days >= 1)
);

-- Privileges (the runtime role owns nothing; explicit grants only; nothing in this phase is ever hard-deleted
-- except holidays, which are configuration and whose every change is audited).
GRANT SELECT, INSERT, UPDATE, DELETE ON holiday TO hrpayroll_app;
GRANT SELECT, INSERT, UPDATE ON annual_leave_allocation, leave_request TO hrpayroll_app;
GRANT SELECT, INSERT ON annual_leave_allocation_history, leave_request_month TO hrpayroll_app;
