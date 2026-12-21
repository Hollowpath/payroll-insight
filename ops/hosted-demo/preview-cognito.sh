#!/usr/bin/env bash
# CREATES a throwaway, COGNITO-ONLY pool so the owner can LOOK at Cognito's managed-login pages in the committed Payroll Insight branding (ops/hosted-demo/branding/) before any
# paid verification window: sign-in, first-time password setup and every step of password recovery. It makes no EC2, RDS, S3, IAM or SSM call and needs no run, host name or
# certificate. Resources: one Essentials user pool (the same email-sign-in, admin-create-only, verified-email-recovery settings the invitation pool uses), one confidential app
# client (its secret is never read), a prefix domain with managed login v2, the branding (created from the repository files and READ BACK; the script stops if Cognito serves AWS's
# default theme or drops a setting, exactly as the launch does), and one user with YOUR inbox as its email, in the "set a new password" state (invitation suppressed).
# Cognito sends no email by itself. It sends ONE email (the recovery code) to PREVIEW_EMAIL only when you press "Forgot your password?" in the browser.
# The temporary password goes to a private file; it is never printed or put on a command line. Teardown: bash ops/hosted-demo/preview-cognito-teardown.sh <preview id>
# Usage: PREVIEW_EMAIL=<an inbox you control> EXPECTED_ACCOUNT_ID=<12 digits> bash ops/hosted-demo/preview-cognito.sh      (ASSUME_YES=1 skips the question)
. "$(dirname "$0")/lib.sh"
. "$(dirname "$0")/branding-lib.sh"
: "${PREVIEW_EMAIL:?export PREVIEW_EMAIL=<an inbox you control: the recovery code is sent there>}"
[[ "$PREVIEW_EMAIL" =~ ^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}$ ]] || die "PREVIEW_EMAIL is not a plain email address"
case "${PREVIEW_EMAIL##*@}" in *.invalid|*.test|*.example|*.internal|*.localhost|example.com|example.org|example.net) die "PREVIEW_EMAIL must be a real inbox you can read: the recovery code is sent there, and $PREVIEW_EMAIL would never arrive" ;; esac
check_region_env; check_account
umask 077
PREVIEW_ID="p$(date -u +%y%m%d%H%M)-$(openssl rand -hex 3)"
NAME="$PROJECT-preview-$PREVIEW_ID"
RUN_DIR="$RUNS_DIR/preview-$PREVIEW_ID"; STATE="$RUN_DIR/state.env"; PRIV="$RUN_DIR/private"
CALLBACK="http://localhost/preview-callback"; SIGNED_OUT="http://localhost/preview-signed-out"    # Cognito allows http for localhost only; nothing listens there: the sign-in ends on a page that fails to load, with the code in its address
say "preview $PREVIEW_ID: Cognito only (one pool, one app client, one domain, one user) in account ...${ACCOUNT_ID: -4}, $REGION. No EC2, RDS, S3 or IAM. Cognito sends no email until you press 'Forgot your password?'; that one code email goes to $PREVIEW_EMAIL."
confirm "Create it?"
mkdir -p "$PRIV"; chmod 700 "$RUN_DIR" "$PRIV"
trap 'rc=$?; [ $rc -eq 0 ] || echo "STOPPED (exit $rc). Whatever was created is in $STATE and is removed by: bash ops/hosted-demo/preview-cognito-teardown.sh $PREVIEW_ID" >&2' EXIT
rec PREVIEW_ID "$PREVIEW_ID"; rec ACCOUNT_ID "$ACCOUNT_ID"

say "user pool (Essentials, MFA off, EMAIL sign-in, admin-create-only, verified-email recovery, temporary password valid 1 day)"
rec COGNITO_POOL_ID "$(awsr cognito-idp create-user-pool --pool-name "$NAME" --user-pool-tier ESSENTIALS --mfa-configuration OFF --deletion-protection INACTIVE \
  --username-attributes email --auto-verified-attributes email --email-configuration EmailSendingAccount=COGNITO_DEFAULT \
  --admin-create-user-config '{"AllowAdminCreateUserOnly":true}' --account-recovery-setting '{"RecoveryMechanisms":[{"Priority":1,"Name":"verified_email"}]}' \
  --policies '{"PasswordPolicy":{"MinimumLength":12,"RequireUppercase":true,"RequireLowercase":true,"RequireNumbers":true,"RequireSymbols":false,"TemporaryPasswordValidityDays":1}}' \
  --user-pool-tags "Project=$PROJECT,RunId=$PREVIEW_ID" --query UserPool.Id --output text | tr -d '\r')"
[[ "$COGNITO_POOL_ID" =~ ^ap-southeast-1_[A-Za-z0-9]+$ ]] || die "unexpected pool id format"

say "confidential app client (the secret stays in AWS; callback $CALLBACK)"
read -r CID _ <<<"$(awsr cognito-idp create-user-pool-client --user-pool-id "$COGNITO_POOL_ID" --client-name "$NAME-client" --generate-secret \
  --allowed-o-auth-flows code --allowed-o-auth-flows-user-pool-client --allowed-o-auth-scopes openid --callback-urls "$CALLBACK" --logout-urls "$SIGNED_OUT" \
  --supported-identity-providers COGNITO --prevent-user-existence-errors ENABLED --enable-token-revocation --query UserPoolClient.ClientId --output text | tr -d '\r')"
[[ "$CID" =~ ^[a-z0-9]{10,40}$ ]] || die "unexpected client id format"
rec COGNITO_CLIENT_ID "$CID"

say "domain prefix (managed login v2) and Payroll Insight branding"
PREFIX="hrpprev-$(openssl rand -hex 5)"
awsr cognito-idp create-user-pool-domain --user-pool-id "$COGNITO_POOL_ID" --domain "$PREFIX" --managed-login-version 2 >/dev/null
rec COGNITO_DOMAIN_PREFIX "$PREFIX"
apply_branding "$COGNITO_POOL_ID" "$COGNITO_CLIENT_ID"      # the committed files, read back; stops on a fallback to AWS defaults

say "one user, your inbox as the email, in the set-a-new-password state (invitation suppressed; the temporary password goes to a private file)"
printf '%s' "$(openssl rand -base64 30 | tr -dc 'A-Za-z0-9' | head -c 16)Aa1" > "$PRIV/temp-password.txt"
printf '{"UserPoolId":"%s","Username":"%s","UserAttributes":[{"Name":"email","Value":"%s"},{"Name":"email_verified","Value":"true"}],"TemporaryPassword":"%s","MessageAction":"SUPPRESS"}' \
  "$COGNITO_POOL_ID" "$PREVIEW_EMAIL" "$PREVIEW_EMAIL" "$(cat "$PRIV/temp-password.txt")" > "$PRIV/create-user.json"
SUB="$(awsr cognito-idp admin-create-user --cli-input-json "$(fileurl "$PRIV/create-user.json")" --query "User.Attributes[?Name=='sub'].Value | [0]" --output text | tr -d '\r')"
rm -f "$PRIV/create-user.json"
[[ "$SUB" =~ ^[0-9a-f-]{36}$ ]] || die "AdminCreateUser returned no valid subject; run the teardown"
rec_quiet COGNITO_USER_SUB "$SUB"      # kept so the teardown can address the user (an email-sign-in pool takes the subject, not the email, in admin calls)

URL="https://$PREFIX.auth.$REGION.amazoncognito.com/oauth2/authorize?client_id=$CID&response_type=code&scope=openid&redirect_uri=http%3A%2F%2Flocalhost%2Fpreview-callback"
printf '%s\n' "$URL" > "$RUN_DIR/preview-url.txt"
say "preview ready (id $PREVIEW_ID)"
echo "  sign-in page : $URL"
echo "                 (also in $RUN_DIR/preview-url.txt)"
echo "  sign in as   : $PREVIEW_EMAIL"
echo "  temporary pw : in $PRIV/temp-password.txt (open it locally; it is not printed). It sends you to the set-a-new-password page on the first sign-in."
echo "  a successful sign-in ends on http://localhost/preview-callback?code=..., a page that will not load: that is expected. The pages above it are what you are reviewing."
echo "  review       : docs/hosted-demo-runbook.md, section 24, 'Cognito-only preview'. Cognito's actual appearance stays UNVERIFIED until you have done it."
echo "NEXT WHEN DONE: bash ops/hosted-demo/preview-cognito-teardown.sh $PREVIEW_ID"
