-- Creates (or re-syncs the password of) the restricted application role. Idempotent. Run as the database owner,
-- BEFORE the migrations, on the same session that has set the password as a session setting:
--     SELECT set_config('app.runtime_role_password', '<password>', false);
-- The password is never part of this file or of any migration. Privileges are granted by V2__runtime_role_privileges.sql.
DO $$
DECLARE
    pw text := current_setting('app.runtime_role_password', true);
BEGIN
    IF pw IS NULL OR length(pw) < 16 THEN
        RAISE EXCEPTION 'app.runtime_role_password must be set to at least 16 characters';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'hrpayroll_app') THEN
        EXECUTE format('CREATE ROLE hrpayroll_app LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT PASSWORD %L', pw);
    ELSE
        EXECUTE format('ALTER ROLE hrpayroll_app LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT PASSWORD %L', pw);
    END IF;
END
$$;
