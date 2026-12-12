#!/usr/bin/env bash
# Owner-side helpers that talk to the host through Session Manager. SOURCE after lib.sh, with the run loaded (state.env). They print only the
# PASS / FAIL / INFO lines the host stages print, never a credential.
SSM_STAGE_POLL_ATTEMPTS="${SSM_STAGE_POLL_ATTEMPTS:-360}"; SSM_STAGE_POLL_SECONDS="${SSM_STAGE_POLL_SECONDS:-5}"

# run_host_stage <stage> [NAME=value ...]   ships the CURRENT scripts, runs host-stages.sh <stage>, prints its lines; non-zero unless it ended Success
# with no FAIL line. Extra values are validated (letters, digits and . _ : / @ + % = - only) so they cannot carry a shell metacharacter.
run_host_stage() {
  local stage="$1"; shift
  within_time_box
  local extra="" kv
  for kv in "$@"; do [[ "$kv" =~ ^[A-Z_]+=[A-Za-z0-9._:/@+%=-]*$ ]] || die "refusing an unsafe value for the host stage"; extra+="$kv "; done
  say "host stage: $stage"
  awsr s3 cp "$(lp "$HERE/host-stages.sh")" "s3://$BUCKET/host/host-stages.sh" --only-show-errors
  awsr s3 cp "$(lp "$REH/probe-lib.sh")" "s3://$BUCKET/host/probe-lib.sh" --only-show-errors
  awsr s3 cp "$(lp "$HERE/cert-lib.sh")" "s3://$BUCKET/host/cert-lib.sh" --only-show-errors
  awsr s3 cp "$(lp "$HERE/payslip-lib.sh")" "s3://$BUCKET/host/payslip-lib.sh" --only-show-errors
  printf '{"commands":["for f in host-stages.sh probe-lib.sh cert-lib.sh payslip-lib.sh; do aws s3 cp s3://%s/host/$f /root/$f --region %s --only-show-errors; done","%sBUCKET=%s bash /root/host-stages.sh %s"]}' \
    "$BUCKET" "$REGION" "$extra" "$BUCKET" "$stage" > "$RUN_DIR/ssm-$stage.json"
  local cid st="" i out
  HOST_CMD_STATE=sending; HOST_CMD_ID=""   # for an interrupted driver: "sending" and "running" mean the remote outcome is unknown
  cid="$(awsr ssm send-command --instance-ids "$INSTANCE_ID" --document-name AWS-RunShellScript --comment "hrp-demo $stage" \
         --timeout-seconds 1800 --parameters "$(fileurl "$RUN_DIR/ssm-$stage.json")" --query Command.CommandId --output text 2>"$RUN_DIR/last.err" | tr -d '\r')" || cid=""
  if [ -z "$cid" ] || [ "$cid" = None ]; then HOST_CMD_STATE=none; echo "send-command was refused or returned no command id: $(head -c 200 "$RUN_DIR/last.err" 2>/dev/null | tr -cd '[:print:]')"; return 1; fi
  HOST_CMD_STATE=running; HOST_CMD_ID="$cid"
  for i in $(seq 1 "$SSM_STAGE_POLL_ATTEMPTS"); do
    st="$(awsr ssm get-command-invocation --command-id "$cid" --instance-id "$INSTANCE_ID" --query Status --output text 2>/dev/null | tr -d '\r' || true)"
    case "$st" in Success|Failed|Cancelled|TimedOut) HOST_CMD_STATE=finished; break;; esac; sleep "$SSM_STAGE_POLL_SECONDS"
  done
  out="$(awsr ssm get-command-invocation --command-id "$cid" --instance-id "$INSTANCE_ID" --query StandardOutputContent --output text 2>/dev/null | tr -d '\r' || true)"
  printf '%s\n' "$out" | grep -E '^(PASS|FAIL|INFO) ' | cut -c1-240 | tee "$RUN_DIR/out-$stage.txt" || true
  if [ "$st" != Success ]; then
    echo "--- stage $stage ended '${st:-no status}'; last stderr lines (host-side messages, no secrets by construction):"
    awsr ssm get-command-invocation --command-id "$cid" --instance-id "$INSTANCE_ID" --query StandardErrorContent --output text 2>/dev/null | tr -d '\r' | tr -cd '[:print:]\n' | tail -n 8 | cut -c1-200
    return 1
  fi
  ! grep -q '^FAIL ' "$RUN_DIR/out-$stage.txt"
}

# The host's group must allow exactly one inbound rule: TCP 443 from the allowed CIDR. Prints a PASS/FAIL line; non-zero on FAIL.
verify_ingress() { # [expect-open-port80: yes|no]
  local rules want="443 ${HTTPS_CIDR}"
  rules="$(awsr ec2 describe-security-groups --group-ids "$SG_RUNNER" --query 'SecurityGroups[0].IpPermissions[].[FromPort,IpRanges[0].CidrIp]' --output text 2>/dev/null | tr -d '\r' | tr '\t' ' ' | sed '/^$/d' || true)"
  if [ "${1:-no}" = yes ]; then
    [ "$(printf '%s\n' "$rules" | sort | tr '\n' ';')" = "$(printf '%s\n%s\n' "443 ${HTTPS_CIDR}" "80 0.0.0.0/0" | sort | tr '\n' ';')" ] && { echo "PASS ingress during issuance: 443 from $HTTPS_CIDR and 80 from 0.0.0.0/0 (the window)"; return 0; }
  else
    [ "$(printf '%s\n' "$rules" | tr '\t' ' ')" = "$want" ] && { echo "PASS ingress is exactly TCP 443 from $HTTPS_CIDR (no port 80, no SSH, nothing else)"; return 0; }
  fi
  echo "FAIL the host security group's inbound rules are not as expected: $(printf '%s' "$rules" | tr '\n\t' ';,')"; return 1
}
