-- Payroll Step 12 (planning/PAYROLL_IMPLEMENTATION_PLAN.md, sections 2.2, 3.7, 9; D-73-D-76, D-80-D-83): the reviewed bilingual
-- glossary registry, the payslip document records and the durable document jobs.
--
-- * payslip_glossary_version is reference data with NO runtime write path (SELECT only) and no row is seeded here: payslip
--   generation stays blocked until the owner supplies a human-reviewed glossary release, which is a later forward-only
--   migration (V14 or the next unused number) recording the reviewer's identity, the review time and the resource checksum.
--   Nothing in the application designates a reviewer or releases a version.
-- * payslip_document is one row per run and employee, created in the payment transaction as PENDING. A generation attempt
--   stores a candidate (attempt token, glossary version, issue timestamp, storage key, expiry); only a conditional update
--   that still matches all five can make it READY. Once READY the issue columns are immutable and only first_viewed_at may
--   be set, once (D-74, D-76). Nothing is ever deleted.
-- * document_job is the durable queue (claimed FOR UPDATE SKIP LOCKED with a lease, retried with backoff).

CREATE TABLE payslip_glossary_version (
    version_id        varchar(40)  PRIMARY KEY,
    resource_path     varchar(120) NOT NULL,
    resource_checksum char(64)     NOT NULL,
    reviewer_identity varchar(120) NOT NULL,
    reviewed_at       timestamptz  NOT NULL,
    released          boolean      NOT NULL DEFAULT false,
    CONSTRAINT ck_glossary_version_id CHECK (version_id ~ '^PSG-[A-Za-z0-9.-]+$'),
    CONSTRAINT ck_glossary_resource_path CHECK (resource_path = 'payslip-glossary/' || version_id || '.json'),
    CONSTRAINT ck_glossary_checksum CHECK (resource_checksum ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_glossary_reviewer CHECK (reviewer_identity = btrim(reviewer_identity) AND length(reviewer_identity) >= 1)
);
CREATE TRIGGER payslip_glossary_version_append_only
    BEFORE UPDATE OR DELETE ON payslip_glossary_version
    FOR EACH ROW EXECUTE FUNCTION append_only_guard();

CREATE TABLE payslip_document (
    id                            uuid         PRIMARY KEY,
    run_id                        uuid         NOT NULL REFERENCES payroll_run (id),
    employee_id                   uuid         NOT NULL REFERENCES employee (id),
    status                        varchar(10)  NOT NULL,
    candidate_attempt_token       uuid,
    candidate_glossary_version_id varchar(40)  REFERENCES payslip_glossary_version (version_id),
    candidate_issue_at            timestamptz,
    candidate_storage_key         varchar(120),
    candidate_expires_at          timestamptz,
    issued_at                     timestamptz,
    checksum                      char(64),
    size_bytes                    bigint,
    storage_key                   varchar(120),
    glossary_version_id           varchar(40)  REFERENCES payslip_glossary_version (version_id),
    glossary_checksum             char(64),
    retention_until               timestamptz,
    first_viewed_at               timestamptz,
    created_at                    timestamptz  NOT NULL,
    CONSTRAINT uq_payslip_document_run_employee UNIQUE (run_id, employee_id),
    CONSTRAINT ck_payslip_document_status CHECK (status IN ('PENDING', 'READY')),
    CONSTRAINT ck_payslip_document_ready CHECK (
        (status = 'READY' AND issued_at IS NOT NULL AND checksum IS NOT NULL AND size_bytes IS NOT NULL AND size_bytes > 0
            AND storage_key IS NOT NULL AND glossary_version_id IS NOT NULL AND glossary_checksum IS NOT NULL
            AND retention_until IS NOT NULL)
        OR (status = 'PENDING' AND issued_at IS NULL AND checksum IS NULL AND size_bytes IS NULL AND storage_key IS NULL
            AND glossary_version_id IS NULL AND glossary_checksum IS NULL AND retention_until IS NULL AND first_viewed_at IS NULL)),
    CONSTRAINT ck_payslip_document_candidate CHECK (
        (candidate_attempt_token IS NULL AND candidate_glossary_version_id IS NULL AND candidate_issue_at IS NULL
            AND candidate_storage_key IS NULL AND candidate_expires_at IS NULL)
        OR (candidate_attempt_token IS NOT NULL AND candidate_glossary_version_id IS NOT NULL AND candidate_issue_at IS NOT NULL
            AND candidate_storage_key IS NOT NULL AND candidate_expires_at IS NOT NULL)),
    CONSTRAINT ck_payslip_document_key CHECK (
        (storage_key IS NULL OR storage_key ~ '^[0-9a-f-]{36}/[0-9a-f-]{36}[.]pdf$')
        AND (candidate_storage_key IS NULL OR candidate_storage_key ~ '^[0-9a-f-]{36}/[0-9a-f-]{36}[.]pdf$')),
    CONSTRAINT ck_payslip_document_hash CHECK (
        (checksum IS NULL OR checksum ~ '^[0-9a-f]{64}$') AND (glossary_checksum IS NULL OR glossary_checksum ~ '^[0-9a-f]{64}$'))
);

CREATE FUNCTION payslip_document_guard() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'payslip_document is never deleted';
    END IF;
    IF NEW.id IS DISTINCT FROM OLD.id OR NEW.run_id IS DISTINCT FROM OLD.run_id OR NEW.employee_id IS DISTINCT FROM OLD.employee_id
       OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'payslip_document identity is immutable';
    END IF;
    IF OLD.status = 'READY' THEN
        -- An issued document: every issue column and the candidate that produced it are frozen; only first_viewed_at may be set, once.
        IF NEW.status IS DISTINCT FROM OLD.status OR NEW.candidate_attempt_token IS DISTINCT FROM OLD.candidate_attempt_token
           OR NEW.candidate_glossary_version_id IS DISTINCT FROM OLD.candidate_glossary_version_id
           OR NEW.candidate_issue_at IS DISTINCT FROM OLD.candidate_issue_at
           OR NEW.candidate_storage_key IS DISTINCT FROM OLD.candidate_storage_key
           OR NEW.candidate_expires_at IS DISTINCT FROM OLD.candidate_expires_at
           OR NEW.issued_at IS DISTINCT FROM OLD.issued_at OR NEW.checksum IS DISTINCT FROM OLD.checksum
           OR NEW.size_bytes IS DISTINCT FROM OLD.size_bytes OR NEW.storage_key IS DISTINCT FROM OLD.storage_key
           OR NEW.glossary_version_id IS DISTINCT FROM OLD.glossary_version_id
           OR NEW.glossary_checksum IS DISTINCT FROM OLD.glossary_checksum OR NEW.retention_until IS DISTINCT FROM OLD.retention_until THEN
            RAISE EXCEPTION 'an issued payslip document is immutable (D-76)';
        END IF;
        IF OLD.first_viewed_at IS NOT NULL AND NEW.first_viewed_at IS DISTINCT FROM OLD.first_viewed_at THEN
            RAISE EXCEPTION 'first_viewed_at is set once';
        END IF;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER payslip_document_guard
    BEFORE UPDATE OR DELETE ON payslip_document
    FOR EACH ROW EXECUTE FUNCTION payslip_document_guard();

CREATE TABLE document_job (
    id               uuid         PRIMARY KEY,
    job_type         varchar(30)  NOT NULL,
    subject_id       uuid         NOT NULL REFERENCES payslip_document (id),
    status           varchar(10)  NOT NULL,
    attempts         int          NOT NULL DEFAULT 0,
    lease_until      timestamptz,
    lease_token      uuid,
    next_attempt_at  timestamptz  NOT NULL,
    last_error_code  varchar(40),
    created_at       timestamptz  NOT NULL,
    CONSTRAINT uq_document_job_subject UNIQUE (job_type, subject_id),
    CONSTRAINT ck_document_job_type CHECK (job_type IN ('PAYSLIP_RENDER')),
    CONSTRAINT ck_document_job_status CHECK (status IN ('PENDING', 'DONE')),
    CONSTRAINT ck_document_job_done CHECK (status <> 'DONE' OR lease_until IS NULL),
    -- A lease always has an owner: the token a worker received at claim time and must present for every later change.
    CONSTRAINT ck_document_job_lease CHECK ((lease_until IS NULL) = (lease_token IS NULL)),
    CONSTRAINT ck_document_job_attempts CHECK (attempts >= 0)
);
CREATE INDEX ix_document_job_due ON document_job (status, next_attempt_at);

CREATE FUNCTION document_job_guard() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'document_job is never deleted';
    END IF;
    IF OLD.status = 'DONE' THEN
        RAISE EXCEPTION 'a finished document job is immutable';
    END IF;
    IF NEW.id IS DISTINCT FROM OLD.id OR NEW.job_type IS DISTINCT FROM OLD.job_type OR NEW.subject_id IS DISTINCT FROM OLD.subject_id
       OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'document_job identity is immutable';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER document_job_guard
    BEFORE UPDATE OR DELETE ON document_job
    FOR EACH ROW EXECUTE FUNCTION document_job_guard();

-- Privileges: the glossary registry is read-only at runtime; documents and jobs change only the listed columns; nothing is deleted.
GRANT SELECT ON payslip_glossary_version TO hrpayroll_app;
GRANT SELECT, INSERT ON payslip_document, document_job TO hrpayroll_app;
GRANT UPDATE (status, candidate_attempt_token, candidate_glossary_version_id, candidate_issue_at, candidate_storage_key,
              candidate_expires_at, issued_at, checksum, size_bytes, storage_key, glossary_version_id, glossary_checksum,
              retention_until, first_viewed_at) ON payslip_document TO hrpayroll_app;
GRANT UPDATE (status, attempts, lease_until, lease_token, next_attempt_at, last_error_code) ON document_job TO hrpayroll_app;
