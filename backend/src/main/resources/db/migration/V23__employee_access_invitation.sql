-- Employee sign-in invitations (hosted mode). One row per Employee account records the state of the Admin's invitation: the last send
-- attempt, its fixed failure code (never provider text), when the invitation expires, which identity link it bound (the provider's exact
-- issuer and subject live on identity_link, not here) and when the person first signed in.
--
-- Access status shown to the Admin is derived, not stored: no usable link = not invited; ACTIVE link and no accepted_at = pending;
-- ACTIVE link and accepted_at (or an older link made without an invitation) = active; a REVOKED link = revoked, FINALLY.
--
-- Revocation is final for Employee accounts: once an Employee account has a REVOKED link, no new ACTIVE link may be made for it, by any
-- route (the invitation service, the legacy identity-link endpoint, or a direct insert), enforced by the trigger below. The ONE exception
-- is an Admin's explicit cancellation of a PENDING (never signed in) invitation, which is recorded in employee_invitation_cancellation
-- in the same transaction as the link's revocation: that link does not count as a revocation of access.
--
-- Nothing here is deleted. The table stores a SHA-256 of the address the invitation was sent to (to notice an edited address), never the
-- address, a subject, a password or a provider message.
CREATE TABLE employee_access_invitation (
    user_identity_id   uuid         PRIMARY KEY REFERENCES user_identity (id),
    state              varchar(9)   NOT NULL,
    attempts           integer      NOT NULL,
    attempt_started_at timestamptz  NOT NULL,
    attempted_by       uuid         NOT NULL REFERENCES user_identity (id),
    recipient_hash     char(64)     NOT NULL,
    failure_code       varchar(30),
    sent_at            timestamptz,
    expires_at         timestamptz,
    identity_link_id   uuid,
    accepted_at        timestamptz,
    updated_at         timestamptz  NOT NULL,
    CONSTRAINT ck_invitation_state CHECK (state IN ('SENDING', 'SENT', 'FAILED', 'CANCELLED')),
    CONSTRAINT ck_invitation_attempts CHECK (attempts >= 1),
    CONSTRAINT ck_invitation_recipient CHECK (recipient_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_invitation_failure CHECK ((state = 'FAILED') = (failure_code IS NOT NULL)),
    CONSTRAINT ck_invitation_sent CHECK (sent_at IS NULL OR (expires_at IS NOT NULL AND identity_link_id IS NOT NULL AND expires_at > sent_at)),
    CONSTRAINT ck_invitation_accepted CHECK (accepted_at IS NULL OR identity_link_id IS NOT NULL),
    -- The bound link must belong to the same account.
    CONSTRAINT fk_invitation_link FOREIGN KEY (identity_link_id, user_identity_id) REFERENCES identity_link (id, user_identity_id)
);
CREATE UNIQUE INDEX uq_invitation_link ON employee_access_invitation (identity_link_id) WHERE identity_link_id IS NOT NULL;

-- Insert-only: a link that an Admin cancelled while its invitation was still pending.
CREATE TABLE employee_invitation_cancellation (
    identity_link_id uuid        PRIMARY KEY,
    user_identity_id uuid        NOT NULL,
    cancelled_at     timestamptz NOT NULL,
    cancelled_by     uuid        NOT NULL REFERENCES user_identity (id),
    CONSTRAINT fk_cancellation_link FOREIGN KEY (identity_link_id, user_identity_id) REFERENCES identity_link (id, user_identity_id)
);

CREATE FUNCTION identity_link_final_revocation_guard() RETURNS trigger AS $$
BEGIN
    IF NEW.status = 'ACTIVE'
       AND EXISTS (SELECT 1 FROM user_identity u WHERE u.id = NEW.user_identity_id AND u.role = 'EMPLOYEE')
       AND EXISTS (SELECT 1 FROM identity_link l
                   WHERE l.user_identity_id = NEW.user_identity_id AND l.status = 'REVOKED'
                     AND NOT EXISTS (SELECT 1 FROM employee_invitation_cancellation c WHERE c.identity_link_id = l.id)) THEN
        RAISE EXCEPTION 'revoked employee access is final' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER identity_link_final_revocation_guard
    BEFORE INSERT ON identity_link
    FOR EACH ROW EXECUTE FUNCTION identity_link_final_revocation_guard();

GRANT SELECT, INSERT ON employee_access_invitation, employee_invitation_cancellation TO hrpayroll_app;
GRANT UPDATE (state, attempts, attempt_started_at, attempted_by, recipient_hash, failure_code, sent_at, expires_at, identity_link_id, accepted_at, updated_at)
    ON employee_access_invitation TO hrpayroll_app;
