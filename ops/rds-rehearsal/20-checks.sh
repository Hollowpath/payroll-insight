#!/usr/bin/env bash
# Owner-side driver for the database checks. Each stage runs runner-checks.sh on the runner through Session Manager and prints only
# its PASS/FAIL/INFO lines. Usage: 20-checks.sh <run id> <stage>...   stages: prep step0 setup tls logs web all
#   all = prep step0 setup tls logs   (web is optional and not part of "all")
# Stages must run in that order. The six-hour limit is checked before every stage. A FAIL stops the sequence: read it, then decide
# whether to continue or to run 90-teardown.sh. Nothing here prints a credential.
. "$(dirname "$0")/lib.sh"
check_region_env; check_account
pick_run "${1:-}"; load_state; shift || true
[ "$ACCOUNT_ID" = "$EXPECTED_ACCOUNT_ID" ] || die "this run belongs to a different account"
[ "$#" -ge 1 ] || die "give at least one stage (prep step0 setup tls logs web all)"
umask 077

set_logging() { # log_statement log_min_error_statement ; dynamic parameters, applied without a reboot
  say "parameter group: log_statement=$1, log_min_error_statement=$2"
  awsr rds modify-db-parameter-group --db-parameter-group-name "$PGROUP" --parameters \
    "ParameterName=log_statement,ParameterValue=$1,ApplyMethod=immediate" "ParameterName=log_min_error_statement,ParameterValue=$2,ApplyMethod=immediate" >/dev/null
  local i s
  for i in $(seq 1 40); do
    s="$(awsr rds describe-db-instances --db-instance-identifier "$DB_ID" --query 'DBInstances[0].DBParameterGroups[0].ParameterApplyStatus' --output text)"
    [ "$s" = in-sync ] && return 0; sleep 15
  done
  die "the parameter group did not report in-sync within 10 minutes"
}

run_stage() { # stage
  within_time_box
  say "runner stage: $1"
  # Always ship the CURRENT local scripts, so a fixed script is what runs on a re-run of a stage (the copy uploaded at creation is stale).
  awsr s3 cp "$(lp "$HERE/runner-checks.sh")" "s3://$BUCKET/runner/runner-checks.sh" --only-show-errors
  awsr s3 cp "$(lp "$HERE/probe-lib.sh")" "s3://$BUCKET/runner/probe-lib.sh" --only-show-errors
  cat > "$RUN_DIR/ssm-$1.json" <<EOF
{"commands":["aws s3 cp s3://$BUCKET/runner/runner-checks.sh /root/runner-checks.sh --region $REGION --only-show-errors","aws s3 cp s3://$BUCKET/runner/probe-lib.sh /root/probe-lib.sh --region $REGION --only-show-errors","BUCKET=$BUCKET bash /root/runner-checks.sh $1"]}
EOF
  local cid st=""
  cid="$(awsr ssm send-command --instance-ids "$INSTANCE_ID" --document-name AWS-RunShellScript --comment "hrp-rds-rehearsal $1" \
         --timeout-seconds 1800 --parameters "$(fileurl "$RUN_DIR/ssm-$1.json")" --query Command.CommandId --output text)"
  [ -n "$cid" ] && [ "$cid" != None ] || { echo "send-command returned no command id"; return 1; }
  local i
  for i in $(seq 1 360); do
    st="$(awsr ssm get-command-invocation --command-id "$cid" --instance-id "$INSTANCE_ID" --query Status --output text 2>/dev/null || true)"
    case "$st" in Success|Failed|Cancelled|TimedOut) break;; esac; sleep 5
  done
  awsr ssm get-command-invocation --command-id "$cid" --instance-id "$INSTANCE_ID" --query StandardOutputContent --output text | tee "$RUN_DIR/out-$1.txt"
  if [ "$st" != Success ]; then
    echo "--- stage $1 ended '$st'; last stderr lines (runner-side messages, no secrets by construction):"
    awsr ssm get-command-invocation --command-id "$cid" --instance-id "$INSTANCE_ID" --query StandardErrorContent --output text | tail -n 15
    return 1
  fi
}

do_stage() { # each stage is one && chain, so a failing stage fails the whole function
  case "$1" in
    prep)  run_stage prep && { say "removing the master password object from S3 (the runner keeps its own copy on tmpfs)"; awsr s3 rm "s3://$BUCKET/secrets/master.pw" --only-show-errors; } ;;
    step0) set_logging none panic && run_stage step0 && set_logging ddl error ;;   # ddl from here on: secret-safe logging becomes observable
    setup) run_stage setup ;;
    tls)   run_stage tls ;;
    logs)  run_stage logs ;;
    web)   run_stage web ;;
    *) die "unknown stage '$1'" ;;
  esac
}

stages=("$@"); [ "${stages[0]}" = all ] && stages=(prep step0 setup tls logs)
for st in "${stages[@]}"; do
  if ! do_stage "$st"; then
    echo "STOPPED at stage $st. Read the FAIL line(s) above. Then either fix and re-run that stage, or tear down: bash ops/rds-rehearsal/90-teardown.sh $RUN_ID"
    awsr s3 cp "s3://$BUCKET/reports/report.txt" "$(lp "$RUN_DIR/report.txt")" --only-show-errors 2>/dev/null || true
    exit 1
  fi
done
awsr s3 cp "s3://$BUCKET/reports/report.txt" "$(lp "$RUN_DIR/report.txt")" --only-show-errors || true
say "stages complete. Report (names, flags, counts only): $RUN_DIR/report.txt"
echo "NEXT: bash ops/rds-rehearsal/30-verify-network.sh $RUN_ID   (again), then TEARDOWN: bash ops/rds-rehearsal/90-teardown.sh $RUN_ID"
