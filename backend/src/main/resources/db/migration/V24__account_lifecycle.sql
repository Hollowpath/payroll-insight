-- Hosted account lifecycle: reversible suspension, provider reconciliation, verified login-email changes and the last-Administrator guard.
--
-- SUSPENSION IS NOT REVOCATION. A suspension never touches identity_link, so V23's final-revocation guard (left exactly as V23 made it) and
-- the issuer/subject link are unchanged. While a suspension is open the account cannot sign in and every application session of it stops on its next request (the
-- lookups in IdentityLinkStore and SessionStore exclude it); reinstating closes it. Revocation stays permanent.
--
-- The database is the authority for what a person may do. The identity provider (Cognito) is brought into line afterwards and tracked in
-- account_provider_sync, because the provider and PostgreSQL cannot be updated in one atomic transaction: suspend writes the database
-- first (fail closed), reinstate enables the provider first and the database second (fail closed), and a divergence is retried or
-- reconciled from the database's desired state.
--
-- Nothing here stores a subject, a password, a code or provider text.

CREATE TABLE account_suspension (
    id               uuid         PRIMARY KEY,
    user_identity_id uuid         NOT NULL REFERENCES user_identity (id),
    suspended_at     timestamptz  NOT NULL,
    suspended_by     uuid         NOT NULL REFERENCES user_identity (id),
    reason           varchar(200) NOT NULL,
    reinstated_at    timestamptz,
    reinstated_by    uuid         REFERENCES user_identity (id),
    reinstate_reason varchar(200),
    CONSTRAINT ck_suspension_reason CHECK (length(btrim(reason)) > 0),
    CONSTRAINT ck_suspension_reinstated CHECK ((reinstated_at IS NULL) = (reinstated_by IS NULL) AND (reinstated_at IS NULL) = (reinstate_reason IS NULL))
);
CREATE UNIQUE INDEX uq_suspension_open ON account_suspension (user_identity_id) WHERE reinstated_at IS NULL;

CREATE FUNCTION account_suspension_not_admin() RETURNS trigger AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM user_identity u WHERE u.id = NEW.user_identity_id AND u.role = 'ADMIN') THEN
        RAISE EXCEPTION 'the Administrator cannot be suspended' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER account_suspension_not_admin BEFORE INSERT ON account_suspension
    FOR EACH ROW EXECUTE FUNCTION account_suspension_not_admin();

-- What the provider should look like, derived from the database, and whether it does. PENDING/FAILED are retried or reconciled.
CREATE TABLE account_provider_sync (
    user_identity_id uuid        PRIMARY KEY REFERENCES user_identity (id),
    desired_enabled  boolean     NOT NULL,
    state            varchar(8)  NOT NULL,
    failure_code     varchar(30),
    attempts         integer     NOT NULL DEFAULT 0,
    updated_at       timestamptz NOT NULL,
    CONSTRAINT ck_provider_sync_state CHECK (state IN ('IN_SYNC', 'PENDING', 'FAILED')),
    CONSTRAINT ck_provider_sync_failure CHECK ((state = 'FAILED') = (failure_code IS NOT NULL)),
    CONSTRAINT ck_provider_sync_attempts CHECK (attempts >= 0)
);

-- A login-email change: Cognito's own verification of the NEW address decides it. The address is kept (it is the application's own
-- login email) but never logged or audited; the old address stays in force until the change is committed.
CREATE TABLE account_email_change (
    id               uuid         PRIMARY KEY,
    user_identity_id uuid         NOT NULL REFERENCES user_identity (id),
    new_email        varchar(254) NOT NULL,
    initiated_by     uuid         NOT NULL REFERENCES user_identity (id),
    state            varchar(13)  NOT NULL,
    failure_code     varchar(30),
    created_at       timestamptz  NOT NULL,
    expires_at       timestamptz  NOT NULL,
    completed_at     timestamptz,
    CONSTRAINT ck_email_change_state CHECK (state IN ('REQUESTING', 'AWAITING_CODE', 'COMMITTED', 'CANCELLED', 'EXPIRED', 'FAILED')),
    CONSTRAINT ck_email_change_lower CHECK (new_email = lower(btrim(new_email)) AND new_email ~ '^[a-z0-9._%+-]{1,64}@[a-z0-9.-]{1,185}$'),
    CONSTRAINT ck_email_change_failure CHECK ((state = 'FAILED') = (failure_code IS NOT NULL)),
    CONSTRAINT ck_email_change_done CHECK ((state IN ('COMMITTED', 'CANCELLED', 'EXPIRED', 'FAILED')) = (completed_at IS NOT NULL)),
    CONSTRAINT ck_email_change_expiry CHECK (expires_at > created_at)
);
-- One open change per account, and one open claim per address, so two people can never be changing to the same address at once.
CREATE UNIQUE INDEX uq_email_change_open_account ON account_email_change (user_identity_id) WHERE state IN ('REQUESTING', 'AWAITING_CODE');
CREATE UNIQUE INDEX uq_email_change_open_address ON account_email_change (new_email) WHERE state IN ('REQUESTING', 'AWAITING_CODE');

-- The last Administrator can never be locked out: an ACTIVE identity link of the Administrator account may be ended only in a transaction
-- that leaves it with another ACTIVE link (a recovery replaces the link; it never just removes it). Checked when the transaction commits.
CREATE FUNCTION admin_link_must_remain() RETURNS trigger AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM user_identity u WHERE u.id = NEW.user_identity_id AND u.role = 'ADMIN' AND u.active)
       AND NOT EXISTS (SELECT 1 FROM identity_link l WHERE l.user_identity_id = NEW.user_identity_id AND l.status = 'ACTIVE') THEN
        RAISE EXCEPTION 'the Administrator must keep an active sign-in link' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;
CREATE CONSTRAINT TRIGGER admin_link_must_remain AFTER UPDATE ON identity_link
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.status = 'ACTIVE' AND NEW.status <> 'ACTIVE')
    EXECUTE FUNCTION admin_link_must_remain();

-- A suspended person's live sessions end with their own reason (V15 allowed only LOGOUT, LINK_REVOKED and OPERATOR).
ALTER TABLE auth_session DROP CONSTRAINT ck_auth_session_revocation;
ALTER TABLE auth_session ADD CONSTRAINT ck_auth_session_revocation CHECK (
    (revoked_at IS NULL AND revoked_reason IS NULL)
    OR (revoked_at IS NOT NULL AND revoked_reason IN ('LOGOUT', 'LINK_REVOKED', 'OPERATOR', 'ACCOUNT_SUSPENDED')));

GRANT SELECT, INSERT ON account_suspension, account_provider_sync, account_email_change TO hrpayroll_app;
GRANT UPDATE (reinstated_at, reinstated_by, reinstate_reason) ON account_suspension TO hrpayroll_app;
GRANT UPDATE (desired_enabled, state, failure_code, attempts, updated_at) ON account_provider_sync TO hrpayroll_app;
GRANT UPDATE (state, failure_code, completed_at) ON account_email_change TO hrpayroll_app;
