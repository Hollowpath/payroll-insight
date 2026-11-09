-- Phase 1 foundation: employees, login identities, salary history, audit trail.
-- Synthetic data only. No bank details are collected: the application never executes payments.

CREATE SEQUENCE employee_no_seq START 1;

CREATE TABLE employee (
    id                uuid PRIMARY KEY,
    employee_no       varchar(20)  NOT NULL,
    full_name         varchar(120) NOT NULL,
    identity_number   varchar(12)  NOT NULL,
    date_of_birth     date         NOT NULL,
    citizenship       varchar(20)  NOT NULL DEFAULT 'MALAYSIAN',
    phone             varchar(20),
    join_date         date         NOT NULL,
    last_working_day  date,
    -- Declarations are explicit; NOT_DECLARED is never treated as "none" or zero.
    tax_residency     varchar(20)  NOT NULL DEFAULT 'NOT_DECLARED',
    marital_status    varchar(20)  NOT NULL DEFAULT 'NOT_DECLARED',
    dependants        varchar(20)  NOT NULL DEFAULT 'NOT_DECLARED',
    version           bigint       NOT NULL DEFAULT 0,
    created_at        timestamptz  NOT NULL,
    updated_at        timestamptz  NOT NULL,
    CONSTRAINT ck_employee_citizenship CHECK (citizenship = 'MALAYSIAN'),
    CONSTRAINT ck_employee_identity_digits CHECK (identity_number ~ '^[0-9]{12}$'),
    CONSTRAINT ck_employee_last_day CHECK (last_working_day IS NULL OR last_working_day >= join_date),
    CONSTRAINT ck_employee_tax_residency CHECK (tax_residency IN ('RESIDENT', 'NOT_RESIDENT', 'NOT_DECLARED')),
    CONSTRAINT ck_employee_marital CHECK (marital_status IN ('SINGLE', 'NOT_SINGLE', 'NOT_DECLARED')),
    CONSTRAINT ck_employee_dependants CHECK (dependants IN ('NONE', 'ONE_OR_MORE', 'NOT_DECLARED'))
);
CREATE UNIQUE INDEX uq_employee_no ON employee (employee_no);
CREATE UNIQUE INDEX uq_employee_identity_number ON employee (identity_number);

CREATE TABLE user_identity (
    id             uuid PRIMARY KEY,
    email          varchar(254) NOT NULL,
    password_hash  varchar(100) NOT NULL,
    role           varchar(20)  NOT NULL,
    employee_id    uuid REFERENCES employee (id),
    display_name   varchar(120),
    active         boolean      NOT NULL DEFAULT true,
    created_at     timestamptz  NOT NULL,
    CONSTRAINT ck_identity_role CHECK (role IN ('ADMIN', 'PAYROLL_OFFICER', 'EMPLOYEE')),
    -- The Admin is management-only and has no employee record; everyone else must have one.
    CONSTRAINT ck_identity_employee_link CHECK (
        (role = 'ADMIN' AND employee_id IS NULL AND display_name IS NOT NULL)
        OR (role <> 'ADMIN' AND employee_id IS NOT NULL)
    ),
    CONSTRAINT ck_identity_email_lower CHECK (email = lower(email))
);
CREATE UNIQUE INDEX uq_identity_email ON user_identity (email);
CREATE UNIQUE INDEX uq_identity_employee ON user_identity (employee_id) WHERE employee_id IS NOT NULL;
-- At most one active Admin and one active Payroll Officer, enforced by the database (safe under concurrency).
CREATE UNIQUE INDEX uq_identity_single_admin ON user_identity (role) WHERE role = 'ADMIN' AND active;
CREATE UNIQUE INDEX uq_identity_single_officer ON user_identity (role) WHERE role = 'PAYROLL_OFFICER' AND active;

CREATE TABLE salary_version (
    id                    uuid PRIMARY KEY,
    employee_id           uuid          NOT NULL REFERENCES employee (id),
    effective_from        date          NOT NULL,
    monthly_basic_salary  numeric(12,2) NOT NULL,
    reason                varchar(200)  NOT NULL,
    created_at            timestamptz   NOT NULL,
    created_by            uuid,
    CONSTRAINT ck_salary_positive CHECK (monthly_basic_salary > 0),
    CONSTRAINT ck_salary_first_of_month CHECK (effective_from = date_trunc('month', effective_from)::date),
    CONSTRAINT uq_salary_employee_effective UNIQUE (employee_id, effective_from)
);

CREATE TABLE audit_event (
    id             uuid PRIMARY KEY,
    occurred_at    timestamptz  NOT NULL,
    actor_user_id  uuid,
    actor_label    varchar(40)  NOT NULL,
    action         varchar(60)  NOT NULL,
    target_type    varchar(40)  NOT NULL,
    target_id      uuid         NOT NULL,
    summary        jsonb        NOT NULL
);
CREATE INDEX ix_audit_target ON audit_event (target_type, target_id, occurred_at DESC);

-- Append-only outside a deliberate operator-run demo reset (which must disable this trigger explicitly).
CREATE FUNCTION audit_event_immutable() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'audit_event is append-only';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER audit_event_no_update_delete
    BEFORE UPDATE OR DELETE ON audit_event
    FOR EACH ROW EXECUTE FUNCTION audit_event_immutable();
