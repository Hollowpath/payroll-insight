-- Hosted authentication cleanup (planning/HOSTED_AUTH_DESIGN.md, section 16; resolves the deletion-grant part of OQ-H-11).
--
-- A dedicated maintenance role, hrpayroll_maint, is the ONLY role allowed to delete hosted-auth rows. The web runtime role
-- (hrpayroll_app) is not touched here: it still has no DELETE privilege on any hosted-auth table.
--
-- Provisioning boundary (a role is cluster-wide, a database is not):
--   * This migration only makes sure the role EXISTS (NOLOGIN, so no password is ever in a migration) and grants it table privileges
--     in THIS database. Creating a role needs CREATEROLE or superuser. A migration owner without it must have the role created first
--     by a privileged user (db/provisioning/maintenance_role.sql, which may be run before or after the migrations).
--   * It does NOT grant CONNECT. The role can reach only the databases where the owner has run maintenance_role.sql, so a local or
--     demo database that shares the PostgreSQL cluster with a hosted database stays unreachable to it even though this migration
--     has been applied there too. It also has no login until that script gives it one.
-- Privileges are exactly what the cleanup needs, no more:
--   * SELECT + DELETE on auth_session and auth_login_transaction (the cleanup reads them to choose rows, and deletes sessions first,
--     then transactions that no remaining session references)
--   * nothing on identity_link, audit_event, user_identity or any business table: links and audit rows are preserved by construction.

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'hrpayroll_maint') THEN
        BEGIN
            CREATE ROLE hrpayroll_maint NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT;
        EXCEPTION WHEN insufficient_privilege THEN
            RAISE EXCEPTION 'cannot create role hrpayroll_maint: the migration owner lacks CREATEROLE. A privileged user must run '
                'db/provisioning/maintenance_role.sql first (it creates the role), then repeat the migration.';
        END;
    END IF;
END
$$;

GRANT USAGE ON SCHEMA public TO hrpayroll_maint;
GRANT SELECT, DELETE ON auth_session, auth_login_transaction TO hrpayroll_maint;

-- Supports the cleanup's eligibility scans (a batch must not scan the whole table).
CREATE INDEX ix_auth_session_revoked ON auth_session (revoked_at) WHERE revoked_at IS NOT NULL;
