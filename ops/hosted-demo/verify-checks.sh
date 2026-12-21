#!/usr/bin/env bash
# The individual checks of verify-accounts.sh (sourced by it; never run alone). Each prints PASS / FAIL / INFO / OBSERVED lines through pass, fail, info and out, which also write the
# report. Tags Q1..Q10 are the numbered questions of the "Cognito-only verification plan" in docs/hosted-account-management.md; B, I, D, T, R are the harness's own extra checks.
# A check FAILS only where the application's contract (that page) is broken; a provider behaviour the contract does not depend on is recorded as INFO with the error CLASS only.
# No address, subject, token, authorization code or emailed code is ever passed to pass/fail/info/out.

need_mailboxes() {
  [ -n "${VERIFY_ADMIN_EMAIL:-}" ] && [ -n "${VERIFY_MEMBER_EMAIL:-}" ] || die "export VERIFY_ADMIN_EMAIL and VERIFY_MEMBER_EMAIL (the same two addresses as at create)"
  valid_verify_email "$VERIFY_ADMIN_EMAIL" && valid_verify_email "$VERIFY_MEMBER_EMAIL" || die "VERIFY_ADMIN_EMAIL and VERIFY_MEMBER_EMAIL must be valid real addresses (the ADMIN_EMAIL rules)"
  ADMIN_MAIL="$(norm_email "$VERIFY_ADMIN_EMAIL")"; MEMBER_MAIL="$(norm_email "$VERIFY_MEMBER_EMAIL")"
}
member_email_now() { if [ "${EMAIL_CHANGED:-}" = yes ]; then plus_addr "$MEMBER_MAIL" "$CHANGE_TAG"; else printf '%s' "$MEMBER_MAIL"; fi; }
need_state() { local k; for k in "$@"; do [ -n "${!k:-}" ] || die "this step needs an earlier one first ($k is not recorded yet); see the order in the header of verify-accounts.sh"; done; }

observe() { # <tag> <key> <question> : an observation only you can make (a mailbox, a browser). VERIFY_OBSERVATIONS_FILE (key=y|n lines) answers non-interactively (offline tests). VERIFY_NONINTERACTIVE=1 forbids ANY terminal prompt: without an answer file the check FAILS instead of asking.
  local ans=""
  if [ -n "${VERIFY_OBSERVATIONS_FILE:-}" ]; then ans="$(sed -n "s/^$2=//p" "$VERIFY_OBSERVATIONS_FILE" | tail -1)"; [ -n "$ans" ] || { fail "$1" "no recorded answer for '$2' in the observations file"; return; }
  elif [ -z "${VERIFY_NONINTERACTIVE:-}" ] && [ -r /dev/tty ]; then printf '  ? %s [y/n] ' "$3" > /dev/tty; read -r ans < /dev/tty
  else fail "$1" "'$2' needs an operator at a terminal"; return; fi
  case "$ans" in y|Y|yes) out "$1" OBSERVED "yes: $3";; *) out "$1" FAIL "no: $3"; FAILED=$((FAILED+1));; esac
}
read_code() { # -> the emailed code in $CODE (from the file VERIFY_CODE_FILE, else a hidden prompt); never echoed, never in an argument
  CODE=""
  if [ -n "${VERIFY_CODE_FILE:-}" ]; then CODE="$(tr -d '\r\n ' < "$VERIFY_CODE_FILE")"
  elif [ -z "${VERIFY_NONINTERACTIVE:-}" ] && [ -r /dev/tty ]; then printf '  Enter the verification code from the email (hidden): ' > /dev/tty; read -rs CODE < /dev/tty; echo > /dev/tty
  else die "the code needs a terminal (or VERIFY_CODE_FILE=<a private file holding it>)"; fi
  [[ "$CODE" =~ ^[0-9]{4,8}$ ]] || die "that does not look like a Cognito verification code"
}
refresh_grant() { token_post "grant_type=refresh_token&refresh_token=$1"; GRANT_HTTP="$HTTP"; GRANT_ERR="$(resp_error)"; rm -f "$PRIV/resp.json"; }
baseline_token() { # <tag> <what> : BEFORE any invalidation test, the access token (GetUser) and its refresh token must each be shown to WORK; otherwise nothing is invalidated and the check stops
  get_user_with "$AT" && pass "$1" "baseline: $2 access token is accepted by Cognito (GetUser, which needs aws.cognito.signin.user.admin) before the test" \
    || { fail "$1" "baseline failed: $2 access token is not accepted before the test (class $(err_class)); nothing was invalidated, so the result would mean nothing. Sign in again with --step-up and repeat straight away"; return 1; }
  refresh_grant "$RT"; [ "$GRANT_HTTP" = 200 ] && pass "$1" "baseline: $2 refresh token produces tokens before the test" \
    || { fail "$1" "baseline failed: $2 refresh token does not produce tokens before the test (HTTP $GRANT_HTTP ${GRANT_ERR:-}); nothing was invalidated"; return 1; }
}
get_user_with() { # <access token> -> rc 0 when Cognito still accepts the token
  cog get-user "{\"AccessToken\":\"$1\"}" --query Username --output text >/dev/null; }

# ---- B: real-email bootstrap -------------------------------------------------------------------------------------------------------------------------------------
check_bootstrap() {
  need_mailboxes; need_state ADMIN_SUB
  local st; st="$(user_state "$ADMIN_SUB")" || { fail B "the Administrator cannot be read ($(err_class))"; return; }
  [ "$(field "$st" 4)" = true ] && pass B "email_verified=true on the Administrator, as the deployment creates it" || fail B "the Administrator's email is not verified"
  [ "$(field "$st" 3)" = "$ADMIN_MAIL" ] && pass B "the pool user's address is the real address given (compared, not shown)" || fail B "the pool user's address is not the one given"
  case "$(field "$st" 2)" in
    FORCE_CHANGE_PASSWORD) pass B "status FORCE_CHANGE_PASSWORD: invited, waiting for the first sign-in"
      observe B B-mail "Did the invitation email arrive at the ADMINISTRATOR mailbox with a temporary password and the site address?" ;;
    CONFIRMED) pass B "status CONFIRMED: the Administrator signed in with the emailed password and chose their own" ;;
    *) fail B "unexpected status '$(field "$st" 2)'" ;;
  esac
  [ "$(field "$st" 1)" = True ] && pass B "the account is enabled" || fail B "the account is not enabled"
}

# Live Cognito REJECTS a RESEND whose Username is the subject (InvalidParameterException) and accepts the account's sign-in address. The same safeguards as the application's provider apply before
# anything is sent: (1) the account read BY SUBJECT has that subject, is pending (FORCE_CHANGE_PASSWORD) and has email_verified=true; (2) the address Cognito holds is the expected one; (3) looking that
# address up (private JSON, never an argument) resolves to the SAME pending subject; only then RESEND with the address (private JSON), and (4) the answer's sub must equal the subject.
# rc 0 accepted, 1 refused or not attempted (RESEND_WHY says why when nothing was sent), 2 the answer named a different subject. The address never reaches a command line, report or log.
by_address() { cog admin-get-user "{\"UserPoolId\":\"$COGNITO_POOL_ID\",\"Username\":\"$1\"}" --query "$2" --output text; }
resend_member() { # <sub> <expected address> [extra JSON members, e.g. ,"DesiredDeliveryMediums":["EMAIL"]]
  local st addr got s1 st2 s2; RESEND_WHY=""
  st="$(user_state "$1")" || { RESEND_WHY="the account cannot be read by its subject ($(err_class)), so nothing was sent"; return 1; }
  s1="$(awsr cognito-idp admin-get-user --user-pool-id "$COGNITO_POOL_ID" --username "$1" --query "UserAttributes[?Name=='sub'].Value | [0]" --output text 2>/dev/null | tr -d '\r')"
  [ "$s1" = "$1" ] || { RESEND_WHY="the account read by subject carries a different subject, so nothing was sent"; return 1; }
  [ "$(field "$st" 2)" = FORCE_CHANGE_PASSWORD ] || { RESEND_WHY="the account is not pending (status $(field "$st" 2)), so nothing was sent"; return 1; }
  [ "$(field "$st" 4)" = true ] || { RESEND_WHY="email_verified is not true on the pending account, so nothing was sent"; return 1; }
  addr="$(field "$st" 3)"
  [ -n "$addr" ] && [ "$addr" = "$2" ] || { RESEND_WHY="the address Cognito holds for that subject is not the expected one, so nothing was sent"; return 1; }
  st2="$(by_address "$addr" "$Q_USER")" || { RESEND_WHY="the address does not resolve to an account ($(err_class)), so nothing was sent"; return 1; }
  [ "$(field "$st2" 2)" = FORCE_CHANGE_PASSWORD ] || { RESEND_WHY="the address resolves to an account that is not pending, so nothing was sent"; return 1; }
  s2="$(by_address "$addr" "UserAttributes[?Name=='sub'].Value | [0]")" || { RESEND_WHY="the address lookup failed ($(err_class)), so nothing was sent"; return 1; }
  [ "$s2" = "$1" ] || { RESEND_WHY="the address resolves to a DIFFERENT subject, so nothing was sent"; return 1; }
  got="$(cog admin-create-user "{\"UserPoolId\":\"$COGNITO_POOL_ID\",\"Username\":\"$addr\",\"MessageAction\":\"RESEND\"${3:-}}" --query "User.Attributes[?Name=='sub'].Value | [0]" --output text)" || return 1
  [ "$got" = "$1" ] || return 2
  return 0
}

# ---- I: invitation and resend -------------------------------------------------------------------------------------------------------------------------------------
check_invite() {
  need_mailboxes; need_state ADMIN_SUB
  local st sub rc
  if [ -z "${MEMBER_SUB:-}" ]; then
    sub="$(create_user "$MEMBER_MAIL" no true | tr -d '\r')" || true
    [[ "$sub" =~ ^[0-9a-f-]{36}$ ]] || { fail I "AdminCreateUser for the invited member failed ($(err_class))"; return; }
    rec_quiet MEMBER_SUB "$sub"; MEMBER_SUB="$sub"
    pass I "the member was invited the way the application does it: created with a verified real address, Cognito emails the temporary password"
  else info I "the member already exists (re-run)"; fi
  st="$(user_state "$MEMBER_SUB")" || { fail I "the member cannot be read ($(err_class))"; return; }
  if [ "$(field "$st" 2)" = FORCE_CHANGE_PASSWORD ]; then
    pass I "status FORCE_CHANGE_PASSWORD (pending first sign-in)"
    observe I I-mail "Did the invitation email arrive at the MEMBER mailbox with a temporary password?"
    resend_member "$MEMBER_SUB" "$(member_email_now)" ',"DesiredDeliveryMediums":["EMAIL"]' && rc=0 || rc=$?
    case "$rc" in
      0) pass I "RESEND accepted: subject, pending status and verified email checked, the address looked up (private JSON) to the same subject, and the answer named the same subject (what the application's resend does)"
         observe I I-resend "Did a SECOND invitation email arrive, and does the FIRST temporary password now fail at sign-in?" ;;
      2) fail I "RESEND answered for a DIFFERENT subject than the invited member: a resend must never reach or create another account" ;;
      *) fail I "RESEND was refused (${RESEND_WHY:-class $(err_class)}): the application's resend would fail (docs/hosted-account-lifecycle-contract.md section 7)" ;;
    esac
  elif [ "$(field "$st" 2)" = CONFIRMED ]; then
    pass I "status CONFIRMED: the member signed in and chose a password"
    resend_member "$MEMBER_SUB" "$(member_email_now)" \
      && info I "RESEND for an already-confirmed user was ACCEPTED (the application refuses this itself: NOT_PENDING)" || info I "RESEND for an already-confirmed user is not accepted: ${RESEND_WHY:-class $(err_class)}"
  else fail I "unexpected member status '$(field "$st" 2)'"; fi
}

# ---- D (Q4): duplicate-address rejection ---------------------------------------------------------------------------------------------------------------------------
check_duplicates() {
  need_mailboxes; need_state ADMIN_SUB MEMBER_SUB
  local sub cls st upper
  sub="$(create_user "$ADMIN_MAIL" yes true | tr -d '\r')" && [[ "$sub" =~ ^[0-9a-f-]{36}$ ]]; local rc=$?
  if [ "$rc" -ne 0 ]; then cls="$(err_class)"; pass Q4 "AdminCreateUser for an address that already has an account is refused by Cognito (class ${cls:-unknown})"
  else delete_user "$sub"; fail Q4 "AdminCreateUser created a SECOND user for an existing address: the provider does not reject duplicates on creation"; fi
  upper="$(printf '%s' "$ADMIN_MAIL" | tr 'a-z' 'A-Z')"
  sub="$(create_user "$upper" yes true | tr -d '\r')" && [[ "$sub" =~ ^[0-9a-f-]{36}$ ]]; rc=$?
  if [ "$rc" -ne 0 ]; then info Q4 "an upper-case variant of an existing address is refused too (class $(err_class)): the pool is case-insensitive"
  else delete_user "$sub"; info Q4 "an upper-case variant of an existing address was ACCEPTED as a new user: the application's lower-casing and its own claim check are what prevent it"; fi
  # Live Q4 (first run, kept in docs/hosted-account-lifecycle-contract.md section 8): Cognito ACCEPTS AdminUpdateUserAttributes for an address another account holds (verify-before-update leaves the
  # existing verified address unchanged), so only a lookup BEFORE the request stands between two accounts and one address. The application does that lookup (AdminGetUser by the new address;
  # any account holding it means nothing is requested). The harness does the same lookup, through a private JSON file, and does NOT send the duplicate update.
  local held
  if st="$(by_address "$ADMIN_MAIL" "$Q_USER")"; then
    held="$(by_address "$ADMIN_MAIL" "UserAttributes[?Name=='sub'].Value | [0]")" || held=""
    if [ "$held" = "$ADMIN_SUB" ]; then pass Q4 "the lookup of an address another account holds finds that account (the application's ADDRESS_IN_USE check): the duplicate email-change request is NOT sent"
    else fail Q4 "the lookup of the Administrator's address did not name the Administrator's subject: the guard cannot be relied on"; fi
  else fail Q4 "the lookup of an address another account holds found nothing ($(err_class)): the application's guard would let a duplicate email-change request through"; fi
  if [ "${VERIFY_RAW_DUPLICATE_UPDATE:-}" = 1 ]; then      # opt-in: re-observe Cognito's own behaviour (it mails a verification code to the held address)
    if cog admin-update-user-attributes "{\"UserPoolId\":\"$COGNITO_POOL_ID\",\"Username\":\"$MEMBER_SUB\",\"UserAttributes\":[{\"Name\":\"email\",\"Value\":\"$ADMIN_MAIL\"}]}" >/dev/null; then
      info Q4 "RAW PROBE: Cognito itself ACCEPTED another account's address as an email-change request (as seen live); the next check shows whether the verified address stayed"
    else info Q4 "RAW PROBE: Cognito itself refused another account's address (class $(err_class))"; fi
  else info Q4 "Cognito's own duplicate update was NOT sent (set VERIFY_RAW_DUPLICATE_UPDATE=1 to re-observe it)"; fi
  st="$(user_state "$MEMBER_SUB")" || { fail Q4 "the member cannot be read afterwards"; return; }
  if [ "$(field "$st" 3)" = "$(member_email_now)" ] && [ "$(field "$st" 4)" = true ]; then pass Q4 "the member's own address is unchanged and email_verified is still true after the duplicate attempt"
  elif [ "$(field "$st" 3)" = "$(member_email_now)" ]; then fail Q4 "the member's address is unchanged but email_verified is NO LONGER true after the duplicate attempt"
  else fail Q4 "the member's address CHANGED after the duplicate attempt"; fi
}

# ---- Q7: plus addressing and the sender -------------------------------------------------------------------------------------------------------------------------
check_plus() {
  need_mailboxes; need_state ADMIN_SUB
  local tag addr sub st
  tag="p$(openssl rand -hex 3)"; addr="$(plus_addr "$ADMIN_MAIL" "$tag")" || { fail Q7 "the address is too long to derive a plus address"; return; }
  sub="$(create_user "$addr" yes false | tr -d '\r')" && [[ "$sub" =~ ^[0-9a-f-]{36}$ ]]; local rc=$?
  if [ "$rc" -eq 0 ]; then
    st="$(user_state "$sub")"; pass Q7 "a plus-addressed login (local+tag@domain) is accepted as a separate account; status $(field "$st" 2)"
    delete_user "$sub"
  else fail Q7 "a plus-addressed address was refused (class $(err_class)); plus-addressed mailboxes cannot be used for this plan"; fi
  info Q7 "email sender: $(awsr cognito-idp describe-user-pool --user-pool-id "$COGNITO_POOL_ID" --query UserPool.EmailConfiguration.EmailSendingAccount --output text | tr -d '\r') (Cognito's default sender; its daily limit is documented by AWS and cannot be read through the API: stop and wait if emails stop arriving)"
}

# ---- Q1 / Q2: start a verified login-email change -----------------------------------------------------------------------------------------------------------------
check_email_change_start() {
  need_mailboxes; need_state ADMIN_SUB MEMBER_SUB
  local st tag new
  st="$(user_state "$MEMBER_SUB")" || { fail Q1 "the member cannot be read ($(err_class))"; return; }
  [ "$(field "$st" 2)" = CONFIRMED ] || { fail Q1 "the member has not signed in yet (status $(field "$st" 2)): run login for the member first"; return; }
  [ "${EMAIL_CHANGE_STARTED:-}" != yes ] || die "a change is already started in this run (confirm it, or tear down and start over)"
  tag="c$(openssl rand -hex 3)"; new="$(plus_addr "$MEMBER_MAIL" "$tag")" || { fail Q1 "the member address is too long to derive a plus address"; return; }
  # The backend's own guard first (AdminGetUser by the NEW address, private JSON): continue ONLY when Cognito answers UserNotFoundException. An account that holds the address, or a lookup that fails for any other reason, requests nothing.
  if by_address "$new" "$Q_USER" >/dev/null; then fail Q1 "the new address is already held by an account (the application answers ADDRESS_IN_USE): nothing was requested"; return; fi
  [ "$(err_class)" = UserNotFoundException ] || { fail Q1 "the lookup of the new address failed (class $(err_class)); nothing was requested"; return; }
  pass Q1 "the new address is free: the lookup answered UserNotFoundException, as the application requires before it requests a change"
  rec CHANGE_TAG "$tag"; rec EMAIL_CHANGE_STARTED yes
  # email_verified is deliberately NOT sent: the pool's verify-before-update setting must make Cognito hold the change (the application relies on exactly this)
  if cog admin-update-user-attributes "{\"UserPoolId\":\"$COGNITO_POOL_ID\",\"Username\":\"$MEMBER_SUB\",\"UserAttributes\":[{\"Name\":\"email\",\"Value\":\"$new\"}]}" >/dev/null; then
    pass Q1 "AdminUpdateUserAttributes on email was accepted"
  else fail Q1 "AdminUpdateUserAttributes on email was refused (class $(err_class))"; return; fi
  st="$(user_state "$MEMBER_SUB")" || { fail Q1 "the member cannot be read afterwards"; return; }
  if [ "$(field "$st" 3)" = "$MEMBER_MAIL" ] && [ "$(field "$st" 4)" = true ]; then pass Q1 "verify-before-update applies to AdminUpdateUserAttributes: the OLD address is still the account's address, still verified"
  elif [ "$(field "$st" 3)" = "$new" ]; then fail Q1 "Cognito applied the NEW address at once (verify-before-update did NOT hold the change): the application's contract is broken"
  else fail Q1 "the member's address is neither the old nor the new one"; fi
  observe Q1 Q1-mail "Did a verification code email arrive at the member mailbox for the NEW (plus-addressed) address, and NOT a second one for the old address?"
  observe Q1 Q1-old-signin "Does signing in with the OLD address still work while the change is pending (private window)?"
  if [ -s "$(tok_file member)" ]; then
    need_token member
    cog verify-user-attribute "{\"AccessToken\":\"$AT\",\"AttributeName\":\"email\",\"Code\":\"000000\"}" >/dev/null && fail Q2 "a wrong code was ACCEPTED" \
      || info Q2 "control: VerifyUserAttribute with an ORDINARY token (no step-up scope) and a wrong code is refused with class $(err_class) (a scope refusal is NotAuthorizedException; CodeMismatchException would mean the scope is not what blocks it)"
  else info Q2 "control skipped: no ordinary member token (login member first if you want the without-scope comparison)"; fi
}

# ---- Q2 / Q3: confirm with the step-up token --------------------------------------------------------------------------------------------------------------------
check_email_change_confirm() {
  need_mailboxes; need_state MEMBER_SUB CHANGE_TAG
  [ "${EMAIL_CHANGE_STARTED:-}" = yes ] || die "start the change first (check email-change-start)"
  local new st lookup
  new="$(plus_addr "$MEMBER_MAIL" "$CHANGE_TAG")"
  need_stepup member
  cog verify-user-attribute "{\"AccessToken\":\"$AT\",\"AttributeName\":\"email\",\"Code\":\"000000\"}" >/dev/null && fail Q2 "a deliberately wrong code was ACCEPTED by VerifyUserAttribute" \
    || info Q2 "a wrong code is refused with class $(err_class), and the change stays pending"
  st="$(user_state "$MEMBER_SUB")"; [ "$(field "$st" 3)" = "$MEMBER_MAIL" ] && pass Q3 "after the wrong code the old address is still the account's address" || fail Q3 "the address changed after a WRONG code"
  need_stepup member
  read_code; printf '%s' "$CODE" > "$PRIV/code.txt"
  if cog verify-user-attribute "{\"AccessToken\":\"$AT\",\"AttributeName\":\"email\",\"Code\":\"$CODE\"}" >/dev/null; then
    pass Q2 "VerifyUserAttribute succeeded with the step-up access token (aws.cognito.signin.user.admin through managed login v2, confidential client, code flow)"
    [ -n "$RT" ] && pass Q10 "VerifyUserAttribute works with an access token that was issued together with a refresh token to a confidential client (nothing was revoked before the confirmation, as the design requires)"
  else fail Q2 "VerifyUserAttribute was refused with the step-up token (class $(err_class)): the application's confirm step cannot work"; CODE=""; rm -f "$PRIV/code.txt"; return; fi
  CODE=""; rm -f "$PRIV/code.txt"
  st="$(user_state "$MEMBER_SUB")" || { fail Q3 "the member cannot be read afterwards"; return; }
  if [ "$(field "$st" 3)" = "$new" ] && [ "$(field "$st" 4)" = true ]; then pass Q3 "AdminGetUser now shows the new address with email_verified=true (what the application reads before it commits)"
  else fail Q3 "AdminGetUser does not show the new address as verified after the confirmation"; fi
  rec EMAIL_CHANGED yes
  cog admin-get-user "{\"UserPoolId\":\"$COGNITO_POOL_ID\",\"Username\":\"$MEMBER_MAIL\"}" --query Username --output text >/dev/null \
    && info Q3 "the OLD address still resolves to an account (class none): check the sign-in observation below" || pass Q3 "the old address no longer resolves to the account (class $(err_class))"
  lookup="$(cog admin-get-user "{\"UserPoolId\":\"$COGNITO_POOL_ID\",\"Username\":\"$new\"}" --query "UserAttributes[?Name=='sub'].Value | [0]" --output text)"
  [ "$lookup" = "$MEMBER_SUB" ] && pass Q3 "the new address resolves to the SAME account (same subject: the application's link is untouched)" || info Q3 "the new address does not resolve to the account by lookup (the application uses the subject, so this is informational)"
  observe Q3 Q3-signin "Is signing in with the OLD address refused and with the NEW address accepted, landing on the same account (private window)?"
}

# ---- Q5: suspension and reinstatement ----------------------------------------------------------------------------------------------------------------------------
check_suspend() {
  need_mailboxes; need_state MEMBER_SUB
  need_stepup member
  local st
  baseline_token Q5 "the member's step-up" || return
  awsr cognito-idp admin-disable-user --user-pool-id "$COGNITO_POOL_ID" --username "$MEMBER_SUB" >/dev/null 2>"$PRIV/call.err" && pass Q5 "AdminDisableUser accepted" || { fail Q5 "AdminDisableUser refused (class $(err_class))"; return; }
  rec SUSPENDED yes
  st="$(user_state "$MEMBER_SUB")"; [ "$(field "$st" 1)" = False ] && pass Q5 "the provider account shows Enabled=false" || fail Q5 "the provider account still shows enabled after AdminDisableUser"
  refresh_grant "$RT"; [ "$GRANT_HTTP" != 200 ] && pass Q5 "a refresh token no longer produces tokens once the account is disabled (HTTP $GRANT_HTTP ${GRANT_ERR:-})" || fail Q5 "the refresh token STILL produces tokens for a disabled account"
  get_user_with "$AT" && info Q5 "the already-issued access token is still accepted by Cognito after AdminDisableUser alone (expires within 5 minutes; the application ends its own sessions first)" || info Q5 "AdminDisableUser alone already makes the access token unusable (class $(err_class))"
  awsr cognito-idp admin-user-global-sign-out --user-pool-id "$COGNITO_POOL_ID" --username "$MEMBER_SUB" >/dev/null 2>"$PRIV/call.err" && pass Q5 "AdminUserGlobalSignOut accepted for the disabled account (the application's suspend order)" || fail Q5 "AdminUserGlobalSignOut refused (class $(err_class))"
  get_user_with "$AT" && info Q5 "the access token is STILL accepted after disable + global sign-out (bounded by its 5-minute life; the application's own session end is what protects the interval)" || pass Q5 "after disable + global sign-out the old access token is refused (class $(err_class))"
  observe Q5 Q5-signin "Is a NEW sign-in as the suspended member refused by Cognito (private window)?"
}
check_reinstate() {
  need_mailboxes; need_state MEMBER_SUB
  [ "${SUSPENDED:-}" = yes ] || die "suspend first (check suspend)"
  local st
  awsr cognito-idp admin-enable-user --user-pool-id "$COGNITO_POOL_ID" --username "$MEMBER_SUB" >/dev/null 2>"$PRIV/call.err" && pass Q5 "AdminEnableUser accepted" || { fail Q5 "AdminEnableUser refused (class $(err_class))"; return; }
  st="$(user_state "$MEMBER_SUB")"; [ "$(field "$st" 1)" = True ] && pass Q5 "the provider account shows Enabled=true again" || fail Q5 "the provider account is not enabled after AdminEnableUser"
  if [ -s "$(tok_file member-stepup)" ]; then local rt; rt="$(tok_field member-stepup refresh_token)"; refresh_grant "$rt"
    [ "$GRANT_HTTP" != 200 ] && pass Q5 "earlier tokens never come back: the old refresh token stays dead after reinstatement (HTTP $GRANT_HTTP ${GRANT_ERR:-})" || fail Q5 "the OLD refresh token works again after reinstatement"; rm -f "$(tok_file member-stepup)"; fi
  observe Q5 Q5-signin2 "Does a NEW sign-in as the reinstated member succeed again, on the same account (private window)?"
  rec SUSPENDED no
}

# ---- Q6: recovery -----------------------------------------------------------------------------------------------------------------------------------------------------
check_reset() {
  need_mailboxes; need_state ADMIN_SUB MEMBER_SUB
  local st sub tag addr
  st="$(user_state "$MEMBER_SUB")" || { fail Q6 "the member cannot be read"; return; }
  [ "$(field "$st" 2)" = CONFIRMED ] && [ "$(field "$st" 1)" = True ] || { fail Q6 "the member must be a confirmed, enabled account for the first case (status $(field "$st" 2))"; return; }
  awsr cognito-idp admin-reset-user-password --user-pool-id "$COGNITO_POOL_ID" --username "$MEMBER_SUB" >/dev/null 2>"$PRIV/call.err" && pass Q6 "AdminResetUserPassword accepted for a confirmed member with a verified email" || { fail Q6 "AdminResetUserPassword refused for a confirmed member (class $(err_class))"; return; }
  st="$(user_state "$MEMBER_SUB")"; [ "$(field "$st" 2)" = RESET_REQUIRED ] && pass Q6 "the member's status is RESET_REQUIRED" || info Q6 "the member's status after the reset is $(field "$st" 2)"
  observe Q6 Q6-mail "Did a password-reset code email arrive at the MEMBER mailbox (the member's current address)?"
  observe Q6 Q6-forgot "Does 'Forgot your password?' on the sign-in page complete with that code and then sign in to the SAME account (private window)? (afterwards run: login <id> member)"
  tag="n$(openssl rand -hex 3)"; addr="$(plus_addr "$ADMIN_MAIL" "$tag")"
  sub="$(create_user "$addr" yes false | tr -d '\r')"
  if [[ "$sub" =~ ^[0-9a-f-]{36}$ ]]; then
    awsr cognito-idp admin-reset-user-password --user-pool-id "$COGNITO_POOL_ID" --username "$sub" >/dev/null 2>"$PRIV/call.err" \
      && info Q6 "AdminResetUserPassword was ACCEPTED for a user WITHOUT a verified email (the application's reset says 'sends a code only if the person has a verified email')" \
      || pass Q6 "AdminResetUserPassword is refused for a user without a verified email (class $(err_class))"
    delete_user "$sub"
  else fail Q6 "could not create the unverified control user ($(err_class))"; fi
  tag="f$(openssl rand -hex 3)"; addr="$(plus_addr "$ADMIN_MAIL" "$tag")"
  sub="$(create_user "$addr" yes true | tr -d '\r')"
  if [[ "$sub" =~ ^[0-9a-f-]{36}$ ]]; then
    awsr cognito-idp admin-reset-user-password --user-pool-id "$COGNITO_POOL_ID" --username "$sub" >/dev/null 2>"$PRIV/call.err" \
      && info Q6 "AdminResetUserPassword is ACCEPTED for a user still in FORCE_CHANGE_PASSWORD" || info Q6 "AdminResetUserPassword is REFUSED for a user still in FORCE_CHANGE_PASSWORD (class $(err_class)): a pending invitation is recovered by a resend, not a reset"
    echo "  (a pending control user exists for the Administrator mailbox with the tag +$tag; its address is the Administrator's with that tag)"
    observe Q6 Q6-pending "Does 'Forgot your password?' deliver a code for that pending (FORCE_CHANGE_PASSWORD) control user, i.e. is recovery possible before the first sign-in?"
    delete_user "$sub"
  else fail Q6 "could not create the pending control user ($(err_class))"; fi
}

# ---- Q8 / T: token revocation -----------------------------------------------------------------------------------------------------------------------------------
check_revoke_endpoint() {
  need_state MEMBER_SUB
  need_stepup member
  local rt="$RT" at="$AT"
  baseline_token Q10 "the member's step-up" || return
  token_post "token=$rt" /oauth2/revoke; [ "$HTTP" = 200 ] && pass Q10 "the revocation endpoint (what the application's logout calls) accepted the refresh token" || { fail Q10 "the revocation endpoint answered HTTP $HTTP ($(resp_error))"; rm -f "$PRIV/resp.json"; return; }
  rm -f "$PRIV/resp.json"
  refresh_grant "$rt"; [ "$GRANT_HTTP" != 200 ] && pass Q10 "the revoked refresh token no longer produces tokens (HTTP $GRANT_HTTP ${GRANT_ERR:-})" || fail Q10 "the REVOKED refresh token still produces tokens"
  get_user_with "$at" && info Q10 "the access token issued with it is still accepted after revoking the refresh token (bounded by its 5-minute life): the application must not rely on revocation to end it" || pass Q10 "revoking the refresh token also makes the access token issued with it unusable (class $(err_class))"
  rm -f "$(tok_file member)" "$(tok_file member-stepup)"; info Q10 "the member's stored tokens were deleted"
}
check_global_signout() {
  need_state MEMBER_SUB
  need_stepup member
  local rt="$RT" at="$AT"
  baseline_token Q8 "the member's step-up" || return
  awsr cognito-idp admin-user-global-sign-out --user-pool-id "$COGNITO_POOL_ID" --username "$MEMBER_SUB" >/dev/null 2>"$PRIV/call.err" && pass Q8 "AdminUserGlobalSignOut accepted" || { fail Q8 "AdminUserGlobalSignOut refused (class $(err_class))"; return; }
  refresh_grant "$rt"; [ "$GRANT_HTTP" != 200 ] && pass Q8 "AdminUserGlobalSignOut revokes the refresh token as documented (HTTP $GRANT_HTTP ${GRANT_ERR:-})" || fail Q8 "the refresh token STILL works after AdminUserGlobalSignOut"
  get_user_with "$at" && info Q8 "the already-issued access token is still accepted after the global sign-out (bounded by its 5-minute life)" || pass Q8 "the already-issued access token is refused after the global sign-out (class $(err_class))"
  rm -f "$(tok_file member)" "$(tok_file member-stepup)"; info Q8 "the member's stored tokens were deleted"
}

run_check() {
  case "$1" in
    bootstrap) check_bootstrap;; invite) check_invite;; duplicates) check_duplicates;; plus) check_plus;;
    email-change-start) check_email_change_start;; email-change-confirm) check_email_change_confirm;;
    suspend) check_suspend;; reinstate) check_reinstate;; reset) check_reset;;
    revoke-endpoint) check_revoke_endpoint;; global-signout) check_global_signout;;
    *) die "unknown check '$1' (bootstrap | invite | duplicates | plus | email-change-start | email-change-confirm | suspend | reinstate | reset | revoke-endpoint | global-signout)";;
  esac
}
