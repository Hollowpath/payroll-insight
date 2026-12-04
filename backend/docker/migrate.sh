#!/bin/sh
# One-shot, owner-credential step. Secrets arrive only through this process's environment and psql's standard input /
# Flyway's environment; they are never placed on a command line, echoed or logged.
set -eu

: "${POSTGRES_DB:?POSTGRES_DB is required}"
: "${POSTGRES_USER:?POSTGRES_USER is required}"
: "${POSTGRES_PASSWORD:?POSTGRES_PASSWORD is required}"
POSTGRES_HOST="${POSTGRES_HOST:-postgres}"

# The restricted runtime role (hrpayroll_app) is provisioned by the shared provisioning script. It validates APP_DB_USER and
# APP_DB_PASSWORD before anything is sent, requires the secret-safe logging protections (and fails closed without them), and discards
# psql's own output. The cleanup role is NOT provisioned here: it is a separate, explicit hosted-database step
# (provision-maintenance.sh), so the local container stack never creates its login.
# Hosted deployments set DB_TLS_REQUIRED=true: both psql (provision-role.sh) and Flyway must verify the CA and the host name.
if [ "${DB_TLS_REQUIRED:-}" = "true" ]; then
  if [ "${PGSSLMODE:-}" != "verify-full" ] || [ -z "${PGSSLROOTCERT:-}" ] || [ ! -r "$PGSSLROOTCERT" ]; then
    echo "migrate: DB_TLS_REQUIRED needs PGSSLMODE=verify-full and a readable PGSSLROOTCERT; nothing was sent to the database." >&2
    exit 1
  fi
fi

# `migrate.sh flyway` runs only the Flyway step (for example to re-apply migrations); the default runs both steps, as before.
if [ "${1:-}" != "flyway" ]; then
  echo "migrate: provisioning the restricted runtime role"
  sh /usr/local/bin/provision-role.sh runtime
fi

echo "migrate: applying Flyway migrations"
# With PGSSLMODE set (hosted), the same mode and root certificate go into the JDBC URL; unset (local), the URL is unchanged.
FLYWAY_URL="jdbc:postgresql://${POSTGRES_HOST}:5432/${POSTGRES_DB}"
if [ -n "${PGSSLMODE:-}" ]; then
  FLYWAY_URL="${FLYWAY_URL}?sslmode=${PGSSLMODE}"
  if [ -n "${PGSSLROOTCERT:-}" ]; then FLYWAY_URL="${FLYWAY_URL}&sslrootcert=${PGSSLROOTCERT}"; fi
fi
export FLYWAY_URL
export FLYWAY_USER="$POSTGRES_USER"
export FLYWAY_PASSWORD="$POSTGRES_PASSWORD"
export FLYWAY_LOCATIONS="filesystem:/migrations"
flyway migrate
echo "migrate: done"
