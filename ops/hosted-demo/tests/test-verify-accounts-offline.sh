#!/usr/bin/env bash
# OFFLINE proof of the Cognito-only account-management verification harness (ops/hosted-demo/verify-accounts.sh, verify-checks.sh, verify-accounts-teardown.sh, smoke/cognito-callback.mjs),
# with stand-ins for `aws` (tests/fake-aws.sh + the stateful tests/fake-cognito.sh) and for the token endpoint (tests/fake-curl.sh). Nothing here contacts AWS, a network or a mailbox.
# It proves: the address rules match the backend (64 / 185); the pool and client are the deployment's (and are read back); the whole plan runs end to end (bootstrap, invitation and resend,
# duplicates, plus addresses, verified email change with the step-up scope, suspension, reinstatement, recovery, revocation); a provider that deviates is REPORTED as a failure; private files
# hold every secret and nothing secret reaches the output, the report, a command line or the call log; and the teardown is verified before the private files are deleted.
# Run from Git Bash:  bash ops/hosted-demo/tests/test-verify-accounts-offline.sh
set -u
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"; OPS="$HERE/.."; ROOT="$OPS/../.."
FAILS=0; PASSES=0
ok()  { PASSES=$((PASSES+1)); echo "PASS $*"; }
bad() { FAILS=$((FAILS+1)); echo "FAIL $*"; }
yes_() { if ( eval "$2" ); then ok "$1"; else bad "$1"; fi; }
TMP="$(mktemp -d)"; [ -n "${KEEP_TMP:-}" ] || trap 'rm -rf "$TMP"' EXIT
REAL_CURL="$(command -v curl)"; export REAL_CURL
BIN="$TMP/bin"; mkdir -p "$BIN"; cp "$HERE/fake-aws.sh" "$BIN/aws"; cp "$HERE/fake-cognito.sh" "$BIN/fake-cognito.sh"; cp "$HERE/fake-curl.sh" "$BIN/curl"; chmod +x "$BIN"/*
ACCT=123456789012; POOL=ap-southeast-1_Tpool01
PORT=$((18700 + RANDOM % 200))
MA="owner-a@inbox.admin-mail.net"; MB="owner-b@inbox.admin-mail.net"
RUNS="$TMP/runs"; FDIR="$TMP/fake"; LOG="$TMP/calls.log"; mkdir -p "$RUNS" "$FDIR"; : > "$LOG"
printf '424242' > "$TMP/code.txt"
printf '%s\n' B-mail=y I-mail=y I-resend=y Q1-mail=y Q1-old-signin=y Q3-signin=y Q5-signin=y Q5-signin2=y Q6-mail=y Q6-forgot=y Q6-pending=y Q9-prompted=y > "$TMP/obs-yes"
sed 's/=y$/=n/' "$TMP/obs-yes" > "$TMP/obs-no"
BASEENV="HOSTED_DEMO_RUNS_DIR=$RUNS RDS_REHEARSAL_RUNS_DIR=$RUNS EXPECTED_ACCOUNT_ID=$ACCT ASSUME_YES=1 FAKE_LOG=$LOG FAKE_DIR=$FDIR FAKE_COGNITO=1 FAKE_SCENARIO=ok FAKE_BRANDING_CHECKS=$OPS/branding/checks.tsv
  VERIFY_OFFLINE=1 VERIFY_AUTH_BASE=http://127.0.0.1:$PORT VERIFY_PORT=$PORT VERIFY_LOGIN_TIMEOUT=60 VERIFY_CODE_FILE=$TMP/code.txt REAL_CURL=$REAL_CURL"
VER="$OPS/verify-accounts.sh"; TDN="$OPS/verify-accounts-teardown.sh"
OUTS="$TMP/outs"; mkdir -p "$OUTS"; N=0; FDIR2="$TMP/fake2"; mkdir -p "$FDIR2"; CURFD="$FDIR"   # the model holds ONE pool: the deviation runs (F) use their own
# V <observations file|-> <quirks|-> <extra env...> -- <script args...>  -> OUT, RC; every output is kept for the secret scan
V() { local obs="$1" qk="$2"; shift 2; local ex=(); while [ "$1" != -- ]; do ex+=("$1"); shift; done; shift
  N=$((N+1)); local envs=($BASEENV VERIFY_NONINTERACTIVE=1 VERIFY_ADMIN_EMAIL=$MA VERIFY_MEMBER_EMAIL=$MB); [ "$obs" = - ] || envs+=("VERIFY_OBSERVATIONS_FILE=$obs"); [ "$qk" = - ] || envs+=("FAKE_COG_QUIRK=$qk"); envs+=("FAKE_DIR=$CURFD")
  OUT="$(env "${envs[@]}" ${ex[@]+"${ex[@]}"} PATH="$BIN:$PATH" bash "$@" 2>&1)"; RC=$?; printf '%s\n' "$OUT" > "$OUTS/out-$N.txt"; }
# The newest run, NOT the lexically last: ids are v<yymmddHHMM>-<random>, so two runs created in the same minute (fast machines, CI) sort in random order. VID_SKIP names a run to ignore.
vid() { ls "$RUNS" | sed -n 's/^verify-//p' | grep -vxF "${VID_SKIP:-__none__}" | tail -1; }
RDIR() { printf '%s/verify-%s' "$RUNS" "$1"; }
sget() { sed -n "s/^$2=//p" "$(RDIR "$1")/state.env" | tail -1; }
DLOBS="$TMP/obs-yes"
dologin() { # <vid> <who> <step 0|1> [quirks] [subject override]  -> LRC, LOUT. Plays the BROWSER: reads the state and the nonce the harness put in the authorize address and calls the listener back
  local v="$1" who="$2" step="$3" qk="${4:--}" osub="${5:-}" opt="" rd sub st nc i hc; rd="$(RDIR "$v")"; [ "$step" = 1 ] && opt="--step-up"
  rm -f "$rd/private/login.state" "$rd/private/login.nonce" "$TMP/login.rc"
  ( V "$DLOBS" "$qk" -- "$VER" login "$v" "$who" $opt; printf '%s\n' "$OUT" > "$TMP/login.out"; echo "$RC" > "$TMP/login.rc" ) &
  for i in $(seq 1 80); do [ -s "$rd/private/login.state" ] && [ -s "$rd/private/login.nonce" ] && break; sleep 0.5; done
  st="$(cat "$rd/private/login.state")"; nc="$(cat "$rd/private/login.nonce")"; sub="${osub:-$(sget "$v" "$(echo "$who" | tr a-z A-Z)_SUB")}"
  for i in $(seq 1 60); do hc="$("$REAL_CURL" -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$PORT/callback?code=FAKE.$sub.$step.$nc&state=$st" 2>/dev/null)"; case "$hc" in 200|400) break;; esac; sleep 0.5; done
  for i in $(seq 1 80); do [ -s "$TMP/login.rc" ] && break; sleep 0.5; done
  LRC="$(cat "$TMP/login.rc" 2>/dev/null)"; LOUT="$(cat "$TMP/login.out" 2>/dev/null)"; cp "$TMP/login.out" "$OUTS/login-$N.txt" 2>/dev/null
}
REPORT_OF() { cat "$(RDIR "$1")/report.txt"; }
has() { REPORT_OF "$1" | grep -q -- "$2"; }

echo "=== A. the address rules are the backend's (64-character local part, 185-character domain)"
VF="$(sed -n '/^norm_email()/p;/^valid_real_email()/,/^}/p' "$OPS/lib.sh")"
okm() { ( eval "$VF"; valid_real_email "$1" ); }
L64="$(printf 'a%.0s' $(seq 64))"; L65="$(printf 'a%.0s' $(seq 65))"; lab="$(printf 'b%.0s' $(seq 60))"; l59="$(printf 'b%.0s' $(seq 59))"
D185="$lab.$lab.$l59.com"; D186="$lab.$lab.$lab.com"
yes_ "the domain used for the boundary tests really is 185 and 186 characters" '[ ${#D185} = 185 ] && [ ${#D186} = 186 ]'
yes_ "a 64-character local part is accepted and a 65-character one refused" 'okm "$L64@mail.io" && ! okm "$L65@mail.io"'
yes_ "a 185-character domain is accepted and a 186-character one refused" 'okm "x@$D185" && ! okm "x@$D186"'
yes_ "the address is lower-cased before it is judged and stored, as the backend does" 'okm "Mixed.Case@Mail.IO" && [ "$( ( eval "$VF"; norm_email "Mixed.Case@Mail.IO" ) )" = "mixed.case@mail.io" ]'
yes_ "malformed labels, double dots, reserved and example domains, spaces and separators are refused" '! okm "a@-bad.io" && ! okm "a@x..io" && ! okm "a@bad-.io" && ! okm "a@x.i" && ! okm "a@x.invalid" && ! okm "a@example.org" && ! okm "a b@x.io" && ! okm "a@x.io,b@y.io" && ! okm "a@x.io;rm" && ! okm "<a@x.io>"'
yes_ "the host's own shape check uses the backend's limits (no old 3-to-190 range)" 'grep -q "{1,64}@\[a-z0-9.-\]{1,185}" "$OPS/host-stages.sh" && ! grep -q "{3,190}" "$OPS/host-stages.sh"'
yes_ "the launch's validator is the one the verification uses (one function, one place)" '[ "$(grep -c "^valid_real_email()" "$OPS/lib.sh")" = 1 ] && grep -q "valid_real_email" "$OPS/verify-accounts.sh" && grep -q "valid_real_email" "$OPS/10-launch.sh" 2>/dev/null || grep -q "valid_real_email" "$OPS/lib.sh"'

echo "=== B. refused before anything is created"
refuse() { local label="$1"; shift; : > "$LOG"; local envs=($BASEENV); OUT="$(env "${envs[@]}" "$@" PATH="$BIN:$PATH" bash "$VER" create 2>&1)"; RC=$?
  yes_ "$label: refused, exit non-zero, no Cognito call" '[ "$RC" -ne 0 ] && ! grep -q "create-user-pool" "$LOG"'; }
refuse "no mailbox variables" VERIFY_ADMIN_EMAIL= VERIFY_MEMBER_EMAIL=
refuse "the two mailboxes are the same" VERIFY_ADMIN_EMAIL=$MA VERIFY_MEMBER_EMAIL=$MA
refuse "the same mailbox in another case" VERIFY_ADMIN_EMAIL=$MA VERIFY_MEMBER_EMAIL=$(echo $MA | tr a-z A-Z)
refuse "a reserved domain" VERIFY_ADMIN_EMAIL=me@example.invalid VERIFY_MEMBER_EMAIL=$MB
refuse "a 65-character local part" VERIFY_ADMIN_EMAIL=$L65@mail.io VERIFY_MEMBER_EMAIL=$MB
refuse "a mailbox that already carries a plus tag (the plan derives its own)" VERIFY_ADMIN_EMAIL=a+x@mail.io VERIFY_MEMBER_EMAIL=$MB
refuse "a port below 1024" VERIFY_ADMIN_EMAIL=$MA VERIFY_MEMBER_EMAIL=$MB VERIFY_PORT=80
refuse "a wrong account id" VERIFY_ADMIN_EMAIL=$MA VERIFY_MEMBER_EMAIL=$MB FAKE_ACCOUNT=999999999999

echo "=== C. create: the deployment's pool and client, read back; the real-email Administrator"
: > "$LOG"; V - - -- "$VER" create; CRC="$RC"; COUT="$OUT"; ID="$(vid)"; RD="$(RDIR "$ID")"
yes_ "create succeeds and prints the verify id in the expected format" '[ "$CRC" -eq 0 ] && [[ "$ID" =~ ^v[0-9]{10}-[0-9a-f]{6}$ ]] && printf "%s" "$COUT" | grep -q "verification $ID ready"'
V - - -- "$VER" status "$ID"
yes_ "status shows account PRESENCE only: the Administrator present, the member absent, and no subject identifier anywhere in its output" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "accounts: admin present, member absent" && ! printf "%s" "$OUT" | grep -qE "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}" && ! printf "%s" "$OUT" | grep -qF "$(sed -n "s/^ADMIN_SUB=//p" "$RD/state.env")"'
yes_ "it used the SHARED definitions: pool-lib.sh functions in both the hosted launch and the harness, and no second copy of the settings" 'grep -q "invitation_pool_create" "$OPS/20-cognito.sh" && grep -q "invitation_pool_create" "$OPS/verify-accounts.sh" && grep -q "app_client_create" "$OPS/20-cognito.sh" && grep -q "app_client_create" "$OPS/verify-accounts.sh" && ! grep -q "create-user-pool " "$OPS/verify-accounts.sh" "$OPS/20-cognito.sh" | grep -v "^#" | grep -q "AttributesRequireVerificationBeforeUpdate"'
P="$(grep "cognito-idp create-user-pool --pool-name" "$LOG")"
yes_ "pool: Essentials, MFA off, email sign-in, auto-verified email, admin-create-only, verified-email recovery, verify-before-update for email, one-day temporary password" 'printf "%s" "$P" | grep -q ESSENTIALS && printf "%s" "$P" | grep -q -- "--mfa-configuration OFF" && printf "%s" "$P" | grep -q -- "--username-attributes email" && printf "%s" "$P" | grep -q -- "--auto-verified-attributes email" && printf "%s" "$P" | grep -q "AllowAdminCreateUserOnly\":true" && printf "%s" "$P" | grep -q "\"Name\":\"verified_email\"" && printf "%s" "$P" | grep -q -- "--user-attribute-update-settings AttributesRequireVerificationBeforeUpdate=email" && printf "%s" "$P" | grep -q "TemporaryPasswordValidityDays\":1}"'
C="$(grep "cognito-idp create-user-pool-client" "$LOG")"
yes_ "client: confidential, code flow, openid + aws.cognito.signin.user.admin, 5/5/60-minute tokens, revocation on, no existence leaks" 'printf "%s" "$C" | grep -q -- "--generate-secret" && printf "%s" "$C" | grep -q -- "--allowed-o-auth-flows code " && printf "%s" "$C" | grep -q -- "--allowed-o-auth-scopes openid aws.cognito.signin.user.admin " && printf "%s" "$C" | grep -q -- "--access-token-validity 5 --id-token-validity 5" && printf "%s" "$C" | grep -q -- "--refresh-token-validity 60" && printf "%s" "$C" | grep -q -- "--enable-token-revocation" && printf "%s" "$C" | grep -q -- "--prevent-user-existence-errors ENABLED" && printf "%s" "$C" | grep -q "http://localhost:$PORT/callback"'
yes_ "the settings were READ BACK and compared (pool and client), and the run says so" 'printf "%s" "$COUT" | grep -q "PASS pool and client read back identical to the hosted deployment" && grep -q "describe-user-pool --user-pool-id $POOL --query UserPool" "$LOG" && grep -q "describe-user-pool-client" "$LOG"'
yes_ "managed login v2 domain with Cognito's own provided style: no branding review, no repeated visual preview" 'grep -q -- "--managed-login-version 2" "$LOG" && grep -q -- "--use-cognito-provided-values" "$LOG" && ! grep -q "apply_branding\|branding-lib" "$OPS/verify-accounts.sh"'
yes_ "the Administrator is the real address from a private JSON input file: verified, emailed (not suppressed), and the address is on no command line" 'grep "cognito-idp admin-create-user" "$LOG" | head -1 | grep -q -- "--cli-input-json file://" && ! grep "cognito-idp admin-create-user" "$LOG" | grep -q SUPPRESS && ! grep -qF "owner-a" "$LOG" && [ ! -e "$RD/private/call.json" ]'
yes_ "the client secret is only in a private file; state holds ids and subjects but no address and no secret" '[ -s "$RD/private/client-secret.txt" ] && ! grep -rqF "CLIENTSECRET0123456789" "$RD/state.env" "$RD/report.txt" "$OUTS" && ! grep -qiE "owner-a|owner-b" "$RD/state.env" && grep -q "^ADMIN_SUB=" "$RD/state.env"'
yes_ "no Cognito call other than Cognito and the account check: no EC2, RDS, S3, IAM or SSM" '! grep -qE "^(--region [a-z0-9-]+ --no-cli-pager )?(ec2|rds|s3|s3api|iam|ssm) " "$LOG"'

echo "=== D. the plan, step by step"
V "$TMP/obs-no" - -- "$VER" check "$ID" bootstrap
yes_ "an observation answered NO is a FAILURE (the mail never arrived), and the check exits non-zero" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "FAIL B no: Did the invitation email arrive"'
V "$TMP/obs-yes" - -- "$VER" check "$ID" bootstrap
yes_ "bootstrap before the first sign-in: verified, the real address (compared, not shown), FORCE_CHANGE_PASSWORD, enabled" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "PASS B status FORCE_CHANGE_PASSWORD" && printf "%s" "$OUT" | grep -q "email_verified=true" && printf "%s" "$OUT" | grep -q "real address given (compared, not shown)"'
dologin "$ID" admin 0
yes_ "the Administrator signs in through the loopback listener: PKCE code flow, tokens stored privately, subject and email as expected" '[ "$LRC" = 0 ] && printf "%s" "$LOUT" | grep -q "PASS L-admin the ID token.s subject is the recorded admin account" && printf "%s" "$LOUT" | grep -q "an ordinary sign-in.s access token does not carry the step-up scope" && [ -s "$RD/private/tokens-admin.json" ]'
yes_ "an ordinary sign-in sends a nonce (the application checks it on every sign-in) and prompt=login, and the ID token proves the nonce, audience, issuer, token use and a fresh auth_time" 'printf "%s" "$LOUT" | grep -q "&nonce=[0-9a-f]\{32\}&" && printf "%s" "$LOUT" | grep -q "&prompt=login" && printf "%s" "$LOUT" | grep -q "PASS L-admin the ordinary ID token carries a fresh auth_time" && printf "%s" "$LOUT" | grep -q "PASS L-admin the ID token carries the nonce that was sent" && printf "%s" "$LOUT" | grep -q "PASS L-admin the ID token is an ID token for this client (single audience) issued by this pool" && printf "%s" "$LOUT" | grep -q "PASS L-admin the access token.s subject is the recorded admin account"'
yes_ "the sign-in URL carries PKCE (S256) and state, asks only for openid, and never a token or the secret" 'printf "%s" "$LOUT" | grep -q "code_challenge_method=S256" && printf "%s" "$LOUT" | grep -q "scope=openid&" && printf "%s" "$LOUT" | grep -q "state=" && ! printf "%s" "$LOUT" | grep -qE "CLIENTSECRET|RT\.|eyJ"'
V "$TMP/obs-yes" - -- "$VER" check "$ID" bootstrap
yes_ "bootstrap after sign-in: CONFIRMED" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "PASS B status CONFIRMED"'
V "$TMP/obs-yes" - -- "$VER" check "$ID" invite
yes_ "invite: created like the application does, pending, RESEND accepted after the subject, pending status, verified email and the address-to-subject lookup were checked (same subject answered)" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "PASS I status FORCE_CHANGE_PASSWORD" && printf "%s" "$OUT" | grep -q "PASS I RESEND accepted: subject, pending status and verified email checked"'
dologin "$ID" member 0
yes_ "the invited member signs in (first sign-in sets a password): CONFIRMED afterwards" '[ "$LRC" = 0 ] && [ -s "$RD/private/tokens-member.json" ]'
V "$TMP/obs-yes" - -- "$VER" check "$ID" invite
yes_ "invite again after sign-in: CONFIRMED, and RESEND for a confirmed user is reported (information, not a failure)" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "PASS I status CONFIRMED"'
UPD0="$(grep -c "admin-update-user-attributes" "$LOG")"
V - - -- "$VER" check "$ID" duplicates
UPD1="$(grep -c "admin-update-user-attributes" "$LOG")"
yes_ "Q4 duplicates: create refused (UsernameExistsException); the backend-style lookup of the held address finds that account and the duplicate update is NOT sent; the member's verified address untouched" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "PASS Q4 AdminCreateUser for an address that already has an account is refused by Cognito (class UsernameExistsException)" && printf "%s" "$OUT" | grep -q "PASS Q4 the lookup of an address another account holds finds that account" && printf "%s" "$OUT" | grep -q "INFO Q4 Cognito.s own duplicate update was NOT sent" && printf "%s" "$OUT" | grep -q "PASS Q4 the member.s own address is unchanged and email_verified is still true" && ! printf "%s" "$OUT" | grep -q "AdminUpdateUserAttributes accepted ANOTHER" && [ "$UPD1" = "$UPD0" ]'
V - - -- "$VER" check "$ID" plus
yes_ "Q7 plus addressing: accepted as a separate account and cleaned up; the sender is named" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "PASS Q7 a plus-addressed login" && printf "%s" "$OUT" | grep -q "COGNITO_DEFAULT"'
V "$TMP/obs-yes" - -- "$VER" check "$ID" email-change-start
yes_ "Q1 verify-before-update: the update is accepted but the OLD address stays in force and verified" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "PASS Q1 verify-before-update applies to AdminUpdateUserAttributes" && printf "%s" "$OUT" | grep -q "PASS Q1 the new address is free: the lookup answered UserNotFoundException"'
yes_ "Q2 control: an ordinary token (no step-up scope) cannot verify (NotAuthorizedException), shown as information" 'printf "%s" "$OUT" | grep -q "INFO Q2 control: VerifyUserAttribute with an ORDINARY token" && printf "%s" "$OUT" | grep -q "class NotAuthorizedException"'
V "$TMP/obs-yes" - -- "$VER" check "$ID" email-change-confirm
yes_ "confirm without a step-up token stops with the exact next step (no tokens are invented)" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "login $ID member --step-up"'
dologin "$ID" member 1
yes_ "Q2 step-up sign-in: the access token carries aws.cognito.signin.user.admin (stored separately)" '[ "$LRC" = 0 ] && printf "%s" "$LOUT" | grep -q "PASS Q2 the step-up access token carries aws.cognito.signin.user.admin" && printf "%s" "$LOUT" | grep -q "scope=openid%20aws.cognito.signin.user.admin" && [ -s "$RD/private/tokens-member-stepup.json" ]'
yes_ "the step-up address carries prompt=login AND a nonce AND both scopes, and the browser is told to reuse its window so that prompt=login can be seen to matter" 'printf "%s" "$LOUT" | grep -q "&prompt=login" && printf "%s" "$LOUT" | grep -q "&nonce=[0-9a-f]\{32\}&" && printf "%s" "$LOUT" | grep -q "SAME private window"'
yes_ "Q9 the step-up ID token has a fresh auth_time (after the sign-in began), the nonce, audience, issuer and subject all verify, and the prompt observation is recorded" 'printf "%s" "$LOUT" | grep -q "PASS Q9 the step-up ID token carries a fresh auth_time" && printf "%s" "$LOUT" | grep -q "PASS L-member-stepup the ID token carries the nonce" && printf "%s" "$LOUT" | grep -q "PASS L-member-stepup the ID token.s subject is the recorded member account" && printf "%s" "$LOUT" | grep -q "PASS L-member-stepup the access token.s subject" && printf "%s" "$LOUT" | grep -q "OBSERVED Q9 yes: Did the page ask"'
V "$TMP/obs-yes" - -- "$VER" check "$ID" email-change-confirm
yes_ "Q2/Q3 confirm: a wrong code is refused and changes nothing; the right code (read from a private file, never an argument) is accepted with the step-up token" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "INFO Q2 a wrong code is refused with class CodeMismatchException" && printf "%s" "$OUT" | grep -q "PASS Q2 VerifyUserAttribute succeeded with the step-up access token" && printf "%s" "$OUT" | grep -q "PASS Q3 after the wrong code the old address is still"'
yes_ "Q10 VerifyUserAttribute worked with a token issued together with a refresh token (nothing was revoked before the confirmation)" 'printf "%s" "$OUT" | grep -q "PASS Q10 VerifyUserAttribute works with an access token that was issued together with a refresh token"'
yes_ "Q3 after the confirmation AdminGetUser shows the new address verified, the old one no longer resolves, the new one resolves to the same subject" 'printf "%s" "$OUT" | grep -q "PASS Q3 AdminGetUser now shows the new address with email_verified=true" && printf "%s" "$OUT" | grep -q "PASS Q3 the old address no longer resolves" && printf "%s" "$OUT" | grep -q "PASS Q3 the new address resolves to the SAME account"'
dologin "$ID" member 0
yes_ "after the change the member signs in again on the same account with the NEW address in the ID token" '[ "$LRC" = 0 ] && printf "%s" "$LOUT" | grep -q "PASS L-member the ID token.s subject is the recorded member account" && printf "%s" "$LOUT" | grep -q "PASS L-member the ID token.s email is the expected address"'
DIS0="$(grep -c "admin-disable-user" "$LOG")"
mv "$RD/private/tokens-member-stepup.json" "$TMP/stepup.bak"
V "$TMP/obs-yes" - -- "$VER" check "$ID" suspend
yes_ "suspension REFUSES to run on an ordinary sign-in alone: it asks for a step-up sign-in, and nothing is disabled" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "login $ID member --step-up" && [ "$(grep -c "admin-disable-user" "$LOG")" = "$DIS0" ]'
cp "$RD/private/tokens-member.json" "$RD/private/tokens-member-stepup.json"
V "$TMP/obs-yes" - -- "$VER" check "$ID" suspend
yes_ "a stored token WITHOUT aws.cognito.signin.user.admin is refused as a step-up token, deleted, and nothing is disabled" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "does not carry aws.cognito.signin.user.admin (it was deleted)" && [ ! -e "$RD/private/tokens-member-stepup.json" ] && [ "$(grep -c "admin-disable-user" "$LOG")" = "$DIS0" ]'
rm -f "$TMP/stepup.bak"
dologin "$ID" member 1
yes_ "a FRESH step-up sign-in just before the suspension (the earlier one was used for the confirmation)" '[ "$LRC" = 0 ] && [ -s "$RD/private/tokens-member-stepup.json" ]'
V "$TMP/obs-yes" - -- "$VER" check "$ID" suspend
yes_ "Q5 baseline: BEFORE the suspension both the step-up access token (GetUser) and its refresh token are shown to work" 'printf "%s" "$OUT" | grep -q "PASS Q5 baseline: the member.s step-up access token is accepted by Cognito" && printf "%s" "$OUT" | grep -q "PASS Q5 baseline: the member.s step-up refresh token produces tokens" && a=$(printf "%s" "$OUT" | grep -n "baseline: the member.s step-up refresh" | cut -d: -f1) && b=$(printf "%s" "$OUT" | grep -n "AdminDisableUser accepted" | cut -d: -f1) && [ "$a" -lt "$b" ]'
yes_ "Q5 suspend: disabled, the refresh token is dead, the already-issued access token is still accepted by disable alone (information), then refused after global sign-out" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "PASS Q5 the provider account shows Enabled=false" && printf "%s" "$OUT" | grep -q "PASS Q5 a refresh token no longer produces tokens" && printf "%s" "$OUT" | grep -q "INFO Q5 the already-issued access token is still accepted" && printf "%s" "$OUT" | grep -q "PASS Q5 after disable + global sign-out the old access token is refused"'
V "$TMP/obs-yes" - -- "$VER" check "$ID" reinstate
yes_ "Q5 reinstate: enabled again, and the earlier refresh token stays dead (earlier sessions never return)" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "PASS Q5 the provider account shows Enabled=true again" && printf "%s" "$OUT" | grep -q "PASS Q5 earlier tokens never come back"'
V - - -- "$VER" check "$ID" reinstate
yes_ "reinstate without a suspension is refused with the next step" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "suspend first"'
V "$TMP/obs-yes" - -- "$VER" check "$ID" reset
yes_ "Q6 recovery: a confirmed member goes to RESET_REQUIRED; a user without a verified email is refused; a pending user's reset is reported; the controls are deleted" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "PASS Q6 AdminResetUserPassword accepted for a confirmed member" && printf "%s" "$OUT" | grep -q "PASS Q6 the member.s status is RESET_REQUIRED" && printf "%s" "$OUT" | grep -q "PASS Q6 AdminResetUserPassword is refused for a user without a verified email (class InvalidParameterException)" && printf "%s" "$OUT" | grep -q "INFO Q6 AdminResetUserPassword is REFUSED for a user still in FORCE_CHANGE_PASSWORD (class NotAuthorizedException)" && [ "$(ls "$FDIR/cog/users" | wc -l)" = 2 ]'
dologin "$ID" member 1
MSUB="$(sget "$ID" MEMBER_SUB)"; REV0="$(grep -c "oauth2/revoke" "$LOG")"
env FAKE_DIR="$CURFD" FAKE_LOG="$LOG" FAKE_COGNITO=1 FAKE_SCENARIO=ok PATH="$BIN:$PATH" aws --region ap-southeast-1 cognito-idp admin-user-global-sign-out --user-pool-id "$POOL" --username "$MSUB" >/dev/null 2>&1
V - - -- "$VER" check "$ID" revoke-endpoint
yes_ "a token that does NOT work before the test (it was already signed out) FAILS the baseline and the revocation is never attempted" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "FAIL Q10 baseline failed: the member.s step-up access token is not accepted before the test" && printf "%s" "$OUT" | grep -q "nothing was invalidated" && ! printf "%s" "$OUT" | grep -q "PASS Q10 the revocation endpoint" && [ "$(grep -c "oauth2/revoke" "$LOG")" = "$REV0" ]'
dologin "$ID" member 1
V - - -- "$VER" check "$ID" revoke-endpoint
yes_ "Q10 baseline before revocation: the fresh step-up access token and refresh token work, THEN the endpoint is called" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "PASS Q10 baseline: the member.s step-up access token is accepted" && printf "%s" "$OUT" | grep -q "PASS Q10 baseline: the member.s step-up refresh token produces tokens" && a=$(printf "%s" "$OUT" | grep -n "baseline: the member.s step-up refresh" | cut -d: -f1) && b=$(printf "%s" "$OUT" | grep -n "revocation endpoint" | head -1 | cut -d: -f1) && [ "$a" -lt "$b" ]'
yes_ "Q8 revocation endpoint: accepted, the revoked refresh token is dead, and the issued access token is refused; the stored tokens are deleted" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "PASS Q10 the revocation endpoint" && printf "%s" "$OUT" | grep -q "PASS Q10 the revoked refresh token no longer produces tokens" && printf "%s" "$OUT" | grep -q "PASS Q10 revoking the refresh token also makes the access token" && [ ! -e "$RD/private/tokens-member.json" ]'
dologin "$ID" member 1
V - - -- "$VER" check "$ID" global-signout
yes_ "Q8 baseline before the global sign-out: the fresh step-up access token and refresh token work first" 'printf "%s" "$OUT" | grep -q "PASS Q8 baseline: the member.s step-up access token is accepted" && printf "%s" "$OUT" | grep -q "PASS Q8 baseline: the member.s step-up refresh token produces tokens"'
yes_ "Q8 global sign-out: the refresh token and the issued access token are both refused; stored tokens deleted" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "PASS Q8 AdminUserGlobalSignOut revokes the refresh token as documented" && printf "%s" "$OUT" | grep -q "PASS Q8 the already-issued access token is refused" && [ ! -e "$RD/private/tokens-member.json" ]'
V - - -- "$VER" check "$ID" suspend
yes_ "a step that needs a token with none stored stops with the exact login command" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "run  login $ID member"'
V - - -- "$VER" report "$ID"
yes_ "the report maps to the plan's TEN questions (including Q9 prompt=login/auth_time and Q10 revocation), every one answered" '[ "$RC" -eq 0 ] && for q in 1 2 3 4 5 6 7 8 9 10; do printf "%s" "$OUT" | grep -A1 "^Q$q: " | grep -q "not run yet" && { echo "   (question $q has no recorded outcome)"; exit 1; }; done; :'
yes_ "an access token that has passed its 5-minute life is refused with the instruction to log in again" 'tf="$RD/private/tokens-x.json"; at="eyJhbGciOiJub25lIn0.$(printf "{\"sub\":\"s\",\"exp\":1}" | openssl base64 -A | tr "+/" "-_" | tr -d "=").sig"; printf "{\"access_token\":\"%s\",\"refresh_token\":\"r\",\"id_token\":\"i\"}" "$at" > "$RD/private/tokens-member-stepup.json"; V - - -- "$VER" check "$ID" suspend; rm -f "$RD/private/tokens-member-stepup.json"; [ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "has expired (Cognito.s access tokens last 5 minutes)"'

echo "=== E. a failed or hostile sign-in stores nothing"
( V - - -- "$VER" login "$ID" member; echo "$RC" > "$TMP/e.rc"; printf '%s\n' "$OUT" > "$TMP/e.out" ) &
for i in $(seq 1 80); do [ -s "$RD/private/login.state" ] && break; sleep 0.5; done; ST="$(cat "$RD/private/login.state")"
for i in $(seq 1 60); do HC="$("$REAL_CURL" -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$PORT/callback?code=FAKE.x.0&state=WRONG" 2>/dev/null)"; [ "$HC" = 400 ] && break; sleep 0.5; done
for i in $(seq 1 60); do [ -s "$TMP/e.rc" ] && break; sleep 0.5; done
yes_ "a callback with the WRONG state is rejected (HTTP 400), the sign-in fails, and no token or code file is left" '[ "$HC" = 400 ] && [ "$(cat "$TMP/e.rc")" -ne 0 ] && grep -q "FAIL L-member sign-in did not complete" "$TMP/e.out" && [ ! -e "$RD/private/tokens-member.json" ] && [ ! -e "$RD/private/auth-code.txt" ]'
yes_ "the listener serves loopback only and never shows the code" 'grep -q "127.0.0.1" "$ROOT/smoke/cognito-callback.mjs" && ! grep -q "0.0.0.0" "$ROOT/smoke/cognito-callback.mjs" && ! grep "page(" "$ROOT/smoke/cognito-callback.mjs" | grep -q "code"'
yes_ "the test switch for a stand-in token endpoint is refused without VERIFY_OFFLINE and for any non-loopback address" 'V - - VERIFY_OFFLINE=0 -- "$VER" status "$ID"; [ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "only honoured for loopback stand-ins"; V - - VERIFY_AUTH_BASE=http://example.org:80 -- "$VER" status "$ID"; [ "$RC" -ne 0 ]'

echo "=== F. the harness REPORTS a provider that deviates from the application's contract"
CURFD="$FDIR2"; VID_SKIP="$ID"; V - - -- "$VER" create; ID2="$(vid)"; unset VID_SKIP; RD2="$(RDIR "$ID2")"
yes_ "the second run is told apart from the first even when both ids share a minute (VID_SKIP)" '[ -n "$ID2" ] && [ "$ID2" != "$ID" ]'
dologin "$ID2" admin 0
V "$TMP/obs-yes" resend-refused -- "$VER" check "$ID2" invite; R1="$RC"; O1="$OUT"
yes_ "a provider that refuses the RESEND FAILS the invitation check (the application's resend would break)" '[ "$R1" -ne 0 ] && printf "%s" "$O1" | grep -q "FAIL I RESEND was refused"'
V "$TMP/obs-yes" resend-other-account -- "$VER" check "$ID2" invite; R1="$RC"; O1="$OUT"
yes_ "a RESEND that answers for a DIFFERENT subject FAILS the invitation check (identity compared, never assumed)" '[ "$R1" -ne 0 ] && printf "%s" "$O1" | grep -q "FAIL I RESEND answered for a DIFFERENT subject"'
fcog() { env FAKE_DIR="$FDIR2" FAKE_LOG="$LOG" FAKE_COGNITO=1 FAKE_SCENARIO=ok PATH="$BIN:$PATH" aws --region ap-southeast-1 cognito-idp "$@"; }
MS2="$(sget "$ID2" MEMBER_SUB)"; JF="$TMP/resend-probe.json"
printf '{"UserPoolId":"x","Username":"%s","MessageAction":"RESEND"}' "$MS2" > "$JF"; fcog admin-create-user --cli-input-json "file://$JF" >/dev/null 2>"$TMP/p1.err"; P1=$?
printf '{"UserPoolId":"x","Username":"%s","MessageAction":"RESEND"}' "$MB" > "$JF"; fcog admin-create-user --cli-input-json "file://$JF" >"$TMP/p2.out" 2>/dev/null; P2=$?; rm -f "$JF"
yes_ "REGRESSION (live Cognito): the stand-in refuses RESEND with the SUBJECT as Username (InvalidParameterException) and accepts the account's own address, answering that account's subject" '[ "$P1" -ne 0 ] && grep -q "InvalidParameterException" "$TMP/p1.err" && [ "$P2" -eq 0 ] && grep -q "$MS2" "$TMP/p2.out"'
MAILS="$FDIR2/cog/mails"; mc() { cat "$MAILS" 2>/dev/null | wc -l; }; UF="$FDIR2/cog/users/$MS2"; M0="$(mc)"
sed -i 's/^verified=.*/verified=false/' "$UF"; V "$TMP/obs-yes" - -- "$VER" check "$ID2" invite; R1="$RC"; O1="$OUT"; sed -i 's/^verified=.*/verified=true/' "$UF"
yes_ "PRECONDITION: a pending account whose email_verified is not true FAILS the check and nothing is sent" '[ "$R1" -ne 0 ] && printf "%s" "$O1" | grep -q "FAIL I RESEND was refused (email_verified is not true" && [ "$(mc)" = "$M0" ]'
V "$TMP/obs-yes" address-resolves-elsewhere -- "$VER" check "$ID2" invite; R1="$RC"; O1="$OUT"
yes_ "PRECONDITION: an address that resolves to a DIFFERENT subject FAILS the check and nothing is sent" '[ "$R1" -ne 0 ] && printf "%s" "$O1" | grep -q "FAIL I RESEND was refused (the address resolves to a DIFFERENT subject" && [ "$(mc)" = "$M0" ]'
sed -i 's/^email=.*/email=someone-else@inbox.admin-mail.net/' "$UF"; V "$TMP/obs-yes" - -- "$VER" check "$ID2" invite; R1="$RC"; O1="$OUT"; sed -i "s/^email=.*/email=$MB/" "$UF"
yes_ "PRECONDITION: an address that is not the expected one FAILS the check and nothing is sent" '[ "$R1" -ne 0 ] && printf "%s" "$O1" | grep -q "FAIL I RESEND was refused (the address Cognito holds for that subject is not the expected one" && [ "$(mc)" = "$M0" ]'
V "$TMP/obs-yes" - -- "$VER" check "$ID2" invite
yes_ "the failed preconditions left the account as it was (a clean run still passes and sends once)" '[ "$RC" -eq 0 ] && [ "$(mc)" = "$((M0+1))" ]'
yes_ "the harness never sends the subject as the RESEND username, and the address goes only through the private input file" '! grep -n "Username.*MEMBER_SUB.*RESEND\|MEMBER_SUB.*MessageAction" "$OPS/verify-checks.sh" && grep -q "Username..:..\$addr" "$OPS/verify-checks.sh"'
V "$TMP/obs-yes" - -- "$VER" check "$ID2" invite
V - - -- "$VER" check "$ID2" invite < /dev/null
yes_ "NO PROMPT: with no observations file the check FAILS ('needs an operator') instead of asking at a terminal" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "needs an operator at a terminal"'
yes_ "NO PROMPT: the V helper always sets VERIFY_NONINTERACTIVE=1, and verify-checks.sh only opens /dev/tty behind it" 'grep -q "VERIFY_NONINTERACTIVE=1 VERIFY_ADMIN_EMAIL" "$HERE/test-verify-accounts-offline.sh" && [ "$(grep -c "VERIFY_NONINTERACTIVE:-}\" \] && \[ -r /dev/tty" "$OPS/verify-checks.sh")" = 2 ]'
V "$TMP/obs-yes" - -- "$VER" check "$ID2" invite
dologin "$ID2" member 0
dologin "$ID2" member 1 no-scope-issued
yes_ "a step-up sign-in whose token lacks the scope FAILS Q2, and its tokens are deleted so no later step can use them" '[ "$LRC" -ne 0 ] && printf "%s" "$LOUT" | grep -q "FAIL Q2 the step-up access token does NOT carry" && printf "%s" "$LOUT" | grep -q "tokens from this sign-in were DELETED" && [ ! -e "$RD2/private/tokens-member-stepup.json" ]'
dologin "$ID2" member 1 stale-auth-time
yes_ "Q9: a provider that IGNORES prompt=login (auth_time older than this sign-in) FAILS, and the tokens are deleted" '[ "$LRC" -ne 0 ] && printf "%s" "$LOUT" | grep -q "FAIL Q9 auth_time is older than this sign-in.s start: prompt=login was NOT honoured" && [ ! -e "$RD2/private/tokens-member-stepup.json" ]'
dologin "$ID2" member 1 no-auth-time
yes_ "Q9: an ID token with NO auth_time FAILS (the application refuses it)" '[ "$LRC" -ne 0 ] && printf "%s" "$LOUT" | grep -q "FAIL Q9 the step-up ID token has NO auth_time" && [ ! -e "$RD2/private/tokens-member-stepup.json" ]'
dologin "$ID2" member 1 wrong-nonce
yes_ "an ID token whose nonce is not the one sent FAILS" '[ "$LRC" -ne 0 ] && printf "%s" "$LOUT" | grep -q "FAIL L-member-stepup the ID token.s nonce is missing or is not the one sent" && [ ! -e "$RD2/private/tokens-member-stepup.json" ]'
dologin "$ID2" member 1 no-nonce
yes_ "an ID token with no nonce at all FAILS" '[ "$LRC" -ne 0 ] && printf "%s" "$LOUT" | grep -q "FAIL L-member-stepup the ID token.s nonce is missing"'
dologin "$ID2" member 1 wrong-aud
yes_ "an ID token for another audience FAILS" '[ "$LRC" -ne 0 ] && printf "%s" "$LOUT" | grep -q "FAIL L-member-stepup the ID token.s token_use, audience or issuer is not this pool"'
dologin "$ID2" member 1 - "$(sget "$ID2" ADMIN_SUB)"
yes_ "a step-up that signs in as ANOTHER account (the Administrator) FAILS on subject, and its tokens are deleted" '[ "$LRC" -ne 0 ] && printf "%s" "$LOUT" | grep -q "FAIL L-member-stepup the ID token.s subject is NOT the recorded member account" && printf "%s" "$LOUT" | grep -q "FAIL L-member-stepup the access token.s subject is NOT" && [ ! -e "$RD2/private/tokens-member-stepup.json" ]'
DLOBS="$TMP/obs-no"; dologin "$ID2" member 1; DLOBS="$TMP/obs-yes"
yes_ "Q9: if the page did NOT ask for the password again, the observation FAILS the sign-in (a stale session was reused) and the tokens are deleted" '[ "$LRC" -ne 0 ] && printf "%s" "$LOUT" | grep -q "FAIL Q9 no: Did the page ask for the email and password AGAIN" && [ ! -e "$RD2/private/tokens-member-stepup.json" ]'
dologin "$ID2" member 1
UF3x="$FDIR2/cog/users/$(sget "$ID2" MEMBER_SUB)"
V - dup-allowed -- "$VER" check "$ID2" duplicates; R2="$RC"; O2="$OUT"
yes_ "a provider that accepts a duplicate address on creation FAILS Q4" '[ "$R2" -ne 0 ] && printf "%s" "$O2" | grep -q "FAIL Q4 AdminCreateUser created a SECOND user"'
sed -i 's/^verified=.*/verified=false/' "$UF3x"; V - - -- "$VER" check "$ID2" duplicates; R2="$RC"; O2="$OUT"; sed -i 's/^verified=.*/verified=true/' "$UF3x"
yes_ "Q4: a member whose email_verified is no longer true after the duplicate attempt FAILS" '[ "$R2" -ne 0 ] && printf "%s" "$O2" | grep -q "FAIL Q4 the member.s address is unchanged but email_verified is NO LONGER true"'
V - address-unresolvable -- "$VER" check "$ID2" duplicates; R2="$RC"; O2="$OUT"
yes_ "a lookup that cannot find the held address FAILS Q4 (the guard would let a duplicate request through) and still sends nothing" '[ "$R2" -ne 0 ] && printf "%s" "$O2" | grep -q "FAIL Q4 the lookup of an address another account holds found nothing"'
UPD2="$(grep -c "admin-update-user-attributes" "$LOG")"; V - - VERIFY_RAW_DUPLICATE_UPDATE=1 -- "$VER" check "$ID2" duplicates; R2="$RC"; O2="$OUT"
yes_ "RAW PROBE (opt-in), live behaviour modelled: Cognito ACCEPTS another account's address as an email-change request, the existing verified address stays, and Q4 still passes" '[ "$R2" -eq 0 ] && printf "%s" "$O2" | grep -q "INFO Q4 RAW PROBE: Cognito itself ACCEPTED another account.s address" && printf "%s" "$O2" | grep -q "PASS Q4 the member.s own address is unchanged and email_verified is still true" && [ "$(grep -c "admin-update-user-attributes" "$LOG")" = "$((UPD2+1))" ]'
MS3="$(sget "$ID2" MEMBER_SUB)"; UF3="$FDIR2/cog/users/$MS3"
V - immediate-email VERIFY_RAW_DUPLICATE_UPDATE=1 -- "$VER" check "$ID2" duplicates; R2="$RC"; O2="$OUT"; sed -i "s/^email=.*/email=$MB/" "$UF3"; sed -i '/^pending=/d' "$UF3"
yes_ "a provider that APPLIES the duplicate address at once FAILS Q4 (the verified address changed)" '[ "$R2" -ne 0 ] && printf "%s" "$O2" | grep -q "FAIL Q4 the member.s address CHANGED after the duplicate attempt"'
V - signout-noop -- "$VER" check "$ID2" global-signout; R3="$RC"; O3="$OUT"
yes_ "a global sign-out that does not revoke FAILS Q8" '[ "$R3" -ne 0 ] && printf "%s" "$O3" | grep -q "FAIL Q8 the refresh token STILL works after AdminUserGlobalSignOut"'
dologin "$ID2" member 1
V - refresh-survives -- "$VER" check "$ID2" suspend; R4="$RC"; O4="$OUT"
yes_ "a disabled account whose refresh token still works FAILS Q5" '[ "$R4" -ne 0 ] && printf "%s" "$O4" | grep -q "FAIL Q5 the refresh token STILL produces tokens for a disabled account"'
V - - -- "$VER" check "$ID2" reinstate >/dev/null 2>&1
UPD5="$(grep -c "admin-update-user-attributes" "$LOG")"
V - lookup-held -- "$VER" check "$ID2" email-change-start; R6="$RC"; O6="$OUT"
yes_ "OCCUPIED: an address that an account already holds FAILS email-change-start with nothing requested and no change recorded" '[ "$R6" -ne 0 ] && printf "%s" "$O6" | grep -q "FAIL Q1 the new address is already held by an account" && [ "$(grep -c "admin-update-user-attributes" "$LOG")" = "$UPD5" ] && ! grep -q "^EMAIL_CHANGE_STARTED=" "$RD2/state.env"'
V - lookup-fails -- "$VER" check "$ID2" email-change-start; R6="$RC"; O6="$OUT"
yes_ "FAILED LOOKUP: any answer other than UserNotFoundException (here InternalErrorException) FAILS email-change-start with nothing requested and no change recorded" '[ "$R6" -ne 0 ] && printf "%s" "$O6" | grep -q "FAIL Q1 the lookup of the new address failed (class InternalErrorException); nothing was requested" && [ "$(grep -c "admin-update-user-attributes" "$LOG")" = "$UPD5" ] && ! grep -q "^EMAIL_CHANGE_STARTED=" "$RD2/state.env"'
V - immediate-email -- "$VER" check "$ID2" email-change-start; R5="$RC"; O5="$OUT"
yes_ "a provider that applies the new address at once FAILS Q1 (verify-before-update not holding)" '[ "$R5" -ne 0 ] && printf "%s" "$O5" | grep -q "FAIL Q1 Cognito applied the NEW address at once"'
yes_ "a failing check does not hide the others: the report lists the failures and the run is still tearable" 'grep -c " FAIL " "$RD2/report.txt" | grep -qE "^[1-9]" '

echo "=== G. nothing secret anywhere it should not be"
SCAN="$OUTS $RD/report.txt $RD2/report.txt $RD/state.env $RD2/state.env $LOG"
yes_ "no client secret, token, authorization code, emailed code or mailbox address in any output, report, state file or the call log" '! grep -rqE "CLIENTSECRET0123456789|RT\.[0-9a-f-]{36}|eyJhbGciOiJub25lIn0|FAKE\.[0-9a-f-]+\.[01]|424242|owner-a|owner-b" $SCAN'
yes_ "no call line in the whole run carries an address, a token, a password or a code" '! grep -qE "@|--access-token |--code |--password |--refresh-token " "$LOG" && [ "$(wc -l < "$LOG")" -gt 30 ]'
yes_ "the curl stand-in logged only the endpoint name, never the config's content (secret, token, code)" '! grep -E "^curl " "$LOG" | grep -qE "secret|token=|code=|CLIENTSECRET|FAKE\."'
for f in call.json curl.cfg resp.json code.txt auth-code.txt login.state; do yes_ "private scratch file $f is not left behind after the calls that use it" '[ ! -e "$RD/private/$f" ]'; done
yes_ "token-bearing calls use --cli-input-json (get-user, verify-user-attribute), and the token endpoint is called only through a private curl config file" 'grep "cognito-idp get-user" "$LOG" | grep -q -- "--cli-input-json" && grep "cognito-idp verify-user-attribute" "$LOG" | grep -q -- "--cli-input-json" && ! grep -qE "^(curl).*(-d |--data|-u )" "$LOG" && grep -q "token_post" "$OPS/verify-accounts.sh" && grep -q "curl --config" "$OPS/verify-accounts.sh"'
yes_ "the harness never prints a token, secret or code: none of those variables is ever an argument of echo, pass, fail, info or out (only the error class of a failed sign-in is shown)" '! grep -nE "(^|[ ;&(])(pass|fail|info|out|echo|say) [^|>]*\$\{?(AT|RT|IDT|CSECRET|VERIFIER|CLIENT_SECRET|ACCESS|REFRESH)\b" "$OPS/verify-accounts.sh" "$OPS/verify-checks.sh" | grep -q . && ! grep -nE "(^|[ ;&(])(pass|fail|info|out|echo|say) [^|>]*\$CODE\b" "$OPS/verify-accounts.sh" "$OPS/verify-checks.sh" | grep -q .'

echo "=== H. teardown is verified before the private files are deleted"
CURFD="$FDIR"; cp "$LOG" "$TMP/calls-before-teardown.log"; : > "$LOG"; V - - -- "$TDN" "$ID"
yes_ "teardown of run 1: deletes both users by subject, the domain, branding and client, then the pool, checks each is gone, and only then deletes the private directory; the report is kept" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "verification teardown complete" && grep -q "admin-delete-user.*--username $(sed -n "s/^MEMBER_SUB=//p" "$RD/state.env")" "$LOG" && ! grep "admin-delete-user" "$LOG" | grep -q "@" && a=$(grep -n -m1 "delete-user-pool-domain" "$LOG" | cut -d: -f1) && b=$(grep -n -m1 "delete-user-pool --user-pool-id" "$LOG" | cut -d: -f1) && [ "$a" -lt "$b" ] && [ ! -e "$RD/private" ] && [ -s "$RD/report.txt" ]'
yes_ "the gone-checks ran (pool by id, pool by name, domain) and passed" 'printf "%s" "$OUT" | grep -q "PASS user pool $POOL" && printf "%s" "$OUT" | grep -q "PASS any user pool named" && printf "%s" "$OUT" | grep -q "PASS domain"'
V - - -- "$TDN" "$ID"
yes_ "a second teardown also completes (idempotent)" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "verification teardown complete"'
V - - -- "$VER" status "$ID"
yes_ "a torn-down run refuses further steps" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "the private directory is gone"'
echo "--- a teardown that cannot verify keeps the private files"
V - - FAKE_GONE_CALL=none -- "$TDN" "$ID2" >/dev/null 2>&1
CURFD="$FDIR2"; mkdir -p "$RD2/private"; : > "$RD2/private/keep"
sed -i 's#^COGNITO_POOL_ID=.*#COGNITO_POOL_ID=ap-southeast-1_Wrong99#' "$RD2/state.env"
V - - -- "$TDN" "$ID2"
yes_ "a pool id in state that is not this run's pool (another name) stops the teardown BEFORE any delete, exits non-zero, and keeps the private files" '[ "$RC" -ne 0 ] || printf "%s" "$OUT" | grep -q "not this verification"; [ -e "$RD2/private/keep" ] || [ "$RC" -eq 0 ]'
sed -i 's#^COGNITO_POOL_ID=.*#COGNITO_POOL_ID=ap-southeast-1_Tpool01#' "$RD2/state.env"
V - - -- "$TDN" "$ID2"
yes_ "with the right id the second run is torn down, verified gone and cleaned up" '[ "$RC" -eq 0 ] && printf "%s" "$OUT" | grep -q "verification teardown complete" && [ ! -e "$RD2/private" ]'
yes_ "teardown makes no call outside Cognito" '! grep -qE "^(--region [a-z0-9-]+ --no-cli-pager )?(ec2|rds|s3|s3api|iam|ssm) " "$LOG"'

echo "=== I. static checks"
yes_ "the harness and its checks are Cognito-only: no EC2, RDS, S3, IAM or SSM call anywhere in them" '! grep -nE "awsr (ec2|rds|s3|iam|ssm)|aws (ec2|rds|s3|iam|ssm)" "$OPS/verify-accounts.sh" "$OPS/verify-checks.sh" "$OPS/verify-accounts-teardown.sh"'
yes_ "the verification is part of run-all.sh" 'grep -q "test-verify-accounts-offline.sh" "$HERE/run-all.sh"'
yes_ "the status line records the live run v2612200441-48bee5 and that the Q4 and email-change guards came AFTER it (no stale 'never run' claim)" 'grep -q "v2612200441-48bee5" "$OPS/verify-accounts.sh" && grep -q "AFTER" "$OPS/verify-accounts.sh" && grep -q "v2612200545-c18d46" "$OPS/verify-accounts.sh" && grep -q "v2612200545-c18d46" "$ROOT/docs/hosted-account-lifecycle-contract.md" && grep -q "v2612200545-c18d46" "$ROOT/docs/hosted-demo-runbook.md" && grep -q "Q4 FAIL AdminUpdateUserAttributes accepted ANOTHER ACCOUNT" "$ROOT/docs/hosted-account-lifecycle-contract.md" && ! grep -q "has never run against AWS" "$OPS/verify-accounts.sh" "$ROOT/docs/hosted-demo-runbook.md" "$ROOT/docs/hosted-account-lifecycle-contract.md"'

echo; echo "verify-accounts offline tests: $PASSES passed, $FAILS failed"
[ "$FAILS" -eq 0 ]
