#!/usr/bin/env bash
# OFFLINE proof, with the stand-in `aws` (tests/fake-aws.sh: it records every call and makes none), of the Cognito-only preview (preview-cognito.sh and preview-cognito-teardown.sh):
# it touches nothing but Cognito (no EC2, RDS, S3, IAM or SSM), uses the committed branding and stops on a fallback to AWS defaults, never prints or passes on a command line the
# temporary password, and its teardown removes everything, also after a stopped creation. No AWS call, no email. The live run is the owner's (runbook section 24).
# Usage: bash ops/hosted-demo/tests/test-preview-offline.sh
set -uo pipefail
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL="*"
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"; OPS="$HERE/.."; B="$OPS/branding"
PASSES=0; FAILS=0
ok()  { PASSES=$((PASSES+1)); echo "PASS $*"; }
bad() { FAILS=$((FAILS+1)); echo "FAIL $*"; }
yes_() { if eval "$2"; then ok "$1"; else bad "$1"; fi; }
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
BIN="$TMP/bin"; mkdir -p "$BIN"; cp "$HERE/fake-aws.sh" "$BIN/aws"; chmod +x "$BIN/aws"
EMAIL=preview.person@inbox-owner.org
new_env() { RUNS="$TMP/runs-$1"; FDIR="$TMP/fake-$1"; LOG="$TMP/calls-$1.log"; mkdir -p "$RUNS" "$FDIR"; : > "$LOG"; }
E() { env FAKE_BRANDING_CHECKS="$B/checks.tsv" HOSTED_DEMO_RUNS_DIR="$RUNS" EXPECTED_ACCOUNT_ID=123456789012 FAKE_LOG="$LOG" FAKE_DIR="$FDIR" PATH="$BIN:$PATH" "$@"; }
create()   { OUT="$(E PREVIEW_EMAIL="${PREVIEW_EMAIL_OVERRIDE-$EMAIL}" ASSUME_YES=1 "$@" bash "$OPS/preview-cognito.sh" 2>&1 </dev/null)"; RC=$?; PD="$(ls -d "$RUNS"/preview-p* 2>/dev/null | head -1)"; PID="$(basename "${PD:-none}" | sed 's/^preview-//')"; }
teardown() { OUT="$(E "$@" 2>&1 </dev/null)"; RC=$?; }
count_of() { grep -c -- "$1" "$LOG"; }
line_of()  { grep -n -m1 -- "$1" "$LOG" | cut -d: -f1; }
before()   { local a b; a="$(line_of "$1")"; b="$(line_of "$2")"; [ -n "$a" ] && [ -n "$b" ] && [ "$a" -lt "$b" ]; }
no_other_service() { ! grep -qE '(^| )(ec2|rds|s3|s3api|iam|ssm|sqs|bedrock|elbv2|route53|acm)( |$)' "$LOG"; }

echo "=== A. refusals: nothing is created and no Cognito call is made"
new_env a1; PREVIEW_EMAIL_OVERRIDE="" create
yes_ "an empty PREVIEW_EMAIL is refused before any AWS call" '[ "$RC" -ne 0 ] && [ ! -s "$LOG" ]'
for bad_mail in "someone@example.com" "me@mailbox.invalid" "not-an-email" 'a"b@inbox-owner.org'; do
  new_env a2; PREVIEW_EMAIL_OVERRIDE="$bad_mail" create
  yes_ "PREVIEW_EMAIL '$bad_mail' is refused before any AWS call" '[ "$RC" -ne 0 ] && [ ! -s "$LOG" ]'
done
new_env a3; OUT="$(E FAKE_ACCOUNT=999999999999 PREVIEW_EMAIL=$EMAIL ASSUME_YES=1 bash "$OPS/preview-cognito.sh" 2>&1 </dev/null)"; RC=$?
yes_ "credentials for another account stop it after the identity check, before any Cognito call" '[ "$RC" -ne 0 ] && [ "$(count_of cognito-idp)" -eq 0 ] && [[ "$OUT" == *EXPECTED_ACCOUNT_ID* ]]'
new_env a4; OUT="$(E PREVIEW_EMAIL=$EMAIL bash "$OPS/preview-cognito.sh" 2>&1 </dev/null)"; RC=$?
yes_ "without the confirmation nothing is created" '[ "$RC" -ne 0 ] && [ "$(count_of create-user-pool)" -eq 0 ]'

echo "=== B. a full creation"
new_env b; create
yes_ "it succeeds and says it is ready" '[ "$RC" -eq 0 ] && [[ "$OUT" == *"preview ready"* ]]'
yes_ "it makes Cognito calls only: no EC2, RDS, S3, IAM or SSM call at all" 'no_other_service && [ "$(count_of cognito-idp)" -gt 5 ]'
yes_ "the pool: email sign-in, admin-create-only, verified-email recovery, Essentials, one-day temporary password, one tag token" \
  'grep -q -- "--username-attributes email" "$LOG" && grep -q "AllowAdminCreateUserOnly\":true" "$LOG" && grep -q "verified_email" "$LOG" && grep -q -- "--user-pool-tier ESSENTIALS" "$LOG" && grep -q "TemporaryPasswordValidityDays\":1" "$LOG" && grep -q -- "--user-pool-tags Project=hrp-demo,RunId=$PID " "$LOG"'
yes_ "the pool is named after the preview id (so teardown can find it)" 'grep -q -- "--pool-name hrp-demo-preview-$PID " "$LOG"'
yes_ "the app client is confidential, code flow only, with a localhost callback, and its secret is never read" \
  'grep -q -- "--generate-secret" "$LOG" && grep -q -- "--allowed-o-auth-flows code" "$LOG" && grep -q -- "--callback-urls http://localhost/preview-callback" "$LOG" && grep -q -- "--query UserPoolClient.ClientId" "$LOG" && ! grep -q "ClientSecret" "$LOG" && [[ "$OUT" != *CLIENTSECRET* ]]'
yes_ "the domain uses managed login v2" 'grep -q -- "create-user-pool-domain .*--managed-login-version 2" "$LOG"'
yes_ "the committed branding is created from the repository files (never the provided-values fallback) and read back" \
  'grep -q -- "create-managed-login-branding .*--settings file://.*settings.json" "$LOG" && ! grep -q -- "--use-cognito-provided-values" "$LOG" && grep -q "describe-managed-login-branding-by-client .*--return-merged-resources" "$LOG" && [[ "$OUT" == *"branding verified"* ]]'
yes_ "order: pool, then client, then domain, then branding, then read-back, then the user" \
  'before "create-user-pool " "create-user-pool-client" && before "create-user-pool-client" "create-user-pool-domain" && before "create-user-pool-domain" "create-managed-login-branding" && before "create-managed-login-branding" "describe-managed-login-branding-by-client" && before "describe-managed-login-branding-by-client" "cognito-idp admin-create-user "'
yes_ "the user is created with the invitation suppressed, from a file (not on the command line)" \
  'grep -q "cognito-idp admin-create-user --cli-input-json file://" "$LOG" && ! grep -q -- "--temporary-password" "$LOG" && ! grep -qE "TemporaryPassword[^V]" "$LOG"'
TP="$(cat "$PD/private/temp-password.txt" 2>/dev/null)"
yes_ "the temporary password is in a private file, long enough for the pool policy, and is neither printed nor in any recorded call" \
  '[ "${#TP}" -ge 12 ] && [[ "$TP" =~ [A-Z] && "$TP" =~ [a-z] && "$TP" =~ [0-9] ]] && [[ "$OUT" != *"$TP"* ]] && ! grep -qF -- "$TP" "$LOG" && ! grep -qF -- "$TP" "$PD/state.env"'
yes_ "the user-file with the password does not stay on disk" '[ ! -e "$PD/private/create-user.json" ]'
SUBV="$(sed -n 's/^COGNITO_USER_SUB=//p' "$PD/state.env")"
yes_ "the owner email is not recorded in state.env, and the subject is kept without being printed" \
  '! grep -qF -- "$EMAIL" "$PD/state.env" && [[ "$SUBV" =~ ^[0-9a-f-]{36}$ ]] && [[ "$OUT" != *"$SUBV"* ]] && [[ "$OUT" == *"COGNITO_USER_SUB (value not shown)"* ]]'
yes_ "it records the ids teardown needs: pool, client, domain prefix, branding" \
  'grep -q "^COGNITO_POOL_ID=" "$PD/state.env" && grep -q "^COGNITO_CLIENT_ID=" "$PD/state.env" && grep -q "^COGNITO_DOMAIN_PREFIX=hrpprev-" "$PD/state.env" && grep -q "^COGNITO_BRANDING_ID=" "$PD/state.env"'
PFX="$(sed -n 's/^COGNITO_DOMAIN_PREFIX=//p' "$PD/state.env")"
yes_ "it prints the sign-in address (the hosted domain and the client), who to sign in as, and where the temporary password is" \
  '[[ "$OUT" == *"https://$PFX.auth.ap-southeast-1.amazoncognito.com/oauth2/authorize?client_id="* ]] && [[ "$OUT" == *"sign in as   : $EMAIL"* ]] && [[ "$OUT" == *"temp-password.txt"* ]]'
yes_ "it points at the teardown for this preview id" '[[ "$OUT" == *"preview-cognito-teardown.sh $PID"* ]]'

echo "=== C. a fallback to AWS's own theme stops the creation before the user exists"
new_env c; create FAKE_BRANDING_DEFAULT=1
yes_ "it stops, says the Payroll Insight branding is NOT in effect, and creates no user" '[ "$RC" -ne 0 ] && [[ "$OUT" == *"NOT in effect"* ]] && [ "$(count_of "cognito-idp admin-create-user ")" -eq 0 ]'
yes_ "what was created is named for the teardown, and recorded" '[[ "$OUT" == *"preview-cognito-teardown.sh $PID"* ]] && grep -q "^COGNITO_POOL_ID=" "$PD/state.env"'
teardown bash "$OPS/preview-cognito-teardown.sh" "$PID"
yes_ "the teardown after that stop completes" '[ "$RC" -eq 0 ] && [[ "$OUT" == *"preview teardown complete"* ]]'

echo "=== D. teardown after a full creation"
new_env d; create; teardown bash "$OPS/preview-cognito-teardown.sh" "$PID"
yes_ "it completes and says so" '[ "$RC" -eq 0 ] && [[ "$OUT" == *"preview teardown complete"* ]]'
yes_ "the pool's name is checked before anything is deleted" 'before "describe-user-pool --user-pool-id" "delete-user-pool-domain" && grep -q "describe-user-pool --user-pool-id [^ ]* --query UserPool.Name" "$LOG"'
yes_ "order: domain, then branding, client, user, and the pool last" \
  'before "delete-user-pool-domain" "delete-managed-login-branding" && before "delete-managed-login-branding" "delete-user-pool-client" && before "delete-user-pool-client" "admin-delete-user" && before "admin-delete-user" "delete-user-pool "'
yes_ "the user is deleted by subject, not by email (an email-sign-in pool refuses the email)" 'grep -qE "admin-delete-user .*--username [0-9a-f]{8}-[0-9a-f-]{27}" "$LOG" && ! grep -qF -- "$EMAIL" "$LOG"'
yes_ "teardown touches Cognito only" 'no_other_service'
yes_ "it checks that the pool, the name and the domain are gone" '[[ "$OUT" == *"PASS user pool "* ]] && [[ "$OUT" == *"PASS any user pool named hrp-demo-preview-$PID"* ]] && [[ "$OUT" == *"PASS domain hrpprev-"* ]]'
yes_ "the temporary password file and the sign-in address are deleted only at the end" '[ ! -e "$PD/private" ] && [ ! -e "$PD/preview-url.txt" ]'
teardown bash "$OPS/preview-cognito-teardown.sh" "$PID"
yes_ "a second teardown is harmless: the pool is reported already deleted, and it still completes" '[ "$RC" -eq 0 ] && [[ "$OUT" == *"already deleted"* ]] && [[ "$OUT" == *"preview teardown complete"* ]]'

echo "=== E. teardown after a stopped creation: the domain exists but its prefix was never recorded"
new_env e; create FAKE_FAIL_CALL=create-managed-login-branding
yes_ "the creation stopped at the branding, with the domain already created" '[ "$RC" -ne 0 ] && [ -s "$FDIR/pool_domain" ]'
sed -i '/^COGNITO_DOMAIN_PREFIX=/d' "$PD/state.env"
teardown bash "$OPS/preview-cognito-teardown.sh" "$PID"
yes_ "teardown asks Cognito for the attached domain and deletes it BEFORE the pool (the stand-in refuses a pool that still has one)" \
  '[ "$RC" -eq 0 ] && before "describe-user-pool " "delete-user-pool-domain" && before "delete-user-pool-domain" "delete-user-pool " && [ ! -s "$FDIR/pool_domain" ]'
yes_ "the discovered domain is verified gone at the end (not only a recorded one), and its prefix is now in state.env" \
  '[[ "$OUT" == *"PASS domain hrpprev-"* ]] && grep -q "describe-user-pool-domain" "$LOG" && grep -q "^COGNITO_DOMAIN_PREFIX=hrpprev-" "$PD/state.env"'

echo "=== F. teardown with the state file lost, and with nothing to find"
new_env f; create; rm -f "$PD/state.env"
teardown bash "$OPS/preview-cognito-teardown.sh" "$PID"
yes_ "no state.env: it falls back to the deterministic name, finds nothing in the stand-in listing, and still ends cleanly" '[ "$RC" -eq 0 ] && [[ "$OUT" == *"no state.env"* ]] && [[ "$OUT" == *"no Cognito pool"* ]]'
new_env g; teardown bash "$OPS/preview-cognito-teardown.sh" "p2601010000-abcdef"
yes_ "an id that was never created ends cleanly too" '[ "$RC" -eq 0 ] && [[ "$OUT" == *"preview teardown complete"* ]]'

echo "=== G. teardown refusals"
new_env h; teardown bash "$OPS/preview-cognito-teardown.sh" "d2601010000-abcdef"
yes_ "a launch run id is refused: it is not a preview id, and nothing is called" '[ "$RC" -ne 0 ] && [[ "$OUT" == *"bad preview id"* ]] && [ ! -s "$LOG" ]'
teardown bash "$OPS/preview-cognito-teardown.sh"
yes_ "without an id it lists candidates and stops, without any AWS call" '[ "$RC" -ne 0 ] && [[ "$OUT" == *"Give the preview id"* ]] && [ ! -s "$LOG" ]'
new_env i; create; teardown FAKE_ACCOUNT=999999999999 bash "$OPS/preview-cognito-teardown.sh" "$PID"
yes_ "credentials for another account: nothing is deleted" '[ "$RC" -ne 0 ] && [ "$(count_of delete-)" -eq 0 ]'
new_env j; create; teardown FAKE_FAIL_CALL=admin-delete-user bash "$OPS/preview-cognito-teardown.sh" "$PID"
yes_ "a failed delete is reported, the teardown is NOT complete, and the local private files are kept for the re-run" '[ "$RC" -ne 0 ] && [[ "$OUT" == *"FAIL  preview user"* ]] && [[ "$OUT" == *"NOT complete"* ]] && [ -e "$PD/private" ]'

echo "=== I. the pool id must belong to THIS preview before anything is deleted"
new_env k; create
teardown FAKE_POOL_NAME=hrp-demo-preview-p2601010000-000000 bash "$OPS/preview-cognito-teardown.sh" "$PID"
yes_ "an id from state.env that names a different pool: it stops, says so, deletes nothing, and the private files stay" \
  '[ "$RC" -ne 0 ] && [[ "$OUT" == *"is not this preview"* ]] && [[ "$OUT" == *"p2601010000-000000"* ]] && [ "$(count_of "cognito-idp delete-")" -eq 0 ] && [ "$(count_of admin-delete-user)" -eq 0 ] && [[ "$OUT" != *"preview teardown complete"* ]] && [ -e "$PD/private" ]'
teardown FAKE_POOL_NAME= bash "$OPS/preview-cognito-teardown.sh" "$PID"
yes_ "an empty name is a mismatch too" '[ "$RC" -ne 0 ] && [[ "$OUT" == *"is not this preview"* ]] && [ "$(count_of "cognito-idp delete-")" -eq 0 ]'
teardown FAKE_FAIL_CALL=UserPool.Name bash "$OPS/preview-cognito-teardown.sh" "$PID"
yes_ "when the name lookup itself fails it stops, says it could not confirm, and deletes nothing" \
  '[ "$RC" -ne 0 ] && [[ "$OUT" == *"could not confirm which pool"* ]] && [ "$(count_of "cognito-idp delete-")" -eq 0 ] && [ "$(count_of admin-delete-user)" -eq 0 ] && [ -e "$PD/private" ]'
teardown bash "$OPS/preview-cognito-teardown.sh" "$PID"
yes_ "with the right name the same preview then tears down normally (the refusals changed nothing)" '[ "$RC" -eq 0 ] && [[ "$OUT" == *"preview teardown complete"* ]] && [ "$(count_of delete-user-pool-domain)" -eq 1 ]'

echo "=== J. a domain found by discovery stays known for the verification, also across a failed attempt"
new_env l; create FAKE_FAIL_CALL=create-managed-login-branding
sed -i '/^COGNITO_DOMAIN_PREFIX=/d' "$PD/state.env"
teardown FAKE_FAIL_CALL=delete-user-pool-domain bash "$OPS/preview-cognito-teardown.sh" "$PID"
yes_ "the first attempt fails to delete the domain: not complete, the pool is not deleted, and the verification reports the domain still present" \
  '[ "$RC" -ne 0 ] && [[ "$OUT" == *"NOT complete"* ]] && [[ "$OUT" == *"FAIL domain hrpprev-"*"still present"* ]] && [ "$(count_of "delete-user-pool --user-pool-id")" -eq 0 ]'
yes_ "the discovered prefix was written to state.env before the delete, so the retry does not depend on rediscovery" 'grep -q "^COGNITO_DOMAIN_PREFIX=hrpprev-" "$PD/state.env"'
teardown bash "$OPS/preview-cognito-teardown.sh" "$PID"
yes_ "the retry completes, deleting the domain and verifying THAT domain gone" \
  '[ "$RC" -eq 0 ] && [[ "$OUT" == *"preview teardown complete"* ]] && [[ "$OUT" == *"PASS domain hrpprev-"* ]] && [ ! -s "$FDIR/pool_domain" ]'
yes_ "the retry used the recorded prefix: Cognito was asked which domain is attached only once, in the first attempt" '[ "$(count_of "UserPool.Domain")" -eq 1 ]'

echo "=== H. the runbook and the suite know about it"
yes_ "the runbook describes the Cognito-only preview, its inputs and its teardown" 'grep -q "Cognito-only preview" "$OPS/../../docs/hosted-demo-runbook.md" && grep -q "preview-cognito.sh" "$OPS/../../docs/hosted-demo-runbook.md" && grep -q "preview-cognito-teardown.sh" "$OPS/../../docs/hosted-demo-runbook.md"'
yes_ "run-all.sh runs this suite" 'grep -q "test-preview-offline.sh" "$HERE/run-all.sh"'

echo
echo "preview tests: $PASSES passed, $FAILS failed"
[ "$FAILS" -eq 0 ]
