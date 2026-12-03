-- Hosted authentication, slice 2 (planning/HOSTED_AUTH_DESIGN.md 12.2): a session may be issued only shortly after its login
-- transaction was consumed. The callback consumes the transaction BEFORE the provider token exchange, so a slow or late provider
-- response must not be able to turn an old consumed transaction into a session. V15 is left untouched (applied migrations are
-- immutable); this migration replaces only the insert-guard function that V15 created.
--
-- The deadline is 15 seconds after consumed_at. It is deliberately longer than the 10-second maximum exchange timeout enforced in
-- the application (HostedLoginService), which leaves headroom for validating the ID token and resolving the link, and is an
-- absolute database backstop even if the application's own deadline check were wrong.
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
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
