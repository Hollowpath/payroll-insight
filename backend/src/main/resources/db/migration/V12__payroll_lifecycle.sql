-- Payroll Step 10 (planning/PAYROLL_IMPLEMENTATION_PLAN.md, sections 3.7, 5.2, D-71, D-77, D-78, D-81, D-84-D-86):
-- the lifecycle schema around the V11 runs: month-end and wage-item declarations, the immutable wage-register record,
-- the payment record and an append-only event history, plus the lifecycle shape of payroll_run.
--
-- * payroll_month_declaration binds each declaration to the revision that was current when it was made, so a recalculation
--   (a new revision) needs new declarations. Kind and role are bound by a check: the Admin declares UNSUPPORTED_WAGE_ITEMS
--   (D-71), the Payroll Officer MONTH_END_INPUTS (D-85).
-- * wage_register_record is the Regulation 5(c) record created atomically at approval (D-77, D-78). The database recomputes
--   the checksum of its stored canonical payload. Only superseded_at may change, once (reopen supersedes it); a partial
--   unique index allows one active (not superseded) record per run, so re-approval after a reopen writes a new one.
-- * payment_record is written once per run, in the wage month (trigger), never changed.
-- * payroll_run_event is the append-only history of every transition, refusal-free (refusals are audited, not stored here).
-- * Nothing is deleted or edited by the runtime role beyond the grants below.

CREATE TABLE payroll_month_declaration (
    id            uuid         PRIMARY KEY,
    run_id        uuid         NOT NULL REFERENCES payroll_run (id),
    revision_id   uuid         NOT NULL,
    kind          varchar(30)  NOT NULL,
    declared_role varchar(20)  NOT NULL,
    declared_by   uuid         NOT NULL REFERENCES user_identity (id),
    declared_at   timestamptz  NOT NULL,
    CONSTRAINT fk_declaration_revision FOREIGN KEY (run_id, revision_id) REFERENCES payroll_revision (run_id, id),
    CONSTRAINT uq_declaration_once UNIQUE (run_id, revision_id, kind),
    CONSTRAINT ck_declaration_kind_role CHECK (
        (kind = 'UNSUPPORTED_WAGE_ITEMS' AND declared_role = 'ADMIN')
        OR (kind = 'MONTH_END_INPUTS' AND declared_role = 'PAYROLL_OFFICER'))
);
CREATE TRIGGER payroll_month_declaration_append_only
    BEFORE UPDATE OR DELETE ON payroll_month_declaration
    FOR EACH ROW EXECUTE FUNCTION append_only_guard();

CREATE TABLE wage_register_record (
    id               uuid         PRIMARY KEY,
    run_id           uuid         NOT NULL REFERENCES payroll_run (id),
    revision_id      uuid         NOT NULL,
    register_payload text         NOT NULL,
    payload_checksum char(64)     NOT NULL,
    finalized_at     timestamptz  NOT NULL,
    deadline_date    date         NOT NULL,
    superseded_at    timestamptz,
    CONSTRAINT fk_register_revision FOREIGN KEY (run_id, revision_id) REFERENCES payroll_revision (run_id, id),
    CONSTRAINT ck_register_checksum CHECK (payload_checksum ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_register_checksum_matches CHECK (
        payload_checksum = encode(sha256(convert_to(register_payload, 'UTF8')), 'hex'))
);
CREATE UNIQUE INDEX uq_register_active_per_run ON wage_register_record (run_id) WHERE superseded_at IS NULL;

CREATE FUNCTION wage_register_guard() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'wage_register_record is immutable';
    END IF;
    IF NEW.id IS DISTINCT FROM OLD.id OR NEW.run_id IS DISTINCT FROM OLD.run_id
       OR NEW.revision_id IS DISTINCT FROM OLD.revision_id OR NEW.register_payload IS DISTINCT FROM OLD.register_payload
       OR NEW.payload_checksum IS DISTINCT FROM OLD.payload_checksum OR NEW.finalized_at IS DISTINCT FROM OLD.finalized_at
       OR NEW.deadline_date IS DISTINCT FROM OLD.deadline_date THEN
        RAISE EXCEPTION 'wage_register_record is immutable except superseded_at';
    END IF;
    IF OLD.superseded_at IS NOT NULL AND NEW.superseded_at IS DISTINCT FROM OLD.superseded_at THEN
        RAISE EXCEPTION 'wage_register_record.superseded_at is set once';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER wage_register_guard
    BEFORE UPDATE OR DELETE ON wage_register_record
    FOR EACH ROW EXECUTE FUNCTION wage_register_guard();

CREATE TABLE payment_record (
    id                  uuid         PRIMARY KEY,
    run_id              uuid         NOT NULL REFERENCES payroll_run (id),
    actual_payment_date date         NOT NULL,
    reference           varchar(60),
    recorded_by         uuid         NOT NULL REFERENCES user_identity (id),
    recorded_at         timestamptz  NOT NULL,
    CONSTRAINT uq_payment_once UNIQUE (run_id),
    CONSTRAINT ck_payment_reference CHECK (reference IS NULL OR (reference = btrim(reference) AND length(reference) BETWEEN 1 AND 60))
);
CREATE FUNCTION payment_record_in_wage_month() RETURNS trigger AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM payroll_run r WHERE r.id = NEW.run_id AND NEW.actual_payment_date >= r.wage_month
                   AND NEW.actual_payment_date <= (r.wage_month + interval '1 month - 1 day')::date) THEN
        RAISE EXCEPTION 'The actual payment date must fall within the wage month (D-56)';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER payment_record_in_wage_month
    BEFORE INSERT ON payment_record
    FOR EACH ROW EXECUTE FUNCTION payment_record_in_wage_month();
CREATE TRIGGER payment_record_append_only
    BEFORE UPDATE OR DELETE ON payment_record
    FOR EACH ROW EXECUTE FUNCTION append_only_guard();

CREATE TABLE payroll_run_event (
    id             uuid         PRIMARY KEY,
    run_id         uuid         NOT NULL REFERENCES payroll_run (id),
    event_type     varchar(30)  NOT NULL,
    from_status    varchar(20),
    to_status      varchar(20)  NOT NULL,
    actor_user_id  uuid,
    reason         varchar(300),
    revision_id    uuid,
    occurred_at    timestamptz  NOT NULL,
    CONSTRAINT fk_run_event_revision FOREIGN KEY (run_id, revision_id) REFERENCES payroll_revision (run_id, id),
    CONSTRAINT ck_run_event_type CHECK (event_type IN (
        'PREPARED', 'SUBMITTED', 'SENT_BACK', 'APPROVED', 'REOPENED', 'PAID', 'BLOCKED_UNSUPPORTED', 'REGISTER_OVERDUE')),
    CONSTRAINT ck_run_event_status CHECK (to_status IN ('DRAFT', 'SUBMITTED', 'APPROVED', 'PAID', 'BLOCKED_UNSUPPORTED')),
    -- A send-back, a reopen and a blocked run always carry a reason.
    CONSTRAINT ck_run_event_reason CHECK (
        event_type NOT IN ('SENT_BACK', 'REOPENED', 'BLOCKED_UNSUPPORTED') OR (reason IS NOT NULL AND length(btrim(reason)) > 0))
);
CREATE TRIGGER payroll_run_event_append_only
    BEFORE UPDATE OR DELETE ON payroll_run_event
    FOR EACH ROW EXECUTE FUNCTION append_only_guard();

-- The lifecycle shape of a run (V11 constrained only DRAFT).
ALTER TABLE payroll_run ADD CONSTRAINT ck_payroll_run_lifecycle_shape CHECK (
    status = 'DRAFT'
    OR (status = 'SUBMITTED' AND submitted_by IS NOT NULL AND submitted_at IS NOT NULL AND current_revision_id IS NOT NULL
        AND approved_revision_id IS NULL AND approved_by IS NULL AND approved_at IS NULL AND paid_at IS NULL)
    OR (status = 'APPROVED' AND submitted_at IS NOT NULL AND approved_revision_id IS NOT NULL AND approved_by IS NOT NULL
        AND approved_at IS NOT NULL AND paid_at IS NULL)
    OR (status = 'PAID' AND approved_revision_id IS NOT NULL AND approved_by IS NOT NULL AND approved_at IS NOT NULL
        AND paid_at IS NOT NULL)
    OR (status = 'BLOCKED_UNSUPPORTED' AND blocked_reason IS NOT NULL AND paid_at IS NULL));

GRANT SELECT, INSERT ON payroll_month_declaration, wage_register_record, payment_record, payroll_run_event TO hrpayroll_app;
GRANT UPDATE (superseded_at) ON wage_register_record TO hrpayroll_app;
