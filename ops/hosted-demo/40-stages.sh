#!/usr/bin/env bash
# Owner-side driver for the host stages: prep -> provision -> up (all = those three, in order). Usage: 40-stages.sh <run id> <stage>...
#   prep       docker, Compose, three images, proxy image, payslip data volume, CA bundle, and the TLS gates (verify-full by name, plaintext refused, wrong CA,
#              private IP as host) BEFORE any provisioning password exists. Afterwards the master credential object is removed from the bucket.
#   provision  gates (logging none/panic, track_utility off server-wide, then off in the step-0 session), step 0, migrate, provision-maintenance, operator,
#              cleanup, the pg_stat_statements audit, password retention (only stack.env and cleanup.env remain). Afterwards the Cognito object is removed
#              and the parameter group moves to ddl/error.
#   verify-payslips   every READY payslip row against its file in the volume: existence, size, SHA-256 (counts only). Run after any restore.
#   up         docker compose up --wait, an HTTPS request from the host with certificate and host name verified, nothing on port 80.
# `all` refuses to START unless the certificate is installed and the Cognito object is uploaded, so no password is sent toward a run that cannot finish.
. "$(dirname "$0")/lib.sh"
. "$HERE/host-lib.sh"
check_region_env; check_account
pick_run "${1:-}"; load_state; shift || true
[ "$ACCOUNT_ID" = "$EXPECTED_ACCOUNT_ID" ] || die "this run belongs to a different account"
[ "$#" -ge 1 ] || die "give at least one stage (prep provision up all)"
umask 077

set_logging() { # log_statement log_min_error_statement ; dynamic parameters, applied without a reboot
  say "parameter group: log_statement=$1, log_min_error_statement=$2"
  awsr rds modify-db-parameter-group --db-parameter-group-name "$PGROUP" --parameters \
    "ParameterName=log_statement,ParameterValue=$1,ApplyMethod=immediate" "ParameterName=log_min_error_statement,ParameterValue=$2,ApplyMethod=immediate" >/dev/null
  local i s
  for i in $(seq 1 "${PGROUP_SYNC_ATTEMPTS:-40}"); do
    s="$(awsr rds describe-db-instances --db-instance-identifier "$DB_ID" --query 'DBInstances[0].DBParameterGroups[0].ParameterApplyStatus' --output text | tr -d '\r')"
    [ "$s" = in-sync ] && return 0; sleep "${PGROUP_SYNC_SECONDS:-15}"
  done
  die "the parameter group did not report in-sync in time"
}
object_gone() { # key  -> prints PASS/FAIL; the retention check for what travelled through the bucket
  if awsr s3api head-object --bucket "$BUCKET" --key "$1" >/dev/null 2>&1; then echo "FAIL $1 is still in the bucket"; return 1; fi
  echo "PASS $1 is not in the bucket"
}

do_stage() {
  case "$1" in
    prep)      run_host_stage prep && { say "removing the master credential object from S3 (the host keeps its own copy on tmpfs for provision)"; awsr s3 rm "s3://$BUCKET/secrets/master.pw" --only-show-errors; object_gone secrets/master.pw; } ;;
    provision) run_host_stage provision && { awsr s3 rm "s3://$BUCKET/secrets/cognito.env" --only-show-errors; object_gone secrets/cognito.env && set_logging ddl error; } ;;
    up)        run_host_stage up && verify_ingress no ;;
    verify-payslips) run_host_stage verify-payslips ;;   # not part of "all": after a restore, or whenever payslips exist (docs/hosted-demo-runbook.md, section 8)
    *) die "unknown stage '$1'" ;;
  esac
}
stages=("$@")
if [ "${stages[0]}" = all ]; then
  [ "${TLS_OBJECTS_REMOVED:-}" = yes ] || die "the certificate is not installed (run 30-certificate.sh first); no password has been sent"
  [ "${COGNITO_ENV_UPLOADED:-}" = yes ] || die "Cognito is not set up (run 20-cognito.sh first); no password has been sent"
  stages=(prep provision up)
fi
for st in "${stages[@]}"; do
  if ! do_stage "$st"; then
    echo "STOPPED at stage $st. Read the FAIL line(s) above. Then either fix and re-run that stage, or tear down: bash ops/hosted-demo/90-teardown.sh $RUN_ID"
    exit 1
  fi
done
say "stages complete. HTTPS: https://$DEMO_HOST_NAME/ (allowed from $HTTPS_CIDR)"
echo "NEXT: the smoke checklist (docs/hosted-demo-runbook.md, section 6), then TEARDOWN by $DEADLINE_UTC: bash ops/hosted-demo/90-teardown.sh $RUN_ID"
