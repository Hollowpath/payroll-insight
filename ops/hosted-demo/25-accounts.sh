#!/usr/bin/env bash
# CREATES two more synthetic Cognito users in the run's pool (USD 0 within the free tier, same as the Admin): demo-officer and demo-employee. Same handling as
# the Admin in 20-cognito.sh: invitation suppressed, no email or phone attribute, a random permanent password in a private file, nothing printed or put on a
# command line. It does NOT create or link any application account: the Admin does that in the application (docs/hosted-demo-runbook.md, section 18).
#   - the Officer's subject stays in private/officer.env; the `link-officer` stage of 40-stages.sh stages it to the bucket for one attempt at a time and removes it;
#   - the Employee's subject stays in the private directory for the Admin to paste into the authenticated link call (section 18).
# OPT-IN invitations run (INVITATIONS_USED=yes): the pool signs in by email, so the Officer's user is demo-officer@example.invalid (still operator-made, permanent password, no email),
# and NO Employee user is made here: the Admin adds the rehearsal Employee in the app (a real inbox you control) and sends the invitation from the Employee record.
# REAL-EMAIL ADMINISTRATOR RUN (launched with ADMIN_EMAIL): this script makes NO user at all. The Administrator, the Payroll Officer and every Employee are real inboxes invited through the
# application (Employees screen), so there is no operator-made Officer, no officer.env, no link-officer stage and no password file.
# Usage: 25-accounts.sh <run id>   (after 20-cognito.sh; once per run)
. "$(dirname "$0")/lib.sh"
check_region_env; check_account
pick_run "${1:-}"; load_state
[ "$ACCOUNT_ID" = "$EXPECTED_ACCOUNT_ID" ] || die "this run belongs to a different account"
within_time_box
umask 077
PRIV="$RUN_DIR/private"; mkdir -p "$PRIV"
[ -n "${COGNITO_POOL_ID:-}" ] || die "this run has no Cognito pool yet (run 20-cognito.sh first)"
[ -z "${COGNITO_OFFICER_USER:-}${COGNITO_EMPLOYEE_USER:-}" ] || die "this run already has its Officer and Employee users; run teardown to start over"
trap 'rc=$?; [ $rc -eq 0 ] || echo "STOPPED (exit $rc). Whatever was created is in $STATE and is removed by: bash ops/hosted-demo/90-teardown.sh $RUN_ID" >&2' EXIT

INV="${INVITATIONS_USED:-no}"
if [ "${ADMIN_EMAIL_REAL_USED:-}" = yes ]; then
  say "real-email Administrator run: no synthetic user is created. Nothing to do here."
  echo "NEXT: sign in as the Administrator (the temporary password was emailed by Cognito), then invite the Payroll Officer and the rehearsal Employee from the Employees screen. Runbook section 24."
  exit 0
fi
create_user() { # username state-key file-stem  -> sets SUB_OUT to the user's subject (not printed: rec and say write to stdout)
  local user="$1" key="$2" stem="$3" sub uid attrs=()
  if [ "$INV" = yes ]; then
    # Email-sign-in pool: the email is the browser sign-in name only. The subject comes from AdminCreateUser's own response and is what every follow-up admin call and the cleanup use.
    attrs=(--user-attributes "Name=email,Value=$user" Name=email_verified,Value=true)
    sub="$(awsr cognito-idp admin-create-user --user-pool-id "$COGNITO_POOL_ID" --username "$user" "${attrs[@]}" --message-action SUPPRESS \
      --query "User.Attributes[?Name=='sub'].Value | [0]" --output text | tr -d '\r')"
    [[ "$sub" =~ ^[0-9a-f-]{36}$ ]] || die "AdminCreateUser returned no valid subject for $user; run teardown"
    rec "$key" "$user"; rec_quiet "${key}_SUB" "$sub"; uid="$sub"
  else
    awsr cognito-idp admin-create-user --user-pool-id "$COGNITO_POOL_ID" --username "$user" --message-action SUPPRESS >/dev/null
    rec "$key" "$user"; uid="$user"
  fi
  printf '%s' "$(openssl rand -base64 30 | tr -dc 'A-Za-z0-9' | head -c 20)Aa1#" > "$PRIV/$stem-password.txt"
  printf '{"UserPoolId":"%s","Username":"%s","Password":"%s","Permanent":true}' "$COGNITO_POOL_ID" "$uid" "$(cat "$PRIV/$stem-password.txt")" > "$PRIV/set-password.json"
  awsr cognito-idp admin-set-user-password --cli-input-json "$(fileurl "$PRIV/set-password.json")" >/dev/null; rm -f "$PRIV/set-password.json"
  if [ "$INV" != yes ]; then
    sub="$(awsr cognito-idp admin-get-user --user-pool-id "$COGNITO_POOL_ID" --username "$user" --query "UserAttributes[?Name=='sub'].Value | [0]" --output text | tr -d '\r')"
    [[ "$sub" =~ ^[0-9a-f-]{36}$ ]] || die "unexpected subject format for $user"
  fi
  SUB_OUT="$sub"
}

if [ "$INV" = yes ]; then
  say "synthetic Payroll Officer user (demo-officer@example.invalid); no Employee user: the app creates that one through its invitation"
  create_user demo-officer@example.invalid COGNITO_OFFICER_USER officer; OFFICER_SUB="$SUB_OUT"
  printf 'OFFICER_SUB=%s\n' "$OFFICER_SUB" > "$PRIV/officer.env"
  rec OFFICER_SUB_SAVED yes
  say "accounts ready. The Officer signs in as demo-officer@example.invalid; the password is in $PRIV/officer-password.txt (local, deleted by teardown)"
  echo "NEXT: sign in as the Admin, create the Payroll Officer and the rehearsal Employee (a real inbox you control) in the Employees screen, link the Officer (link-officer stage), then send the Employee's invitation from the Employee record. Runbook section 24."
  exit 0
fi
say "synthetic Payroll Officer user (demo-officer)"
create_user demo-officer COGNITO_OFFICER_USER officer; OFFICER_SUB="$SUB_OUT"
say "synthetic Employee user (demo-employee)"
create_user demo-employee COGNITO_EMPLOYEE_USER employee; EMPLOYEE_SUB="$SUB_OUT"
[ "$OFFICER_SUB" != "$EMPLOYEE_SUB" ] || die "the two users have the same subject"

printf 'OFFICER_SUB=%s\n' "$OFFICER_SUB" > "$PRIV/officer.env"
printf '%s' "$EMPLOYEE_SUB" > "$PRIV/employee-sub.txt"
rec OFFICER_SUB_SAVED yes

say "accounts ready. Passwords: $PRIV/officer-password.txt and $PRIV/employee-password.txt. Employee subject: $PRIV/employee-sub.txt (all local, deleted by teardown)"
echo "NEXT: sign in as the Admin, create the Officer and the Employee in the Employees screen, then follow docs/hosted-demo-runbook.md section 18."
