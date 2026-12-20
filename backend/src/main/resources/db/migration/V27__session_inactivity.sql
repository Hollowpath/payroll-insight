-- Sessions expire after 30 minutes without activity (idle) or 8 hours after sign-in (absolute), whichever comes first.
--
-- * auth_session gets last_seen_at, the time of the last user activity. expires_at stays the ABSOLUTE end and is still fixed at issue time and
--   immutable: activity only moves last_seen_at, never the absolute end, so a session can never outlive 8 hours.
-- * Sessions that exist now KEEP their original expires_at (created_at + 15 minutes). Their last_seen_at is backfilled to created_at, so the
--   idle rule (created_at + 30 minutes) can never make an existing session live longer than it was issued for.
-- * The update guard (V15) rejects every update of a revoked row and every change but the revocation columns. The backfill must therefore
--   touch revoked rows too (last_seen_at is NOT NULL for all rows), so the guard is disabled for exactly this one statement inside this
--   migration's transaction and re-enabled before it ends. Nothing else runs between, and the migration runs as the table owner.
-- * The runtime role may update last_seen_at only: the guard allows it to move forward, never on a revoked row, never past the absolute end
--   and never after the idle window has passed. These checks repeat in the application's UPDATE ... WHERE; the database is the backstop, so a
--   delayed or concurrent activity update cannot revive an expired or revoked session.

ALTER TABLE auth_session ADD COLUMN last_seen_at timestamptz;

ALTER TABLE auth_session DISABLE TRIGGER auth_session_update_guard;
UPDATE auth_session SET last_seen_at = created_at;
ALTER TABLE auth_session ENABLE TRIGGER auth_session_update_guard;

ALTER TABLE auth_session ALTER COLUMN last_seen_at SET NOT NULL;
ALTER TABLE auth_session ADD CONSTRAINT ck_auth_session_last_seen CHECK (last_seen_at >= created_at);

-- Fixed at issue time and immutable, but no longer exactly 15 minutes: at most 8 hours after creation. (The application issues exactly
-- 8 hours; existing rows keep their 15 minutes.)
ALTER TABLE auth_session DROP CONSTRAINT ck_auth_session_lifetime;
ALTER TABLE auth_session ADD CONSTRAINT ck_auth_session_lifetime CHECK (expires_at > created_at AND expires_at <= created_at + interval '8 hours');

-- A session inserted without last_seen_at starts its idle window at creation.
CREATE OR REPLACE FUNCTION auth_session_insert_guard() RETURNS trigger AS $$
DECLARE
    consumed timestamptz;
BEGIN
    SELECT t.consumed_at INTO consumed FROM auth_login_transaction t WHERE t.id = NEW.login_transaction_id;
    IF consumed IS NULL THEN
        RAISE EXCEPTION 'a session requires a consumed login transaction' USING ERRCODE = '23514';
    END IF;
    IF NEW.created_at < consumed OR NEW.created_at > consumed + interval '15 seconds' THEN
        RAISE EXCEPTION 'a session must be issued within 15 seconds of the login transaction being consumed' USING ERRCODE = '23514';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM identity_link l WHERE l.id = NEW.identity_link_id AND l.user_identity_id = NEW.user_identity_id
                   AND l.status = 'ACTIVE') THEN
        RAISE EXCEPTION 'a session requires an active identity link' USING ERRCODE = '23514';
    END IF;
    NEW.last_seen_at := COALESCE(NEW.last_seen_at, NEW.created_at);
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION auth_session_update_guard() RETURNS trigger AS $$
BEGIN
    IF OLD.revoked_at IS NOT NULL THEN
        RAISE EXCEPTION 'a revoked session is immutable' USING ERRCODE = '23514';
    END IF;
    IF NEW.id IS DISTINCT FROM OLD.id OR NEW.token_hash IS DISTINCT FROM OLD.token_hash
       OR NEW.user_identity_id IS DISTINCT FROM OLD.user_identity_id OR NEW.identity_link_id IS DISTINCT FROM OLD.identity_link_id
       OR NEW.login_transaction_id IS DISTINCT FROM OLD.login_transaction_id OR NEW.created_at IS DISTINCT FROM OLD.created_at
       OR NEW.expires_at IS DISTINCT FROM OLD.expires_at THEN
        RAISE EXCEPTION 'session columns other than the revocation columns and last_seen_at are immutable' USING ERRCODE = '23514';
    END IF;
    IF NEW.last_seen_at IS DISTINCT FROM OLD.last_seen_at THEN
        IF NEW.last_seen_at <= OLD.last_seen_at THEN
            RAISE EXCEPTION 'last_seen_at only moves forward' USING ERRCODE = '23514';
        END IF;
        IF NEW.last_seen_at >= OLD.expires_at THEN
            RAISE EXCEPTION 'activity cannot be recorded after the absolute expiry' USING ERRCODE = '23514';
        END IF;
        IF NEW.last_seen_at >= OLD.last_seen_at + interval '30 minutes' THEN
            RAISE EXCEPTION 'activity cannot be recorded after the idle expiry' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

GRANT UPDATE (last_seen_at) ON auth_session TO hrpayroll_app;
