#!/usr/bin/env bash
# OFFLINE proof, with the stand-in `aws` (tests/fake-aws.sh: it records every call and makes none), of the hosted ACCOUNT-LIFECYCLE deployment wiring
# (docs/hosted-account-lifecycle-contract.md, docs/hosted-demo-runbook.md section 24): the pool's verify-before-update setting and step-up scope, the real-email Administrator
# bootstrap (no password made or stored, the address kept out of state, run.env, the launch calls and the output), no operator-made Officer in that mode, and teardown.
# The exact eight-action IAM document is checked in test-invitations-offline.sh. Nothing here contacts AWS or sends email.
# Run from Git Bash:  bash ops/hosted-demo/tests/test-account-lifecycle-offline.sh
set -u
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"; OPS="$HERE/.."; ROOT="$OPS/../.."
FAILS=0; PASSES=0
ok()  { PASSES=$((PASSES+1)); echo "PASS $*"; }
bad() { FAILS=$((FAILS+1)); echo "FAIL $*"; }
yes_() { if ( eval "$2" ); then ok "$1"; else bad "$1"; fi; }
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
BIN="$TMP/bin"; mkdir -p "$BIN"; cp "$HERE/fake-aws.sh" "$BIN/aws"; chmod +x "$BIN/aws"
printf '#!/bin/sh\necho 198.51.100.7\n' > "$BIN/resolve-ok"; chmod +x "$BIN/resolve-ok"
HOSTN=hr-demo.example.org; CIDR=203.0.113.0/24
NOWR="$(date -u +%s)"; DEADLINE="$(date -u -d "@$((NOWR + 86400 - 120))" +%Y-%m-%dT%H:%M:%SZ)"
SHA="$(printf 'b%.0s' $(seq 1 64))"
POOL=ap-southeast-1_Tpool01; ACCT=123456789012
REAL="real-admin@inbox.admin-mail.net"; REALSUB=99999999-bbbb-cccc-dddd-eeeeeeeeeeee
CD="$TMP/cert"; mkdir -p "$CD/good"; (cd "$CD" && openssl req -x509 -newkey rsa:2048 -nodes -keyout ca.key -out ca.pem -days 30 -subj "/CN=test-ca" >/dev/null 2>&1
  openssl req -newkey rsa:2048 -nodes -keyout good/privkey.pem -out good.csr -subj "/CN=$HOSTN" >/dev/null 2>&1; printf 'subjectAltName=DNS:%s\n' "$HOSTN" > good.ext
  openssl x509 -req -in good.csr -CA ca.pem -CAkey ca.key -CAcreateserial -out good/fullchain.pem -days 10 -extfile good.ext >/dev/null 2>&1)
new_env() { RUNS="$TMP/runs-$1"; FDIR="$TMP/fake-$1"; LOG="$TMP/calls-$1.log"; mkdir -p "$RUNS/images" "$FDIR"; : > "$LOG"
  for i in migrate backend frontend; do printf '%s-image-stand-in' "$i" > "$RUNS/images/$i.tar.gz"; done; }
COMMON_ENV() { echo "FAKE_BRANDING_CHECKS=$OPS/branding/checks.tsv HOSTED_DEMO_RUNS_DIR=$RUNS RDS_REHEARSAL_RUNS_DIR=$RUNS EXPECTED_ACCOUNT_ID=$ACCT ASSUME_YES=1 FAKE_LOG=$LOG FAKE_DIR=$FDIR FAKE_DBID=hrp-demo-x
  SSM_ONLINE_ATTEMPTS=2 SSM_POLL_SECONDS=0 READY_POLL_ATTEMPTS=2 READY_POLL_SECONDS=0 SSM_STAGE_POLL_ATTEMPTS=2 SSM_STAGE_POLL_SECONDS=0 PGROUP_SYNC_ATTEMPTS=2 PGROUP_SYNC_SECONDS=0 ENI_WAIT_ATTEMPTS=1 ENI_WAIT_SECONDS=0
  CERT_DNS_ATTEMPTS=2 CERT_DNS_SECONDS=0 DEMO_RESOLVE_CMD=$BIN/resolve-ok"; }
E() { env $(COMMON_ENV) PATH="$BIN:$PATH" "$@"; }
LAUNCH_ENV="DEMO_HOST=$HOSTN ALLOWED_HTTPS_CIDR=$CIDR DEMO_DEADLINE_UTC=$DEADLINE CERT_METHOD=dns01-file CERT_DIR=$CD/good COMPOSE_VERSION=v2.40.3 COMPOSE_SHA256=$SHA"
run() { local sc="$1" extra="$2"; shift 2; OUT="$(E $extra FAKE_SCENARIO="$sc" bash "$@" 2>&1)"; RC=$?; }
launch() { run "$1" "$LAUNCH_ENV ${2:-}" "$OPS/10-launch.sh"; RD="$(ls -d "$RUNS"/d*-* 2>/dev/null | head -1)"; RID="$(basename "${RD:-none}")"; }
line_of() { grep -n -m1 -- "$1" "$LOG" | cut -d: -f1; }

echo "=== A. the address validator"
VF="$(awk '/^(norm_email|valid_real_email)\(\)/{f=1} f{print} f&&/^}/{f=0}' "$OPS/lib.sh")"
okmail()  { ( eval "$VF"; valid_real_email "$1" ); }
yes_ "accepts ordinary real-looking addresses" 'okmail "a.b+c@mail.example-corp.io" && okmail "name@gmail.com" && okmail "x_y@sub.domain.co.uk"'
yes_ "refuses reserved, example and documentation domains" '! okmail "a@example.invalid" && ! okmail "a@x.invalid" && ! okmail "a@example.com" && ! okmail "a@mail.example.org" && ! okmail "a@host.test" && ! okmail "a@x.example" && ! okmail "a@localhost" && ! okmail "a@box.local"'
yes_ "refuses malformed, spaced, quoted, multiple or shell-bearing values" '! okmail "" && ! okmail "plain" && ! okmail "a b@x.io" && ! okmail "a@x" && ! okmail "a@@x.io" && ! okmail "a@x.io,b@y.io" && ! okmail "a@x.io;rm" && ! okmail "\"a\"@x.io" && ! okmail "a@x.io\$(echo)" && ! okmail "<a@x.io>"'

echo "=== B. refused BEFORE any AWS call"
refuse() { local label="$1"; shift; new_env "b$RANDOM"; OUT="$(E $LAUNCH_ENV "$@" FAKE_SCENARIO=ok bash "$OPS/10-launch.sh" 2>&1)"; RC=$?
  yes_ "$label: refused, exit non-zero, the AWS stand-in never called" '[ "$RC" -ne 0 ] && [ ! -s "$LOG" ]'; }
refuse "ADMIN_EMAIL without the invitations opt-in" ADMIN_EMAIL=me@mail.admin-mail.net
refuse "the invitations opt-in WITHOUT ADMIN_EMAIL (the synthetic .invalid Administrator is gone in this mode)" EMPLOYEE_INVITATIONS=yes
refuse "the invitations opt-in with an empty ADMIN_EMAIL" EMPLOYEE_INVITATIONS=yes ADMIN_EMAIL=
refuse "ADMIN_EMAIL on a reserved domain" EMPLOYEE_INVITATIONS=yes ADMIN_EMAIL=me@example.invalid
refuse "ADMIN_EMAIL that is not an address" EMPLOYEE_INVITATIONS=yes ADMIN_EMAIL=not-an-address
refuse "two addresses" EMPLOYEE_INVITATIONS=yes ADMIN_EMAIL=a@x-mail.io,b@y-mail.io

echo "=== C. real-email launch: the address is never recorded"
new_env c; launch ok "EMPLOYEE_INVITATIONS=yes INVITATION_VALIDITY_DAYS=2 ADMIN_EMAIL=$REAL"; CRD="$RD"; CRID="$RID"; CLOG="$LOG"; CRUNS="$RUNS"; CFDIR="$FDIR"
yes_ "launch completes and records only the flag" '[ "$RC" -eq 0 ] && grep -q "^ADMIN_EMAIL_REAL_USED=yes$" "$CRD/state.env" && grep -q "^INVITATIONS_USED=yes$" "$CRD/state.env"'
yes_ "the address is in no state file, no run.env, no AWS call and no output of the launch" '! grep -rqF "$REAL" "$CRD" && ! grep -qF "$REAL" "$CLOG" && ! printf "%s" "$OUT" | grep -qF "$REAL" && ! grep -qF "real-admin" "$CRD/run.env"'

echo "=== D. the pool, the client and the real Administrator"
RD="$CRD"; RUNS="$CRUNS"; LOG="$CLOG"; FDIR="$CFDIR"; RID="$CRID"; : > "$LOG"
run ok "" "$OPS/20-cognito.sh" "$RID"
yes_ "20-cognito.sh refuses without the address given again, and made no pool" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "give ADMIN_EMAIL again" && ! grep -q "create-user-pool" "$LOG"'
run ok "ADMIN_EMAIL=someone-else@example.invalid" "$OPS/20-cognito.sh" "$RID"
yes_ "20-cognito.sh refuses a reserved address too" '[ "$RC" -ne 0 ] && ! grep -q "create-user-pool" "$LOG"'
: > "$LOG"; run ok "ADMIN_EMAIL=$REAL" "$OPS/20-cognito.sh" "$RID"
[ "$RC" -eq 0 ] && ok "20-cognito.sh completes in real-email mode" || { bad "20-cognito.sh exit $RC"; printf '%s\n' "$OUT" | tail -5; }
P="$(grep "cognito-idp create-user-pool --pool-name" "$LOG")"
yes_ "the pool holds an email change until the new address is verified" 'printf "%s" "$P" | grep -q -- "--user-attribute-update-settings AttributesRequireVerificationBeforeUpdate=email" && printf "%s" "$P" | grep -q -- "--auto-verified-attributes email"'
C="$(grep "cognito-idp create-user-pool-client" "$LOG")"
yes_ "the app client may request the step-up scope as well as openid, and keeps code flow, a secret and revocation" 'printf "%s" "$C" | grep -q -- "--allowed-o-auth-scopes openid aws.cognito.signin.user.admin " && printf "%s" "$C" | grep -q -- "--generate-secret" && printf "%s" "$C" | grep -q -- "--allowed-o-auth-flows code " && printf "%s" "$C" | grep -q -- "--enable-token-revocation"'
yes_ "the Administrator is created from a private JSON input file with the real address, verified, delivery by EMAIL, and the invitation is NOT suppressed" '[ "$(grep "cognito-idp admin-create-user" "$LOG" | grep -c .)" = 1 ] && grep "cognito-idp admin-create-user" "$LOG" | grep -q -- "--cli-input-json file://" && ! grep "cognito-idp admin-create-user" "$LOG" | grep -q "SUPPRESS" && [ -s "$FDIR/create-input.json" ] && grep -q "\"Username\":\"$REAL\"" "$FDIR/create-input.json" && grep -q "{\"Name\":\"email\",\"Value\":\"$REAL\"}" "$FDIR/create-input.json" && grep -q "{\"Name\":\"email_verified\",\"Value\":\"true\"}" "$FDIR/create-input.json" && grep -q "\"DesiredDeliveryMediums\":\[\"EMAIL\"\]" "$FDIR/create-input.json"'
yes_ "the address is on NO command line (the whole call log is clean) and the input file is deleted afterwards" '! grep -qF "$REAL" "$LOG" && [ ! -e "$RD/private/create-admin.json" ]'
yes_ "no password is made, set, written or printed: no set-user-password call, no password file, no password variable in the private files" '! grep -q "admin-set-user-password" "$LOG" && [ ! -e "$RD/private/admin-password.txt" ] && ! ls "$RD/private" | grep -qi "password" && ! grep -qiE "^(ADMIN_)?PASSWORD" "$RD/private/cognito.env"'
yes_ "the subject comes from the create response and is what state records, with a label instead of the address" 'grep "cognito-idp admin-create-user" "$LOG" | grep -qF -- "--query User.Attributes" && ! grep -q "cognito-idp admin-get-user" "$LOG" && grep -q "^COGNITO_USER_SUB=$REALSUB$" "$RD/state.env" && grep -q "^COGNITO_USER_NAME=bootstrap-admin$" "$RD/state.env"'
yes_ "the address is only in the private cognito.env (for the one provision-admin command): not in state, not in run.env, not in any output, and the subject is never printed" '[ "$(grep -rlF "$REAL" "$RD" | sed "s#.*/##" | sort | tr "\n" " ")" = "cognito.env " ] && grep -q "^ADMIN_EMAIL=$REAL$" "$RD/private/cognito.env" && grep -q "^ADMIN_SUB=$REALSUB$" "$RD/private/cognito.env" && ! printf "%s" "$OUT" | grep -qF "$REAL" && ! printf "%s" "$OUT" | grep -q "99999999-bbbb"'
yes_ "the private cognito.env is what is uploaded (to secrets/, the object the host deletes), never run.env" 'grep -q "s3 cp .*cognito.env s3://hrp-demo-$RID/secrets/cognito.env" "$LOG" || grep -q "secrets/cognito.env" "$LOG"'
yes_ "no second Cognito write beyond the one IAM policy: exactly one put-role-policy, to the second policy" '[ "$(grep -c "iam put-role-policy" "$LOG")" = 1 ] && grep "iam put-role-policy" "$LOG" | grep -q -- "-invitations"'

echo "=== E. accounts, host handoff and the unchanged default"
: > "$LOG"; run ok "" "$OPS/25-accounts.sh" "$RID"
yes_ "25-accounts.sh creates no user, writes no officer.env and says to invite from the Employees screen" '[ "$RC" -eq 0 ] && ! grep -q "cognito-idp" "$LOG" && [ ! -e "$RD/private/officer.env" ] && ! grep -q "OFFICER_SUB_SAVED" "$RD/state.env" && printf "%s" "$OUT" | grep -q "invite the Payroll Officer"'
yes_ "40-stages.sh link-officer tells a real-email run to invite the Officer instead" 'grep -q "A run launched with ADMIN_EMAIL has no operator-made Officer" "$OPS/40-stages.sh"'
yes_ "the host passes the address from cognito.env to provision-admin and keeps the placeholder when there is none" 'grep -q "APP_HOSTED_OPERATOR_ADMIN_EMAIL=\${ADMIN_EMAIL:-admin@example.invalid}" "$OPS/host-stages.sh"'
yes_ "the host shape-checks the sourced address before it reaches an env file" 'grep -q "the Administrator address in cognito.env is not a plain address" "$OPS/host-stages.sh"'
new_env d; launch ok "EMPLOYEE_INVITATIONS=yes ADMIN_EMAIL=$REAL"; DRD="$RD"; DID="$RID"; DLOG="$LOG"
sed -i '/^ADMIN_EMAIL_REAL_USED=/d' "$DRD/state.env"; run ok "ADMIN_EMAIL=$REAL" "$OPS/20-cognito.sh" "$DID"
yes_ "a run whose real-address choice is missing from state refuses 20-cognito.sh before any pool is made" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "records no real Administrator address choice" && ! grep -q "create-user-pool" "$DLOG"'
new_env e; launch ok "EMPLOYEE_INVITATIONS=yes ADMIN_EMAIL=$REAL"; ERD="$RD"; EID="$RID"; ELOG="$LOG"
run ok "FAKE_FAIL_CALL=admin-create-user ADMIN_EMAIL=$REAL" "$OPS/20-cognito.sh" "$EID"
yes_ "a create call that errors out leaves no input file, no address on any command line and a pointer to teardown" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "90-teardown.sh $EID" && [ ! -e "$ERD/private/create-admin.json" ] && ! grep -qF "$REAL" "$ELOG" && ! printf "%s" "$OUT" | grep -qF "$REAL"'
new_env f; launch ok; FRD="$RD"; FID="$RID"; FLOG="$LOG"; run ok "" "$OPS/20-cognito.sh" "$FID"
yes_ "the DEFAULT launch is unchanged: openid only, no attribute-update setting, no real-address flag, no Cognito IAM right" '[ "$RC" -eq 0 ] && grep "create-user-pool-client" "$FLOG" | grep -q -- "--allowed-o-auth-scopes openid --callback-urls" && ! grep -q "user-attribute-update-settings" "$FLOG" && ! grep -q "ADMIN_EMAIL" "$FRD/state.env" && ! grep "iam put-role-policy" "$FLOG" | grep -q -- "-invitations" && ! grep -q "ADMIN_EMAIL" "$FRD/private/cognito.env"'
new_env g; launch ok "ADMIN_EMAIL=$REAL"; yes_ "the DEFAULT launch refuses ADMIN_EMAIL (a username pool cannot sign in by email)" '[ "$RC" -ne 0 ] && [ ! -s "$LOG" ]'

echo "=== F. teardown"
RD="$CRD"; RUNS="$CRUNS"; LOG="$CLOG"; FDIR="$CFDIR"; RID="$CRID"; : > "$LOG"
run ok "" "$OPS/90-teardown.sh" "$RID" --yes
yes_ "teardown deletes the Administrator by subject (never the address), then the pool, and both policies before the role" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "teardown complete" && grep -q "admin-delete-user.*--username $REALSUB" "$LOG" && ! grep -qF "$REAL" "$LOG" && ! printf "%s" "$OUT" | grep -qF "$REAL" && a=$(line_of "iam delete-role-policy --role-name hrp-demo-$RID-host --policy-name hrp-demo-$RID-invitations") && b=$(line_of "iam delete-role --role-name") && [ "$a" -lt "$b" ] && grep -q "delete-user-pool --user-pool-id $POOL" "$LOG"'
run ok "" "$OPS/95-verify-gone.sh" "$RID"
yes_ "95-verify-gone.sh passes" '[ "$RC" -eq 0 ] && ! printf "%s" "$OUT" | grep -q "^FAIL"'

echo "=== G. static checks"
yes_ "the lifecycle action list is exactly the eight actions the contract page documents" 'for a in AdminCreateUser AdminGetUser AdminDeleteUser AdminDisableUser AdminEnableUser AdminResetUserPassword AdminUpdateUserAttributes AdminUserGlobalSignOut; do grep -q "cognito-idp:$a" "$ROOT/docs/hosted-account-lifecycle-contract.md" && grep -q "$a" "$OPS/lib.sh" || exit 1; done; [ "$(sed -n "s/^LIFECYCLE_ACTIONS=(\(.*\))/\1/p" "$OPS/lib.sh" | wc -w)" = 8 ]'
yes_ "every action the backend provider calls is in the grant (a new provider call must extend LIFECYCLE_ACTIONS)" 'f="$ROOT/backend/src/main/java/com/portfolio/hrpayroll/hostedauth/CognitoInvitationProvider.java"; [ -f "$f" ] || exit 0; for c in $(grep -o "client\.admin[A-Za-z]*" "$f" | sort -u | sed "s/client\.a/A/"); do grep -q "$c" "$OPS/lib.sh" || { echo "missing $c"; exit 1; }; done'
yes_ "no script writes the real address to a state or run file (the only writer is the private cognito.env)" '! grep -nE "rec(_quiet)? [A-Z_]*(ADMIN_EMAIL|EMAIL)[A-Z_]* \"?\$" "$OPS"/*.sh && [ "$(grep -l "ADMIN_EMAIL" "$OPS"/*.sh | xargs -n1 basename | sort | tr "\n" " ")" = "10-launch.sh 20-cognito.sh 25-accounts.sh 40-stages.sh host-stages.sh lib.sh verify-accounts.sh verify-checks.sh " ]'

yes_ "the runbook has the initial-Administrator recovery section: resend, lost password, wrong address by teardown, no hand-made Administrator, no input file left behind" 'R="$ROOT/docs/hosted-demo-runbook.md"; grep -q "^### Initial Administrator invitation: recovery" "$R" && grep -q "MessageAction.:.RESEND" "$R" && grep -q "Forgot your password" "$R" && grep -q "90-teardown.sh <run id>" "$R" && grep -q "admin-set-user-password" "$R" && grep -q "delete the file" "$R"'
yes_ "the recovery steps and the contract say RESEND takes the sign-in ADDRESS (the subject is rejected with InvalidParameterException), after the subject/pending/verified and address-to-subject checks, in private files, with the returned sub checked" 'R="$ROOT/docs/hosted-demo-runbook.md"; K="$ROOT/docs/hosted-account-lifecycle-contract.md"; ! grep -q "\"Username\":\"<ADMIN_SUB>\"" "$R" && grep -q "\"Username\":\"<the sign-in address>\"" "$R" && grep -q "InvalidParameterException" "$R" && grep -q "must equal .ADMIN_SUB" "$R" && grep -q "email_verified" "$R" && grep -q "maps to the same pending subject" "$R" && grep -q "^## 7. RESEND takes the address, not the subject" "$K" && grep -q "InvalidParameterException" "$K" && ! grep -q "refused with .UserNotFoundException" "$K" && grep -q "live check was incomplete" "$K" && grep -q "Username. = the sign-in address" "$K"'
yes_ "section 5 no longer lists the backend resend fix as outstanding" '! grep -q "resend. must be changed" "$ROOT/docs/hosted-account-lifecycle-contract.md"'
yes_ "the contract keeps the original live Q4 failure, the lookup guard and the recorded lifecycle results with the teardown; the runbook describes the new Q4 behaviour" 'K="$ROOT/docs/hosted-account-lifecycle-contract.md"; R="$ROOT/docs/hosted-demo-runbook.md"; grep -q "^## 8. Duplicate login-email requests" "$K" && grep -q "Q4 FAIL AdminUpdateUserAttributes accepted ANOTHER ACCOUNT" "$K" && grep -q "ADDRESS_IN_USE" "$K" && grep -q "implemented AFTER live run" "$K" && grep -q "continues \*\*only\*\* on .UserNotFoundException" "$K" && grep -q "^## 9. Recorded results of the live lifecycle run" "$K" && grep -q "^\*\*Teardown.\*\*" "$K" && grep -q "VERIFY_RAW_DUPLICATE_UPDATE=1" "$R" && grep -q "VERIFY_RAW_DUPLICATE_UPDATE" "$ROOT/ops/hosted-demo/verify-checks.sh"'
yes_ "the scripts point an operator at that recovery section" 'grep -q "Initial Administrator invitation: recovery" "$OPS/20-cognito.sh" && grep -q "Initial Administrator invitation: recovery" "$OPS/25-accounts.sh"'
yes_ "the invitations opt-in is documented as REQUIRING ADMIN_EMAIL, and the legacy flow as unchanged when off" 'grep -q "ADMIN_EMAIL. is required" "$ROOT/docs/hosted-demo-runbook.md" && grep -q "required.* whenever" "$ROOT/docs/hosted-account-lifecycle-contract.md"'
echo; echo "account-lifecycle wiring offline tests: $PASSES passed, $FAILS failed"
[ "$FAILS" -eq 0 ]
