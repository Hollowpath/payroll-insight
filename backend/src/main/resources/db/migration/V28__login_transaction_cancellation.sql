-- Sign-out and a new sign-in start CANCEL the login transactions of the browser's current sign-in, whether or not they have been used, so
-- one still in flight can never produce a session and a session already issued from one stops authenticating.
--
-- * cancelled_at is set once and never cleared or changed. The application also sets consumed_at on a cancelled row nothing had used, so
--   that an application version older than this column (after a rollback) cannot use it either.
-- * Cancellation and session issuance lock the same transaction row (SELECT ... FOR UPDATE).
-- * The guard stays as strict as V15's: a consumed row is immutable except for that one NULL -> value step of cancelled_at. The step-up
--   columns (V25) join the immutable list, since a consumed row can now be updated at all.

ALTER TABLE auth_login_transaction ADD COLUMN cancelled_at timestamptz;
ALTER TABLE auth_login_transaction ADD CONSTRAINT ck_login_tx_cancelled CHECK (cancelled_at IS NULL OR cancelled_at >= created_at);

CREATE OR REPLACE FUNCTION auth_login_transaction_guard() RETURNS trigger AS $$
BEGIN
    IF OLD.cancelled_at IS NOT NULL AND NEW.cancelled_at IS DISTINCT FROM OLD.cancelled_at THEN
        RAISE EXCEPTION 'a cancelled login transaction stays cancelled' USING ERRCODE = '23514';
    END IF;
    IF OLD.consumed_at IS NOT NULL AND (NEW.consumed_at IS DISTINCT FROM OLD.consumed_at
            OR NOT (OLD.cancelled_at IS NULL AND NEW.cancelled_at IS NOT NULL)) THEN
        RAISE EXCEPTION 'a consumed login transaction is immutable' USING ERRCODE = '23514';
    END IF;
    IF NEW.id IS DISTINCT FROM OLD.id OR NEW.state_hash IS DISTINCT FROM OLD.state_hash
       OR NEW.binder_hash IS DISTINCT FROM OLD.binder_hash OR NEW.nonce IS DISTINCT FROM OLD.nonce
       OR NEW.return_path IS DISTINCT FROM OLD.return_path OR NEW.created_at IS DISTINCT FROM OLD.created_at
       OR NEW.expires_at IS DISTINCT FROM OLD.expires_at OR NEW.step_up_account_id IS DISTINCT FROM OLD.step_up_account_id
       OR NEW.step_up_session_id IS DISTINCT FROM OLD.step_up_session_id THEN
        RAISE EXCEPTION 'login transaction columns other than consumed_at and cancelled_at are immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

GRANT UPDATE (cancelled_at) ON auth_login_transaction TO hrpayroll_app;

-- Sessions that exist now were issued for a cookie this version cannot name, so it could never cancel or revoke them, and after a rollback
-- the older version would accept them again. They are all revoked here (everyone signs in again). Pending sign-ins are not touched.
UPDATE auth_session SET revoked_at = now(), revoked_reason = 'OPERATOR' WHERE revoked_at IS NULL;
