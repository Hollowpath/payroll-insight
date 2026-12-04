#!/usr/bin/env bash
# Runs every OFFLINE check for the RDS rehearsal scripts: shell syntax, the setting probe, and the network verifier's CR normalization.
# No AWS call, no database, no Docker. (06-local-launch-guards.sh is separate: it needs Docker and the built image.)
# Run from the repository root in Git Bash:  bash ops/rds-rehearsal/tests/run-all.sh
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RC=0; set -o pipefail
echo "== bash -n"
for f in "$HERE"/../*.sh "$HERE"/*.sh; do bash -n "$f" && echo "ok   $(basename "$f")" || { echo "BAD  $f"; RC=1; }; done
echo "== probe"; bash "$HERE/test-probe-setting.sh" | tail -1 || RC=1
echo "== network verifier CRLF"; bash "$HERE/test-network-verifier-crlf.sh" | tail -1 || RC=1
echo "== pg_stat_statements (disposable local PostgreSQL 16 in Docker; skipped if the image is absent)"; bash "$HERE/test-pgss-utility.sh" | tail -1 || RC=1
echo "== create order with a stand-in aws (Session Manager and readiness before RDS and any password)"; bash "$HERE/test-create-order.sh" | tail -1 || RC=1
[ "$RC" -eq 0 ] && echo "all offline checks passed" || echo "OFFLINE CHECKS FAILED"
exit "$RC"
