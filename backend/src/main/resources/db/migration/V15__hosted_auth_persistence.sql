-- Hosted authentication persistence (planning/HOSTED_AUTH_DESIGN.md, revision 5, sections 7 and 12.2): provider identity links,
-- one-time login transactions and server-side sessions. Persistence only: nothing here enables hosted sign-in, stores a Cognito
-- token, or changes the local login (user_identity.password_hash stays NOT NULL in this slice).
--
-- Only SHA-256 hashes of random opaque values are stored (state, binder cookie, session cookie); a raw value never reaches
-- the database, and the hash columns are constrained to 64 lowercase hex characters so a raw value cannot be stored by mistake.
--
-- Intended deletion order for the later cleanup job (the runtime role has NO DELETE privilege in this migration; that grant is
-- pending the retention decision, OQ-H-11): (1) auth_session rows past the retention after expiry or revocation; (2) then
-- auth_login_transaction rows past the retention that no remaining auth_session references (the session's transaction FK has no
-- cascade, so a transaction cannot be deleted while its session exists); (3) identity_link rows are never deleted (history, and
-- sessions reference them); (4) never a live session or an unconsumed, unexpired transaction.

-- ---------------------------------------------------------------------------------------------------------------------
-- identity_link: (issuer, subject) -> one application account. Append-mostly; a revoked link is never revived.
CREATE TABLE identity_link (
    id               uuid         PRIMARY KEY,
    user_identity_id uuid         NOT NULL REFERENCES user_identity (id),
    issuer           varchar(300) NOT NULL,
    subject          varchar(255) NOT NULL,
    status           varchar(10)  NOT NULL,
    created_at       timestamptz  NOT NULL,
    created_by       uuid         REFERENCES user_identity (id),   -- null for the operator task
    revoked_at       timestamptz,
    revoked_by       uuid         REFERENCES user_identity (id),
    revoke_reason    varchar(200),
    CONSTRAINT ck_identity_link_status CHECK (status IN ('ACTIVE', 'REVOKED')),
    CONSTRAINT ck_identity_link_issuer CHECK (issuer = btrim(issuer) AND length(issuer) >= 1),
    CONSTRAINT ck_identity_link_subject CHECK (subject = btrim(subject) AND length(subject) >= 1),
    CONSTRAINT ck_identity_link_revocation CHECK (
        (status = 'ACTIVE' AND revoked_at IS NULL AND revoked_by IS NULL AND revoke_reason IS NULL)
        OR (status = 'REVOKED' AND revoked_at IS NOT NULL AND revoke_reason IS NOT NULL
            AND revoke_reason = btrim(revoke_reason) AND length(revoke_reason) >= 1)),
    CONSTRAINT ck_identity_link_revoked_after CHECK (revoked_at IS NULL OR revoked_at >= created_at),
    -- Target of the session's composite foreign key: a session's link must belong to the session's account.
    CONSTRAINT uq_identity_link_id_account UNIQUE (id, user_identity_id)
);
CREATE UNIQUE INDEX uq_identity_link_active_subject ON identity_link (issuer, subject) WHERE status = 'ACTIVE';
CREATE UNIQUE INDEX uq_identity_link_active_account ON identity_link (user_identity_id) WHERE status = 'ACTIVE';
CREATE INDEX ix_identity_link_subject ON identity_link (issuer, subject);

CREATE FUNCTION identity_link_guard() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'identity_link is never deleted' USING ERRCODE = '23514';
    END IF;
    IF OLD.status = 'REVOKED' THEN
        RAISE EXCEPTION 'a revoked identity link is immutable' USING ERRCODE = '23514';
    END IF;
    IF NEW.id IS DISTINCT FROM OLD.id OR NEW.user_identity_id IS DISTINCT FROM OLD.user_identity_id
       OR NEW.issuer IS DISTINCT FROM OLD.issuer OR NEW.subject IS DISTINCT FROM OLD.subject
       OR NEW.created_at IS DISTINCT FROM OLD.created_at OR NEW.created_by IS DISTINCT FROM OLD.created_by THEN
        RAISE EXCEPTION 'identity_link identity columns are immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER identity_link_guard
    BEFORE UPDATE OR DELETE ON identity_link
    FOR EACH ROW EXECUTE FUNCTION identity_link_guard();

-- ---------------------------------------------------------------------------------------------------------------------
-- auth_login_transaction: short-lived (at most 10 minutes), consumed exactly once. The PKCE verifier is derived, not stored.
CREATE TABLE auth_login_transaction (
    id          uuid         PRIMARY KEY,
    state_hash  char(64)     NOT NULL,
    binder_hash char(64)     NOT NULL,
    nonce       varchar(100) NOT NULL,
    return_path varchar(300) NOT NULL,
    created_at  timestamptz  NOT NULL,
    expires_at  timestamptz  NOT NULL,
    consumed_at timestamptz,
    CONSTRAINT ck_login_tx_state_hash CHECK (state_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_login_tx_binder_hash CHECK (binder_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_login_tx_nonce CHECK (length(nonce) >= 16),
    CONSTRAINT ck_login_tx_return_path CHECK (return_path ~ '^/([^/\\:][^\\:]*)?$'),
    CONSTRAINT ck_login_tx_lifetime CHECK (expires_at > created_at AND expires_at <= created_at + interval '10 minutes'),
    CONSTRAINT ck_login_tx_consumed CHECK (consumed_at IS NULL OR consumed_at >= created_at)
);
CREATE UNIQUE INDEX uq_login_tx_state ON auth_login_transaction (state_hash);
CREATE INDEX ix_login_tx_expires ON auth_login_transaction (expires_at);

CREATE FUNCTION auth_login_transaction_guard() RETURNS trigger AS $$
BEGIN
    IF OLD.consumed_at IS NOT NULL THEN
        RAISE EXCEPTION 'a consumed login transaction is immutable' USING ERRCODE = '23514';
    END IF;
    IF NEW.id IS DISTINCT FROM OLD.id OR NEW.state_hash IS DISTINCT FROM OLD.state_hash
       OR NEW.binder_hash IS DISTINCT FROM OLD.binder_hash OR NEW.nonce IS DISTINCT FROM OLD.nonce
       OR NEW.return_path IS DISTINCT FROM OLD.return_path OR NEW.created_at IS DISTINCT FROM OLD.created_at
       OR NEW.expires_at IS DISTINCT FROM OLD.expires_at THEN
        RAISE EXCEPTION 'login transaction columns other than consumed_at are immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER auth_login_transaction_guard
    BEFORE UPDATE ON auth_login_transaction
    FOR EACH ROW EXECUTE FUNCTION auth_login_transaction_guard();

-- ---------------------------------------------------------------------------------------------------------------------
-- auth_session: opaque cookie (hash only), 15-minute absolute expiry, revocable. One session per login transaction.
CREATE TABLE auth_session (
    id                   uuid        PRIMARY KEY,
    token_hash           char(64)    NOT NULL,
    user_identity_id     uuid        NOT NULL REFERENCES user_identity (id),
    identity_link_id     uuid        NOT NULL,
    login_transaction_id uuid        NOT NULL REFERENCES auth_login_transaction (id),   -- no cascade: see the deletion order above
    created_at           timestamptz NOT NULL,
    expires_at           timestamptz NOT NULL,
    revoked_at           timestamptz,
    revoked_reason       varchar(20),
    CONSTRAINT fk_auth_session_link FOREIGN KEY (identity_link_id, user_identity_id)
        REFERENCES identity_link (id, user_identity_id),
    CONSTRAINT ck_auth_session_token_hash CHECK (token_hash ~ '^[0-9a-f]{64}$'),
    -- Absolute, never sliding: the expiry is fixed at exactly 15 minutes after creation, so a code bug cannot issue a longer one.
    CONSTRAINT ck_auth_session_lifetime CHECK (expires_at = created_at + interval '15 minutes'),
    CONSTRAINT ck_auth_session_revocation CHECK (
        (revoked_at IS NULL AND revoked_reason IS NULL)
        OR (revoked_at IS NOT NULL AND revoked_reason IN ('LOGOUT', 'LINK_REVOKED', 'OPERATOR')))
);
CREATE UNIQUE INDEX uq_auth_session_token ON auth_session (token_hash);
CREATE UNIQUE INDEX uq_auth_session_transaction ON auth_session (login_transaction_id);
CREATE INDEX ix_auth_session_link ON auth_session (identity_link_id);
CREATE INDEX ix_auth_session_expires ON auth_session (expires_at);

-- A session can only be created for a consumed transaction and an ACTIVE link of the same account.
CREATE FUNCTION auth_session_insert_guard() RETURNS trigger AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM auth_login_transaction t WHERE t.id = NEW.login_transaction_id AND t.consumed_at IS NOT NULL) THEN
        RAISE EXCEPTION 'a session requires a consumed login transaction' USING ERRCODE = '23514';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM identity_link l WHERE l.id = NEW.identity_link_id AND l.user_identity_id = NEW.user_identity_id
                   AND l.status = 'ACTIVE') THEN
        RAISE EXCEPTION 'a session requires an active identity link' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER auth_session_insert_guard
    BEFORE INSERT ON auth_session
    FOR EACH ROW EXECUTE FUNCTION auth_session_insert_guard();

-- Once revoked a session stays revoked, and nothing but the revocation columns ever changes.
CREATE FUNCTION auth_session_update_guard() RETURNS trigger AS $$
BEGIN
    IF OLD.revoked_at IS NOT NULL THEN
        RAISE EXCEPTION 'a revoked session is immutable' USING ERRCODE = '23514';
    END IF;
    IF NEW.id IS DISTINCT FROM OLD.id OR NEW.token_hash IS DISTINCT FROM OLD.token_hash
       OR NEW.user_identity_id IS DISTINCT FROM OLD.user_identity_id OR NEW.identity_link_id IS DISTINCT FROM OLD.identity_link_id
       OR NEW.login_transaction_id IS DISTINCT FROM OLD.login_transaction_id OR NEW.created_at IS DISTINCT FROM OLD.created_at
       OR NEW.expires_at IS DISTINCT FROM OLD.expires_at THEN
        RAISE EXCEPTION 'session columns other than the revocation columns are immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER auth_session_update_guard
    BEFORE UPDATE ON auth_session
    FOR EACH ROW EXECUTE FUNCTION auth_session_update_guard();

-- Privileges (explicit; no DELETE anywhere in this slice, no default privileges).
GRANT SELECT, INSERT ON identity_link, auth_login_transaction, auth_session TO hrpayroll_app;
GRANT UPDATE (status, revoked_at, revoked_by, revoke_reason) ON identity_link TO hrpayroll_app;
GRANT UPDATE (consumed_at) ON auth_login_transaction TO hrpayroll_app;
GRANT UPDATE (revoked_at, revoked_reason) ON auth_session TO hrpayroll_app;
