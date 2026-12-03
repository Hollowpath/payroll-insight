-- Creates (if needed) the cleanup role, gives it a login and a password, and lets it connect to THIS database only. Idempotent. Run as
-- a privileged user connected to the HOSTED database, on the session that has set the password as a session setting:
--     SELECT set_config('app.maintenance_role_password', '<password>', false);
-- It may run before the migrations (a migration owner without CREATEROLE needs that) or after; V18 grants the table privileges.
-- Roles are cluster-wide: the password is one value for the whole cluster, but CONNECT is granted per database, so run this only in
-- the hosted database, never in a local or demo database. The password is never part of this file or of any migration.
--
-- Account: a superuser, or a non-superuser that owns this database and has CREATEROLE (the supported hosted setup). Such an account can
-- only alter a role it created or holds ADMIN OPTION on; if the role was created by someone else the run fails (permission denied to
-- alter role) and a privileged user must GRANT hrpayroll_maint TO <account> WITH ADMIN OPTION first.
DO $$
DECLARE
    pw text := current_setting('app.maintenance_role_password', true);
    superuser boolean := (SELECT rolsuper FROM pg_roles WHERE rolname = current_user);
BEGIN
    IF pw IS NULL OR length(pw) < 16 THEN
        RAISE EXCEPTION 'app.maintenance_role_password must be set to at least 16 characters';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'hrpayroll_maint') THEN
        EXECUTE format('CREATE ROLE hrpayroll_maint LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT PASSWORD %L', pw);
    ELSIF superuser THEN
        EXECUTE format('ALTER ROLE hrpayroll_maint LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT PASSWORD %L', pw);
    ELSE
        -- PostgreSQL 16 does not let a CREATEROLE account restate SUPERUSER, REPLICATION or BYPASSRLS (even to turn them off), so it changes
        -- only the login and the password, then refuses a role that is not the restricted one (this whole statement is rolled back).
        EXECUTE format('ALTER ROLE hrpayroll_maint LOGIN PASSWORD %L', pw);
        IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'hrpayroll_maint'
                   AND (rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls OR rolinherit)) THEN
            RAISE EXCEPTION 'role hrpayroll_maint has privileged attributes; a superuser must restore it to NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT';
        END IF;
    END IF;
    EXECUTE format('GRANT CONNECT ON DATABASE %I TO hrpayroll_maint', current_database());
END
$$;
