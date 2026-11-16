-- Payroll Step 9 (planning/PAYROLL_IMPLEMENTATION_PLAN.md, sections 2.1, 3.7, 5.4): payroll runs, immutable calculation
-- revisions, their per-employee results and component lines, and the scoped idempotency records.
--
-- * A payroll_run is one wage month (2026). Step 9 only ever writes DRAFT runs; the other statuses and columns exist
--   because this migration is complete for its scope and is not amended later (lifecycle behaviour is Step 10).
-- * A payroll_revision is one calculation: the canonical payload (every source fact, rule identifier and resource
--   checksum, intermediate and result) and the SHA-256 of its bytes, which the database recomputes and enforces. The only
--   column that may change after insert is superseded_at, once. Revisions, results and component lines are never
--   deleted or edited: the runtime role has no such privilege and triggers reject it for every role.
-- * The checksum detects accidental corruption only; it is not tamper resistance against the database owner.
-- * payroll_month_declaration is deliberately NOT here: declarations belong to the lifecycle step (V12).
-- * Money is numeric(12,2). Exact intermediates live in the canonical payload and in component_line.facts as strings.

CREATE TABLE payroll_run (
    id                    uuid         PRIMARY KEY,
    wage_month            date         NOT NULL,
    status                varchar(20)  NOT NULL,
    intended_payment_date date         NOT NULL,
    current_revision_id   uuid,
    approved_revision_id  uuid,
    submitted_by          uuid,
    submitted_at          timestamptz,
    approved_by           uuid,
    approved_at           timestamptz,
    paid_at               timestamptz,
    register_overdue_at   timestamptz,
    blocked_reason        varchar(300),
    created_by            uuid         NOT NULL,
    created_at            timestamptz  NOT NULL,
    version               bigint       NOT NULL DEFAULT 0,
    CONSTRAINT uq_payroll_run_month UNIQUE (wage_month),
    CONSTRAINT ck_payroll_run_month CHECK (
        wage_month = date_trunc('month', wage_month)::date AND extract(year FROM wage_month) = 2026),
    CONSTRAINT ck_payroll_run_status CHECK (status IN ('DRAFT', 'SUBMITTED', 'APPROVED', 'PAID', 'BLOCKED_UNSUPPORTED')),
    -- D-56: the intended payment date is inside the wage month.
    CONSTRAINT ck_payroll_run_payment_date CHECK (
        intended_payment_date >= wage_month
        AND intended_payment_date <= (wage_month + interval '1 month - 1 day')::date),
    CONSTRAINT ck_payroll_run_draft_shape CHECK (
        status <> 'DRAFT' OR (approved_revision_id IS NULL AND submitted_by IS NULL AND submitted_at IS NULL
            AND approved_by IS NULL AND approved_at IS NULL AND paid_at IS NULL))
);

CREATE TABLE payroll_revision (
    id                       uuid         PRIMARY KEY,
    run_id                   uuid         NOT NULL REFERENCES payroll_run (id),
    revision_no              int          NOT NULL,
    created_by               uuid         NOT NULL,
    created_at               timestamptz  NOT NULL,
    source_fingerprint       char(64)     NOT NULL,
    calculation_version      int          NOT NULL,
    canonical_schema_version int          NOT NULL,
    canonical_payload        text         NOT NULL,
    payload_checksum         char(64)     NOT NULL,
    superseded_at            timestamptz,
    CONSTRAINT uq_payroll_revision_no UNIQUE (run_id, revision_no),
    CONSTRAINT ck_payroll_revision_no CHECK (revision_no >= 1),
    CONSTRAINT ck_payroll_revision_fingerprint CHECK (source_fingerprint ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_payroll_revision_checksum CHECK (payload_checksum ~ '^[0-9a-f]{64}$'),
    -- The database itself recomputes the checksum of the stored canonical bytes.
    CONSTRAINT ck_payroll_revision_checksum_matches CHECK (
        payload_checksum = encode(sha256(convert_to(canonical_payload, 'UTF8')), 'hex'))
);

-- A run's current and approved revisions must belong to that same run: the references are composite (run, revision), so a
-- revision of another run is refused by the database. A null reference is not checked (MATCH SIMPLE), as intended.
ALTER TABLE payroll_revision ADD CONSTRAINT uq_payroll_revision_run_id UNIQUE (run_id, id);
ALTER TABLE payroll_run
    ADD CONSTRAINT fk_payroll_run_current_revision FOREIGN KEY (id, current_revision_id)
        REFERENCES payroll_revision (run_id, id),
    ADD CONSTRAINT fk_payroll_run_approved_revision FOREIGN KEY (id, approved_revision_id)
        REFERENCES payroll_revision (run_id, id);

CREATE FUNCTION payroll_revision_guard() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'payroll_revision is immutable';
    END IF;
    -- Only superseded_at may change, and only from NULL to a value.
    IF NEW.id IS DISTINCT FROM OLD.id OR NEW.run_id IS DISTINCT FROM OLD.run_id
       OR NEW.revision_no IS DISTINCT FROM OLD.revision_no OR NEW.created_by IS DISTINCT FROM OLD.created_by
       OR NEW.created_at IS DISTINCT FROM OLD.created_at OR NEW.source_fingerprint IS DISTINCT FROM OLD.source_fingerprint
       OR NEW.calculation_version IS DISTINCT FROM OLD.calculation_version
       OR NEW.canonical_schema_version IS DISTINCT FROM OLD.canonical_schema_version
       OR NEW.canonical_payload IS DISTINCT FROM OLD.canonical_payload
       OR NEW.payload_checksum IS DISTINCT FROM OLD.payload_checksum THEN
        RAISE EXCEPTION 'payroll_revision is immutable except superseded_at';
    END IF;
    IF OLD.superseded_at IS NOT NULL AND NEW.superseded_at IS DISTINCT FROM OLD.superseded_at THEN
        RAISE EXCEPTION 'payroll_revision.superseded_at is set once';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER payroll_revision_guard
    BEFORE UPDATE OR DELETE ON payroll_revision
    FOR EACH ROW EXECUTE FUNCTION payroll_revision_guard();

CREATE TABLE payroll_employee_result (
    id                       uuid         PRIMARY KEY,
    revision_id              uuid         NOT NULL REFERENCES payroll_revision (id),
    employee_id              uuid         NOT NULL REFERENCES employee (id),
    status                   varchar(10)  NOT NULL,
    blocked_reason_code      varchar(40),
    blocked_reasons          jsonb,
    contractual_monthly_rate numeric(12,2),
    scheduled_working_days   int,
    paid_working_days        int,
    annual_leave_days        int,
    proration_eligible_days  int,
    proration_calendar_days  int,
    basic_payable            numeric(12,2),
    overtime_minutes         int,
    overtime_pay             numeric(12,2),
    gross                    numeric(12,2),
    total_deductions         numeric(12,2),
    net_pay                  numeric(12,2),
    employer_total           numeric(12,2),
    -- The employee EPF actually counted in PCB's K (limited by the annual qualifying amount), kept for later months' K.
    pcb_k1_used              numeric(12,2),
    CONSTRAINT uq_payroll_result_revision_employee UNIQUE (revision_id, employee_id),
    CONSTRAINT ck_payroll_result_status CHECK (status IN ('INCLUDED', 'BLOCKED')),
    CONSTRAINT ck_payroll_result_shape CHECK (
        (status = 'INCLUDED' AND blocked_reason_code IS NULL AND blocked_reasons IS NULL
            AND contractual_monthly_rate IS NOT NULL AND scheduled_working_days IS NOT NULL AND paid_working_days IS NOT NULL
            AND annual_leave_days IS NOT NULL AND proration_eligible_days IS NOT NULL AND proration_calendar_days IS NOT NULL
            AND basic_payable IS NOT NULL AND overtime_minutes IS NOT NULL AND overtime_pay IS NOT NULL
            AND gross IS NOT NULL AND total_deductions IS NOT NULL AND net_pay IS NOT NULL AND employer_total IS NOT NULL
            AND pcb_k1_used IS NOT NULL)
        OR (status = 'BLOCKED' AND blocked_reason_code IS NOT NULL AND blocked_reasons IS NOT NULL
            AND jsonb_typeof(blocked_reasons) = 'array'
            AND contractual_monthly_rate IS NULL AND basic_payable IS NULL AND overtime_pay IS NULL AND gross IS NULL
            AND total_deductions IS NULL AND net_pay IS NULL AND employer_total IS NULL AND pcb_k1_used IS NULL)),
    CONSTRAINT ck_payroll_result_net CHECK (status = 'BLOCKED' OR net_pay = gross - total_deductions),
    CONSTRAINT ck_payroll_result_gross CHECK (status = 'BLOCKED' OR gross = basic_payable + overtime_pay)
);
CREATE TRIGGER payroll_employee_result_append_only
    BEFORE UPDATE OR DELETE ON payroll_employee_result
    FOR EACH ROW EXECUTE FUNCTION append_only_guard();

CREATE TABLE payroll_component_line (
    id         uuid         PRIMARY KEY,
    result_id  uuid         NOT NULL REFERENCES payroll_employee_result (id),
    code       varchar(30)  NOT NULL,
    side       varchar(10)  NOT NULL,
    amount     numeric(12,2) NOT NULL,
    facts      jsonb        NOT NULL,
    CONSTRAINT uq_payroll_line UNIQUE (result_id, code, side),
    CONSTRAINT ck_payroll_line_side CHECK (side IN ('EARNING', 'EMPLOYEE', 'EMPLOYER')),
    CONSTRAINT ck_payroll_line_code CHECK (code IN ('BASIC_PAYABLE', 'OVERTIME_PAY', 'EPF', 'SOCSO', 'SKBBK', 'EIS', 'PCB')),
    CONSTRAINT ck_payroll_line_facts CHECK (jsonb_typeof(facts) = 'object')
);
CREATE TRIGGER payroll_component_line_append_only
    BEFORE UPDATE OR DELETE ON payroll_component_line
    FOR EACH ROW EXECUTE FUNCTION append_only_guard();

-- Section 5.4: one record per (actor, action scope, key). The same key from another actor or in another scope is a
-- different key. Stored bodies are the non-sensitive run view only (no per-employee amounts).
CREATE TABLE idempotency_record (
    id               uuid         PRIMARY KEY,
    actor_user_id    uuid         NOT NULL REFERENCES user_identity (id),
    action_scope     varchar(60)  NOT NULL,
    idempotency_key  varchar(80)  NOT NULL,
    request_hash     char(64)     NOT NULL,
    response_status  smallint     NOT NULL,
    response_body    jsonb        NOT NULL,
    created_at       timestamptz  NOT NULL,
    CONSTRAINT uq_idempotency_scope UNIQUE (actor_user_id, action_scope, idempotency_key),
    CONSTRAINT ck_idempotency_hash CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_idempotency_key CHECK (length(idempotency_key) BETWEEN 1 AND 80 AND idempotency_key = btrim(idempotency_key))
);
CREATE TRIGGER idempotency_record_append_only
    BEFORE UPDATE OR DELETE ON idempotency_record
    FOR EACH ROW EXECUTE FUNCTION append_only_guard();

-- Privileges (explicit; no DELETE or TRUNCATE anywhere): runs change state columns only; revisions change superseded_at
-- only; results, lines and idempotency records are insert-only.
GRANT SELECT, INSERT ON payroll_run, payroll_revision, payroll_employee_result, payroll_component_line, idempotency_record
    TO hrpayroll_app;
GRANT UPDATE (status, intended_payment_date, current_revision_id, approved_revision_id, submitted_by, submitted_at, approved_by,
              approved_at, paid_at, register_overdue_at, blocked_reason, version) ON payroll_run TO hrpayroll_app;
GRANT UPDATE (superseded_at) ON payroll_revision TO hrpayroll_app;
