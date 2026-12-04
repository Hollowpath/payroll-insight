#!/bin/sh
# TEST-ONLY. Step 0 of "Database setup order" (docs/hosted-runbook.md) for the disposable PostgreSQL: a non-superuser migration
# account with CREATEROLE that owns the hosted database, plus the four GRANT SET ON PARAMETER privileges. On a real deployment this
# is privileged one-time work done outside the repository. Runs once, on an empty data volume, as the bootstrap superuser.
set -eu
psql -v ON_ERROR_STOP=1 -q -v mig="$HOSTED_MIGRATION_USER" -v pw="$HOSTED_MIGRATION_PASSWORD" -v db="$HOSTED_DB_NAME" \
  --username "$POSTGRES_USER" --dbname postgres <<'SQL'
-- the server runs with log_statement=all in the rehearsal: keep this session's password statement out of its log
SET log_statement = 'none';
SET log_min_error_statement = 'panic';
CREATE ROLE :"mig" LOGIN NOSUPERUSER NOCREATEDB CREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD :'pw';
CREATE DATABASE :"db" OWNER :"mig";
GRANT SET ON PARAMETER log_min_error_statement, log_error_verbosity, log_statement, log_min_duration_statement TO :"mig";
SQL
