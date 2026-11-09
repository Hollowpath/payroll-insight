-- Least-privilege grants for the application's runtime role (hrpayroll_app).
-- The role itself is created by db/provisioning/runtime_role.sql (scripts/migrate.ps1 runs it first) so that no
-- password ever appears in a migration. This migration fails loudly if the role does not exist yet.
--
-- The runtime role does NOT own any object and has no DELETE, TRUNCATE, REFERENCES or TRIGGER privilege anywhere,
-- no UPDATE on salary history or audit rows, no CREATE on the schema, and no access to the Flyway history table.
-- Future migrations must grant explicitly; default privileges are intentionally not used.

REVOKE ALL ON ALL TABLES IN SCHEMA public FROM PUBLIC;
REVOKE ALL ON ALL SEQUENCES IN SCHEMA public FROM PUBLIC;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;

DO $$
BEGIN
    EXECUTE format('REVOKE ALL ON DATABASE %I FROM PUBLIC', current_database());
    EXECUTE format('GRANT CONNECT ON DATABASE %I TO hrpayroll_app', current_database());
END
$$;

GRANT USAGE ON SCHEMA public TO hrpayroll_app;

-- Mutable business records.
GRANT SELECT, INSERT, UPDATE ON employee, user_identity TO hrpayroll_app;
-- Append-only records: no UPDATE, no DELETE for the runtime role (the audit trigger remains a second layer).
GRANT SELECT, INSERT ON salary_version, audit_event TO hrpayroll_app;
GRANT USAGE ON SEQUENCE employee_no_seq TO hrpayroll_app;
