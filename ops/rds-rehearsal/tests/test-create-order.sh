#!/usr/bin/env bash
# OFFLINE proof, with a stand-in `aws` (it records every call and makes none), that 10-create.sh creates RDS and uploads a database password
# ONLY AFTER the EC2 runner has registered with Session Manager and completed the harmless readiness command, that a runner timeout or a
# failed readiness command stops the script before either, and that teardown stays usable for the partially created run.
# Run from Git Bash:  bash ops/rds-rehearsal/tests/test-create-order.sh
set -u
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OPS="$HERE/.."
FAILS=0; PASSES=0
ok()  { PASSES=$((PASSES+1)); echo "PASS $*"; }
bad() { FAILS=$((FAILS+1)); echo "FAIL $*"; }
yes_() { if eval "$2"; then ok "$1"; else bad "$1"; fi; }

TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
BIN="$TMP/bin"; mkdir -p "$BIN"
cat > "$BIN/aws" <<'EOF'
#!/usr/bin/env bash
# stand-in AWS CLI: appends the arguments to $FAKE_LOG, answers from canned values, contacts nothing.
a="$*"; echo "$a" >> "$FAKE_LOG"
nid() { local c; c="$(cat "$FAKE_DIR/ctr" 2>/dev/null || echo 0)"; c=$((c+1)); echo "$c" > "$FAKE_DIR/ctr"; printf '%03d' "$c"; }
sc="${FAKE_SCENARIO:-ok}"
case "$a" in
  "--version"*) echo "aws-cli/2.99.0 stand-in"; exit 0 ;;
  *"sts get-caller-identity"*) echo "${FAKE_ACCOUNT:-123456789012}" ;;
  *"describe-orderable-db-instance-options"*) echo "gp3 20 65536" ;;
  *"describe-db-engine-versions"*) echo postgres16 ;;
  *"describe-certificates"*) echo rds-ca-rsa2048-g1 ;;
  *"describe-availability-zones"*) echo available ;;
  *"describe-instance-type-offerings"*) echo 1 ;;
  *"length(Vpcs)"*|*"length(InternetGateways)"*) echo 0 ;;
  *"ec2 create-vpc"*) echo "vpc-t$(nid)" ;;
  *"create-internet-gateway"*) echo "igw-t$(nid)" ;;
  *"ec2 create-subnet"*) echo "subnet-t$(nid)" ;;
  *"ec2 create-route-table"*) echo "rtb-t$(nid)" ;;
  *"associate-route-table"*) echo "rtbassoc-t$(nid)" ;;
  *"ec2 create-security-group"*) echo "sg-t$(nid)" ;;
  *"ssm get-parameter"*) echo ami-test ;;
  *"ec2 run-instances"*) echo i-t0001 ;;
  *"BlockDeviceMappings[0].Ebs.VolumeId"*) echo "vol-t0001 eni-t0001" ;;
  *"State.Name,IamInstanceProfile.Arn"*) echo "running arn:aws:iam::123456789012:instance-profile/leak-check 203.0.113.9 required" ;;
  *"describe-instance-status"*) echo "ok ok" ;;
  *"ssm describe-instance-information"*PingStatus,AgentVersion*) [ "$sc" = ssm-offline ] && echo None || echo "Online 3.3 Amazon Linux" ;;
  *"ssm describe-instance-information"*) [ "$sc" = ssm-offline ] && echo None || echo Online ;;
  *"list-attached-role-policies"*) echo 1 ;;
  *"describe-route-tables"*"Routes[?DestinationCidrBlock"*) echo igw-t0001 ;;
  *"describe-security-groups"*"length(IpPermissions)"*) echo "0 1" ;;
  *"get-console-output"*) printf 'boot ok\nkernel: noise\namazon-ssm-agent: register failed token=SECRETTOKEN123 at 203.0.113.9\nPASSWORD=hunter2\ndocker: not started\n' ;;
  *"ssm send-command"*) [ "$sc" = send-refused ] && { echo "AccessDenied: ssm:SendCommand" >&2; exit 254; }; echo cmd-0001 ;;
  *"get-command-invocation"*"--query Status"*) case "$sc" in ready-fails) echo Failed;; *) echo Success;; esac ;;
  *"get-command-invocation"*"StandardOutputContent"*)
      case "$sc" in
        ready-fails)      printf 'PASS session manager command ran (user root, x86_64)\nFAIL docker daemon does not answer after 5 minutes (systemd says: failed; user-data log lines: 4)\n' ;;
        ready-fail-line)  printf 'PASS session manager command ran (user root, x86_64)\nFAIL staged images/backend.tar.gz: size unreadable, uploaded 3\n' ;;
        ready-empty)      printf '' ;;
        *)                printf 'PASS session manager command ran (user root, x86_64)\nPASS docker daemon answers (server 25.0)\nPASS staged images/migrate.tar.gz: readable\n' ;;
      esac ;;
  *"get-command-invocation"*"StandardErrorContent"*) echo "runner-side stderr line" ;;
  *"rds create-db-instance"*) : > "$FAKE_DIR/rds_created"; id="$(printf '%s' "$a" | sed -E 's/.*--db-instance-identifier ([^ ]+).*/\1/')"; echo "db-FAKERESOURCE arn:aws:rds:ap-southeast-1:123456789012:db:$id" ;;
  *"Endpoint.Address"*) echo "db.fake.invalid rds-ca-rsa2048-g1 16.16 db.t4g.micro gp3 20 False True False 0 False" ;;
  *"rds describe-db-instances"*"DBInstanceStatus"*) [ -f "$FAKE_DIR/rds_created" ] && echo available || { echo "An error occurred (DBInstanceNotFound) when calling DescribeDBInstances" >&2; exit 254; } ;;
  *"rds delete-db-parameter-group"*|*"rds delete-db-subnet-group"*) [ -f "$FAKE_DIR/rds_created" ] || { echo "DBParameterGroupNotFound / DBSubnetGroupNotFoundFault" >&2; exit 254; } ;;
  *"describe-network-interfaces"*"length("*) echo 0 ;;
  *) : ;;
esac
exit 0
EOF
chmod +x "$BIN/aws"

new_env() { # scenario -> fresh runs dir with the two image archives; sets RUNS, LOG, FDIR
  RUNS="$TMP/runs-$1"; FDIR="$TMP/fake-$1"; LOG="$TMP/calls-$1.log"; mkdir -p "$RUNS/images" "$FDIR"; : > "$LOG"
  printf 'migrate-image-stand-in' > "$RUNS/images/migrate.tar.gz"; printf 'backend-image-stand-in' > "$RUNS/images/backend.tar.gz"
}
run_script() { # scenario script args...
  local sc="$1"; shift
  OUT="$(RDS_REHEARSAL_RUNS_DIR="$RUNS" EXPECTED_ACCOUNT_ID=123456789012 ASSUME_YES=1 FAKE_SCENARIO="$sc" FAKE_LOG="$LOG" FAKE_DIR="$FDIR" \
         SSM_ONLINE_ATTEMPTS=2 SSM_POLL_SECONDS=0 READY_POLL_ATTEMPTS=2 READY_POLL_SECONDS=0 PATH="$BIN:$PATH" bash "$@" 2>&1)"; RC=$?
}
line_of() { grep -n -m1 -- "$1" "$LOG" | cut -d: -f1; }   # first line number in the call log, empty if absent
RUN_DIR_OF() { ls -d "$RUNS"/r*-* 2>/dev/null | head -1; }

echo "=== A. healthy runner: the order of calls"
new_env ok; run_script ok "${CREATE_SCRIPT:-$OPS/10-create.sh}"
[ "$RC" -eq 0 ] && ok "10-create.sh completes (exit 0)" || { bad "10-create.sh exit $RC"; printf '%s\n' "$OUT" | tail -5; }
RD="$(RUN_DIR_OF)"
L_ONLINE="$(line_of 'ssm describe-instance-information')"; L_SEND="$(line_of 'ssm send-command')"; L_SG="$(line_of 'rds create-db-subnet-group')"
L_PG="$(line_of 'rds create-db-parameter-group')"; L_DB="$(line_of 'rds create-db-instance')"; L_PW="$(line_of 'secrets/master.pw')"; L_FIRSTPW="$(line_of 'master.pw')"; L_RUN="$(line_of 'ec2 run-instances')"
yes_ "the runner is launched, then Session Manager is polled, then the readiness command is sent (lines $L_RUN < $L_ONLINE < $L_SEND)" '[ -n "$L_RUN" ] && [ "$L_RUN" -lt "$L_ONLINE" ] && [ "$L_ONLINE" -lt "$L_SEND" ]'
yes_ "no RDS create call comes before the readiness command (send-command line $L_SEND < subnet group $L_SG, parameter group $L_PG, instance $L_DB)" '[ "$L_SEND" -lt "$L_SG" ] && [ "$L_SEND" -lt "$L_PG" ] && [ "$L_SEND" -lt "$L_DB" ]'
yes_ "the first mention of any master.pw is the create-db-instance call itself, after the readiness command (line $L_FIRSTPW = $L_DB > $L_SEND)" '[ "$L_FIRSTPW" = "$L_DB" ] && [ "$L_FIRSTPW" -gt "$L_SEND" ]'
yes_ "the password upload comes after create-db-instance (line $L_PW > $L_DB)" '[ "$L_PW" -gt "$L_DB" ]'
yes_ "the database password is uploaded only to the secrets/ key" 'grep -c "secrets/master.pw" "$LOG" | grep -qx 1'
yes_ "readiness result recorded (out-ready.txt has the first PASS line)" 'grep -q "^PASS session manager command ran" "$RD/out-ready.txt"'
if [ -f "$RD/ssm-ready.json" ]; then
  PAYLOAD="$(sed -E 's/.*"echo ([A-Za-z0-9+\/=]+) \| base64 -d.*/\1/' "$RD/ssm-ready.json" | base64 -d 2>/dev/null)"
  yes_ "the readiness payload checks Docker and the staged artifacts" 'printf "%s" "$PAYLOAD" | grep -q "docker info" && printf "%s" "$PAYLOAD" | grep -q "head-object"'
  yes_ "the readiness payload is harmless: no aws rds call, no psql, no secrets/ key, no master.pw, no write to S3" '! printf "%s" "$PAYLOAD" | grep -qiE "aws rds|psql|PGPASSWORD|secrets/|master\.pw|s3 cp|s3 rm|s3api put|s3api delete"'
  yes_ "the readiness command carries the staged artifact sizes" 'grep -q "images/migrate.tar.gz=22" "$RD/ssm-ready.json"'
else bad "ssm-ready.json missing"; fi

echo "=== B. what is preserved"
yes_ "the absolute deadline is recorded before the first create call (state.env order)" '[ "$(grep -n "^DEADLINE_EPOCH=" "$RD/state.env" | cut -d: -f1)" -lt "$(grep -n "^VPC_ID=" "$RD/state.env" | cut -d: -f1)" ]'
yes_ "DEADLINE.txt exists" '[ -s "$RD/DEADLINE.txt" ]'
DL="$(sed -n 's/^DEADLINE_EPOCH=//p' "$RD/state.env")"
yes_ "the runner fallback timers still use the absolute deadline ($DL)" 'grep -q "$DL" "$RD/userdata.sh"'
yes_ "the database is private (--no-publicly-accessible)" 'grep "rds create-db-instance" "$LOG" | grep -q -- "--no-publicly-accessible"'
yes_ "the database is not publicly accessible by any other flag" '! grep "rds create-db-instance" "$LOG" | grep -q -- "--publicly-accessible"'
yes_ "the parameter group sets pg_stat_statements.track_utility=0" 'grep "rds modify-db-parameter-group" "$LOG" | grep -q "ParameterName=pg_stat_statements.track_utility,ParameterValue=0,"'
yes_ "the parameter group still forces SSL and starts logging at none/panic" 'grep "rds modify-db-parameter-group" "$LOG" | grep -q "rds.force_ssl,ParameterValue=1" && grep "rds modify-db-parameter-group" "$LOG" | grep -q "log_statement,ParameterValue=none"'
yes_ "the runner policy uses the expected database ARN (it exists before the database does)" 'grep -q "db:hrp-rds-rehearsal-" "$RD/inline.json" && ! grep -q "ACCOUNT:" "$RD/inline.json"'
yes_ "the runner security group still has no inbound rule" '! grep "authorize-security-group-ingress" "$LOG" | grep -q -- "--group-id $(sed -n "s/^SG_RUNNER=//p" "$RD/state.env") "'

echo "=== C. failure cases stop BEFORE RDS and before any database password"
no_rds_no_pw() { # label
  yes_ "$1: no RDS create/modify call" '! grep -qE "rds (create|modify)-" "$LOG"'
  yes_ "$1: no DB subnet group or parameter group" '! grep -qE "rds create-db-(subnet|parameter)-group" "$LOG"'
  yes_ "$1: no password upload (no master.pw anywhere in the calls)" '! grep -q "master.pw" "$LOG"'
  yes_ "$1: no local master.pw file" '[ ! -e "$RD/master.pw" ]'
  yes_ "$1: the script stopped (non-zero) with the explicit message" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "STOPPED BEFORE RDS"'
  yes_ "$1: diagnostics were printed and carry no ARN, address, token or secret" 'printf "%s" "$OUT" | grep -q "^DIAG" && ! printf "%s" "$OUT" | grep -qE "arn:aws|203\.0\.113|SECRETTOKEN|hunter2"'
  yes_ "$1: the diagnostics say the cause is not established" 'printf "%s" "$OUT" | grep -qi "cause not established\|do not by themselves establish a cause"'
  yes_ "$1: state.env lists what exists, so teardown can find it (instance, volume, network interface, bucket, role)" 'for k in INSTANCE_ID VOLUME_ID ENI_ID BUCKET_NAME ROLE_CREATED VPC_ID; do grep -q "^$k=" "$RD/state.env" || exit 1; done'
}
new_env ssm-offline; run_script ssm-offline "${CREATE_SCRIPT:-$OPS/10-create.sh}"; RD="$(RUN_DIR_OF)"
no_rds_no_pw "runner never registers with Session Manager"
yes_ "runner never registers: no readiness command was sent" '! grep -q "ssm send-command" "$LOG"'
yes_ "runner never registers: the report says it never registered" 'printf "%s" "$OUT" | grep -q "has never registered"'
SSM_OFF_RD="$RD"; SSM_OFF_RUNS="$RUNS"; SSM_OFF_LOG="$LOG"; SSM_OFF_FDIR="$FDIR"

new_env ready-fails; run_script ready-fails "${CREATE_SCRIPT:-$OPS/10-create.sh}"; RD="$(RUN_DIR_OF)"
no_rds_no_pw "readiness command fails (Docker not answering)"
yes_ "readiness command fails: the command was sent and its FAIL line is shown" 'grep -q "ssm send-command" "$LOG" && printf "%s" "$OUT" | grep -q "^FAIL docker daemon does not answer"'
new_env ready-fail-line; run_script ready-fail-line "${CREATE_SCRIPT:-$OPS/10-create.sh}"; RD="$(RUN_DIR_OF)"
no_rds_no_pw "command Success but a FAIL line (staged artifact)"
new_env ready-empty; run_script ready-empty "${CREATE_SCRIPT:-$OPS/10-create.sh}"; RD="$(RUN_DIR_OF)"
no_rds_no_pw "command Success but no PASS line (empty output)"
new_env send-refused; run_script send-refused "${CREATE_SCRIPT:-$OPS/10-create.sh}"; RD="$(RUN_DIR_OF)"
no_rds_no_pw "Session Manager refuses SendCommand"

echo "=== D. teardown stays usable for the partially created run (runner never registered)"
RUNS="$SSM_OFF_RUNS"; LOG="$SSM_OFF_LOG"; FDIR="$SSM_OFF_FDIR"; : > "$LOG"; RD="$SSM_OFF_RD"; RID="$(basename "$RD")"
run_script ssm-offline "$OPS/90-teardown.sh" "$RID" --yes
[ "$RC" -eq 0 ] && ok "90-teardown.sh exits 0 on the partial run" || { bad "90-teardown.sh exit $RC"; printf '%s\n' "$OUT" | tail -6; }
yes_ "it reports 'teardown complete'" 'printf "%s" "$OUT" | grep -q "teardown complete"'
yes_ "RDS never existed: it reports it gone and issues no delete-db-instance" 'printf "%s" "$OUT" | grep -q "gone  RDS" && ! grep -q "rds delete-db-instance" "$LOG"'
yes_ "it terminates the recorded runner" 'grep -q "ec2 terminate-instances --instance-ids i-t0001" "$LOG"'
yes_ "it removes the bucket, the role and the VPC" 'grep -q "s3 rb" "$LOG" && grep -q "iam delete-role --role-name" "$LOG" && grep -q "ec2 delete-vpc" "$LOG"'
yes_ "no local database password file remains" '[ ! -e "$RD/master.pw" ] && [ ! -e "$RD/userdata.sh" ]'

echo; echo "create-order tests: $PASSES passed, $FAILS failed"
[ "$FAILS" -eq 0 ]
