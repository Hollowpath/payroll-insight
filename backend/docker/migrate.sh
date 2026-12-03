#!/bin/sh
# One-shot, owner-credential step. Secrets arrive only through this process's environment and psql's standard input /
# Flyway's environment; they are never placed on a command line, echoed or logged.
set -eu

: "${POSTGRES_DB:?POSTGRES_DB is required}"
: "${POSTGRES_USER:?POSTGRES_USER is required}"
: "${POSTGRES_PASSWORD:?POSTGRES_PASSWORD is required}"
: "${APP_DB_PASSWORD:?APP_DB_PASSWORD is required}"
POSTGRES_HOST="${POSTGRES_HOST:-postgres}"

# runtime_role.sql creates exactly this role, and V2 grants its privileges.
if [ "${APP_DB_USER:-hrpayroll_app}" != "hrpayroll_app" ]; then
  echo "migrate: APP_DB_USER must be hrpayroll_app (the role created by runtime_role.sql)." >&2
  exit 1
fi

# Validate BEFORE anything is sent to PostgreSQL: runtime_role.sql requires at least 16 characters, and the value is placed in
# a quoted SQL literal, so only letters, digits and . _ ~ - are accepted (random hex is recommended). The value is never echoed.
if [ "${#APP_DB_PASSWORD}" -lt 16 ]; then
  echo "migrate: APP_DB_PASSWORD must be at least 16 characters; nothing was sent to the database." >&2
  exit 1
fi
case "$APP_DB_PASSWORD" in
  *[!A-Za-z0-9._~-]*)
    echo "migrate: APP_DB_PASSWORD may contain only letters, digits and . _ ~ - (use random hex); nothing was sent to the database." >&2
    exit 1 ;;
esac

echo "migrate: provisioning the restricted runtime role"
export PGPASSWORD="$POSTGRES_PASSWORD"
# The session first turns off the server's statement and context logging, because PostgreSQL would otherwise log the failed
# statement (including a CREATE/ALTER ROLE ... PASSWORD text in the error context) to its own log. Only a superuser may change
# these settings; if they cannot be set, psql stops here (ON_ERROR_STOP) BEFORE the password is sent. psql's own output and
# errors are discarded, so a failure prints only the generic message below.
if ! {
  printf "SET log_min_error_statement = 'panic';\nSET log_error_verbosity = 'terse';\nSET log_statement = 'none';\nSET log_min_duration_statement = -1;\n"
  printf "SELECT set_config('app.runtime_role_password', '%s', false);\n" "$APP_DB_PASSWORD"
  cat /provisioning/runtime_role.sql
} | psql -v ON_ERROR_STOP=1 -q -o /dev/null -h "$POSTGRES_HOST" -U "$POSTGRES_USER" -d "$POSTGRES_DB" >/dev/null 2>&1; then
  echo "migrate: provisioning the runtime role failed (details are withheld so no password is logged); check that PostgreSQL is reachable and the owner credentials and privileges are valid." >&2
  exit 1
fi
unset PGPASSWORD

echo "migrate: applying Flyway migrations"
export FLYWAY_URL="jdbc:postgresql://${POSTGRES_HOST}:5432/${POSTGRES_DB}"
export FLYWAY_USER="$POSTGRES_USER"
export FLYWAY_PASSWORD="$POSTGRES_PASSWORD"
export FLYWAY_LOCATIONS="filesystem:/migrations"
flyway migrate
echo "migrate: done"
