#!/bin/sh
# Provisions ONE database role (login and password) through db/provisioning/*.sql. Usage: provision-role.sh runtime|maintenance
#   runtime      hrpayroll_app   (APP_DB_PASSWORD)    run by migrate.sh before Flyway, for every database
#   maintenance  hrpayroll_maint (MAINT_DB_PASSWORD)  run ONLY by provision-maintenance.sh, an explicit step for the hosted database
# The connection account (POSTGRES_USER) is whoever migrates: the PostgreSQL superuser in the local stack, or a non-superuser with
# CREATEROLE that owns the database (see docs/hosted-runbook.md, "Database setup order"). Secrets arrive only through this
# process's environment and psql's standard input; they are never placed on a command line, echoed or logged.
set -eu

kind="${1:-}"
case "$kind" in
  runtime)
    tag=migrate; role=hrpayroll_app; secret_name=APP_DB_PASSWORD; user_name=APP_DB_USER
    setting=app.runtime_role_password; sqlfile=/provisioning/runtime_role.sql; sql_name=runtime_role.sql ;;
  maintenance)
    tag=provision-maintenance; role=hrpayroll_maint; secret_name=MAINT_DB_PASSWORD; user_name=MAINT_DB_USER
    setting=app.maintenance_role_password; sqlfile=/provisioning/maintenance_role.sql; sql_name=maintenance_role.sql ;;
  *)
    echo "usage: provision-role.sh runtime|maintenance" >&2
    exit 2 ;;
esac

: "${POSTGRES_DB:?POSTGRES_DB is required}"
: "${POSTGRES_USER:?POSTGRES_USER is required}"
: "${POSTGRES_PASSWORD:?POSTGRES_PASSWORD is required}"
POSTGRES_HOST="${POSTGRES_HOST:-postgres}"
# The two names above are fixed words chosen by this script, never caller input, so the indirect read below is safe.
eval "password=\${$secret_name:-}"
eval "wanted_role=\${$user_name:-$role}"
if [ -z "$password" ]; then
  echo "$tag: $secret_name is required" >&2
  exit 1
fi

# The SQL file creates exactly this role (and V2 / V18 grant its privileges), so another name cannot be honoured.
if [ "$wanted_role" != "$role" ]; then
  echo "$tag: $user_name must be $role (the role created by $sql_name)." >&2
  exit 1
fi

# Validate BEFORE anything is sent to PostgreSQL: the SQL requires at least 16 characters, and the value is placed in a quoted SQL
# literal, so only letters, digits and . _ ~ - are accepted (random hex is recommended). The value is never echoed.
if [ "${#password}" -lt 16 ]; then
  echo "$tag: $secret_name must be at least 16 characters; nothing was sent to the database." >&2
  exit 1
fi
case "$password" in
  *[!A-Za-z0-9._~-]*)
    echo "$tag: $secret_name may contain only letters, digits and . _ ~ - (use random hex); nothing was sent to the database." >&2
    exit 1 ;;
esac

# PostgreSQL would otherwise log a failed statement (including a CREATE/ALTER ROLE ... PASSWORD text in the error context) and, with
# log_statement set, every statement. These four settings turn that off for this session. Changing them needs superuser, or on
# PostgreSQL 15 and later an explicit GRANT SET ON PARAMETER for the connecting account. The protections are REQUIRED: if they cannot
# be applied the run stops here, before the password is sent (fail closed). There is no option to skip them.
protections() {
  printf "SET log_min_error_statement = 'panic';\nSET log_error_verbosity = 'terse';\nSET log_statement = 'none';\nSET log_min_duration_statement = -1;\n"
}
# Hosted deployments set DB_TLS_REQUIRED=true: the connection must verify the server certificate against a given CA AND the host name
# (libpq verify-full). Anything weaker, or a missing CA file, stops here, before anything is sent. Unset (the local stack), nothing changes.
if [ "${DB_TLS_REQUIRED:-}" = "true" ]; then
  if [ "${PGSSLMODE:-}" != "verify-full" ] || [ -z "${PGSSLROOTCERT:-}" ] || [ ! -r "$PGSSLROOTCERT" ]; then
    echo "$tag: DB_TLS_REQUIRED needs PGSSLMODE=verify-full and a readable PGSSLROOTCERT; nothing was sent to the database." >&2
    exit 1
  fi
fi
export PGPASSWORD="$POSTGRES_PASSWORD"
psql_session() {
  psql -v ON_ERROR_STOP=1 -q -o /dev/null -h "$POSTGRES_HOST" -U "$POSTGRES_USER" -d "$POSTGRES_DB"
}

# Step 1, carrying no secret: prove the protections can be applied, with the server's own message visible (it names only a parameter).
if ! reason=$(protections | psql_session 2>&1 >/dev/null); then
  echo "$tag: the database account cannot apply the secret-safe logging protections, so nothing was sent to the database." >&2
  echo "$tag: it needs superuser, or GRANT SET ON PARAMETER log_min_error_statement, log_error_verbosity, log_statement, log_min_duration_statement (PostgreSQL 15 or later)." >&2
  printf '%s\n' "$reason" | head -n 3 | sed "s/^/$tag: server said: /" >&2
  exit 1
fi

# Step 2: the protections again, in the SAME session, then the password. Output and errors are discarded, so a failure prints only
# the generic message below.
if ! {
  protections
  printf "SELECT set_config('%s', '%s', false);\n" "$setting" "$password"
  cat "$sqlfile"
} | psql_session >/dev/null 2>&1; then
  echo "$tag: provisioning the $role role failed (details are withheld so no password is logged); check that PostgreSQL is reachable and that the database account has the privileges listed in docs/hosted-runbook.md (Database setup order)." >&2
  exit 1
fi
unset PGPASSWORD
echo "$tag: the $role role is provisioned"
