#!/usr/bin/env bash
# Runner readiness gate, sourced by 10-create.sh after lib.sh. The gate runs BEFORE the script creates RDS (or the DB subnet and parameter
# groups) and before any database password is generated or uploaded. It makes only EC2/SSM/IAM/S3 calls.
#   ready_gate  : wait for the runner to register with Session Manager, run runner-ready.sh through it, and DIE with sanitized diagnostics
#                 if either step fails. Everything created so far is in state.env, so 90-teardown.sh stays usable.
# Timing knobs exist only so the offline tests do not wait for real minutes.
SSM_ONLINE_ATTEMPTS="${SSM_ONLINE_ATTEMPTS:-45}"; SSM_POLL_SECONDS="${SSM_POLL_SECONDS:-20}"
READY_POLL_ATTEMPTS="${READY_POLL_ATTEMPTS:-120}"; READY_POLL_SECONDS="${READY_POLL_SECONDS:-5}"
READY_TEARDOWN_CMD="${READY_TEARDOWN_CMD:-bash ops/rds-rehearsal/90-teardown.sh}"   # the teardown command a stop message prints; ops/hosted-demo/lib.sh sets its own, so a hosted run never points at the rehearsal
declare -p READY_ARTIFACTS >/dev/null 2>&1 || READY_ARTIFACTS=()

# One safe line per fact. Nothing here prints an address, an ARN, a key, a token or a secret: yes/no, states, counts and keyword-filtered log lines.
yn() { case "${1:-}" in ""|None|null) echo no;; *) echo yes;; esac; }

runner_diagnostics() { # sanitized, best effort: every call may fail without stopping the report
  echo "--- sanitized diagnostics (facts only; they do not by themselves establish a cause)"
  local r st
  r="$(awsr ec2 describe-instances --instance-ids "$INSTANCE_ID" --query 'Reservations[0].Instances[0].[State.Name,IamInstanceProfile.Arn,PublicIpAddress,MetadataOptions.HttpTokens]' --output text 2>/dev/null | tr -d '\r' || true)"
  set -- $r
  echo "DIAG instance state: ${1:-unknown}; instance profile attached: $(yn "${2:-}"); public IPv4 assigned: $(yn "${3:-}"); IMDS tokens: ${4:-unknown}"
  st="$(awsr ec2 describe-instance-status --instance-ids "$INSTANCE_ID" --include-all-instances --query 'InstanceStatuses[0].[SystemStatus.Status,InstanceStatus.Status]' --output text 2>/dev/null | tr -d '\r' || true)"
  echo "DIAG EC2 status checks (system, instance): ${st:-unknown}"
  r="$(awsr ssm describe-instance-information --filters "Key=InstanceIds,Values=$INSTANCE_ID" --query 'InstanceInformationList[0].[PingStatus,AgentVersion,PlatformName]' --output text 2>/dev/null | tr -d '\r' || true)"
  case "$r" in ""|None) echo "DIAG Session Manager: the instance has never registered";; *) echo "DIAG Session Manager: ping/agent/platform: $r";; esac
  r="$(awsr iam list-attached-role-policies --role-name "$ROLE_NAME" --query "AttachedPolicies[?PolicyName=='AmazonSSMManagedInstanceCore'] | length(@)" --output text 2>/dev/null | tr -d '\r' || true)"
  echo "DIAG role has AmazonSSMManagedInstanceCore: $([ "${r:-0}" = 1 ] && echo yes || echo "no/unknown (${r:-?})")"
  r="$(awsr ec2 describe-route-tables --route-table-ids "$RT_PUB" --query "RouteTables[0].Routes[?DestinationCidrBlock=='0.0.0.0/0'].GatewayId | [0]" --output text 2>/dev/null | tr -d '\r' || true)"
  case "$r" in igw-*) echo "DIAG public route table sends 0.0.0.0/0 to an internet gateway: yes";; *) echo "DIAG public route table sends 0.0.0.0/0 to an internet gateway: no/unknown";; esac
  r="$(awsr ec2 describe-security-groups --group-ids "$SG_RUNNER" --query "SecurityGroups[0].[length(IpPermissions), length(IpPermissionsEgress[?FromPort==\`443\`])]" --output text 2>/dev/null | tr -d '\r' || true)"
  echo "DIAG runner security group (inbound rules, outbound 443 rules): ${r:-unknown}"
  echo "DIAG console output, boot/agent/docker lines only (filtered, 160 characters, at most 15 lines):"
  awsr ec2 get-console-output --instance-id "$INSTANCE_ID" --latest --output text 2>/dev/null | tr -d '\r' | tr -cd '[:print:]\n' \
    | grep -iE 'ssm|amazon-ssm-agent|cloud-init.*(fail|error|warn)|docker|dnf|hrp-userdata|imds|credentials' | cut -c1-160 | tail -n 15 \
    | sed -E 's/((token|secret|passw[a-z]*|key|credential[a-z]*)[A-Za-z_]*[=:] *)[^ ]+/\1<redacted>/Ig; s/[A-Za-z0-9+\/=_-]{32,}/<redacted>/g; s/([0-9]{1,3}\.){3}[0-9]{1,3}/<ip>/g; s/^/DIAG   /' || true
  echo "--- no database or database password exists yet."
}

wait_ssm_online() { # -> 0 when Online
  local i p=""
  for i in $(seq 1 "$SSM_ONLINE_ATTEMPTS"); do
    p="$(awsr ssm describe-instance-information --filters "Key=InstanceIds,Values=$INSTANCE_ID" --query 'InstanceInformationList[0].PingStatus' --output text 2>/dev/null | tr -d '\r' || true)"
    [ "$p" = Online ] && return 0
    sleep "$SSM_POLL_SECONDS"
  done
  return 1
}

run_ready_check() { # -> 0 only if the command ran, finished Success, printed its first PASS line and no FAIL line
  local sizes=() k f cid st="" i out b64
  # Callers other than the rehearsal (ops/hosted-demo) may set READY_ARTIFACTS (key=local-file pairs), READY_SCRIPT and READY_EXTRA_ARGS; the defaults are the rehearsal's.
  local kvs=(images/migrate.tar.gz="$IMG_DIR/migrate.tar.gz" images/backend.tar.gz="$IMG_DIR/backend.tar.gz" runner/runner-checks.sh="$HERE/runner-checks.sh" runner/probe-lib.sh="$HERE/probe-lib.sh")
  [ "${#READY_ARTIFACTS[@]}" -gt 0 ] 2>/dev/null && kvs=("${READY_ARTIFACTS[@]}")
  for kv in "${kvs[@]}"; do
    k="${kv%%=*}"; f="${kv#*=}"; sizes+=("$k=$(wc -c < "$f" | tr -d '[:space:]')")
  done
  b64="$(base64 < "${READY_SCRIPT:-$HERE/runner-ready.sh}" | tr -d '\n\r')"
  printf '{"commands":["echo %s | base64 -d > /root/runner-ready.sh","bash /root/runner-ready.sh %s %s %s %s"]}' "$b64" "$BUCKET" "$REGION" "${sizes[*]}" "${READY_EXTRA_ARGS:-}" > "$RUN_DIR/ssm-ready.json"
  cid="$(awsr ssm send-command --instance-ids "$INSTANCE_ID" --document-name AWS-RunShellScript --comment "hrp-rds-rehearsal readiness (harmless)" \
         --timeout-seconds 900 --parameters "$(fileurl "$RUN_DIR/ssm-ready.json")" --query Command.CommandId --output text 2>"$RUN_DIR/last.err" | tr -d '\r')" || cid=""
  if [ -z "$cid" ] || [ "$cid" = None ]; then echo "readiness: send-command was refused or returned no command id: $(head -c 200 "$RUN_DIR/last.err" 2>/dev/null | tr -cd '[:print:]')"; return 1; fi
  for i in $(seq 1 "$READY_POLL_ATTEMPTS"); do
    st="$(awsr ssm get-command-invocation --command-id "$cid" --instance-id "$INSTANCE_ID" --query Status --output text 2>/dev/null | tr -d '\r' || true)"
    case "$st" in Success|Failed|Cancelled|TimedOut) break;; esac; sleep "$READY_POLL_SECONDS"
  done
  out="$(awsr ssm get-command-invocation --command-id "$cid" --instance-id "$INSTANCE_ID" --query StandardOutputContent --output text 2>/dev/null | tr -d '\r' || true)"
  printf '%s\n' "$out" | grep -E '^(PASS|FAIL|INFO) ' | cut -c1-220 | tee "$RUN_DIR/out-ready.txt" || true
  if [ "$st" != Success ]; then
    echo "readiness command ended '${st:-no status}'; runner-side stderr, last lines:"
    awsr ssm get-command-invocation --command-id "$cid" --instance-id "$INSTANCE_ID" --query StandardErrorContent --output text 2>/dev/null | tr -d '\r' | tr -cd '[:print:]\n' | tail -n 8 | cut -c1-200
    return 1
  fi
  grep -q '^PASS session manager command ran' "$RUN_DIR/out-ready.txt" || { echo "readiness: the command reported success but did not print its first PASS line"; return 1; }
  ! grep -q '^FAIL ' "$RUN_DIR/out-ready.txt" || { echo "readiness: at least one check failed (see FAIL lines above)"; return 1; }
}

ready_gate() {
  say "waiting for the runner to register with Session Manager (up to $((SSM_ONLINE_ATTEMPTS * SSM_POLL_SECONDS / 60)) min; outbound only)"
  if ! wait_ssm_online; then
    runner_diagnostics
    die "the runner did not register with Session Manager; STOPPED BEFORE RDS: no database, DB subnet group, parameter group or database password was created. Cause not established. Teardown: $READY_TEARDOWN_CMD $RUN_ID"
  fi
  say "runner is Online; running the harmless readiness command (Docker, staged image artifacts, outbound HTTPS)"
  if ! run_ready_check; then
    runner_diagnostics
    die "the runner readiness command failed (read the FAIL and INFO lines above; an https line gives the curl exit code and category); STOPPED BEFORE RDS: no database, DB subnet group, parameter group or database password was created. Teardown: $READY_TEARDOWN_CMD $RUN_ID"
  fi
  say "runner ready: Session Manager online, Docker answering, staged artifacts readable. Creating the database now."
}
