#!/usr/bin/env bash
# OFFLINE proof, with a stand-in `aws` (tests/fake-aws.sh: it records every call and makes none), of the owner-run launch and teardown scripts of the hosted demo:
# explicit inputs refused BEFORE any AWS call; the order of creation (no RDS and no database password before the host passed its readiness command); HTTPS
# restricted to the allowed CIDR throughout both certificate paths (including a failed HTTP-01 issuance); partial failures; teardown and verification;
# password retention; the stage driver's gates; the backup pair. Run from Git Bash:  bash ops/hosted-demo/tests/test-launch-offline.sh
set -u
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"; OPS="$HERE/.."
FAILS=0; PASSES=0
ok()  { PASSES=$((PASSES+1)); echo "PASS $*"; }
bad() { FAILS=$((FAILS+1)); echo "FAIL $*"; }
yes_() { if eval "$2"; then ok "$1"; else bad "$1"; fi; }
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
BIN="$TMP/bin"; mkdir -p "$BIN"; cp "$HERE/fake-aws.sh" "$BIN/aws"; chmod +x "$BIN/aws"
printf '#!/bin/sh\necho 198.51.100.7\n' > "$BIN/resolve-ok"; printf '#!/bin/sh\necho 192.0.2.99\n' > "$BIN/resolve-wrong"; chmod +x "$BIN/resolve-ok" "$BIN/resolve-wrong"
HOSTN=hr-demo.example.org; CIDR=203.0.113.0/24
NOWR="$(date -u +%s)"; DEADLINE="$(date -u -d "@$((NOWR + 86400 - 120))" +%Y-%m-%dT%H:%M:%SZ)"     # just under 24 h from now
SHA="$(printf 'b%.0s' $(seq 1 64))"

# certificates for the dns01-file path (real, made here; nothing leaves this machine)
CD="$TMP/cert"; mkdir -p "$CD/good" "$CD/other"; (cd "$CD" && openssl req -x509 -newkey rsa:2048 -nodes -keyout ca.key -out ca.pem -days 30 -subj "/CN=test-ca" >/dev/null 2>&1
  for n in good:$HOSTN other:other.example.org; do d="${n%%:*}"; h="${n#*:}"; openssl req -newkey rsa:2048 -nodes -keyout "$d/privkey.pem" -out "$d.csr" -subj "/CN=$h" >/dev/null 2>&1
    printf 'subjectAltName=DNS:%s\n' "$h" > "$d.ext"; openssl x509 -req -in "$d.csr" -CA ca.pem -CAkey ca.key -CAcreateserial -out "$d/fullchain.pem" -days 10 -extfile "$d.ext" >/dev/null 2>&1; done)

new_env() { # name -> RUNS FDIR LOG, three image archives
  RUNS="$TMP/runs-$1"; FDIR="$TMP/fake-$1"; LOG="$TMP/calls-$1.log"; mkdir -p "$RUNS/images" "$FDIR"; : > "$LOG"
  for i in migrate backend frontend; do printf '%s-image-stand-in' "$i" > "$RUNS/images/$i.tar.gz"; done
}
COMMON_ENV() { echo "FAKE_BRANDING_CHECKS=$OPS/branding/checks.tsv HOSTED_DEMO_RUNS_DIR=$RUNS RDS_REHEARSAL_RUNS_DIR=$RUNS EXPECTED_ACCOUNT_ID=123456789012 ASSUME_YES=1 FAKE_LOG=$LOG FAKE_DIR=$FDIR FAKE_DBID=hrp-demo-x
  SSM_ONLINE_ATTEMPTS=2 SSM_POLL_SECONDS=0 READY_POLL_ATTEMPTS=2 READY_POLL_SECONDS=0 SSM_STAGE_POLL_ATTEMPTS=2 SSM_STAGE_POLL_SECONDS=0 PGROUP_SYNC_ATTEMPTS=2 PGROUP_SYNC_SECONDS=0 ENI_WAIT_ATTEMPTS=1 ENI_WAIT_SECONDS=0
  CERT_DNS_ATTEMPTS=2 CERT_DNS_SECONDS=0 DEMO_RESOLVE_CMD=$BIN/resolve-ok"; }
E() { env $(COMMON_ENV) PATH="$BIN:$PATH" "$@"; }   # PATH on its own: it can contain spaces
LAUNCH_ENV="DEMO_HOST=$HOSTN ALLOWED_HTTPS_CIDR=$CIDR DEMO_DEADLINE_UTC=$DEADLINE CERT_METHOD=dns01-file CERT_DIR=$CD/good COMPOSE_VERSION=v2.40.3 COMPOSE_SHA256=$SHA"
run() { # scenario "ENV=.. ENV=.." script args...   -> OUT, RC
  local sc="$1" extra="$2"; shift 2
  OUT="$(E $extra FAKE_SCENARIO="$sc" bash "$@" 2>&1)"; RC=$?
}
launch() { run "$1" "$LAUNCH_ENV ${2:-}" "$OPS/10-launch.sh"; RD="$(ls -d "$RUNS"/d*-* 2>/dev/null | head -1)"; RID="$(basename "${RD:-none}")"; }
line_of() { grep -n -m1 -- "$1" "$LOG" | cut -d: -f1; }
line_after() { awk -v pat="$1" -v after="$2" 'NR>after && index($0,pat){print NR; exit}' "$LOG"; }
st() { sed -n "s/^$1=//p" "$RD/state.env" | tail -1; }

echo "=== A. a healthy launch (dns01-file): order, ingress, secrets, deadline"
new_env a; launch ok
[ "$RC" -eq 0 ] && ok "10-launch.sh completes (exit 0)" || { bad "10-launch.sh exit $RC"; printf '%s\n' "$OUT" | tail -8; }
L_RUN="$(line_of 'ec2 run-instances')"; L_ONLINE="$(line_of 'ssm describe-instance-information')"; L_SEND="$(line_of 'ssm send-command')"; L_SG="$(line_of 'rds create-db-subnet-group')"
L_PG="$(line_of 'rds create-db-parameter-group')"; L_DB="$(line_of 'rds create-db-instance')"; L_PW="$(line_of 'secrets/master.pw')"; L_FIRSTPW="$(line_of 'master.pw')"
yes_ "host launched, then Session Manager polled, then the readiness command sent ($L_RUN < $L_ONLINE < $L_SEND)" '[ "$L_RUN" -lt "$L_ONLINE" ] && [ "$L_ONLINE" -lt "$L_SEND" ]'
yes_ "no RDS call before the readiness command (send $L_SEND < subnet group $L_SG, parameter group $L_PG, instance $L_DB)" '[ "$L_SEND" -lt "$L_SG" ] && [ "$L_SEND" -lt "$L_PG" ] && [ "$L_SEND" -lt "$L_DB" ]'
yes_ "the first master.pw mention is the create-db-instance call, after readiness; the upload comes later and only to secrets/" '[ "$L_FIRSTPW" = "$L_DB" ] && [ "$L_DB" -gt "$L_SEND" ] && [ "$L_PW" -gt "$L_DB" ] && [ "$(grep -c "secrets/master.pw" "$LOG")" = 1 ]'
PAYLOAD="$(sed -E 's/.*"echo ([A-Za-z0-9+\/=]+) \| base64 -d.*/\1/' "$RD/ssm-ready.json" | base64 -d 2>/dev/null)"
yes_ "the readiness command asks for the Compose plugin and carries all three image sizes plus the host scripts" 'grep -q "need=compose" "$RD/ssm-ready.json" && grep -q "images/frontend.tar.gz=" "$RD/ssm-ready.json" && grep -q "host/host-stages.sh=" "$RD/ssm-ready.json" && printf "%s" "$PAYLOAD" | grep -q "docker compose version"'
yes_ "the readiness payload is harmless (no aws rds, psql, secrets/, master.pw, S3 write)" '! printf "%s" "$PAYLOAD" | grep -qiE "aws rds|psql|PGPASSWORD|secrets/|master\.pw|s3 cp|s3 rm|s3api put|s3api del"'
echo "--- ingress: HTTPS only from the allowed CIDR"
ING="$(grep "authorize-security-group-ingress" "$LOG")"
yes_ "exactly two inbound rules are ever authorized (host 443, database 5432)" '[ "$(printf "%s\n" "$ING" | grep -c .)" = 2 ]'
yes_ "the host rule is TCP 443 from $CIDR" 'printf "%s\n" "$ING" | grep -q "FromPort=443,ToPort=443,IpRanges=\[{CidrIp=$CIDR"'
yes_ "no rule for port 80, port 22 or 0.0.0.0/0 is ever added" '! printf "%s\n" "$ING" | grep -qE "FromPort=(80|22)|CidrIp=0\.0\.0\.0/0"'
yes_ "the host group ends with exactly one inbound rule: 443 from $CIDR" '[ "$(cat "$FDIR/ingress")" = "443 $CIDR" ]'
yes_ "the default allow-all egress is removed; egress is 443 and the database port only" 'grep -q "revoke-security-group-egress" "$LOG" && [ "$(grep -c "authorize-security-group-egress" "$LOG")" = 2 ]'
yes_ "the database group admits 5432 from the host group only" 'printf "%s\n" "$ING" | grep "FromPort=5432" | grep -q "UserIdGroupPairs"'
echo "--- host identity, volume, address"
yes_ "the host role has no RDS, Cognito or EC2 rights (and there is no dead-man delete)" '! grep -qiE "rds:|cognito|ec2:" "$RD/inline.json" && ! grep -q "delete-db-instance" "$RD/userdata.sh"'
yes_ "the host terminates itself 15 minutes after the absolute deadline (from the deadline, not boot time)" 'grep -q "$(st DEADLINE_EPOCH) + 900" "$RD/userdata.sh"'
yes_ "the Compose plugin is installed only after a SHA-256 check against the owner input" 'grep -q "sha256sum -c" "$RD/userdata.sh" && grep -q "$SHA" "$RD/userdata.sh" && grep -q "v2.40.3" "$RD/userdata.sh"'
yes_ "the payslip volume is a separate encrypted gp3 volume, attached, and the host root is encrypted too" 'grep "ec2 create-volume" "$LOG" | grep -q -- "--encrypted" && grep -q "ec2 attach-volume" "$LOG" && grep "ec2 run-instances" "$LOG" | grep -q "Encrypted=true"'
yes_ "an Elastic IP is allocated and associated; the data volume and the address are recorded for teardown" '[ -n "$(st EIP_ALLOC)" ] && [ -n "$(st EIP_ASSOC)" ] && [ -n "$(st DATA_VOLUME_ID)" ] && [ "$(st ELASTIC_IP)" = 198.51.100.7 ]'
yes_ "the DNS instruction names the host and the address" 'printf "%s" "$OUT" | grep -q "create   $HOSTN   A   198.51.100.7"'
yes_ "run.env is uploaded twice: before the readiness gate (no database yet) and after the database is available" '[ "$(grep -c "runner/run.env" "$LOG")" = 2 ] && [ "$(line_of runner/run.env)" -lt "$L_SEND" ] && [ "$(awk "/runner\/run.env/{n=NR} END{print n}" "$LOG")" -gt "$L_DB" ] && grep -q "^DB_HOST=" "$RD/run.env"'
yes_ "the host scripts and compose files are staged (host-stages, probe-lib, cert-lib, payslip-lib, both compose files, proxy.conf)" 'for k in host/host-stages.sh host/probe-lib.sh host/cert-lib.sh host/payslip-lib.sh deploy/docker-compose.hosted.yml deploy/docker-compose.hosted-demo.yml deploy/proxy.conf; do grep -q "$k" "$LOG" || exit 1; done'
echo "--- deadline, database, cost"
yes_ "the deadline is the owner's input, recorded before the first create call" '[ "$(st DEADLINE_UTC)" = "$DEADLINE" ] && [ "$(grep -n "^DEADLINE_EPOCH=" "$RD/state.env" | cut -d: -f1)" -lt "$(grep -n "^VPC_ID=" "$RD/state.env" | cut -d: -f1)" ] && [ -s "$RD/DEADLINE.txt" ]'
yes_ "the banner shows the deadline, the estimate (24 h) and the USD 3 ceiling" 'printf "%s" "$OUT" | grep -q "TEARDOWN DEADLINE: $DEADLINE" && printf "%s" "$OUT" | grep -q "Estimate for that lifetime: USD 1.4" && printf "%s" "$OUT" | grep -q "ceiling USD 3"'
yes_ "the database is private and not publicly accessible by any flag" 'grep "rds create-db-instance" "$LOG" | grep -q -- "--no-publicly-accessible" && ! grep "rds create-db-instance" "$LOG" | grep -q -- "--publicly-accessible"'
yes_ "track_utility=0, rds.force_ssl=1 and none/panic logging are in the parameter group before the first password" 'P="$(grep "rds modify-db-parameter-group" "$LOG" | head -1)"; for k in "pg_stat_statements.track_utility,ParameterValue=0" "rds.force_ssl,ParameterValue=1" "log_statement,ParameterValue=none" "log_min_error_statement,ParameterValue=panic"; do printf "%s" "$P" | grep -q "$k" || exit 1; done; [ "$(line_of "rds modify-db-parameter-group")" -lt "$L_DB" ]'
yes_ "the master password file is local only and the master user is demo_master" 'grep "rds create-db-instance" "$LOG" | grep -q -- "--master-username demo_master" && [ -f "$RD/master.pw" ]'
OKRD="$RD"; OKRUNS="$RUNS"; OKLOG="$LOG"; OKFDIR="$FDIR"; OKRID="$RID"; OKOUT="$OUT"

echo "=== B. explicit inputs are refused BEFORE any AWS call"
refuse() { # label env...
  local label="$1"; shift; new_env "b$RANDOM"
  OUT="$(E $LAUNCH_ENV "$@" FAKE_SCENARIO=ok bash "$OPS/10-launch.sh" 2>&1)"; RC=$?
  yes_ "$label: refused, exit non-zero, and the AWS stand-in was never called" '[ "$RC" -ne 0 ] && [ ! -s "$LOG" ]'
}
refuse "no host name" DEMO_HOST=
refuse "an IP address as the host name" DEMO_HOST=1.2.3.4
refuse "a malformed CIDR" ALLOWED_HTTPS_CIDR=203.0.113.0/99
refuse "open HTTPS without ALLOW_OPEN_HTTPS" ALLOWED_HTTPS_CIDR=0.0.0.0/0
refuse "no deadline" DEMO_DEADLINE_UTC=
refuse "a deadline in the past" DEMO_DEADLINE_UTC=2020-01-01T00:00:00Z
refuse "a deadline beyond the proposed 24 h" DEMO_DEADLINE_UTC="$(date -u -d "@$((NOWR + 90000))" +%Y-%m-%dT%H:%M:%SZ)"
refuse "no certificate method" CERT_METHOD=
refuse "http01 without the port-80 acknowledgement" CERT_METHOD=http01 ACME_EMAIL=o@example.org CERTBOT_IMAGE=certbot/certbot:v9
refuse "a certificate for a different name" CERT_DIR="$CD/other"
refuse "a Compose version without a checksum" COMPOSE_SHA256=
new_env b-noimg; rm -f "$RUNS/images/frontend.tar.gz"; OUT="$(E $LAUNCH_ENV FAKE_SCENARIO=ok bash "$OPS/10-launch.sh" 2>&1)"; RC=$?
yes_  "a missing frontend image archive: refused before any AWS call, pointing at 05-build-images.sh" '[ "$RC" -ne 0 ] && [ ! -s "$LOG" ] && printf "%s" "$OUT" | grep -q 05-build-images'

echo "=== C. partial failures stop BEFORE RDS and before any password; teardown works"
no_rds_no_pw() { # label
  yes_ "$1: no RDS create/modify, no DB subnet or parameter group" '! grep -qE "rds (create|modify)-" "$LOG"'
  yes_ "$1: no password anywhere (no master.pw in any call, no local file)" '! grep -q "master.pw" "$LOG" && [ ! -e "$RD/master.pw" ]'
  yes_ "$1: stopped with the explicit message; diagnostics carry no ARN, address, token" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "STOPPED BEFORE RDS" && printf "%s" "$OUT" | grep -q "^DIAG" && ! printf "%s" "$OUT" | grep -qE "arn:aws|203\.0\.113\.9|SECRETTOKEN"'
  yes_ "$1: state.env lists what exists (instance, volume, data volume, address, bucket, role, VPC)" 'for k in INSTANCE_ID VOLUME_ID DATA_VOLUME_ID EIP_ALLOC BUCKET_NAME ROLE_CREATED VPC_ID; do grep -q "^$k=" "$RD/state.env" || exit 1; done'
}
new_env c1; launch ssm-offline; no_rds_no_pw "host never registers"
yes_ "host never registers: no readiness command was sent" '! grep -q "ssm send-command" "$LOG"'
C1RD="$RD"; C1RUNS="$RUNS"; C1LOG="$LOG"; C1FDIR="$FDIR"; C1RID="$RID"
new_env c2; launch ready-fails; no_rds_no_pw "readiness command fails (Docker)"
new_env c3; launch ready-nocompose; no_rds_no_pw "readiness fails: Docker Compose plugin missing"
yes_ "Compose missing: the FAIL line is shown" 'printf "%s" "$OUT" | grep -q "^FAIL docker compose plugin missing"'
new_env c4; launch send-refused; no_rds_no_pw "Session Manager refuses SendCommand"
echo "--- teardown of the partial run (host never registered)"
RUNS="$C1RUNS"; LOG="$C1LOG"; FDIR="$C1FDIR"; : > "$LOG"; RD="$C1RD"
run ssm-offline "" "$OPS/90-teardown.sh" "$C1RID" --yes
yes_ "teardown exits 0 and says complete" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "teardown complete"'
yes_ "teardown terminated the host, released the Elastic IP and deleted the data volume" 'grep -q "terminate-instances" "$LOG" && grep -q "release-address --allocation-id eipalloc-t0001" "$LOG" && grep -q "delete-volume --volume-id vol-d" "$LOG"'
yes_ "teardown issued no database delete (none was ever created) and removed the bucket, role and VPC" '! grep -q "delete-db-instance" "$LOG" && grep -q "s3 rb" "$LOG" && grep -q "iam delete-role" "$LOG" && grep -q "delete-vpc" "$LOG"'
yes_ "teardown reminds the owner to delete the DNS record" 'printf "%s" "$OUT" | grep -q "delete the DNS record for $HOSTN"'
run ssm-offline "" "$OPS/90-teardown.sh" "$C1RID" --yes
yes_ "teardown is idempotent: a second run also exits 0" '[ "$RC" -eq 0 ]'
run ssm-offline "" "$OPS/95-verify-gone.sh" "$C1RID"
yes_ "95-verify-gone.sh passes for the partial run" '[ "$RC" -eq 0 ] && ! printf "%s" "$OUT" | grep -q "^FAIL"'
run lingering-eip "" "$OPS/95-verify-gone.sh" "$C1RID"
yes_ "95-verify-gone.sh FAILS when an Elastic IP lingers" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "^FAIL Elastic IP"'

echo "=== D. teardown of a fully created run: RDS first, snapshots by choice"
RD="$OKRD"; RUNS="$OKRUNS"; LOG="$OKLOG"; FDIR="$OKFDIR"; RID="$OKRID"
yes_ "the run's master.pw exists before teardown" '[ -f "$RD/master.pw" ]'
echo "hrp-demo-$RID-bk-1" > "$FDIR/rsnaps"; echo snap-t0001 > "$FDIR/esnaps"
: > "$LOG"; run ok "" "$OPS/90-teardown.sh" "$RID" --yes
yes_ "teardown exits 0" '[ "$RC" -eq 0 ]'
yes_ "RDS deletion is requested before the host is terminated (the expensive line first), without a final snapshot" '[ "$(line_of "rds delete-db-instance")" -lt "$(line_of "terminate-instances")" ] && grep "rds delete-db-instance" "$LOG" | grep -q -- "--skip-final-snapshot"'
yes_ "by default the manual snapshots of the run are deleted (RDS and EBS)" 'grep -q "rds delete-db-snapshot" "$LOG" && grep -q "ec2 delete-snapshot" "$LOG"'
yes_ "the local master.pw and private files are removed" '[ ! -e "$RD/master.pw" ] && [ ! -e "$RD/userdata.sh" ] && [ ! -d "$RD/private" ]'
run ok "" "$OPS/95-verify-gone.sh" "$RID"; yes_ "95-verify-gone.sh passes after a full teardown" '[ "$RC" -eq 0 ]'
new_env d2; launch ok; echo "hrp-demo-$RID-bk-1" > "$FDIR/rsnaps"; echo snap-t0001 > "$FDIR/esnaps"; : > "$LOG"
run ok "" "$OPS/90-teardown.sh" "$RID" --yes --keep-snapshots
yes_ "--keep-snapshots deletes neither snapshot, records the choice, and still removes the instance" '[ "$RC" -eq 0 ] && ! grep -qE "delete-db-snapshot|ec2 delete-snapshot" "$LOG" && [ "$(st SNAPSHOTS_KEPT)" = yes ] && grep -q "rds delete-db-instance" "$LOG"'
run ok "" "$OPS/95-verify-gone.sh" "$RID"; yes_ "95-verify-gone.sh reports kept snapshots as INFO, not FAIL" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "^INFO snapshots were kept on purpose"'

echo "=== E. Cognito: URLs from the host name, secret never printed, teardown order"
RD="$OKRD"; RUNS="$OKRUNS"; LOG="$OKLOG"; FDIR="$OKFDIR"; RID="$OKRID"; : > "$LOG"; rm -f "$FDIR/rds_deleted"; : > "$FDIR/rds_created"
sed -i '/^SNAPSHOTS_KEPT=/d' "$RD/state.env"; mkdir -p "$RD"; : > "$RD/master.pw"
run ok "" "$OPS/20-cognito.sh" "$RID"
[ "$RC" -eq 0 ] && ok "20-cognito.sh completes" || { bad "20-cognito.sh exit $RC"; printf '%s\n' "$OUT" | tail -5; }
yes_ "pool, client, domain, branding, user are created in that order, then the host object is uploaded" 'a=$(line_of "create-user-pool --pool-name"); b=$(line_of "create-user-pool-client"); c=$(line_of "create-user-pool-domain"); d=$(line_of "create-managed-login-branding"); e=$(line_of "cognito-idp admin-create-user --user-pool-id"); f=$(line_of "secrets/cognito.env"); [ "$a" -lt "$b" ] && [ "$b" -lt "$c" ] && [ "$c" -lt "$d" ] && [ "$d" -lt "$e" ] && [ "$e" -lt "$f" ]'
yes_ "the callback and sign-out URLs are exactly https://$HOSTN/api/auth/hosted/callback and /login" 'grep "create-user-pool-client" "$LOG" | grep -q -- "--callback-urls https://$HOSTN/api/auth/hosted/callback" && grep "create-user-pool-client" "$LOG" | grep -q -- "--logout-urls https://$HOSTN/login"'
yes_ "the client is confidential, code flow only, scope openid, revocation on" 'grep "create-user-pool-client" "$LOG" | grep -q -- "--generate-secret" && grep "create-user-pool-client" "$LOG" | grep -q -- "--allowed-o-auth-flows code" && grep "create-user-pool-client" "$LOG" | grep -q -- "--allowed-o-auth-scopes openid" && grep "create-user-pool-client" "$LOG" | grep -q -- "--enable-token-revocation"'
yes_ "Essentials tier, MFA off, admin-create-only (the spike's settings)" 'grep "create-user-pool --pool-name" "$LOG" | grep -q "ESSENTIALS" && grep "create-user-pool --pool-name" "$LOG" | grep -q -- "--mfa-configuration OFF" && grep "create-user-pool --pool-name" "$LOG" | grep -q "AllowAdminCreateUserOnly"'
yes_ "the user-pool tag map is ONE shorthand argument (Key=Value,Key=Value), as the AWS CLI requires" 'T="$(grep "cognito-idp create-user-pool --pool-name" "$LOG" | sed -E "s/.*--user-pool-tags ([^ ]+)( .*)?$/\1/")"; [ "$T" = "Project=hrp-demo,RunId=$RID" ]'
mkdir -p "$TMP/fx"; TA() { env FAKE_LOG="$TMP/tag.log" FAKE_DIR="$TMP/fx" PATH="$BIN:$PATH" aws "$@"; }
yes_ "the stand-in rejects the old shape (two space-separated tag tokens) the way the real CLI does, and accepts the shorthand" '! TA cognito-idp create-user-pool --pool-name x --user-pool-tags Project=hrp-demo RunId=r1 --query UserPool.Id >/dev/null 2>&1 && TA cognito-idp create-user-pool --pool-name x --user-pool-tags Project=hrp-demo,RunId=r1 --query UserPool.Id >/dev/null 2>&1'
yes_ "the stand-in rejects a malformed tag map (no =)" '! TA cognito-idp create-user-pool --pool-name x --user-pool-tags Projecthrp --query UserPool.Id >/dev/null 2>&1'
yes_ "no other script passes a space-separated map to --user-pool-tags" '! grep -hn -- "--user-pool-tags" "$OPS"/*.sh | grep -vE -- "--user-pool-tags \"[^ \"]+\" --" | grep -q .'
yes_ "the client secret and the admin password never appear in the output or in any call" '! printf "%s" "$OUT" | grep -q "CLIENTSECRET0123" && ! grep -q "CLIENTSECRET0123" "$LOG" && ! grep -qF "$(cat "$RD/private/admin-password.txt")" "$LOG"'
yes_ "the secret reaches the host only through the private bucket object (cognito.env holds it, mode of a private dir)" 'grep -q "^COGNITO_CLIENT_SECRET=CLIENTSECRET0123" "$RD/private/cognito.env" && grep -q "^COGNITO_ISSUER=https://cognito-idp.ap-southeast-1.amazonaws.com/ap-southeast-1_Tpool01$" "$RD/private/cognito.env"'
yes_ "a second run is refused (one pool per run)" 'run ok "" "$OPS/20-cognito.sh" "$RID"; [ "$RC" -ne 0 ]'

echo "=== E2. Synthetic Officer and Employee users, the link-officer and employee-account stages"
new_env e2; launch ok; E2RD="$RD"; E2RID="$RID"
run ok "" "$OPS/25-accounts.sh" "$E2RID"
yes_ "25-accounts.sh is refused while the run has no Cognito pool, and makes no AWS call to create a user" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "no Cognito pool" && ! grep -q "admin-create-user" "$LOG"'
: > "$LOG"; run ok "" "$OPS/40-stages.sh" "$E2RID" link-officer
yes_ "link-officer is refused before 25-accounts.sh has run, with no host call" '[ "$RC" -ne 0 ] && ! grep -q "ssm send-command" "$LOG"'
run ok "" "$OPS/20-cognito.sh" "$E2RID"; : > "$LOG"
run ok "" "$OPS/25-accounts.sh" "$E2RID"
[ "$RC" -eq 0 ] && ok "25-accounts.sh completes" || { bad "25-accounts.sh exit $RC"; printf '%s\n' "$OUT" | tail -5; }
yes_ "exactly two users are created (demo-officer, then demo-employee), each with the invitation suppressed and a permanent password set" '[ "$(grep -c "cognito-idp admin-create-user" "$LOG")" = 2 ] && [ "$(grep -c -- "--message-action SUPPRESS" "$LOG")" = 2 ] && [ "$(grep -c "cognito-idp admin-set-user-password" "$LOG")" = 2 ] && a=$(line_of "--username demo-officer") && b=$(line_of "--username demo-employee") && [ "$a" -lt "$b" ]'
yes_ "no email or phone attribute is sent for either user" '! grep "admin-create-user" "$LOG" | grep -qiE "user-attributes|email|phone"'
yes_ "the passwords and subjects never appear in the output or in any AWS call" '! printf "%s" "$OUT" | grep -qE "bbbbbbbb-bbbb|cccccccc-bbbb" && ! grep -qE "bbbbbbbb-bbbb|cccccccc-bbbb" "$LOG" && ! grep -qF "$(cat "$E2RD/private/officer-password.txt")" "$LOG" && ! grep -qF "$(cat "$E2RD/private/employee-password.txt")" "$LOG"'
yes_ "the Officer subject is saved in the private directory only; 25-accounts.sh leaves no bucket object and the Employee subject stays local" 'grep -q "^OFFICER_SUB=bbbbbbbb-bbbb-cccc-dddd-eeeeeeeeeeee$" "$E2RD/private/officer.env" && [ "$(cat "$E2RD/private/employee-sub.txt")" = cccccccc-bbbb-cccc-dddd-eeeeeeeeeeee ] && ! grep -q "s3 cp .*officer.env" "$LOG" && ! grep -q "employee-sub" "$LOG"'
yes_ "the run state records both users and that the Officer subject is saved, and no subject" 'grep -q "^COGNITO_OFFICER_USER=demo-officer" "$E2RD/state.env" && grep -q "^COGNITO_EMPLOYEE_USER=demo-employee" "$E2RD/state.env" && grep -q "^OFFICER_SUB_SAVED=yes" "$E2RD/state.env" && ! grep -qE "bbbbbbbb-bbbb|cccccccc-bbbb" "$E2RD/state.env"'
yes_ "a second run is refused (one Officer and one Employee user per run)" 'run ok "" "$OPS/25-accounts.sh" "$E2RID"; [ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "already has its Officer and Employee users"'
: > "$LOG"; run ok "" "$OPS/40-stages.sh" "$E2RID" link-officer
yes_ "link-officer stages the subject, runs the host stage, removes secrets/officer.env and confirms it gone, in that order" '[ "$RC" -eq 0 ] && a=$(line_of "s3 cp .*officer.env s3://") && b=$(line_of "ssm-link-officer") && c=$(line_of "s3 rm s3://.*secrets/officer.env") && d=$(line_of "s3api head-object --bucket .* --key secrets/officer.env") && [ "$a" -lt "$b" ] && [ "$b" -lt "$c" ] && [ "$c" -lt "$d" ] && printf "%s" "$OUT" | grep -q "PASS secrets/officer.env is not in the bucket"'
yes_ "the subject is never put in the host command (the stage reads it from the bucket)" '! grep -qE "bbbbbbbb-bbbb|OFFICER_SUB" "$E2RD/ssm-link-officer.json"'
: > "$LOG"; run ok "FAKE_FAIL_STAGE=link-officer" "$OPS/40-stages.sh" "$E2RID" link-officer
yes_ "a failing link-officer exits non-zero and still removes secrets/officer.env" '[ "$RC" -ne 0 ] && grep -q "s3 rm s3://.*secrets/officer.env" "$LOG"'

echo "--- E2 retry and cleanup failures"
P="$E2RD/private"; SUMS() { cksum < "$P/officer.env"; cksum < "$P/officer-password.txt"; cksum < "$P/employee-password.txt"; cksum < "$P/employee-sub.txt"; }; B4="$(SUMS)"
: > "$LOG"; run ok "FAKE_FAIL_ONCE=link-officer" "$OPS/40-stages.sh" "$E2RID" link-officer
yes_ "attempt 1 (Officer account missing): fails, the object is removed and confirmed gone, and no user is created or password changed" '[ "$RC" -ne 0 ] && grep -q "s3 rm s3://.*secrets/officer.env" "$LOG" && printf "%s" "$OUT" | grep -q "PASS secrets/officer.env is not in the bucket" && ! grep -qE "admin-create-user|admin-set-user-password" "$LOG"'
: > "$LOG"; run ok "FAKE_FAIL_ONCE=link-officer" "$OPS/40-stages.sh" "$E2RID" link-officer
yes_ "attempt 2 restages the same subject from the private file and succeeds, without creating a user, rotating a password or reading the subject from Cognito" '[ "$RC" -eq 0 ] && grep -q "s3 cp .*officer.env s3://.*secrets/officer.env" "$LOG" && ! grep -qE "admin-create-user|admin-set-user-password|admin-get-user" "$LOG" && printf "%s" "$OUT" | grep -q "PASS secrets/officer.env is not in the bucket"'
yes_ "the private files are byte-for-byte unchanged by both attempts, and the subject never appears in the output or in any AWS call" '[ "$(SUMS)" = "$B4" ] && ! printf "%s" "$OUT" | grep -q "bbbbbbbb-bbbb" && ! grep -q "bbbbbbbb-bbbb" "$LOG"'
: > "$LOG"; run s3rm-fails "" "$OPS/40-stages.sh" "$E2RID" link-officer
yes_ "an S3 deletion error fails the run and says how to delete the object by hand" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "FAIL could not delete secrets/officer.env" && printf "%s" "$OUT" | grep -q "aws s3 rm s3://"'
: > "$LOG"; run officer-lingers "" "$OPS/40-stages.sh" "$E2RID" link-officer
yes_ "an object that is still present after the deletion fails the run" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "FAIL secrets/officer.env is still in the bucket" && ! printf "%s" "$OUT" | grep -q "PASS secrets/officer.env is not in the bucket"'
: > "$LOG"; run head-inconclusive "" "$OPS/40-stages.sh" "$E2RID" link-officer
yes_ "an inconclusive check (403, not a 404) fails clearly and never reports the object gone" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "FAIL cannot confirm secrets/officer.env is gone" && ! printf "%s" "$OUT" | grep -q "PASS secrets/officer.env is not in the bucket"'
run_interrupted() { # signal scenario -> OUT RC ; the stage is started in the background (job control, so SIGINT is deliverable), then signalled while the remote command is "running"
  local sig="$1" sc="$2" i pid; : > "$LOG"
  set -m
  env $(COMMON_ENV) PATH="$BIN:$PATH" FAKE_SCENARIO="$sc" SSM_STAGE_POLL_ATTEMPTS=200 SSM_STAGE_POLL_SECONDS=1 bash "$OPS/40-stages.sh" "$E2RID" link-officer > "$TMP/int.out" 2>&1 &
  pid=$!
  for i in $(seq 1 60); do grep -q "get-command-invocation" "$LOG" 2>/dev/null && break; sleep 1; done
  kill -"$sig" "$pid" 2>/dev/null; wait "$pid"; RC=$?; set +m 2>/dev/null
  OUT="$(cat "$TMP/int.out")"
}
for SIG in TERM INT; do
  CODE=143; [ "$SIG" = INT ] && CODE=130
  run_interrupted "$SIG" ssm-running
  yes_ "SIG$SIG during the remote command: exits $CODE, says the host outcome is unknown, removes the object and reports absence CONFIRMED" '[ "$RC" -eq "$CODE" ] && printf "%s" "$OUT" | grep -q "INTERRUPTED by SIG$SIG" && printf "%s" "$OUT" | grep -q "UNKNOWN: the host command may still be running" && printf "%s" "$OUT" | grep -q "CLEANUP CONFIRMED" && grep -q "s3 rm s3://.*secrets/officer.env" "$LOG" && ! printf "%s" "$OUT" | grep -q "bbbbbbbb-bbbb"'
done
run_interrupted TERM ssm-running,head-inconclusive
yes_ "an interruption whose S3 check is inconclusive exits non-zero and says the cleanup is NOT confirmed (never 'confirmed')" '[ "$RC" -eq 143 ] && printf "%s" "$OUT" | grep -q "CLEANUP NOT CONFIRMED" && ! printf "%s" "$OUT" | grep -q "CLEANUP CONFIRMED"'
run_interrupted TERM ssm-running,s3rm-fails
yes_ "an interruption whose S3 deletion fails says the cleanup is NOT confirmed" '[ "$RC" -eq 143 ] && printf "%s" "$OUT" | grep -q "FAIL could not delete secrets/officer.env" && printf "%s" "$OUT" | grep -q "CLEANUP NOT CONFIRMED"'
mv "$P/officer.env" "$P/officer.env.hold"; : > "$LOG"; run ok "" "$OPS/40-stages.sh" "$E2RID" link-officer; mv "$P/officer.env.hold" "$P/officer.env"
yes_ "a missing private subject file is refused before any bucket or host call, and nothing is recreated" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "private subject file is missing" && ! grep -qE "s3 cp|ssm send-command|admin-create-user" "$LOG"'

: > "$LOG"; run ok "EMPLOYEE_NO=EMP-0002" "$OPS/40-stages.sh" "$E2RID" employee-account
yes_ "employee-account passes only the validated employee number to the host" '[ "$RC" -eq 0 ] && grep -q "EMPLOYEE_NO=EMP-0002 BUCKET=" "$E2RD/ssm-employee-account.json"'
: > "$LOG"; run ok 'EMPLOYEE_NO=emp;touch' "$OPS/40-stages.sh" "$E2RID" employee-account
yes_ "employee-account refuses an unsafe value before any host call" '[ "$RC" -ne 0 ] && ! grep -q "ssm send-command" "$LOG"'
: > "$LOG"; run ok "" "$OPS/40-stages.sh" "$E2RID" employee-account
yes_ "employee-account refuses a missing employee number before any host call" '[ "$RC" -ne 0 ] && ! grep -q "ssm send-command" "$LOG"'
: > "$LOG"; run ok "" "$OPS/90-teardown.sh" "$E2RID" --yes
yes_ "teardown deletes the Officer and Employee users before the pool, and removes the private files" '[ "$RC" -eq 0 ] && a=$(line_of "admin-delete-user --user-pool-id .* --username demo-officer") && b=$(line_of "admin-delete-user --user-pool-id .* --username demo-employee") && c=$(line_of "delete-user-pool --user-pool-id") && [ "$a" -lt "$c" ] && [ "$b" -lt "$c" ] && [ ! -d "$E2RD/private" ]'
RD="$OKRD"; RUNS="$OKRUNS"; LOG="$OKLOG"; FDIR="$OKFDIR"; RID="$OKRID"

echo "=== E3. the rehearsal launch gate and the rehearsal-clock stage driver"
new_env e3; launch ok "REHEARSAL=yes"
yes_ "REHEARSAL=yes on a public-certificate launch is refused before any AWS call" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "domain-free restricted launch" && ! grep -q "create-vpc" "$LOG"'
new_env e4; launch ok; E4RD="$RD"; E4RID="$RID"
yes_ "an ordinary run records no rehearsal in its state" '! grep -q "REHEARSAL_USED" "$E4RD/state.env"'
: > "$LOG"; run ok "REHEARSAL_TARGET=2026-01-30T19:00:00+08:00" "$OPS/40-stages.sh" "$E4RID" rehearsal-clock
yes_ "rehearsal-clock is refused for a run that was not launched with REHEARSAL=yes, with no host call" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "not launched with REHEARSAL=yes" && ! grep -q "ssm send-command" "$LOG"'
echo "REHEARSAL_USED=yes" >> "$E4RD/state.env"
: > "$LOG"; run ok "" "$OPS/40-stages.sh" "$E4RID" rehearsal-clock
yes_ "rehearsal-clock needs a target and makes no host call without one" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "REHEARSAL_TARGET" && ! grep -q "ssm send-command" "$LOG"'
: > "$LOG"; run ok "REHEARSAL_TARGET=2026-01-30T19:00:00Z;touch" "$OPS/40-stages.sh" "$E4RID" rehearsal-clock
yes_ "an unsafe or malformed target is refused before any host call" '[ "$RC" -ne 0 ] && ! grep -q "ssm send-command" "$LOG"'
: > "$LOG"; run ok "REHEARSAL_TARGET=2026-01-30T19:00:00+08:00" "$OPS/40-stages.sh" "$E4RID" rehearsal-clock
yes_ "a valid target runs the host stage with exactly that target" '[ "$RC" -eq 0 ] && grep -q "REHEARSAL_TARGET=2026-01-30T19:00:00+08:00 BUCKET=" "$E4RD/ssm-rehearsal-clock.json"'
: > "$LOG"; run ok "" "$OPS/40-stages.sh" "$E4RID" up
yes_ "up for a rehearsal run is refused without REHEARSAL_TARGET, before any host call (no rehearsal boot on a placeholder offset)" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "first boot is already aimed" && ! grep -q "ssm send-command" "$LOG"'
: > "$LOG"; run ok "REHEARSAL_TARGET=2026-01-30T19:00:00Z;touch" "$OPS/40-stages.sh" "$E4RID" up
yes_ "up refuses an unsafe target before any host call" '[ "$RC" -ne 0 ] && ! grep -q "ssm send-command" "$LOG"'
: > "$LOG"; run ok "REHEARSAL_TARGET=2026-01-30T19:00:00+08:00" "$OPS/40-stages.sh" "$E4RID" up
yes_ "up passes the January target to the host stage, so the first boot is aimed" 'grep -q "ssm-up" "$LOG" && grep -q "REHEARSAL_TARGET=2026-01-30T19:00:00+08:00 BUCKET=" "$E4RD/ssm-up.json"'
printf "TLS_OBJECTS_REMOVED=yes\nCOGNITO_ENV_UPLOADED=yes\n" >> "$E4RD/state.env"
: > "$LOG"; run ok "" "$OPS/40-stages.sh" "$E4RID" all
yes_ "all for a rehearsal run is refused without a target, with no host call and no password sent" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "needs REHEARSAL_TARGET with the all stages" && ! grep -q "ssm send-command" "$LOG"'
yes_ "rehearsal-clock is not part of the all-stages sequence (the list is exactly prep, provision, up)" 'grep -q "^  stages=(prep provision up)\$" "$OPS/40-stages.sh" && ! grep -q "stages=(.*rehearsal" "$OPS/40-stages.sh"'

echo "=== E5. optional Bedrock Mantle explanations: off by default, one extra IAM statement and the container hop limit only when requested"
new_env e5d; launch ok; D5RD="$RD"; D5LOG="$LOG"
yes_ "the default launch has no Bedrock statement in the host role and no hop-limit change" '[ "$RC" -eq 0 ] && ! grep -q "bedrock" "$D5RD/inline.json" && ! grep -q "HttpPutResponseHopLimit" "$D5LOG" && grep "run-instances" "$D5LOG" | grep -q "HttpTokens=required,HttpEndpoint=enabled" && ! grep -q "EXPLANATIONS_USED" "$D5RD/state.env"'
new_env e5; launch ok "EXPLANATIONS=bedrock-mantle DOCUMENTS_WORKER=yes"; E5RD="$RD"; E5LOG="$LOG"
yes_ "EXPLANATIONS=bedrock-mantle adds exactly one statement: bedrock-mantle:CreateInference on the region's projects, and nothing else Bedrock" '[ "$RC" -eq 0 ] && grep -q "\"Action\":\[\"bedrock-mantle:CreateInference\"\],\"Resource\":\"arn:aws:bedrock-mantle:eu-west-2:123456789012:project/\*\"" "$E5RD/inline.json" && [ "$(grep -o "bedrock" "$E5RD/inline.json" | wc -l)" = 2 ] && ! grep -qiE "bedrock:|CallWithBearerToken|sqs:|\"Resource\":\"\*\"" "$E5RD/inline.json"'
yes_ "the host role still has no RDS, Cognito, EC2 or SQS rights, and the policy is valid JSON" '! grep -qiE "rds:|cognito|ec2:|sqs:" "$E5RD/inline.json" && python -c "import json,sys; json.load(open(sys.argv[1]))" "$(cygpath -m "$E5RD/inline.json" 2>/dev/null || echo "$E5RD/inline.json")"'
yes_ "the instance is launched with IMDSv2 required AND a hop limit of 2 (the backend runs in a container)" 'grep "run-instances" "$E5LOG" | grep -q "HttpTokens=required,HttpEndpoint=enabled,HttpPutResponseHopLimit=2"'
yes_ "state and run.env record the feature, the region, the model and the document worker, and the run.env upload carries no credential" 'grep -q "^EXPLANATIONS_USED=bedrock-mantle" "$E5RD/state.env" && grep -q "^BEDROCK_REGION=eu-west-2" "$E5RD/state.env" && grep -q "^DOCUMENTS_WORKER_USED=yes" "$E5RD/state.env" && grep -q "^EXPLANATIONS=bedrock-mantle$" "$E5RD/run.env" && grep -q "^BEDROCK_MODEL_ID=openai.gpt-oss-20b$" "$E5RD/run.env" && grep -q "^DOCUMENTS_WORKER=yes$" "$E5RD/run.env" && ! grep -qiE "secret|password|token" "$E5RD/run.env"'
yes_ "an ordinary run's run.env says EXPLANATIONS=no and DOCUMENTS_WORKER=no" 'grep -q "^EXPLANATIONS=no$" "$D5RD/run.env" && grep -q "^DOCUMENTS_WORKER=no$" "$D5RD/run.env" && ! grep -q "BEDROCK" "$D5RD/run.env"'

new_env e5r; launch ok "EXPLANATIONS=bedrock-mantle DOCUMENTS_WORKER=yes HRPAYROLL_REVIEW_PLANNER_ENABLED=true"; E5R="$RD"
yes_ "with the review planner: state and run.env record it, and the host role is the same as for explanations alone (no extra statement)" '[ "$RC" -eq 0 ] && grep -q "^REVIEW_PLANNER_USED=yes" "$E5R/state.env" && grep -q "^HRPAYROLL_REVIEW_PLANNER_ENABLED=true$" "$E5R/run.env" && [ "$(grep -o "bedrock" "$E5R/inline.json" | wc -l)" = 2 ]'
yes_ "without it, run.env says the planner is off, by default and with explanations alone" 'grep -q "^HRPAYROLL_REVIEW_PLANNER_ENABLED=false$" "$D5RD/run.env" && grep -q "^HRPAYROLL_REVIEW_PLANNER_ENABLED=false$" "$E5RD/run.env"'
new_env e5a; launch ok "HRPAYROLL_REVIEW_PLANNER_ENABLED=true"
yes_ "the review planner alone is refused before anything is created" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "needs EXPLANATIONS=bedrock-mantle" && ! grep -qE "create-|run-instances|put-role-policy|s3 cp" "$LOG"'

echo "=== F. certificate and DNS with restricted ingress"
RD="$OKRD"; RUNS="$OKRUNS"; LOG="$OKLOG"; FDIR="$OKFDIR"; RID="$OKRID"; : > "$LOG"
run ok "CERT_DIR=$CD/good" "$OPS/30-certificate.sh" "$RID"
[ "$RC" -eq 0 ] && ok "dns01-file: 30-certificate.sh completes" || { bad "30-certificate.sh exit $RC"; printf '%s\n' "$OUT" | tail -5; }
yes_ "dns01-file: NO ingress call at all (the certificate came from a DNS-01 challenge off the host)" '! grep -qE "security-group-(ingress)" "$LOG"'
yes_ "dns01-file: the key goes up under secrets/tls, the host installs it, the objects are removed and checked gone" 'a=$(line_of "secrets/tls/privkey.pem"); b=$(line_of "send-command"); c=$(line_after "s3 rm" "$b"); [ -n "$a" ] && [ "$a" -lt "$b" ] && [ -n "$c" ] && grep -q "secrets/tls/" "$LOG" && printf "%s" "$OUT" | grep -q "certificate objects are gone"'
yes_ "dns01-file: the final inbound rule is still exactly 443 from $CIDR" '[ "$(cat "$FDIR/ingress")" = "443 $CIDR" ] && printf "%s" "$OUT" | grep -q "PASS ingress is exactly TCP 443 from $CIDR"'
yes_ "dns01-file: the state records the certificate as installed" '[ "$(st TLS_OBJECTS_REMOVED)" = yes ]'
: > "$LOG"; run tls-lingers "CERT_DIR=$CD/good" "$OPS/30-certificate.sh" "$RID"
yes_ "a certificate object left in the bucket fails the step" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "still in the bucket"'
: > "$LOG"; run ok "CERT_DIR=$CD/other" "$OPS/30-certificate.sh" "$RID"
yes_ "a certificate for another name is refused before anything is uploaded" '[ "$RC" -ne 0 ] && ! grep -q "s3 cp.*secrets/tls" "$LOG"'
: > "$LOG"; run ok "CERT_DIR=$CD/good DEMO_RESOLVE_CMD=$BIN/resolve-wrong" "$OPS/30-certificate.sh" "$RID"
yes_ "dns01-file with the A record not yet pointing here: a warning, not a failure" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "^WARN $HOSTN does not resolve"'
echo "--- http01: port 80 only for the issuance window, 443 restricted throughout"
H1="DEMO_HOST=$HOSTN ALLOWED_HTTPS_CIDR=$CIDR DEMO_DEADLINE_UTC=$DEADLINE CERT_METHOD=http01 ACME_EMAIL=owner@example.org CERTBOT_IMAGE=certbot/certbot:v9.9.9 ALLOW_PORT80_WINDOW=yes COMPOSE_VERSION=v2.40.3 COMPOSE_SHA256=$SHA"
new_env f2; run ok "$H1" "$OPS/10-launch.sh"; RD="$(ls -d "$RUNS"/d*-* | head -1)"; RID="$(basename "$RD")"
yes_ "http01 launch: still only 443 from the CIDR at creation (port 80 is opened later, only by 30-certificate.sh)" '[ "$RC" -eq 0 ] && [ "$(cat "$FDIR/ingress")" = "443 $CIDR" ] && ! grep -q "FromPort=80" "$LOG"'
: > "$LOG"; run ok "ACME_EMAIL=owner@example.org CERTBOT_IMAGE=certbot/certbot:v9.9.9" "$OPS/30-certificate.sh" "$RID"
[ "$RC" -eq 0 ] && ok "http01: 30-certificate.sh completes" || { bad "http01 exit $RC"; printf '%s\n' "$OUT" | tail -6; }
yes_ "http01: port 80 is authorized, then the certificate stage runs, then port 80 is revoked (in that order)" 'a=$(line_of "FromPort=80"); b=$(line_of "send-command"); c=$(line_after "revoke-security-group-ingress" "$b"); [ -n "$a" ] && [ "$a" -lt "$b" ] && [ -n "$c" ] && [ "$b" -lt "$c" ]'
yes_ "http01: the window rule was the only port-80 rule and it is gone; 443 stayed restricted; the end state is exactly 443 from $CIDR" '[ "$(grep -c "authorize-security-group-ingress" "$LOG")" = 1 ] && [ "$(cat "$FDIR/ingress")" = "443 $CIDR" ] && [ "$(st PORT80_RULE_OPEN)" = closed ]'
yes_ "http01: the certbot image and email are passed as validated values, not interpolated freely" 'grep -q "CERTBOT_IMAGE=certbot/certbot:v9.9.9 ACME_EMAIL=owner@example.org BUCKET=" "$RD/ssm-cert-http01.json"'
echo "--- http01 failures: the window is closed anyway"
rm -f "$FDIR/ingress"; echo "443 $CIDR" > "$FDIR/ingress"; : > "$LOG"
FAKE_FAIL_STAGE=cert-http01 run ok "ACME_EMAIL=owner@example.org CERTBOT_IMAGE=certbot/certbot:v9.9.9 FAKE_FAIL_STAGE=cert-http01" "$OPS/30-certificate.sh" "$RID"
yes_ "a failed issuance exits non-zero and revokes the port-80 rule (trap), leaving exactly 443 from $CIDR" '[ "$RC" -ne 0 ] && grep -q "FromPort=80" "$LOG" && grep -q "revoke-security-group-ingress" "$LOG" && [ "$(cat "$FDIR/ingress")" = "443 $CIDR" ]'
: > "$LOG"; echo "443 $CIDR" > "$FDIR/ingress"
run ok "ACME_EMAIL=owner@example.org CERTBOT_IMAGE=certbot/certbot:v9.9.9 DEMO_RESOLVE_CMD=$BIN/resolve-wrong" "$OPS/30-certificate.sh" "$RID"
yes_ "http01 with DNS pointing elsewhere: refused BEFORE port 80 is opened (Let's Encrypt could not validate it anyway)" '[ "$RC" -ne 0 ] && ! grep -q "authorize-security-group-ingress" "$LOG" && printf "%s" "$OUT" | grep -q "does not resolve"'
: > "$LOG"; run ok "ACME_EMAIL=bad;rm CERTBOT_IMAGE=certbot/certbot:v9.9.9" "$OPS/30-certificate.sh" "$RID"
yes_ "an unsafe email value is refused before port 80 is opened" '[ "$RC" -ne 0 ] && ! grep -q "authorize-security-group-ingress" "$LOG"'

echo "=== G. stage driver: gates, order, retention"
RD="$OKRD"; RUNS="$OKRUNS"; LOG="$OKLOG"; FDIR="$OKFDIR"; RID="$OKRID"
cp "$RD/state.env" "$TMP/state.full"
sed -i '/^TLS_OBJECTS_REMOVED=/d' "$RD/state.env"; : > "$LOG"
run ok "" "$OPS/40-stages.sh" "$RID" all
yes_ "'all' refuses to START without an installed certificate: no host command, no password step" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "no password has been sent" && ! grep -q "ssm send-command" "$LOG"'
cp "$TMP/state.full" "$RD/state.env"; sed -i '/^COGNITO_ENV_UPLOADED=/d' "$RD/state.env"; : > "$LOG"
run ok "" "$OPS/40-stages.sh" "$RID" all
yes_ "'all' refuses to START without Cognito set up" '[ "$RC" -ne 0 ] && ! grep -q "ssm send-command" "$LOG"'
cp "$TMP/state.full" "$RD/state.env"; echo "COGNITO_ENV_UPLOADED=yes" >> "$RD/state.env"; echo "TLS_OBJECTS_REMOVED=yes" >> "$RD/state.env"; : > "$LOG"
run ok "" "$OPS/40-stages.sh" "$RID" all
[ "$RC" -eq 0 ] && ok "prep, provision and up run in order (exit 0)" || { bad "40-stages exit $RC"; printf '%s\n' "$OUT" | tail -6; }
yes_ "order: prep, then the master object is removed, then provision, then the Cognito object is removed and logging moves to ddl/error, then up" 'a=$(line_of "ssm-prep"); b=$(line_of "s3 rm s3://$(st BUCKET_NAME)/secrets/master.pw"); c=$(line_after "ssm-provision" "$b"); d=$(line_after "secrets/cognito.env" "$c"); e=$(line_after "log_statement,ParameterValue=ddl" "$d"); f=$(line_after "ssm-up" "$e"); [ -n "$a$b$c$d$e$f" ] && [ "$a" -lt "$b" ] && [ "$b" -lt "$c" ] && [ "$c" -lt "$d" ] && [ "$d" -lt "$e" ] && [ "$e" -lt "$f" ]'
yes_ "retention check on the owner side: both objects verified absent, ingress verified" 'printf "%s" "$OUT" | grep -q "PASS secrets/master.pw is not in the bucket" && printf "%s" "$OUT" | grep -q "PASS secrets/cognito.env is not in the bucket" && printf "%s" "$OUT" | grep -q "PASS ingress is exactly"'
yes_ "the payload that runs a stage passes only validated values and the bucket name" 'grep -q "BUCKET=$(st BUCKET_NAME) bash /root/host-stages.sh provision" "$RD/ssm-provision.json"'
: > "$LOG"; run ok "FAKE_FAIL_STAGE=provision" "$OPS/40-stages.sh" "$RID" provision up
yes_ "a failing provision stops the sequence: the Cognito object is NOT removed by the driver, logging is not switched, up never runs" '[ "$RC" -ne 0 ] && ! grep -q "rm s3://.*secrets/cognito.env" "$LOG" && ! grep -q "ParameterValue=ddl" "$LOG" && ! grep -q "ssm-up" "$LOG" && printf "%s" "$OUT" | grep -q "STOPPED at stage provision"'
: > "$LOG"; run ok "FAKE_FAIL_STAGE=prep" "$OPS/40-stages.sh" "$RID" all
yes_ "a failing prep stops before provision: no provision command, master object left for teardown to delete with the bucket" '[ "$RC" -ne 0 ] && ! grep -q "ssm-provision" "$LOG" && ! grep -q "rm s3://.*secrets/master.pw" "$LOG"'
yes_ "an unsafe extra value is refused by the stage runner" 'bash -c ". \"$OPS/lib.sh\"; . \"$OPS/host-lib.sh\"; run_host_stage x \"A=b;rm -rf /\"" >/dev/null 2>&1; [ $? -ne 0 ]'

echo "=== H. backup pair"
new_env h; launch ok; : > "$LOG"; rm -f "$FDIR/rsnaps" "$FDIR/esnaps"
run ok "" "$OPS/60-backup.sh" "$RID"
[ "$RC" -eq 0 ] && ok "60-backup.sh completes" || { bad "60-backup exit $RC"; printf '%s\n' "$OUT" | tail -5; }
yes_ "order: quiesce, RDS snapshot, EBS snapshot, resume" 'a=$(line_of "ssm-quiesce"); b=$(line_of "rds create-db-snapshot"); c=$(line_of "ec2 create-snapshot"); d=$(line_of "ssm-resume"); [ "$a" -lt "$b" ] && [ "$b" -lt "$c" ] && [ "$c" -lt "$d" ]'
yes_ "both snapshots carry the same BackupId" 'B="$(sed -n "s/^BACKUP_ID_LAST=//p" "$RD/state.env" | tail -1)"; [ -n "$B" ] && grep "rds create-db-snapshot" "$LOG" | grep -q "Key=BackupId,Value=$B" && grep "ec2 create-snapshot" "$LOG" | grep -q "Key=BackupId,Value=$B"'
: > "$LOG"; rm -f "$FDIR/rsnaps" "$FDIR/esnaps"
run ebs-snapshot-fails "" "$OPS/60-backup.sh" "$RID"
yes_ "when the EBS snapshot fails the backend is still restarted, and the run reports failure" '[ "$RC" -ne 0 ] && grep -q "ssm-resume" "$LOG" && ! grep -q "ParameterValue" "$LOG"'

echo "=== I. static checks of the host-side script (not executed here)"
HS="$OPS/host-stages.sh"
yes_ "host-stages.sh passes bash -n" 'bash -n "$HS"'
ln() { grep -n -m1 -- "$1" "$HS" | cut -d: -f1; }
yes_ "the server-wide track_utility check comes BEFORE any password is generated or sent" '[ "$(ln "track_utility is off server-wide")" -lt "$(ln "for s in mig_pw app_pw maint_pw; do rand")" ]'
yes_ "the in-session pgss guard comes before the CREATE ROLE ... PASSWORD statement" '[ "$(ln "pgss_guard_sql; cat")" -lt "$(ln "CREATE ROLE :")" ]'
yes_ "the TLS gates (verify-full login, plaintext refused, private IP, wrong CA) are in prep, before any provisioning password" '[ "$(ln "master login with verify-full")" -lt "$(ln "stage_provision()")" ] && grep -q "sslmode=disable" "$HS" && grep -q "wrong CA" "$HS" && grep -q "private IP as host" "$HS"'
yes_ "the logging gate (none/panic) precedes the track_utility gate and both precede step 0" '[ "$(ln "logging is none/panic before any password")" -lt "$(ln "track_utility is off server-wide")" ] && [ "$(ln "track_utility is off server-wide")" -lt "$(ln "date +%s > ")" ]'
yes_ "no secret is passed on a command line (no docker -e, no --password, no PGPASSWORD= argument outside an env file)" '! grep -nE "docker (run|compose)[^|]*( -e |--password)" "$HS" | grep -v "^.*#" | grep -q .'
yes_ "the retained files are the stack and cleanup env only, and a check proves the migration password is not in them" 'grep -q "stack.env and \$E/cleanup.env" "$HS" && grep -q "retained files hold no migration password variable" "$HS"'
yes_ "the migration and master credentials are deleted from /run/hrp and the deletion is verified" 'grep -q "rm -f \"\$H/sec/\"\*" "$HS" && grep -q "password retention: no secret file remains" "$HS"'
yes_ "the Compose override does not touch the base file and maps the payslip volume to the data volume" 'grep -q "device: /srv/hrp/documents" "$OPS/../../docker-compose.hosted-demo.yml" && ( cd "$OPS/../.." && git diff --quiet -- docker-compose.hosted.yml )'
yes_ "the host never listens on port 80 (up stage checks) and the proxy publishes only 443" 'grep -q "nothing listens on port 80" "$HS" && grep -q "HOSTED_PUBLISH=0.0.0.0:443" "$HS" && ! grep -q "HOSTED_PUBLISH=443:8443" "$HS"'

echo; echo "launch/teardown offline tests: $PASSES passed, $FAILS failed"
[ "$FAILS" -eq 0 ]
