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
echo "migrate: provisioning the restricted runtime role"
sh /usr/local/bin/provision-role.sh runtime

echo "migrate: applying Flyway migrations"
export FLYWAY_URL="jdbc:postgresql://${POSTGRES_HOST}:5432/${POSTGRES_DB}"
export FLYWAY_USER="$POSTGRES_USER"
export FLYWAY_PASSWORD="$POSTGRES_PASSWORD"
export FLYWAY_LOCATIONS="filesystem:/migrations"
flyway migrate
echo "migrate: done"
