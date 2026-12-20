#!/usr/bin/env bash
# STAND-IN for the Cognito part of the AWS CLI, used only by tests/test-verify-accounts-offline.sh (reached through fake-aws.sh when FAKE_COGNITO=1). It keeps a small, stateful model of
# ONE user pool in $FAKE_DIR/cog (users, pending email changes, the sign-out epoch, revoked tokens) so the verification harness can be exercised end to end WITHOUT contacting AWS. It models
# what the application's contract expects Cognito to do; FAKE_COG_QUIRK=<comma list> makes it misbehave on purpose so the harness can be shown to REPORT a deviation:
#   immediate-email (AdminUpdateUserAttributes applies at once)  dup-allowed (duplicates accepted)  no-scope-check (VerifyUserAttribute ignores the scope)
#   refresh-survives (a disabled account's refresh token still works)  signout-noop (global sign-out changes nothing)  resend-refused (RESEND refuses everything)  resend-other-account (RESEND answers with another subject)  address-resolves-elsewhere (AdminGetUser by address names another subject)  address-unresolvable (AdminGetUser by address finds nothing)  lookup-held (every address lookup finds an account)  lookup-fails (an address lookup errors)
# REAL BEHAVIOUR, always modelled (seen against live Cognito): RESEND accepts the account's sign-in ADDRESS as Username and refuses its SUBJECT (InvalidParameterException).
# Exit 99 = "not mine": fake-aws.sh then falls through to its own cases. Errors look like the real CLI's: "An error occurred (Class) when calling the Op operation: ...".
C="$FAKE_DIR/cog"; mkdir -p "$C/users"
args=("$@"); a="$*"
q() { [[ ",${FAKE_COG_QUIRK:-}," == *",$1,"* ]]; }
err() { echo "An error occurred ($1) when calling the $2 operation: $3" >&2; exit 254; }
opt() { local i; for ((i=0;i<${#args[@]};i++)); do [ "${args[$i]}" = "$1" ] && { printf '%s' "${args[$((i+1))]}"; return; }; done; }
sub_cmd() { local i; for ((i=0;i<${#args[@]};i++)); do [ "${args[$i]}" = cognito-idp ] && { printf '%s' "${args[$((i+1))]}"; return; }; done; }
CMD="$(sub_cmd)"
[ -n "$CMD" ] || exit 99
jfile() { local f; f="$(opt --cli-input-json)"; f="${f#file://}"; [ -n "$f" ] && [ -s "$f" ] && cat "$f"; }
jstr() { sed -n "s/.*\"$1\":\"\\([^\"]*\\)\".*/\\1/p" | head -1; }                       # first "key":"value" in the JSON on stdin
attr() { sed -n "s/.*{\"Name\":\"$1\",\"Value\":\"\\([^\"]*\\)\"}.*/\\1/p" | head -1; }  # one user attribute out of a UserAttributes list
lc() { printf '%s' "$1" | tr 'A-Z' 'a-z'; }
uget() { sed -n "s/^$2=//p" "$C/users/$1" 2>/dev/null | head -1; }
uset() { local f="$C/users/$1"; touch "$f"; grep -v "^$2=" "$f" > "$f.n" 2>/dev/null; printf '%s=%s\n' "$2" "$3" >> "$f.n"; mv "$f.n" "$f"; }
find_user() { # sub or email (case-insensitive) -> sub
  local k="$1" f; [ -f "$C/users/$k" ] && { printf '%s' "$k"; return 0; }
  for f in "$C"/users/*; do [ -f "$f" ] || continue; [ "$(sed -n 's/^email=//p' "$f" | head -1)" = "$(lc "$k")" ] && { basename "$f"; return 0; }; done; return 1
}
holder_of() { local f; for f in "$C"/users/*; do [ -f "$f" ] || continue; [ "$(sed -n 's/^email=//p' "$f" | head -1)" = "$(lc "$1")" ] && { basename "$f"; return 0; }; done; return 1; }
newsub() { local n; n="$(cat "$C/ctr" 2>/dev/null || echo 0)"; n=$((n+1)); echo "$n" > "$C/ctr"; printf '3c0ffee0-0000-4000-8000-%012d' "$n"; }
b64u() { openssl base64 -A | tr '+/' '-_' | tr -d '='; }
now() { date -u +%s; }
user_or_die() { local s; s="$(find_user "$1")" || err UserNotFoundException "$2" "User does not exist."; printf '%s' "$s"; }

pool_args() { cat "$C/pool.args" 2>/dev/null; }
case "$CMD" in
  create-user-pool)   [ "$(opt --pool-name)" ] || exit 99; echo "$a" > "$C/pool.args"; opt --pool-name > "$C/pool.name"; rm -f "$C/pool_deleted"; echo "ap-southeast-1_Tpool01" ;;
  create-user-pool-client) echo "$a" > "$C/client.args"; echo "t1client0123456789abcdef CLIENTSECRET0123456789ABCDEFGHIJ" ;;
  create-user-pool-domain) opt --domain > "$C/domain" ;;
  delete-user-pool-domain) [ -s "$C/domain" ] || err ResourceNotFoundException DeleteUserPoolDomain "domain does not exist"; rm -f "$C/domain" ;;
  describe-user-pool-domain) d="$(opt --domain)"; if [ -s "$C/domain" ] && [ "$(cat "$C/domain")" = "$d" ]; then echo ap-southeast-1_Tpool01; else echo None; fi ;;
  create-managed-login-branding) echo "11111111-2222-3333-4444-555555555555" ;;
  delete-managed-login-branding|delete-user-pool-client) : ;;
  list-user-pools) nm="$(printf '%s' "$a" | sed -n "s/.*Name=='\([^']*\)'.*/\1/p")"
    if [ ! -e "$C/pool_deleted" ] && [ -s "$C/pool.name" ] && [ "$(cat "$C/pool.name")" = "$nm" ]; then echo ap-southeast-1_Tpool01; else case "$a" in *"| [0]"*) echo None;; esac; fi ;;
  delete-user-pool) [ -s "$C/domain" ] && err InvalidParameterException DeleteUserPool "The user pool cannot be deleted while a domain is attached"; : > "$C/pool_deleted"; rm -rf "$C/users" ;;
  describe-user-pool)
    [ -e "$C/pool_deleted" ] && err ResourceNotFoundException DescribeUserPool "User pool does not exist."
    case "$a" in
      *UserPool.Name*) cat "$C/pool.name" ;;
      *UserPool.Domain*) if [ -s "$C/domain" ]; then cat "$C/domain"; else echo None; fi ;;
      *UserPool.Id*) echo ap-southeast-1_Tpool01 ;;
      *EmailSendingAccount*) echo COGNITO_DEFAULT ;;
      *MfaConfiguration*) p="$(pool_args)"
        d="$(printf '%s' "$p" | sed -n 's/.*TemporaryPasswordValidityDays":\([0-9]*\).*/\1/p')"
        v="$(printf '%s' "$p" | grep -o 'AttributesRequireVerificationBeforeUpdate=email' >/dev/null && echo email || echo None)"
        m="$(printf '%s' "$p" | grep -o -- '--mfa-configuration [A-Z]*' | cut -d' ' -f2)"
        un="$(printf '%s' "$p" | grep -o -- '--username-attributes [a-z]*' | cut -d' ' -f2)"; av="$(printf '%s' "$p" | grep -o -- '--auto-verified-attributes [a-z]*' | cut -d' ' -f2)"
        ad="$(printf '%s' "$p" | grep -q 'AllowAdminCreateUserOnly":true' && echo True || echo False)"
        rc="$(printf '%s' "$p" | grep -q 'Name":"verified_email' && echo verified_email || echo other)"
        printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "${m:-None}" "${un:-None}" "${av:-None}" "$ad" "$v" "$rc" "${d:-None}" ;;
      *) exit 99 ;;
    esac ;;
  describe-user-pool-client)
    p="$(cat "$C/client.args" 2>/dev/null)"
    case "$a" in
      *length\(AllowedOAuthScopes\)*) fl="$(printf '%s' "$p" | grep -o -- '--allowed-o-auth-flows [a-z]*' | cut -d' ' -f2)"
        n="$(printf '%s' "$p" | sed -n 's/.*--allowed-o-auth-scopes \(.*\) --callback-urls.*/\1/p' | wc -w)"
        at="$(printf '%s' "$p" | grep -o -- '--access-token-validity [0-9]*' | cut -d' ' -f2)"; it="$(printf '%s' "$p" | grep -o -- '--id-token-validity [0-9]*' | cut -d' ' -f2)"; rt="$(printf '%s' "$p" | grep -o -- '--refresh-token-validity [0-9]*' | cut -d' ' -f2)"
        rev="$(printf '%s' "$p" | grep -q -- '--enable-token-revocation' && echo True || echo False)"; pe="$(printf '%s' "$p" | grep -q -- '--prevent-user-existence-errors ENABLED' && echo ENABLED || echo LEGACY)"
        printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$fl" "$at" "$it" "$rt" "$rev" "$pe" "$n" ;;
      *"UserPoolClient.AllowedOAuthScopes"*) printf '%s' "$p" | sed -n 's/.*--allowed-o-auth-scopes \(.*\) --callback-urls.*/\1/p' | tr ' ' '\t'; echo ;;
      *) exit 99 ;;
    esac ;;
  admin-create-user)
    body="$(jfile)"; [ -n "$body" ] || exit 99
    un="$(printf '%s' "$body" | jstr Username)"; ma="$(printf '%s' "$body" | jstr MessageAction)"
    if [ "$ma" = RESEND ]; then
      if [[ "$un" =~ ^[0-9a-f-]{36}$ ]]; then err InvalidParameterException AdminCreateUser "1 validation error detected: Value at username failed to satisfy constraint (the subject is not accepted as the RESEND username)."; fi
      if q resend-refused; then err UserNotFoundException AdminCreateUser "User does not exist."; fi
      s="$(user_or_die "$un" AdminCreateUser)" || exit 254
      [ "$(uget "$s" status)" = FORCE_CHANGE_PASSWORD ] || err UnsupportedUserStateException AdminCreateUser "User is not in a pending state."
      echo "resend $s" >> "$C/mails"; if q resend-other-account; then echo "3c0ffee0-0000-4000-8000-999999999999"; else echo "$s"; fi; exit 0
    fi
    em="$(printf '%s' "$body" | attr email)"; ev="$(printf '%s' "$body" | attr email_verified)"; em="$(lc "${em:-$un}")"
    if ! q dup-allowed && holder_of "$em" >/dev/null; then err UsernameExistsException AdminCreateUser "An account with the given email already exists."; fi
    s="$(newsub)"; uset "$s" email "$em"; uset "$s" verified "${ev:-false}"; uset "$s" enabled True; uset "$s" status FORCE_CHANGE_PASSWORD; uset "$s" epoch 0
    printf '%s' "$body" | grep -q SUPPRESS || echo "invite $s" >> "$C/mails"
    echo "$s" ;;
  admin-get-user)
    un="$(opt --username)"; [ -n "$un" ] || un="$(jfile | jstr Username)"
    if [[ "$un" == *@* ]] && q lookup-fails; then err InternalErrorException AdminGetUser "Internal error."; fi
    if [[ "$un" == *@* ]] && q lookup-held; then un="$(basename "$(ls "$C"/users/* | head -1)")"; fi       # every address is held by the first account
    s="$(user_or_die "$un" AdminGetUser)" || exit 254
    if [[ "$un" == *@* ]] && q address-unresolvable; then err UserNotFoundException AdminGetUser "User does not exist."; fi
    if [[ "$un" == *@* ]] && q address-resolves-elsewhere; then case "$a" in *UserStatus*) ;; *) echo "3c0ffee0-0000-4000-8000-888888888888"; exit 0 ;; esac; fi
    case "$a" in *UserStatus*) printf '%s\t%s\t%s\t%s\n' "$(uget "$s" enabled)" "$(uget "$s" status)" "$(uget "$s" email)" "$(uget "$s" verified)" ;; *sub*) echo "$s" ;; *) echo "$s" ;; esac ;;
  admin-update-user-attributes)
    body="$(jfile)"; s="$(user_or_die "$(printf '%s' "$body" | jstr Username)" AdminUpdateUserAttributes)" || exit 254; ne="$(lc "$(printf '%s' "$body" | attr email)")"
    # LIVE BEHAVIOUR (Q4): a request for an address another account holds is ACCEPTED (nothing is refused); with verify-before-update the existing address stays and the change is pending.
    if q immediate-email; then uset "$s" email "$ne"; else uset "$s" pending "$ne"; echo "code $s" >> "$C/mails"; fi ;;
  verify-user-attribute)
    body="$(jfile)"; at="$(printf '%s' "$body" | jstr AccessToken)"; code="$(printf '%s' "$body" | jstr Code)"
    pl="$(printf '%s' "$at" | cut -d. -f2 | tr '_-' '/+')"; case $(( ${#pl} % 4 )) in 2) pl="$pl==";; 3) pl="$pl=";; esac; pl="$(printf '%s' "$pl" | openssl base64 -d -A 2>/dev/null)"
    s="$(printf '%s' "$pl" | jstr sub)"; [ -f "$C/users/$s" ] || err NotAuthorizedException VerifyUserAttribute "Invalid Access Token"
    if ! q no-scope-check && [[ "$pl" != *aws.cognito.signin.user.admin* ]]; then err NotAuthorizedException VerifyUserAttribute "Access Token does not have required scopes"; fi
    [ -n "$(uget "$s" pending)" ] || err ExpiredCodeException VerifyUserAttribute "Invalid code provided, please request a code again."
    [ "$code" = 424242 ] || err CodeMismatchException VerifyUserAttribute "Invalid verification code provided, please try again."
    uset "$s" email "$(uget "$s" pending)"; uset "$s" verified true; uset "$s" pending "" ;;
  get-user)
    body="$(jfile)"; at="$(printf '%s' "$body" | jstr AccessToken)"
    pl="$(printf '%s' "$at" | cut -d. -f2 | tr '_-' '/+')"; case $(( ${#pl} % 4 )) in 2) pl="$pl==";; 3) pl="$pl=";; esac; pl="$(printf '%s' "$pl" | openssl base64 -d -A 2>/dev/null)"
    [[ "$pl" == *aws.cognito.signin.user.admin* ]] || err NotAuthorizedException GetUser "Access Token does not have required scopes"   # GetUser needs the step-up scope, as in Cognito
    s="$(printf '%s' "$pl" | jstr sub)"; ep="$(printf '%s' "$pl" | sed -n 's/.*"ep":\([0-9]*\).*/\1/p')"; rn="$(printf '%s' "$pl" | sed -n 's/.*"rn":\([0-9]*\).*/\1/p')"
    [ -f "$C/users/$s" ] && [ "$ep" = "$(uget "$s" epoch)" ] && ! grep -qx "access $rn" "$C/revoked" 2>/dev/null || err NotAuthorizedException GetUser "Access Token has been revoked"
    echo "$s" ;;
  admin-disable-user) s="$(user_or_die "$(opt --username)" AdminDisableUser)" || exit 254; uset "$s" enabled False ;;
  admin-enable-user) s="$(user_or_die "$(opt --username)" AdminEnableUser)" || exit 254; uset "$s" enabled True ;;
  admin-user-global-sign-out) s="$(user_or_die "$(opt --username)" AdminUserGlobalSignOut)" || exit 254; q signout-noop || uset "$s" epoch "$(( $(uget "$s" epoch) + 1 ))" ;;
  admin-reset-user-password)
    s="$(user_or_die "$(opt --username)" AdminResetUserPassword)" || exit 254
    [ "$(uget "$s" verified)" = true ] || err InvalidParameterException AdminResetUserPassword "Cannot reset password for the user as there is no registered/verified email or phone_number"
    [ "$(uget "$s" status)" = CONFIRMED ] || err NotAuthorizedException AdminResetUserPassword "User password cannot be reset in the current state."
    uset "$s" status RESET_REQUIRED; echo "reset $s" >> "$C/mails" ;;
  admin-delete-user) s="$(user_or_die "$(opt --username)" AdminDeleteUser)" || exit 254; rm -f "$C/users/$s" ;;
  *) exit 99 ;;
esac
exit 0
