-- Async "Explain my pay": one durable record per (run, employee, approved revision). Independent of payslip_document and document_job.
--
-- * The record is both the queue entry and the result. A worker claims it with FOR UPDATE SKIP LOCKED and a lease (the same
--   lease_until / lease_token pattern as document_job), persists attempt_marked_at under that lease BEFORE a provider is called
--   (outside any transaction), and finalizes under the same lease. A reclaimed record whose marker is set but which has no result is
--   finished with the saved-breakdown fallback and never calls a provider again.
-- * Only validated choices are stored (result_choices: approved statement types and approved evidence ids). Wording, amounts and links
--   are rendered from the approved payslip when read, never stored and never provider text.
-- * SUCCEEDED and FALLBACK are terminal and frozen. The marker, once set, cannot be cleared. Nothing is ever deleted.

CREATE TABLE payslip_explanation (
    id                   uuid          PRIMARY KEY,
    run_id               uuid          NOT NULL REFERENCES payroll_run (id),
    employee_id          uuid          NOT NULL REFERENCES employee (id),
    approved_revision_id uuid          NOT NULL REFERENCES payroll_revision (id),
    status               varchar(10)   NOT NULL,
    attempts             int           NOT NULL DEFAULT 0,
    lease_until          timestamptz,
    lease_token          uuid,
    next_attempt_at      timestamptz   NOT NULL,
    attempt_marked_at    timestamptz,
    last_error_code      varchar(40),
    result_choices       jsonb,
    result_label         varchar(500),
    created_at           timestamptz   NOT NULL,
    completed_at         timestamptz,
    CONSTRAINT uq_payslip_explanation_subject UNIQUE (run_id, employee_id, approved_revision_id),
    CONSTRAINT ck_payslip_explanation_status CHECK (status IN ('QUEUED', 'SUCCEEDED', 'FALLBACK')),
    CONSTRAINT ck_payslip_explanation_lease CHECK ((lease_until IS NULL) = (lease_token IS NULL)),
    CONSTRAINT ck_payslip_explanation_attempts CHECK (attempts >= 0),
    CONSTRAINT ck_payslip_explanation_choices CHECK (result_choices IS NULL OR jsonb_typeof(result_choices) = 'array'),
    CONSTRAINT ck_payslip_explanation_state CHECK (
        (status = 'QUEUED' AND result_choices IS NULL AND result_label IS NULL AND completed_at IS NULL)
        OR (status = 'SUCCEEDED' AND result_choices IS NOT NULL AND result_label IS NOT NULL AND completed_at IS NOT NULL
            AND attempt_marked_at IS NOT NULL AND lease_until IS NULL)
        OR (status = 'FALLBACK' AND result_choices IS NULL AND result_label IS NOT NULL AND completed_at IS NOT NULL
            AND lease_until IS NULL))
);

CREATE FUNCTION payslip_explanation_guard() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'payslip_explanation is never deleted';
    END IF;
    IF NEW.id IS DISTINCT FROM OLD.id OR NEW.run_id IS DISTINCT FROM OLD.run_id OR NEW.employee_id IS DISTINCT FROM OLD.employee_id
       OR NEW.approved_revision_id IS DISTINCT FROM OLD.approved_revision_id OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'payslip_explanation identity is immutable';
    END IF;
    IF OLD.status <> 'QUEUED' THEN
        RAISE EXCEPTION 'a finished payslip_explanation is immutable';
    END IF;
    IF OLD.attempt_marked_at IS NOT NULL AND NEW.attempt_marked_at IS DISTINCT FROM OLD.attempt_marked_at THEN
        RAISE EXCEPTION 'the attempt marker is set once';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER payslip_explanation_guard
    BEFORE UPDATE OR DELETE ON payslip_explanation
    FOR EACH ROW EXECUTE FUNCTION payslip_explanation_guard();

-- Supports the worker's claim scan.
CREATE INDEX ix_payslip_explanation_due ON payslip_explanation (next_attempt_at) WHERE status = 'QUEUED';

-- Runtime role: insert and read; update only the worker-owned columns. No DELETE, no identity columns.
GRANT SELECT, INSERT ON payslip_explanation TO hrpayroll_app;
GRANT UPDATE (status, attempts, lease_until, lease_token, next_attempt_at, attempt_marked_at, last_error_code, result_choices,
              result_label, completed_at) ON payslip_explanation TO hrpayroll_app;
