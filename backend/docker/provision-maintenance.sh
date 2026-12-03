#!/bin/sh
# The explicit HOSTED-database step that gives the cleanup role (hrpayroll_maint) its login and its CONNECT on this one database.
# It is never run by migrate.sh, the local container stack or any test fixture other than the hosted rehearsal. Run it only against
# the hosted database (a role is cluster-wide, CONNECT is per database); order and privileges: docs/hosted-runbook.md.
# Environment: POSTGRES_HOST, POSTGRES_DB, POSTGRES_USER, POSTGRES_PASSWORD (the migration account) and MAINT_DB_PASSWORD.
set -eu
exec sh /usr/local/bin/provision-role.sh maintenance
