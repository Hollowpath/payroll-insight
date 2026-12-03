-- Creates (if needed) the cleanup role, gives it a login and a password, and lets it connect to THIS database only. Idempotent. Run as
-- a privileged user connected to the HOSTED database, on the session that has set the password as a session setting:
--     SELECT set_config('app.maintenance_role_password', '<password>', false);
-- It may run before the migrations (a migration owner without CREATEROLE needs that) or after; V18 grants the table privileges.
-- Roles are cluster-wide: the password is one value for the whole cluster, but CONNECT is granted per database, so run this only in
-- the hosted database, never in a local or demo database. The password is never part of this file or of any migration.
DO $$
DECLARE
    pw text := current_setting('app.maintenance_role_password', true);
BEGIN
    IF pw IS NULL OR length(pw) < 16 THEN
        RAISE EXCEPTION 'app.maintenance_role_password must be set to at least 16 characters';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'hrpayroll_maint') THEN
        EXECUTE format('CREATE ROLE hrpayroll_maint LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT PASSWORD %L', pw);
    ELSE
        EXECUTE format('ALTER ROLE hrpayroll_maint LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT PASSWORD %L', pw);
    END IF;
    EXECUTE format('GRANT CONNECT ON DATABASE %I TO hrpayroll_maint', current_database());
END
$$;
