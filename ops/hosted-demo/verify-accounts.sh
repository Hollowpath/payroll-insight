#!/usr/bin/env bash
# COGNITO-ONLY verification of the account-management operations in docs/hosted-account-management.md ("Cognito-only verification plan"). It answers, against a throwaway pool, the
# questions that the application's tests can only answer with a fake provider: real-email bootstrap, invitations and resend, verified login-email change (verify-before-update, the step-up
# scope and VerifyUserAttribute), duplicate-address rejection, suspension and reinstatement, password recovery, and token revocation. It makes Cognito calls ONLY (plus the account check):
# no EC2, RDS, S3, IAM or SSM. It does NOT repeat the visual preview of preview-cognito.sh (no branding review; Cognito's own provided style is used so managed login v2 works).
# STATUS: tested OFFLINE against stand-ins (tests/test-verify-accounts-offline.sh) and RUN LIVE by the owner: v2612200441-48bee5 (full plan; recorded the Q4 failure) and, after the fix, the targeted run v2612200545-c18d46 at b409d12 (47 PASS, 0 FAIL;
# results: docs/hosted-account-lifecycle-contract.md section 9). The Q4 duplicate-address
# lookup (check duplicates) and the same lookup in email-change-start were implemented AFTER the first run and proven live by the second. Running it is the owner's decision.
#
# SAME SETTINGS AS THE DEPLOYMENT: the pool and the confidential app client come from pool-lib.sh, the very functions 20-cognito.sh uses for the hosted invitations launch (email sign-in,
# admin-create-only, verified-email recovery, verify-before-update for email, openid + aws.cognito.signin.user.admin, 5-minute tokens, revocation on). After creating them the script READS
# THEM BACK and stops on any difference. The client secret, every token, every authorization code and every emailed code are handled in PRIVATE FILES (directory 700, files 600) and are
# never printed, never put on a command line and never written to the report; calls that carry a token or code take a JSON input file that is deleted at once. The report names
# outcomes and error classes only: no address, subject, token or code.
#
# INPUTS: EXPECTED_ACCOUNT_ID (12 digits; the credentials must reach that account), VERIFY_ADMIN_EMAIL and VERIFY_MEMBER_EMAIL (two DIFFERENT real mailboxes you can read; the same
# validation as ADMIN_EMAIL, i.e. the backend's 64-character local part and 185-character domain). Optional VERIFY_PORT (loopback callback port, default 8765).
# Region is pinned to ap-southeast-1 (lib.sh). Cognito's default email sender is rate-limited: the whole plan sends roughly ten emails.
#
# USAGE (the order is the plan's; each step prints PASS / FAIL / INFO / OBSERVED lines and appends them to the report):
#   create                                  (new run; prints the verify id; emails the Administrator's temporary password)
#   login <id> admin|member [--step-up]     (prints a sign-in address (nonce on every sign-in; prompt=login on --step-up) for a PRIVATE browser window; waits for the redirect on localhost; exchanges the code; stores tokens privately)
#   check <id> <name>                       bootstrap | invite | duplicates | plus | email-change-start | email-change-confirm | suspend | reinstate | reset | revoke-endpoint | global-signout
#   report <id>                             the report so far, mapped to the plan's ten questions
#   status <id>                             what exists and which private token files are present (no values)
# TEARDOWN (always): bash ops/hosted-demo/verify-accounts-teardown.sh <id>
. "$(dirname "$0")/lib.sh"
. "$(dirname "$0")/pool-lib.sh"
HERE_DIR="$(cd "$(dirname "$0")" && pwd)"
CALLBACK_JS="$HERE_DIR/../../smoke/cognito-callback.mjs"
ADMIN_SCOPES="openid"; STEPUP_SCOPES="$LIFECYCLE_SCOPES"
LOGIN_TIMEOUT="${VERIFY_LOGIN_TIMEOUT:-300}"
umask 077

CMD="${1:-}"; shift || true
# shellcheck source=/dev/null
. "$HERE_DIR/verify-checks.sh"
valid_verify_email() { valid_real_email "$1" && [[ "$(norm_email "$1")" != *+* ]]; }       # the base mailbox carries no '+': the plus addresses are derived from it
plus_addr() { local e; e="$(norm_email "$1")"; local loc="${e%@*}" dom="${e#*@}"; local out="$loc+$2@$dom"; [ "${#loc}" -le 40 ] && printf '%s' "$out"; }
urlenc_scope() { printf '%s' "${1// /%20}"; }

# ---- the run's own files ----------------------------------------------------------------------------------------------------------------------------------------
use_verify() {
  VERIFY_ID="${1:-}"; [[ "$VERIFY_ID" =~ ^v[0-9]{10}-[0-9a-f]{6}$ ]] || die "give the verify id (vYYMMDDHHMM-xxxxxx); candidates: $(ls "$RUNS_DIR" 2>/dev/null | sed -n 's/^verify-//p' | tr '\n' ' ')"
  NAME="$PROJECT-verify-$VERIFY_ID"; RUN_DIR="$RUNS_DIR/verify-$VERIFY_ID"; STATE="$RUN_DIR/state.env"; PRIV="$RUN_DIR/private"; REPORT="$RUN_DIR/report.txt"
  [ -f "$STATE" ] || die "no such verification run here ($STATE)"
  check_region_env; check_account; load_state
  [ "$ACCOUNT_ID" = "${EXPECTED_ACCOUNT_ID:-}" ] || die "this run belongs to a different account"
  [ -d "$PRIV" ] || die "the private directory is gone (the run was torn down)"
  PORT="${VERIFY_PORT:-${VERIFY_PORT_USED:-8765}}"
  CALLBACK_URL="http://localhost:${VERIFY_PORT_USED:-$PORT}/callback"
  AUTH_BASE="https://${COGNITO_DOMAIN_PREFIX:-x}.auth.$REGION.amazoncognito.com"
  if [ -n "${VERIFY_AUTH_BASE:-}" ]; then   # OFFLINE TESTS ONLY: a loopback stand-in for the token endpoint, and only when the test switch is set
    [ "${VERIFY_OFFLINE:-}" = 1 ] && [[ "$VERIFY_AUTH_BASE" =~ ^http://(127\.0\.0\.1|localhost):[0-9]+$ ]] || die "VERIFY_AUTH_BASE is only honoured for loopback stand-ins in the offline tests"
    AUTH_BASE="$VERIFY_AUTH_BASE"
  fi
  CLIENT_SECRET_FILE="$PRIV/client-secret.txt"
  trap 'rm -f "$PRIV/call.json" "$PRIV/curl.cfg" "$PRIV/resp.json" "$PRIV/auth-code.txt" "$PRIV/code.txt" "$PRIV/call.err"' EXIT
}
out() { # TAG STATUS text : print and append to the report. Never pass an address, subject, token or code here.
  printf '%s %s %s\n' "$2" "$1" "$3"; printf '%s %s %s\n' "$1" "$2" "$3" >> "$REPORT"
}
pass() { out "$1" PASS "$2"; }
fail() { out "$1" FAIL "$2"; FAILED=$((FAILED+1)); }
info() { out "$1" INFO "$2"; }
FAILED=0

# ---- Cognito calls that carry a token, a code or an address use a private JSON input file, deleted at once -------------------------------------------------------
cog() { # <subcommand> <json body> [extra aws args...] -> stdout; stderr kept in private/call.err (class only is ever shown)
  local f="$PRIV/call.json" rc
  printf '%s' "$2" > "$f"; chmod 600 "$f"
  awsr cognito-idp "$1" --cli-input-json "$(fileurl "$f")" "${@:3}" 2>"$PRIV/call.err" | tr -d '\r'; rc=${PIPESTATUS[0]}
  rm -f "$f"; return "$rc"
}
err_class() { sed -n 's/.*(\([A-Za-z]*\)) when calling.*/\1/p' "$PRIV/call.err" | head -1; }
Q_USER='[Enabled,UserStatus,UserAttributes[?Name==`email`].Value|[0],UserAttributes[?Name==`email_verified`].Value|[0]]'
user_state() { # <sub> -> "Enabled<TAB>Status<TAB>email<TAB>verified" (empty and rc 1 when absent)
  awsr cognito-idp admin-get-user --user-pool-id "$COGNITO_POOL_ID" --username "$1" --query "$Q_USER" --output text 2>"$PRIV/call.err" | tr -d '\r'; return "${PIPESTATUS[0]}"
}
field() { printf '%s' "$1" | awk -F'\t' -v n="$2" '{print $n}'; }       # 1 Enabled, 2 Status, 3 email, 4 email_verified
create_user() { # <email> <suppress: yes|no> <verified: true|false> -> the user's sub on stdout (rc 1 with the error class in call.err)
  local msg=""; [ "$2" = yes ] && msg=',"MessageAction":"SUPPRESS"' || msg=',"DesiredDeliveryMediums":["EMAIL"]'
  cog admin-create-user "{\"UserPoolId\":\"$COGNITO_POOL_ID\",\"Username\":\"$1\",\"UserAttributes\":[{\"Name\":\"email\",\"Value\":\"$1\"},{\"Name\":\"email_verified\",\"Value\":\"$3\"}]$msg}" \
    --query "User.Attributes[?Name=='sub'].Value | [0]" --output text
}
delete_user() { awsr cognito-idp admin-delete-user --user-pool-id "$COGNITO_POOL_ID" --username "$1" >/dev/null 2>&1; }

# ---- tokens: private files, never printed ------------------------------------------------------------------------------------------------------------------------
b64url_decode() { local s="$1"; s="${s//-/+}"; s="${s//_//}"; case $(( ${#s} % 4 )) in 2) s="$s==";; 3) s="$s=";; esac; printf '%s' "$s" | openssl base64 -d -A 2>/dev/null; }
claims_of() { b64url_decode "$(printf '%s' "$1" | cut -d. -f2)"; }
claim_str() { printf '%s' "$1" | sed -n "s/.*\"$2\":\"\\([^\"]*\\)\".*/\\1/p" | head -1; }
claim_num() { printf '%s' "$1" | sed -n "s/.*\"$2\":\\([0-9][0-9]*\\).*/\\1/p" | head -1; }
tok_file() { printf '%s/tokens-%s.json' "$PRIV" "$1"; }
tok_field() { sed -n "s/.*\"$2\":\"\\([^\"]*\\)\".*/\\1/p" "$(tok_file "$1")" | head -1; }
need_token() { # <slot> -> sets AT RT IDT, or stops with the exact next step
  local f; f="$(tok_file "$1")"; [ -s "$f" ] || die "no tokens for '$1' yet: run  login $VERIFY_ID ${1%-stepup}$([[ "$1" == *-stepup ]] && echo ' --step-up')"
  AT="$(tok_field "$1" access_token)"; RT="$(tok_field "$1" refresh_token)"; IDT="$(tok_field "$1" id_token)"
  local exp now; exp="$(claim_num "$(claims_of "$AT")" exp)"; now="$(date -u +%s)"
  [ -n "$exp" ] && [ "$exp" -gt $((now + 20)) ] || die "the '$1' access token has expired (Cognito's access tokens last 5 minutes): run  login $VERIFY_ID again, then repeat this step straight away"
}
need_stepup() { # <admin|member> -> AT RT IDT of a stored STEP-UP token: unexpired, carrying aws.cognito.signin.user.admin, and issued for the recorded account
  local want ac; need_token "$1-stepup"; ac="$(claims_of "$AT")"
  [[ " $(claim_str "$ac" scope) " == *" aws.cognito.signin.user.admin "* ]] || { rm -f "$(tok_file "$1-stepup")"; die "the stored '$1' step-up token does not carry aws.cognito.signin.user.admin (it was deleted): run  login $VERIFY_ID $1 --step-up"; }
  if [ "$1" = admin ]; then want="${ADMIN_SUB:-}"; else want="${MEMBER_SUB:-}"; fi
  [ -n "$want" ] && [ "$(claim_str "$ac" sub)" = "$want" ] || { rm -f "$(tok_file "$1-stepup")"; die "the stored '$1' step-up token is not for the recorded account (it was deleted): run  login $VERIFY_ID $1 --step-up"; }
}
token_post() { # <form body> [path, default /oauth2/token] -> HTTP code in $HTTP, body in private/resp.json (never printed)
  local cfg="$PRIV/curl.cfg" path="${2:-/oauth2/token}"; local sec; sec="$(cat "$CLIENT_SECRET_FILE")"
  : > "$cfg"; chmod 600 "$cfg"
  printf 'url = "%s%s"\nuser = "%s:%s"\nheader = "Content-Type: application/x-www-form-urlencoded"\ndata = "%s"\nsilent\nmax-time = 30\noutput = "%s"\nwrite-out = "%%{http_code}"\n' \
    "$AUTH_BASE" "$path" "$COGNITO_CLIENT_ID" "$sec" "$1" "$(lp "$PRIV/resp.json")" > "$cfg"
  unset sec
  HTTP="$(curl --config "$(lp "$cfg")" 2>/dev/null)" || HTTP=000
  rm -f "$cfg"
}
resp_error() { sed -n 's/.*"error":"\([A-Za-z_]*\)".*/\1/p' "$PRIV/resp.json" 2>/dev/null | head -1; }

# =============================================================================================================================================================
case "$CMD" in
create)
  : "${VERIFY_ADMIN_EMAIL:?export VERIFY_ADMIN_EMAIL=<a real inbox you control: the temporary password for the Administrator account is emailed there>}"
  : "${VERIFY_MEMBER_EMAIL:?export VERIFY_MEMBER_EMAIL=<a second, different real inbox you control>}"
  valid_verify_email "$VERIFY_ADMIN_EMAIL" || die "VERIFY_ADMIN_EMAIL must be one real address (the ADMIN_EMAIL rules: 64-character local part, 185-character domain, no reserved domains, no '+')"
  valid_verify_email "$VERIFY_MEMBER_EMAIL" || die "VERIFY_MEMBER_EMAIL must be one real address (the same rules, no '+')"
  [ "$(norm_email "$VERIFY_ADMIN_EMAIL")" != "$(norm_email "$VERIFY_MEMBER_EMAIL")" ] || die "the two mailboxes must be different addresses"
  PORT="${VERIFY_PORT:-8765}"; [[ "$PORT" =~ ^[0-9]{4,5}$ ]] && [ "$PORT" -ge 1024 ] && [ "$PORT" -le 65535 ] || die "VERIFY_PORT must be a port from 1024 to 65535"
  check_region_env; check_account
  VERIFY_ID="v$(date -u +%y%m%d%H%M)-$(openssl rand -hex 3)"
  NAME="$PROJECT-verify-$VERIFY_ID"; RUN_DIR="$RUNS_DIR/verify-$VERIFY_ID"; STATE="$RUN_DIR/state.env"; PRIV="$RUN_DIR/private"; REPORT="$RUN_DIR/report.txt"
  CALLBACK_URL="http://localhost:$PORT/callback"; SIGNED_OUT="http://localhost:$PORT/signed-out"
  say "verification $VERIFY_ID: Cognito only (one pool, one app client, one domain, up to a few users) in account ...${ACCOUNT_ID: -4}, $REGION. No EC2, RDS, S3 or IAM. The Administrator's temporary password is emailed to VERIFY_ADMIN_EMAIL now; later steps email both mailboxes."
  confirm "Create it?"
  mkdir -p "$PRIV"; chmod 700 "$RUN_DIR" "$PRIV"; : > "$REPORT"
  trap 'rc=$?; rm -f "$PRIV/call.json"; [ $rc -eq 0 ] || echo "STOPPED (exit $rc). Whatever was created is in $STATE and is removed by: bash ops/hosted-demo/verify-accounts-teardown.sh $VERIFY_ID" >&2' EXIT
  rec VERIFY_ID "$VERIFY_ID"; rec ACCOUNT_ID "$ACCOUNT_ID"; rec VERIFY_PORT_USED "$PORT"
  say "user pool (the hosted invitations pool: pool-lib.sh, one-day temporary password)"
  rec COGNITO_POOL_ID "$(invitation_pool_create "$NAME" 1 "http://localhost:$PORT" "$VERIFY_ID")"
  [[ "$COGNITO_POOL_ID" =~ ^ap-southeast-1_[A-Za-z0-9]+$ ]] || die "unexpected pool id format"
  say "confidential app client (callback $CALLBACK_URL; scopes: $LIFECYCLE_SCOPES, as the deployment)"
  read -r CID CSECRET <<<"$(app_client_create "$COGNITO_POOL_ID" "$NAME-client" "$CALLBACK_URL" "$SIGNED_OUT" "$LIFECYCLE_SCOPES")"
  [[ "$CID" =~ ^[a-z0-9]{10,40}$ ]] || die "unexpected client id format"
  [[ "$CSECRET" =~ ^[A-Za-z0-9]{20,80}$ ]] || die "unexpected client secret format"
  printf '%s' "$CSECRET" > "$PRIV/client-secret.txt"; unset CSECRET
  rec COGNITO_CLIENT_ID "$CID"
  say "domain prefix (managed login v2) with Cognito's own provided style (no branding review here)"
  PREFIX="hrpver-$(openssl rand -hex 5)"
  awsr cognito-idp create-user-pool-domain --user-pool-id "$COGNITO_POOL_ID" --domain "$PREFIX" --managed-login-version 2 >/dev/null
  rec COGNITO_DOMAIN_PREFIX "$PREFIX"
  BID="$(awsr cognito-idp create-managed-login-branding --user-pool-id "$COGNITO_POOL_ID" --client-id "$CID" --use-cognito-provided-values --query ManagedLoginBranding.ManagedLoginBrandingId --output text | tr -d '\r')"
  [[ "$BID" =~ ^[0-9a-f-]{36}$ ]] && rec COGNITO_BRANDING_ID "$BID"
  say "read-back: the pool and the client must be exactly the deployment's"
  PS="$(awsr cognito-idp describe-user-pool --user-pool-id "$COGNITO_POOL_ID" --query 'UserPool.[MfaConfiguration,UsernameAttributes[0],AutoVerifiedAttributes[0],AdminCreateUserConfig.AllowAdminCreateUserOnly,UserAttributeUpdateSettings.AttributesRequireVerificationBeforeUpdate[0],AccountRecoverySetting.RecoveryMechanisms[0].Name,Policies.PasswordPolicy.TemporaryPasswordValidityDays]' --output text | tr -d '\r' | tr '\t' ' ')"
  [ "$PS" = "OFF email email True email verified_email 1" ] || { echo "FAIL pool settings read back as: $PS"; die "the pool is not what the deployment creates; run the teardown"; }
  CS="$(awsr cognito-idp describe-user-pool-client --user-pool-id "$COGNITO_POOL_ID" --client-id "$CID" --query 'UserPoolClient.[AllowedOAuthFlows[0],AccessTokenValidity,IdTokenValidity,RefreshTokenValidity,EnableTokenRevocation,PreventUserExistenceErrors,length(AllowedOAuthScopes)]' --output text | tr -d '\r' | tr '\t' ' ')"
  [ "$CS" = "code 5 5 60 True ENABLED 2" ] || { echo "FAIL client settings read back as: $CS"; die "the app client is not what the deployment creates; run the teardown"; }
  SC="$(awsr cognito-idp describe-user-pool-client --user-pool-id "$COGNITO_POOL_ID" --client-id "$CID" --query 'UserPoolClient.AllowedOAuthScopes' --output text | tr -d '\r' | tr '\t' '\n' | sort | tr '\n' ' ')"
  [ "$SC" = "aws.cognito.signin.user.admin openid " ] || die "the client's scopes read back differently; run the teardown"
  echo "PASS pool and client read back identical to the hosted deployment (email sign-in, admin-create-only, verified-email recovery, verify-before-update for email, $LIFECYCLE_SCOPES, 5/5/60-minute tokens, revocation on)" | tee -a "$REPORT"
  say "the Administrator (check B: bootstrap): your real address, verified, Cognito emails the temporary password; created from a private input file, the address on no command line"
  ASUB="$(create_user "$(norm_email "$VERIFY_ADMIN_EMAIL")" no true | tr -d '\r')"
  [[ "$ASUB" =~ ^[0-9a-f-]{36}$ ]] || die "AdminCreateUser returned no valid subject ($(err_class)); run the teardown"
  rec_quiet ADMIN_SUB "$ASUB"
  say "verification $VERIFY_ID ready"
  echo "  mailboxes   : the Administrator's temporary password was emailed (check spam; Cognito's default sender can be slow)."
  echo "  next        : VERIFY_ADMIN_EMAIL, VERIFY_MEMBER_EMAIL and EXPECTED_ACCOUNT_ID stay exported; then  bash ops/hosted-demo/verify-accounts.sh login $VERIFY_ID admin"
  echo "  when done   : bash ops/hosted-demo/verify-accounts-teardown.sh $VERIFY_ID"
  ;;

login)
  use_verify "${1:-}"; WHO="${2:-}"; STEP="${3:-}"
  case "$WHO" in admin|member) ;; *) die "login <id> admin|member [--step-up]";; esac
  [ -z "$STEP" ] || [ "$STEP" = --step-up ] || die "the only option is --step-up"
  SCOPE="$ADMIN_SCOPES"; SLOT="$WHO"; [ -z "$STEP" ] || { SCOPE="$STEPUP_SCOPES"; SLOT="$WHO-stepup"; }
  rm -f "$PRIV/auth-code.txt"
  STATE_V="$(openssl rand -hex 16)"; printf '%s' "$STATE_V" > "$PRIV/login.state"
  NONCE="$(openssl rand -hex 16)"; printf '%s' "$NONCE" > "$PRIV/login.nonce"; chmod 600 "$PRIV/login.state" "$PRIV/login.nonce"   # the application sends a nonce on every sign-in and checks it in the ID token
  PROMPT="&prompt=login"                                                                                                       # every sign-in forces a fresh authentication, as the application does
  LOGIN_START="$(date -u +%s)"; AUTH_SKEW=60                                                                                    # the application accepts auth_time from (start - 60 s) to (now + 60 s)
  VERIFIER="$(openssl rand -base64 60 | tr '+/' '-_' | tr -d '=\n' | head -c 64)"
  CHALLENGE="$(printf '%s' "$VERIFIER" | openssl dgst -sha256 -binary | openssl base64 -A | tr '+/' '-_' | tr -d '=')"
  URL="$AUTH_BASE/oauth2/authorize?client_id=$COGNITO_CLIENT_ID&response_type=code&scope=$(urlenc_scope "$SCOPE")&redirect_uri=http%3A%2F%2Flocalhost%3A${VERIFY_PORT_USED:-8765}%2Fcallback&state=$STATE_V&nonce=$NONCE&code_challenge=$CHALLENGE&code_challenge_method=S256$PROMPT"
  say "sign in as the $WHO mailbox in a PRIVATE browser window (scope: $SCOPE). Waiting up to ${LOGIN_TIMEOUT}s on localhost:${VERIFY_PORT_USED:-8765} for the redirect."
  [ -z "$STEP" ] || echo "  (step-up: use the SAME private window as your earlier sign-in, so that a session already exists: prompt=login must make the page ask for the password again)"
  echo "  $URL"
  echo "  (first sign-in: use the emailed temporary password, then choose a new one of 12+ characters with upper, lower and a digit. The browser then lands on a page served by this script.)"
  LRC=0; node "$(lp "$CALLBACK_JS")" "${VERIFY_PORT_USED:-8765}" "$(lp "$PRIV/login.state")" "$(lp "$PRIV/auth-code.txt")" "$LOGIN_TIMEOUT" || LRC=$?
  CODE="$(cat "$PRIV/auth-code.txt" 2>/dev/null | tr -d '\r\n')"; rm -f "$PRIV/auth-code.txt" "$PRIV/login.state" "$PRIV/login.nonce"
  if [ "$LRC" -ne 0 ] || [[ "$CODE" == ERROR* ]] || [ -z "$CODE" ]; then fail "L-$SLOT" "sign-in did not complete (listener exit $LRC${CODE:+, ${CODE%% *} ${CODE#* }}); nothing was stored"; unset VERIFIER CODE; exit 1; fi
  token_post "grant_type=authorization_code&code=$CODE&redirect_uri=http%3A%2F%2Flocalhost%3A${VERIFY_PORT_USED:-8765}%2Fcallback&code_verifier=$VERIFIER"
  unset CODE VERIFIER
  if [ "$HTTP" != 200 ]; then fail "L-$SLOT" "the token endpoint answered HTTP $HTTP ($(resp_error)); nothing was stored"; rm -f "$PRIV/resp.json"; exit 1; fi
  mv "$PRIV/resp.json" "$(tok_file "$SLOT")"; chmod 600 "$(tok_file "$SLOT")"
  AT="$(tok_field "$SLOT" access_token)"; IDT="$(tok_field "$SLOT" id_token)"; RT="$(tok_field "$SLOT" refresh_token)"
  [ -n "$AT" ] && [ -n "$IDT" ] && [ -n "$RT" ] || { fail "L-$SLOT" "the token response lacked a token"; rm -f "$(tok_file "$SLOT")"; exit 1; }
  AC="$(claims_of "$AT")"; IC="$(claims_of "$IDT")"
  EXPECT_SUB="${ADMIN_SUB:-}"; EXPECT_EMAIL="$(norm_email "${VERIFY_ADMIN_EMAIL:-}")"
  if [ "$WHO" = member ]; then
    EXPECT_SUB="${MEMBER_SUB:-}"; EXPECT_EMAIL=""
    if [ -n "${VERIFY_MEMBER_EMAIL:-}" ]; then MEMBER_MAIL="$(norm_email "$VERIFY_MEMBER_EMAIL")"; EXPECT_EMAIL="$(member_email_now)"; fi
  fi
  [ -z "$STEP" ] || [ -n "$EXPECT_SUB" ] || fail "L-$SLOT" "a step-up is only meaningful for a recorded account: run the check that creates the $WHO first"
  [ -n "$EXPECT_SUB" ] || { info "L-$SLOT" "no recorded subject for '$WHO' yet (run the check that creates it first); the claims below are not compared"; }
  [ -z "$EXPECT_SUB" ] || { [ "$(claim_str "$IC" sub)" = "$EXPECT_SUB" ] && pass "L-$SLOT" "the ID token's subject is the recorded $WHO account" || fail "L-$SLOT" "the ID token's subject is NOT the recorded $WHO account"; }
  [ -z "$EXPECT_SUB" ] || { [ "$(claim_str "$AC" sub)" = "$EXPECT_SUB" ] && pass "L-$SLOT" "the access token's subject is the recorded $WHO account" || fail "L-$SLOT" "the access token's subject is NOT the recorded $WHO account"; }
  [ "$(claim_str "$IC" nonce)" = "$NONCE" ] && pass "L-$SLOT" "the ID token carries the nonce that was sent (the application refuses any other)" || fail "L-$SLOT" "the ID token's nonce is missing or is not the one sent"
  case "$(claim_str "$IC" iss)" in https://cognito-idp.*/"$COGNITO_POOL_ID") ISS_OK=1;; *) ISS_OK=0;; esac
  [ "$(claim_str "$IC" token_use)" = id ] && [ "$(claim_str "$IC" aud)" = "$COGNITO_CLIENT_ID" ] && [ "$ISS_OK" = 1 ] && pass "L-$SLOT" "the ID token is an ID token for this client (single audience) issued by this pool" || fail "L-$SLOT" "the ID token's token_use, audience or issuer is not this pool's and client's"
  AUTHT="$(claim_num "$IC" auth_time)"; NOWT="$(date -u +%s)"
  if [ -n "$STEP" ]; then
    if [ -z "$AUTHT" ]; then fail Q9 "the step-up ID token has NO auth_time: the application refuses it"
    elif [ "$AUTHT" -lt $((LOGIN_START - AUTH_SKEW)) ]; then fail Q9 "auth_time is older than this sign-in's start: prompt=login was NOT honoured (an earlier session was reused); the application refuses it"
    elif [ "$AUTHT" -gt $((NOWT + AUTH_SKEW)) ]; then fail Q9 "auth_time is in the future beyond the application's tolerance"
    else pass Q9 "the step-up ID token carries a fresh auth_time (after this sign-in began: the application accepts it)"; fi
    observe Q9 Q9-prompted "Did the page ask for the email and password AGAIN although this private window already held a session (prompt=login honoured)?"
  elif [ -z "$AUTHT" ]; then fail "L-$SLOT" "the ordinary ID token has NO auth_time: the application refuses it"
  elif [ "$AUTHT" -lt $((LOGIN_START - AUTH_SKEW)) ] || [ "$AUTHT" -gt $((NOWT + AUTH_SKEW)) ]; then fail "L-$SLOT" "auth_time is not from this sign-in (prompt=login not honoured, or the clocks differ): the application refuses it"
  else pass "L-$SLOT" "the ordinary ID token carries a fresh auth_time (the application accepts it)"; fi
  [ -z "$EXPECT_EMAIL" ] || { [ "$(claim_str "$IC" email)" = "$EXPECT_EMAIL" ] && pass "L-$SLOT" "the ID token's email is the expected address (not shown)" || info "L-$SLOT" "the ID token's email differs from the expected address (not shown)"; }
  [ "$(claim_str "$AC" token_use)" = access ] && [ "$(claim_num "$AC" exp)" -gt "$(date -u +%s)" ] && pass "L-$SLOT" "an access token was issued and is current (5-minute lifetime)" || fail "L-$SLOT" "the access token is not a current access token"
  HAS="$(printf '%s' "$(claim_str "$AC" scope)" | tr ' ' '\n' | grep -c '^aws.cognito.signin.user.admin$' || true)"
  if [ -n "$STEP" ]; then [ "$HAS" = 1 ] && pass "Q2" "the step-up access token carries aws.cognito.signin.user.admin (managed login v2, confidential client, code flow + PKCE accepted the scope)" || fail "Q2" "the step-up access token does NOT carry aws.cognito.signin.user.admin"
  else [ "$HAS" = 0 ] && pass "L-$SLOT" "an ordinary sign-in's access token does not carry the step-up scope" || fail "L-$SLOT" "an ordinary sign-in unexpectedly carries the step-up scope"; fi
  unset NONCE
  [ "$FAILED" -eq 0 ] || { rm -f "$(tok_file "$SLOT")"; out "L-$SLOT" INFO "a check failed: the tokens from this sign-in were DELETED, so no later step can use them"; exit 1; }
  info "L-$SLOT" "tokens stored privately (not shown); the refresh token is kept for the revocation checks"
  ;;

status)
  use_verify "${1:-}"
  echo "run $VERIFY_ID: pool ${COGNITO_POOL_ID:-none}, client ${COGNITO_CLIENT_ID:-none}, domain ${COGNITO_DOMAIN_PREFIX:-none}; accounts: admin $([ -n "${ADMIN_SUB:-}" ] && echo present || echo absent), member $([ -n "${MEMBER_SUB:-}" ] && echo present || echo absent) (subject identifiers are never printed)"
  for s in admin member admin-stepup member-stepup; do [ -s "$(tok_file "$s")" ] && echo "  tokens '$s': present (private, not shown)" || echo "  tokens '$s': none"; done
  ;;

report)
  use_verify "${1:-}"
  echo "== report for $VERIFY_ID (outcomes and error classes only: no address, subject, token or code)"; cat "$REPORT"
  echo "== the plan's ten questions"
  for q in 1 2 3 4 5 6 7 8 9 10; do
    echo "Q$q: $(grep -E "^Q$q (PASS|FAIL|INFO|OBSERVED)" "$REPORT" | sed "s/^Q$q //" | tr '\n' '|' | cut -c1-400)"
    grep -qE "^Q$q " "$REPORT" || echo "     (not run yet)"
  done
  ;;

check)
  use_verify "${1:-}"; NAME_C="${2:-}"; shift 2 || true
  [ -n "$NAME_C" ] || die "check <id> <name>"
  need_mailboxes
  run_check "$NAME_C"
  [ "$FAILED" -eq 0 ] || { echo "== $FAILED check(s) FAILED in this step (see the lines above; nothing else was changed)" >&2; exit 1; }
  ;;

*) die "usage: verify-accounts.sh create | login <id> admin|member [--step-up] | check <id> <name> | report <id> | status <id>   (see the header of this file)";;
esac
