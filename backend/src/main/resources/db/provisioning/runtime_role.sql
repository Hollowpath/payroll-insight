-- Creates (or re-syncs the password of) the restricted application role. Idempotent. Run as the database owner,
-- BEFORE the migrations, on the same session that has set the password as a session setting:
--     SELECT set_config('app.runtime_role_password', '<password>', false);
-- The password is never part of this file or of any migration. Privileges are granted by V2__runtime_role_privileges.sql.
--
-- Account: a superuser, or a non-superuser that owns the database and has CREATEROLE (the supported hosted setup). Such an account can
-- only alter a role it created or holds ADMIN OPTION on.
DO $$
DECLARE
    pw text := current_setting('app.runtime_role_password', true);
    superuser boolean := (SELECT rolsuper FROM pg_roles WHERE rolname = current_user);
BEGIN
    IF pw IS NULL OR length(pw) < 16 THEN
        RAISE EXCEPTION 'app.runtime_role_password must be set to at least 16 characters';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'hrpayroll_app') THEN
        EXECUTE format('CREATE ROLE hrpayroll_app LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT PASSWORD %L', pw);
    ELSIF superuser THEN
        EXECUTE format('ALTER ROLE hrpayroll_app LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT PASSWORD %L', pw);
    ELSE
        -- PostgreSQL 16 does not let a CREATEROLE account restate SUPERUSER, REPLICATION or BYPASSRLS (even to turn them off), so it changes
        -- only the login and the password, then refuses a role that is not the restricted one (this whole statement is rolled back).
        EXECUTE format('ALTER ROLE hrpayroll_app LOGIN PASSWORD %L', pw);
        IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'hrpayroll_app'
                   AND (rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls OR rolinherit)) THEN
            RAISE EXCEPTION 'role hrpayroll_app has privileged attributes; a superuser must restore it to NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT';
        END IF;
    END IF;
END
$$;
