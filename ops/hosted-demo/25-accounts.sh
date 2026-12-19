#!/usr/bin/env bash
# LEGACY SYNTHETIC FLOW (EMPLOYEE_INVITATIONS off): CREATES two more synthetic Cognito users in the run's pool (USD 0 within the free tier, same as the Admin): demo-officer and
# demo-employee. Same handling as the Admin in 20-cognito.sh: invitation suppressed, no email or phone attribute, a random permanent password in a private file, nothing printed or put on a
# command line. It does NOT create or link any application account: the Admin does that in the application (docs/hosted-demo-runbook.md, section 18).
#   - the Officer's subject stays in private/officer.env; the `link-officer` stage of 40-stages.sh stages it to the bucket for one attempt at a time and removes it;
#   - the Employee's subject stays in the private directory for the Admin to paste into the authenticated link call (section 18).
# INVITATIONS RUN (EMPLOYEE_INVITATIONS=yes, which requires a real ADMIN_EMAIL at launch): this script makes NO user at all. The Administrator, the Payroll Officer and every Employee are
# real inboxes invited through the application (Employees screen), so there is no operator-made Officer, no officer.env, no link-officer stage and no password file.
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

if [ "${INVITATIONS_USED:-no}" = yes ]; then
  say "invitations run: no synthetic user is created. Nothing to do here."
  echo "NEXT: sign in as the Administrator (the temporary password was emailed by Cognito; if it did not arrive or has expired see docs/hosted-demo-runbook.md section 24, 'Initial Administrator invitation: recovery'), then invite the Payroll Officer and the rehearsal Employee from the Employees screen."
  exit 0
fi

create_user() { # username state-key file-stem  -> sets SUB_OUT to the user's subject (not printed: rec and say write to stdout)
  local user="$1" key="$2" stem="$3" sub
  awsr cognito-idp admin-create-user --user-pool-id "$COGNITO_POOL_ID" --username "$user" --message-action SUPPRESS >/dev/null
  rec "$key" "$user"
  printf '%s' "$(openssl rand -base64 30 | tr -dc 'A-Za-z0-9' | head -c 20)Aa1#" > "$PRIV/$stem-password.txt"
  printf '{"UserPoolId":"%s","Username":"%s","Password":"%s","Permanent":true}' "$COGNITO_POOL_ID" "$user" "$(cat "$PRIV/$stem-password.txt")" > "$PRIV/set-password.json"
  awsr cognito-idp admin-set-user-password --cli-input-json "$(fileurl "$PRIV/set-password.json")" >/dev/null; rm -f "$PRIV/set-password.json"
  sub="$(awsr cognito-idp admin-get-user --user-pool-id "$COGNITO_POOL_ID" --username "$user" --query "UserAttributes[?Name=='sub'].Value | [0]" --output text | tr -d '\r')"
  [[ "$sub" =~ ^[0-9a-f-]{36}$ ]] || die "unexpected subject format for $user"
  SUB_OUT="$sub"
}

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
