#!/usr/bin/env bash
# OFFLINE proof, with the stand-in `aws` (tests/fake-aws.sh: it records every call and makes none), of the OPT-IN Employee-invitation wiring of the hosted demo
# (docs/hosted-demo-runbook.md section 24): default behavior unchanged; the opt-in refused when malformed; an email-sign-in pool with the right settings; the exact IAM scope;
# the configuration handoff to the backend; the operator-only bootstrap kept; and teardown after partial failures. Nothing here contacts AWS or sends email.
# Run from Git Bash:  bash ops/hosted-demo/tests/test-invitations-offline.sh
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
st() { sed -n "s/^$1=//p" "$RD/state.env" | tail -1; }
pyjson() { python -c "import json,sys; json.load(open(sys.argv[1]))" "$(cygpath -m "$1" 2>/dev/null || echo "$1")"; }

echo "=== A. the default is unchanged: no invitations, no email pool, no Cognito rights, no hop-limit change"
new_env a; launch ok; ARD="$RD"; ARID="$RID"; ALOG="$LOG"; ARUNS="$RUNS"; AFDIR="$FDIR"
yes_ "default launch: nothing recorded about invitations, run.env says INVITATIONS=no" '[ "$RC" -eq 0 ] && ! grep -q "INVITATION" "$ARD/state.env" && grep -q "^INVITATIONS=no$" "$ARD/run.env" && ! grep -q "INVITATION_VALIDITY" "$ARD/run.env"'
yes_ "default launch: no Cognito right in any IAM call, and the IMDS hop limit stays the default" '! grep "iam put-role-policy" "$ALOG" | grep -qi cognito && ! grep -q "HttpPutResponseHopLimit" "$ALOG" && [ "$(grep -c "iam put-role-policy" "$ALOG")" = 1 ]'
run ok "" "$OPS/20-cognito.sh" "$ARID"
yes_ "default pool: unchanged (usernames, admin_only recovery, one-day password, user demo-admin), and no second IAM policy" '[ "$RC" -eq 0 ] && P="$(grep "cognito-idp create-user-pool --pool-name" "$ALOG")" && printf "%s" "$P" | grep -q "\"Name\":\"admin_only\"" && ! printf "%s" "$P" | grep -q -- "--username-attributes" && ! printf "%s" "$P" | grep -q "verified_email" && printf "%s" "$P" | grep -q "TemporaryPasswordValidityDays\":1}" && [ "$(grep -c "iam put-role-policy" "$ALOG")" = 1 ] && grep -q "admin-create-user.*--username demo-admin --message-action SUPPRESS" "$ALOG" && ! grep -q "ROLE_INVITATIONS_PUT" "$ARD/state.env"'
: > "$ALOG"; run ok "" "$OPS/25-accounts.sh" "$ARID"
yes_ "default accounts: still the Officer and the Employee users (the demo's link-by-subject path is untouched)" '[ "$RC" -eq 0 ] && [ "$(grep -c "cognito-idp admin-create-user" "$ALOG")" = 2 ] && grep -q "^COGNITO_EMPLOYEE_USER=demo-employee$" "$ARD/state.env"'
yes_ "the default stack gets no invitation setting from the host stage" 'FN="$(awk "/^invitation_kv\(\)/{f=1} f{print} f&&/^}/{exit}" "$OPS/host-stages.sh")"; [ -n "$FN" ]; out="$(INVITATIONS=no; COGNITO_ISSUER=https://cognito-idp.ap-southeast-1.amazonaws.com/$POOL; REGION=ap-southeast-1; eval "$FN"; invitation_kv)"; [ -z "$out" ]'

echo "=== B. the opt-in is explicit and validated BEFORE any AWS call"
refuse() { local label="$1"; shift; new_env "b$RANDOM"; OUT="$(E $LAUNCH_ENV "$@" FAKE_SCENARIO=ok bash "$OPS/10-launch.sh" 2>&1)"; RC=$?
  yes_ "$label: refused, exit non-zero, the AWS stand-in never called" '[ "$RC" -ne 0 ] && [ ! -s "$LOG" ]'; }
refuse "EMPLOYEE_INVITATIONS=maybe" EMPLOYEE_INVITATIONS=maybe
refuse "a validity of 0 days" EMPLOYEE_INVITATIONS=yes INVITATION_VALIDITY_DAYS=0
refuse "a validity of 8 days" EMPLOYEE_INVITATIONS=yes INVITATION_VALIDITY_DAYS=8
refuse "a validity that is not a number" EMPLOYEE_INVITATIONS=yes INVITATION_VALIDITY_DAYS=p7d
refuse "a validity without the opt-in" INVITATION_VALIDITY_DAYS=3

echo "=== C. opt-in launch: IMDSv2 with hop limit 2, the host policy unchanged, state and run.env carry the choice"
new_env c; launch ok "EMPLOYEE_INVITATIONS=yes INVITATION_VALIDITY_DAYS=3"; CRD="$RD"; CRID="$RID"; CLOG="$LOG"; CRUNS="$RUNS"; CFDIR="$FDIR"
yes_ "the instance requires IMDSv2 and the hop limit is 2 (the backend runs in a container)" '[ "$RC" -eq 0 ] && grep "run-instances" "$CLOG" | grep -q "HttpTokens=required,HttpEndpoint=enabled,HttpPutResponseHopLimit=2"'
yes_ "the launch-time host policy is unchanged: S3 only, no Cognito (the pool does not exist yet), and still the only policy put at launch" '! grep -qi cognito "$CRD/inline.json" && grep -q "s3:GetObject" "$CRD/inline.json" && [ "$(grep -c "iam put-role-policy" "$CLOG")" = 1 ] && pyjson "$CRD/inline.json"'
yes_ "state and run.env record the opt-in and the validity" 'grep -q "^INVITATIONS_USED=yes$" "$CRD/state.env" && grep -q "^INVITATION_VALIDITY_DAYS_USED=3$" "$CRD/state.env" && grep -q "^INVITATIONS=yes$" "$CRD/run.env" && grep -q "^INVITATION_VALIDITY_DAYS=3$" "$CRD/run.env"'
new_env c2; launch ok "EMPLOYEE_INVITATIONS=yes EXPLANATIONS=bedrock-mantle"; C2RD="$RD"
yes_ "with Bedrock too: both coexist, the Bedrock statement stays in the original policy, the validity defaults to 1 day" '[ "$RC" -eq 0 ] && grep -q "bedrock-mantle:CreateInference" "$C2RD/inline.json" && grep -q "s3:GetObject" "$C2RD/inline.json" && grep -q "^INVITATION_VALIDITY_DAYS=1$" "$C2RD/run.env" && grep -q "^EXPLANATIONS=bedrock-mantle$" "$C2RD/run.env"'

echo "=== D. the email-sign-in pool, and the exact IAM grant once it exists"
RD="$CRD"; RUNS="$CRUNS"; LOG="$CLOG"; FDIR="$CFDIR"; RID="$CRID"; : > "$LOG"
run ok "" "$OPS/20-cognito.sh" "$RID"
[ "$RC" -eq 0 ] && ok "20-cognito.sh completes in invitations mode" || { bad "20-cognito.sh exit $RC"; printf '%s\n' "$OUT" | tail -5; }
P="$(grep "cognito-idp create-user-pool --pool-name" "$LOG")"
yes_ "email is the sign-in name and is auto-verified" 'printf "%s" "$P" | grep -q -- "--username-attributes email" && printf "%s" "$P" | grep -q -- "--auto-verified-attributes email"'
yes_ "only the admin may create users (no public self-signup)" 'printf "%s" "$P" | grep -q "\"AllowAdminCreateUserOnly\":true"'
yes_ "recovery is by the verified email only (not admin_only, not phone)" 'printf "%s" "$P" | grep -q "\"RecoveryMechanisms\":\[{\"Priority\":1,\"Name\":\"verified_email\"}\]" && ! printf "%s" "$P" | grep -qE "admin_only|verified_phone"'
yes_ "the temporary-password validity is 3 days: the same number as the app's invitation expiry in run.env (P3D at the host)" 'printf "%s" "$P" | grep -q "TemporaryPasswordValidityDays\":3}" && [ "$(sed -n "s/^INVITATION_VALIDITY_DAYS=//p" "$RD/run.env")" = 3 ]'
yes_ "the invitation email points to the demo site and keeps the two required placeholders" 'printf "%s" "$P" | grep -q "https://$HOSTN/ " && printf "%s" "$P" | grep -q "{username}" && printf "%s" "$P" | grep -q "{####}" && printf "%s" "$P" | grep -q "3 day(s)"'
yes_ "Cognito default email sending; Essentials, MFA off unchanged" 'printf "%s" "$P" | grep -q "EmailSendingAccount=COGNITO_DEFAULT" && printf "%s" "$P" | grep -q ESSENTIALS && printf "%s" "$P" | grep -q -- "--mfa-configuration OFF"'
PUT="$(grep "iam put-role-policy" "$LOG")"
yes_ "exactly one IAM write, AFTER the pool exists, to a SECOND policy (the S3 and Bedrock policy is not overwritten)" '[ "$(printf "%s\n" "$PUT" | grep -c .)" = 1 ] && printf "%s" "$PUT" | grep -q -- "--policy-name hrp-demo-$RID-invitations" && [ "$(line_of "iam put-role-policy")" -gt "$(line_of "cognito-idp create-user-pool --pool-name")" ] && ! printf "%s" "$PUT" | grep -q -- "-inline"'
policy_exact() { python -c '
import json,sys
d=json.load(open(sys.argv[1])); s=d["Statement"]
assert len(s)==1 and s[0]["Effect"]=="Allow" and set(s[0].keys())=={"Effect","Action","Resource"}
assert sorted(s[0]["Action"])==sorted("cognito-idp:"+a for a in ["AdminCreateUser","AdminGetUser","AdminDeleteUser","AdminDisableUser","AdminEnableUser","AdminResetUserPassword","AdminUpdateUserAttributes","AdminUserGlobalSignOut"])
assert s[0]["Resource"]==sys.argv[2]
' "$(cygpath -m "$1" 2>/dev/null || echo "$1")" "$2" 2>/dev/null; }
yes_ "the policy is valid JSON with ONE statement: exactly the eight lifecycle actions on this pool's exact ARN" 'policy_exact "$RD/invitations.json" "arn:aws:cognito-idp:ap-southeast-1:$ACCT:userpool/$POOL"'
yes_ "the exactness check itself bites: a wildcard resource, a fourth action, or another pool's ARN is rejected" 'cp "$RD/invitations.json" "$TMP/bad1.json"; sed -i "s#userpool/$POOL#userpool/*#" "$TMP/bad1.json"; cp "$RD/invitations.json" "$TMP/bad2.json"; sed -i "s#\"cognito-idp:AdminGetUser\"#\"cognito-idp:AdminGetUser\",\"cognito-idp:AdminSetUserPassword\"#" "$TMP/bad2.json"; grep -v "AdminEnableUser" "$TMP/bad2.json" >/dev/null; python -c "import json,sys;d=json.load(open(sys.argv[1]));d[\"Statement\"][0][\"Action\"].remove(\"cognito-idp:AdminEnableUser\");json.dump(d,open(sys.argv[2],\"w\"))" "$(cygpath -m "$RD/invitations.json" 2>/dev/null || echo "$RD/invitations.json")" "$(cygpath -m "$TMP/bad3.json" 2>/dev/null || echo "$TMP/bad3.json")"; ! policy_exact "$TMP/bad1.json" "arn:aws:cognito-idp:ap-southeast-1:$ACCT:userpool/$POOL" && ! policy_exact "$TMP/bad2.json" "arn:aws:cognito-idp:ap-southeast-1:$ACCT:userpool/$POOL" && ! policy_exact "$TMP/bad3.json" "arn:aws:cognito-idp:ap-southeast-1:$ACCT:userpool/$POOL" && ! policy_exact "$RD/invitations.json" "arn:aws:cognito-idp:ap-southeast-1:$ACCT:userpool/ap-southeast-1_Other"'
yes_ "no wildcard anywhere in the grant, exactly eight Cognito actions, and none of the self-service or password-setting ones" '! grep -q "[*]" "$RD/invitations.json" && [ "$(grep -o "cognito-idp:Admin[A-Za-z]*" "$RD/invitations.json" | wc -l)" = 8 ] && ! grep -qE "SetUserPassword|VerifyUserAttribute|ConfirmSignUp|UpdateUserPool|CreateUserPool|DeleteUserPool|ListUsers" "$RD/invitations.json"'
yes_ "the grant is recorded in state for the record" 'grep -q "^ROLE_INVITATIONS_PUT=hrp-demo-$RID-invitations$" "$RD/state.env"'
yes_ "the bootstrap Admin is operator-made: email username, verified email attribute, invitation suppressed, permanent password" 'grep "cognito-idp admin-create-user" "$LOG" | head -1 | grep -q -- "--username demo-admin@example.invalid --user-attributes Name=email,Value=demo-admin@example.invalid Name=email_verified,Value=true --message-action SUPPRESS" && grep -q "admin-set-user-password" "$LOG" && grep -q "^COGNITO_USER_NAME=demo-admin@example.invalid$" "$RD/state.env"'
QF="--query User.Attributes[?Name=='sub'].Value"
yes_ "the Admin's subject is read from AdminCreateUser's own response (a --query on the create call), never from a follow-up call by email" 'grep "cognito-idp admin-create-user" "$LOG" | head -1 | grep -qF -- "$QF" && ! grep -q "cognito-idp admin-get-user" "$LOG"'
yes_ "no follow-up admin call passes the email where the stable identifier is expected (set-password carries the sub in its JSON, and the stand-in refused it otherwise)" '! grep -E "cognito-idp admin-(get|delete|set|update|disable|enable|reset)[a-z-]* .*--username [^ ]*@" "$LOG" && [ "$RC" -eq 0 ]'
yes_ "the subject is recorded in state for cleanup, but never printed by the script" 'grep -q "^COGNITO_USER_SUB=aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee$" "$RD/state.env" && grep -q "^COGNITO_USER_NAME=demo-admin@example.invalid$" "$RD/state.env" && ! printf "%s" "$OUT" | grep -q "aaaaaaaa-bbbb"'
yes_ "the subject still reaches the host the same way (ADMIN_SUB in the private cognito.env): the first-Admin operator command is unchanged" 'grep -q "^ADMIN_SUB=aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee$" "$RD/private/cognito.env" && grep -q "APP_HOSTED_OPERATOR_COMMAND=provision-admin" "$OPS/host-stages.sh" && grep -q "APP_HOSTED_OPERATOR_SUBJECT=\$ADMIN_SUB" "$OPS/host-stages.sh"'
yes_ "the client secret and the admin password never appear in the output or in any call" '! printf "%s" "$OUT" | grep -q "CLIENTSECRET0123" && ! grep -q "CLIENTSECRET0123" "$LOG" && ! grep -qF "$(cat "$RD/private/admin-password.txt")" "$LOG"'
: > "$LOG"; run ok "" "$OPS/25-accounts.sh" "$RID"
yes_ "accounts: only the Officer is made by the script (email username, permanent password); NO Employee user: the app creates it through its invitation" '[ "$RC" -eq 0 ] && [ "$(grep -c "cognito-idp admin-create-user" "$LOG")" = 1 ] && grep "admin-create-user" "$LOG" | grep -q -- "--username demo-officer@example.invalid --user-attributes Name=email,Value=demo-officer@example.invalid Name=email_verified,Value=true --message-action SUPPRESS" && ! grep -q "demo-employee" "$LOG" && ! grep -q "COGNITO_EMPLOYEE_USER" "$RD/state.env" && [ ! -e "$RD/private/employee-sub.txt" ] && grep -q "^OFFICER_SUB=bbbbbbbb-bbbb-cccc-dddd-eeeeeeeeeeee$" "$RD/private/officer.env"'
yes_ "accounts: the Officer's subject comes from the create response; set-password and cleanup use it, never the email; no admin-get-user at all" 'grep "cognito-idp admin-create-user" "$LOG" | grep -q -- "--query User.Attributes" && ! grep -q "cognito-idp admin-get-user" "$LOG" && grep -q "^COGNITO_OFFICER_USER=demo-officer@example.invalid$" "$RD/state.env" && grep -q "^COGNITO_OFFICER_USER_SUB=bbbbbbbb-bbbb-cccc-dddd-eeeeeeeeeeee$" "$RD/state.env" && ! printf "%s" "$OUT" | grep -q "bbbbbbbb-bbbb"'
yes_ "accounts: the Officer's browser sign-in name stays the email, and the subject file for link-officer is unchanged" 'grep -q "^OFFICER_SUB=bbbbbbbb-bbbb-cccc-dddd-eeeeeeeeeeee$" "$RD/private/officer.env" && grep -q "Name=email,Value=demo-officer@example.invalid" "$LOG"'
yes_ "accounts: the Officer link-by-subject path (link-officer stage, secrets/officer.env) is untouched" '! grep -q "officer.env" "$LOG" && grep -q "link-officer" "$OPS/40-stages.sh"'
yes_ "accounts: a second run is refused" 'run ok "" "$OPS/25-accounts.sh" "$RID"; [ "$RC" -ne 0 ]'

echo "--- the stand-in itself rejects what the wiring must never do"
mkdir -p "$TMP/g"; GT() { env FAKE_LOG="$TMP/g.log" FAKE_DIR="$TMP/g" PATH="$BIN:$PATH" aws "$@"; }; rm -f "$TMP/g/email_pool"
printf '{"UserPoolId":"p","Username":"%s","Password":"x","Permanent":true}' "x@example.invalid" > "$TMP/g/bad.json"; printf '{"UserPoolId":"p","Username":"%s","Password":"x","Permanent":true}' "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee" > "$TMP/g/good.json"
yes_ "in a username pool the stand-in still accepts a user name (the default flow)" 'GT cognito-idp admin-get-user --user-pool-id p --username demo-admin >/dev/null && GT cognito-idp admin-delete-user --user-pool-id p --username demo-admin >/dev/null'
: > "$TMP/g/email_pool"
yes_ "in an email pool it rejects the email for get, delete and set-password, and accepts the sub for each" '! GT cognito-idp admin-get-user --user-pool-id p --username x@example.invalid >/dev/null 2>&1 && ! GT cognito-idp admin-delete-user --user-pool-id p --username x@example.invalid >/dev/null 2>&1 && ! GT cognito-idp admin-set-user-password --cli-input-json "file://$TMP/g/bad.json" >/dev/null 2>&1 && GT cognito-idp admin-get-user --user-pool-id p --username aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee >/dev/null && GT cognito-idp admin-delete-user --user-pool-id p --username aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee >/dev/null && GT cognito-idp admin-set-user-password --cli-input-json "file://$TMP/g/good.json" >/dev/null'
yes_ "it rejects deleting a pool while a domain is attached, and allows it after the domain is deleted" 'GT cognito-idp create-user-pool-domain --user-pool-id p --domain hrpdemo-x >/dev/null && ! GT cognito-idp delete-user-pool --user-pool-id p >/dev/null 2>&1 && [ "$(GT cognito-idp describe-user-pool --user-pool-id p --query UserPool.Domain --output text)" = hrpdemo-x ] && GT cognito-idp delete-user-pool-domain --user-pool-id p --domain hrpdemo-x >/dev/null && GT cognito-idp delete-user-pool --user-pool-id p >/dev/null'
new_env bs; launch ok "EMPLOYEE_INVITATIONS=yes"; BSRD="$RD"; BSID="$RID"; BSLOG="$LOG"
run ok "FAKE_BAD_SUB=1" "$OPS/20-cognito.sh" "$BSID"
yes_ "a create response with no valid subject stops the script before any password is set or anything is uploaded" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "returned no valid subject" && ! grep -q "admin-set-user-password" "$BSLOG" && ! grep -q "secrets/cognito.env" "$BSLOG" && ! grep -q "COGNITO_USER_SUB" "$BSRD/state.env"'

RD="$CRD"; RUNS="$CRUNS"; LOG="$CLOG"; FDIR="$CFDIR"; RID="$CRID"      # back to the main opt-in run
echo "=== E. configuration handoff to the hosted backend"
FN="$(awk '/^invitation_kv\(\)/{f=1} f{print} f&&/^}/{exit}' "$OPS/host-stages.sh")"
KV="$(INVITATIONS=yes; INVITATION_VALIDITY_DAYS=3; COGNITO_ISSUER="https://cognito-idp.ap-southeast-1.amazonaws.com/$POOL"; REGION=ap-southeast-1; eval "$FN"; invitation_kv)"
yes_ "the host stage writes exactly the four settings, from the run's own pool, region and validity" '[ "$KV" = "$(printf "%s\n" APP_HOSTED_INVITATIONS_ENABLED=true "APP_HOSTED_INVITATIONS_USER_POOL_ID=$POOL" APP_HOSTED_INVITATIONS_REGION=ap-southeast-1 APP_HOSTED_INVITATIONS_VALIDITY=P3D)" ]'
yes_ "every name written is one the Compose file passes to the backend (so none is silently dropped)" 'for n in $(printf "%s\n" "$KV" | cut -d= -f1); do grep -q "^      $n: " "$ROOT/docker-compose.hosted.yml" || exit 1; done'
yes_ "the pool in the settings is the pool behind the issuer (a different issuer path, region or validity makes the stage refuse)" '! ( INVITATIONS=yes; INVITATION_VALIDITY_DAYS=3; COGNITO_ISSUER="https://cognito-idp.eu-west-1.amazonaws.com/$POOL"; REGION=ap-southeast-1; eval "$FN"; invitation_kv >/dev/null ) && ! ( INVITATIONS=yes; INVITATION_VALIDITY_DAYS=9; COGNITO_ISSUER="https://cognito-idp.ap-southeast-1.amazonaws.com/$POOL"; REGION=ap-southeast-1; eval "$FN"; invitation_kv >/dev/null )'
yes_ "provision refuses (fail) rather than start with malformed invitation settings, and writes them into stack.env only" 'grep -q "the invitation settings are invalid" "$OPS/host-stages.sh" && grep -c "invite_kv" "$OPS/host-stages.sh" | grep -qE "^[3-9]$"'
yes_ "the run.env the host reads carries the choice and no credential" '! grep -qiE "secret|password|token" "$RD/run.env" && grep -q "^INVITATIONS=yes$" "$RD/run.env"'
yes_ "the app side: the Compose defaults keep the feature off, and the example env documents the same four names" 'grep -q "APP_HOSTED_INVITATIONS_ENABLED:-false" "$ROOT/docker-compose.hosted.yml" && [ "$(grep -c "^APP_HOSTED_INVITATIONS_" "$ROOT/.env.hosted.example")" = 4 ]'

echo "=== F. teardown removes the invitation policy and the pool, including after a partial launch"
: > "$LOG"; run ok "" "$OPS/90-teardown.sh" "$RID" --yes
yes_ "full run: teardown completes, deletes the invitation policy BEFORE the role, the pool, and both users" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "teardown complete" && a=$(line_of "iam delete-role-policy --role-name hrp-demo-$RID-host --policy-name hrp-demo-$RID-invitations") && b=$(line_of "iam delete-role --role-name") && [ "$a" -lt "$b" ] && grep -q "delete-user-pool --user-pool-id $POOL" "$LOG" && grep -q "admin-delete-user.*--username aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee" "$LOG" && grep -q "admin-delete-user.*--username bbbbbbbb-bbbb-cccc-dddd-eeeeeeeeeeee" "$LOG" && ! grep "admin-delete-user" "$LOG" | grep -q "@"'
yes_ "the original inline policy is removed too (both policies, both by name)" 'grep -q "iam delete-role-policy --role-name hrp-demo-$RID-host --policy-name hrp-demo-$RID-inline" "$LOG"'
run ok "" "$OPS/95-verify-gone.sh" "$RID"
yes_ "95-verify-gone.sh passes after teardown" '[ "$RC" -eq 0 ] && ! printf "%s" "$OUT" | grep -q "^FAIL"'

echo "--- partial launch 1: the pool was created but the grant failed"
new_env f1; launch ok "EMPLOYEE_INVITATIONS=yes"; F1RD="$RD"; F1ID="$RID"; F1LOG="$LOG"
run ok "FAKE_FAIL_CALL=put-role-policy" "$OPS/20-cognito.sh" "$F1ID"
yes_ "20-cognito.sh stops, says what to do, and left the pool recorded but no grant recorded" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "STOPPED" && printf "%s" "$OUT" | grep -q "90-teardown.sh $F1ID" && grep -q "^COGNITO_POOL_ID=$POOL$" "$F1RD/state.env" && ! grep -q "ROLE_INVITATIONS_PUT" "$F1RD/state.env"'
yes_ "nothing past the failed grant ran (no app client, no user, nothing uploaded)" '! grep -q "create-user-pool-client" "$F1LOG" && ! grep -q "cognito-idp admin-create-user" "$F1LOG" && ! grep -q "secrets/cognito.env" "$F1LOG"'
: > "$LOG"; run ok "" "$OPS/90-teardown.sh" "$F1ID" --yes
yes_ "teardown after it: exit 0, deletes the pool and the (never-created) policy by its derived name; NoSuchEntity counts as gone" '[ "$RC" -eq 0 ] && grep -q "delete-user-pool --user-pool-id $POOL" "$F1LOG" && grep -q "iam delete-role-policy --role-name hrp-demo-$F1ID-host --policy-name hrp-demo-$F1ID-invitations" "$F1LOG"'

echo "--- partial launch 2: the pool id was never recorded (state lost it); the grant exists"
new_env f2; launch ok "EMPLOYEE_INVITATIONS=yes"; F2RD="$RD"; F2ID="$RID"; F2LOG="$LOG"
run ok "" "$OPS/20-cognito.sh" "$F2ID"
sed -i '/^COGNITO_POOL_ID=/d;/^ROLE_INVITATIONS_PUT=/d' "$F2RD/state.env"; : > "$LOG"
run ok "" "$OPS/90-teardown.sh" "$F2ID" --yes
yes_ "teardown still removes the invitation policy from derived names alone, and looks the pool up by its run name" '[ "$RC" -eq 0 ] && grep -q "iam delete-role-policy --role-name hrp-demo-$F2ID-host --policy-name hrp-demo-$F2ID-invitations" "$F2LOG" && grep -q "list-user-pools" "$F2LOG"'

echo "--- partial launch 3: the policy is already gone"
new_env f3; launch ok "EMPLOYEE_INVITATIONS=yes"; F3ID="$RID"; F3LOG="$LOG"
run ok "FAKE_GONE_CALL=delete-role-policy" "$OPS/90-teardown.sh" "$F3ID" --yes
yes_ "a missing policy is reported as gone, not as a failure, and the role is still deleted" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "gone  delete invitation policy" && grep -q "iam delete-role --role-name" "$F3LOG"'

echo "--- a default run's teardown also tries the derived invitation policy and is happy when it is absent"
new_env f4; launch ok; F4ID="$RID"; F4LOG="$LOG"
run ok "FAKE_GONE_CALL=delete-role-policy" "$OPS/90-teardown.sh" "$F4ID" --yes
yes_ "default run: teardown exits 0" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "teardown complete"'

echo "--- partial launch 4: the pool and its domain exist, the domain prefix was never written down"
new_env f5; launch ok "EMPLOYEE_INVITATIONS=yes"; F5RD="$RD"; F5ID="$RID"; F5LOG="$LOG"; F5FDIR="$FDIR"
run ok "" "$OPS/20-cognito.sh" "$F5ID"
sed -i '/^COGNITO_DOMAIN_PREFIX=/d' "$F5RD/state.env"; DOMAIN="$(cat "$F5FDIR/pool_domain")"; : > "$F5LOG"
yes_ "set up: the domain is attached in the stand-in, the prefix is not in state, the pool is" '[ -n "$DOMAIN" ] && ! grep -q "^COGNITO_DOMAIN_PREFIX=" "$F5RD/state.env" && grep -q "^COGNITO_POOL_ID=$POOL$" "$F5RD/state.env"'
run ok "" "$OPS/90-teardown.sh" "$F5ID" --yes
yes_ "teardown asks Cognito which domain the pool has, deletes THAT domain, and only then the pool (the stand-in refuses a pool delete while a domain remains)" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "teardown complete" && a=$(line_of "describe-user-pool --user-pool-id $POOL --query UserPool.Domain") && b=$(line_of "delete-user-pool-domain --user-pool-id $POOL --domain $DOMAIN") && c=$(line_of "delete-user-pool --user-pool-id $POOL") && [ "$a" -lt "$b" ] && [ "$b" -lt "$c" ] && [ ! -s "$F5FDIR/pool_domain" ]'
yes_ "the discovery is reported (so the owner can see what was found), and nothing was left behind" 'printf "%s" "$OUT" | grep -q "the domain prefix was not recorded; found $DOMAIN" && ! printf "%s" "$OUT" | grep -q "^FAIL"'
run ok "" "$OPS/90-teardown.sh" "$F5ID" --yes
yes_ "a second teardown also exits 0 (the domain and pool are already gone)" '[ "$RC" -eq 0 ]'
echo "--- partial launch 5: a domain that is not a plain prefix is never passed to a delete, and the pool is kept"
new_env f6; launch ok "EMPLOYEE_INVITATIONS=yes"; F6RD="$RD"; F6ID="$RID"; F6LOG="$LOG"; F6FDIR="$FDIR"
run ok "" "$OPS/20-cognito.sh" "$F6ID"; sed -i '/^COGNITO_DOMAIN_PREFIX=/d' "$F6RD/state.env"; echo 'bad.domain;x' > "$F6FDIR/pool_domain"; : > "$F6LOG"
run ok "" "$OPS/90-teardown.sh" "$F6ID" --yes
yes_ "teardown fails loudly, issues no domain delete and no pool delete, and still tears the rest down" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "^FAIL  the pool has a domain that is not a plain prefix" && ! grep -q "delete-user-pool-domain" "$F6LOG" && ! grep -q "delete-user-pool --user-pool-id" "$F6LOG" && printf "%s" "$OUT" | grep -q "skip  user pool" && grep -q "terminate-instances" "$F6LOG"'
echo "--- a default (username-pool) run is unchanged: the recorded prefix is deleted without asking Cognito"
new_env f7; launch ok; F7RD="$RD"; F7ID="$RID"; F7LOG="$LOG"; run ok "" "$OPS/20-cognito.sh" "$F7ID"; : > "$F7LOG"
run ok "" "$OPS/90-teardown.sh" "$F7ID" --yes
yes_ "default run: the recorded domain is deleted before the pool, no describe-user-pool lookup, the user is deleted by its name" '[ "$RC" -eq 0 ] && ! grep -q "describe-user-pool --user-pool-id $POOL --query UserPool.Domain" "$F7LOG" && a=$(line_of "delete-user-pool-domain") && b=$(line_of "delete-user-pool --user-pool-id") && [ "$a" -lt "$b" ] && grep -q "admin-delete-user.*--username demo-admin$" "$F7LOG"'

echo "=== G. static checks"
yes_ "the only script that puts the invitation policy is 20-cognito.sh (the launch never grants Cognito rights)" '[ "$(grep -l "INVITE_POLICY_NAME" "$OPS"/*.sh | xargs -n1 basename | sort | tr "\n" " ")" = "20-cognito.sh 90-teardown.sh lib.sh " ] && ! grep -q "put-role-policy.*INVITE_POLICY_NAME" "$OPS/10-launch.sh"'
yes_ "no script creates a public sign-up client or enables self-signup" '! grep -qiE "allow-admin-create-user-only false|AllowAdminCreateUserOnly\":false|sign-up|signup" "$OPS/20-cognito.sh"'
yes_ "the demo pool in invitations mode is not used to link the Employee by subject (no employee-sub file is written in that mode)" '! sed -n "/^if \[ \"\\\$INV\" = yes \]; then/,/^fi/p" "$OPS/25-accounts.sh" | grep -q "employee-sub"'

echo; echo "invitation wiring offline tests: $PASSES passed, $FAILS failed"
[ "$FAILS" -eq 0 ]
