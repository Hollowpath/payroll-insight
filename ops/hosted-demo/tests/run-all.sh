#!/usr/bin/env bash
# Every OFFLINE check of the hosted demo scripts (no AWS call, no network): syntax of every script, then the suites. It also re-runs the rehearsal's
# create-order suite, because the demo reuses (and slightly extends) the rehearsal's readiness library. Run from Git Bash:  bash ops/hosted-demo/tests/run-all.sh
set -o pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"; OPS="$HERE/.."; REH="$OPS/../rds-rehearsal"
RC=0
for f in "$OPS"/*.sh "$HERE"/*.sh "$REH/ready-lib.sh" "$REH/runner-ready.sh"; do bash -n "$f" || { echo "SYNTAX FAIL $f"; RC=1; }; done
[ "$RC" -eq 0 ] && echo "syntax: every script parses"
for t in "$HERE/test-inputs-cert-payslip.sh" "$HERE/test-launch-offline.sh" "$HERE/test-invitations-offline.sh" "$HERE/test-account-lifecycle-offline.sh" "$HERE/test-verify-accounts-offline.sh" "$HERE/test-branding-offline.sh" "$HERE/test-preview-offline.sh" "$HERE/test-local-ca.sh" "$HERE/test-provision-local.sh" "$HERE/test-link-stages-local.sh" "$HERE/test-explanation-wiring.sh" "$HERE/test-host-fixes.sh" "$REH/tests/test-create-order.sh" "$REH/tests/test-ready-https.sh" "$REH/tests/test-pgss-counters.sh" "$REH/tests/test-pgss-utility.sh"; do
  bash "$t" | tail -1 || RC=1
done
[ "$RC" -eq 0 ] && echo "all offline checks passed" || echo "SOME OFFLINE CHECKS FAILED"
exit "$RC"
