#!/usr/bin/env bash
# Owner-side driver for the host stages: prep -> provision -> up (all = those three, in order). Usage: 40-stages.sh <run id> <stage>...
#   prep       docker, Compose, three images, proxy image, payslip data volume, CA bundle, and the TLS gates (verify-full by name, plaintext refused, wrong CA,
#              private IP as host) BEFORE any provisioning password exists. Afterwards the master credential object is removed from the bucket.
#   provision  gates (logging none/panic, track_utility off server-wide, then off in the step-0 session), step 0, migrate, provision-maintenance, operator,
#              cleanup, the pg_stat_statements audit, password retention (only stack.env and cleanup.env remain). Afterwards the Cognito object is removed
#              and the parameter group moves to ddl/error.
#   verify-payslips   every READY payslip row against its file in the volume: existence, size, SHA-256 (counts only). Run after any restore.
#   link-officer   the operator command link-officer for the Cognito user made by 25-accounts.sh (its subject is staged from private/officer.env to secrets/officer.env for each attempt only, and removed and confirmed gone afterwards; safe to re-run).
#              The Admin must have created the Payroll Officer in the application first. Not part of `all`.
#   employee-account <EMPLOYEE_NO>   prints the application account id of one Employee, read as hrpayroll_app (the Admin needs it for the link call). Not part of `all`.
#   rehearsal-clock   REHEARSAL_TARGET=<ISO instant>: restart the backend with the isolated synthetic rehearsal clock aimed at it (runs launched with REHEARSAL=yes only). Not part of `all`.
#   up         docker compose up --wait, an HTTPS request from the host with certificate and host name verified, nothing on port 80. For a rehearsal run (REHEARSAL=yes at
#              launch) REHEARSAL_TARGET=<ISO instant> is REQUIRED here and with `all`: the clock is aimed before the first boot.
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
object_gone() { # key  -> PASS only when S3 itself says the key does not exist (404). Present: return 1. Any other error (denied, timeout, throttled): inconclusive, return 2.
  local err rc=0; err="$(awsr s3api head-object --bucket "$BUCKET" --key "$1" 2>&1 >/dev/null)" || rc=$?   # (set -e: the assignment must not abort)
  if [ "$rc" -eq 0 ]; then echo "FAIL $1 is still in the bucket"; return 1; fi
  case "$err" in *"(404)"*|*"Not Found"*|*NoSuchKey*) echo "PASS $1 is not in the bucket"; return 0 ;; esac
  echo "FAIL cannot confirm $1 is gone: the check was inconclusive ($(printf '%s' "$err" | tr -cd '[:print:]' | cut -c1-120)); check the bucket by hand before going on"; return 2
}
remove_object() { # key  -> deletes it, then confirms. Success only when the deletion worked AND absence is confirmed.
  local rc=0
  awsr s3 rm "s3://$BUCKET/$1" --only-show-errors || { rc=$?; echo "FAIL could not delete $1 from the bucket (aws exit $rc); delete it by hand: aws s3 rm s3://$BUCKET/$1"; }
  object_gone "$1" || rc=1
  return "$rc"
}
interrupted_link_officer() { # signal name -> report, attempt the cleanup, say whether S3 absence was confirmed, exit non-zero (130 INT, 143 TERM)
  local sig="$1" code=143 rc=0; [ "$sig" = INT ] && code=130
  trap - INT TERM
  echo "INTERRUPTED by SIG$sig while linking the Officer."
  case "${HOST_CMD_STATE:-none}" in
    sending|running) echo "UNKNOWN: the host command may still be running (state: ${HOST_CMD_STATE}${HOST_CMD_ID:+, command id $HOST_CMD_ID}); its outcome is unknown. Wait for it to end, then run link-officer again: it is safe to repeat." ;;
    finished) echo "The host command had already finished before the interruption; read its PASS/FAIL lines above, or run the stage again." ;;
  esac
  if remove_object secrets/officer.env; then echo "CLEANUP CONFIRMED: secrets/officer.env is absent from the bucket."
  else rc=1; echo "CLEANUP NOT CONFIRMED: secrets/officer.env may still be in the bucket. Delete and check it by hand (docs/hosted-demo-runbook.md, section 18, recovery)."; fi
  exit "$code"
}
link_officer() { # restages the Officer subject from the private local file for THIS attempt only, runs the stage, then always removes the object and confirms it
  local f="$RUN_DIR/private/officer.env" rc=0
  { [ "${OFFICER_SUB_SAVED:-}" = yes ] && [ -s "$f" ]; } || die "the Officer's private subject file is missing (run 25-accounts.sh first; if the user already exists, recover the file as in docs/hosted-demo-runbook.md section 18). A run launched with ADMIN_EMAIL has no operator-made Officer: invite the Officer from the Employees screen instead (runbook section 24)"
  grep -qE '^OFFICER_SUB=[0-9a-f-]{36}$' "$f" || die "the private Officer subject file is not in the expected format"
  say "staging the Officer subject for this attempt only (secrets/officer.env)"
  HOST_CMD_STATE=none; HOST_CMD_ID=""
  trap 'interrupted_link_officer INT' INT; trap 'interrupted_link_officer TERM' TERM
  awsr s3 cp "$(lp "$f")" "s3://$BUCKET/secrets/officer.env" --only-show-errors || { remove_object secrets/officer.env; trap - INT TERM; die "could not stage secrets/officer.env"; }
  run_host_stage link-officer || rc=1
  remove_object secrets/officer.env || rc=1
  trap - INT TERM
  return "$rc"
}

do_stage() {
  case "$1" in
    prep)      run_host_stage prep && { say "removing the master credential object from S3 (the host keeps its own copy on tmpfs for provision)"; remove_object secrets/master.pw; } ;;
    provision) run_host_stage provision && { remove_object secrets/cognito.env && set_logging ddl error; } ;;
    up)        if [ "${REHEARSAL_USED:-}" = yes ]; then
                 [[ "${REHEARSAL_TARGET:-}" =~ ^20[0-9]{2}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(Z|[+-][0-9]{2}:[0-9]{2})$ ]] || die "a rehearsal run needs REHEARSAL_TARGET at the up stage so the first boot is already aimed, for example REHEARSAL_TARGET=2026-01-30T19:00:00+08:00"
                 run_host_stage up "REHEARSAL_TARGET=$REHEARSAL_TARGET" && verify_ingress no
               else run_host_stage up && verify_ingress no; fi ;;
    link-officer) link_officer ;;
    rehearsal-clock) [ "${REHEARSAL_USED:-}" = yes ] || die "this run was not launched with REHEARSAL=yes"
               [[ "${REHEARSAL_TARGET:-}" =~ ^20[0-9]{2}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(Z|[+-][0-9]{2}:[0-9]{2})$ ]] || die "set REHEARSAL_TARGET to the business instant to aim at, for example REHEARSAL_TARGET=2026-01-30T19:00:00+08:00"
               run_host_stage rehearsal-clock "REHEARSAL_TARGET=$REHEARSAL_TARGET" ;;
    employee-account) [[ "${EMPLOYEE_NO:-}" =~ ^[A-Z0-9-]{3,20}$ ]] || die "set EMPLOYEE_NO to the employee number (letters, digits and - only), for example EMPLOYEE_NO=EMP-0002"
               run_host_stage employee-account "EMPLOYEE_NO=$EMPLOYEE_NO" ;;
    verify-payslips) run_host_stage verify-payslips ;;   # not part of "all": after a restore, or whenever payslips exist (docs/hosted-demo-runbook.md, section 8)
    *) die "unknown stage '$1'" ;;
  esac
}
stages=("$@")
if [ "${stages[0]}" = all ]; then
  [ "${TLS_OBJECTS_REMOVED:-}" = yes ] || die "the certificate is not installed (run 30-certificate.sh first); no password has been sent"
  [ "${COGNITO_ENV_UPLOADED:-}" = yes ] || die "Cognito is not set up (run 20-cognito.sh first); no password has been sent"
  stages=(prep provision up)
  if [ "${REHEARSAL_USED:-}" = yes ]; then [[ "${REHEARSAL_TARGET:-}" =~ ^20[0-9]{2}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(Z|[+-][0-9]{2}:[0-9]{2})$ ]] || die "a rehearsal run needs REHEARSAL_TARGET with the all stages (so the first boot is aimed at it): no password has been sent"; fi
fi
for st in "${stages[@]}"; do
  if ! do_stage "$st"; then
    echo "STOPPED at stage $st. Read the FAIL line(s) above. Then either fix and re-run that stage, or tear down: bash ops/hosted-demo/90-teardown.sh $RUN_ID"
    exit 1
  fi
done
say "stages complete. HTTPS: https://$DEMO_HOST_NAME/ (allowed from $HTTPS_CIDR)"
echo "NEXT: the smoke checklist (docs/hosted-demo-runbook.md, section 6), then TEARDOWN by $DEADLINE_UTC: bash ops/hosted-demo/90-teardown.sh $RUN_ID"
