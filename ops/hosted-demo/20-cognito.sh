#!/usr/bin/env bash
# CREATES Cognito resources (USD 0 within the free tier per the pricing page; the plan's section 7). Same settings as the spike (smoke/cognito-aws.mjs):
# Essentials pool, MFA off, admin-create-only, one CONFIDENTIAL app client (code flow, scope openid, 5-minute ID/access tokens, 60-minute refresh,
# revocation on), a prefix domain with managed login v2, one synthetic Admin user. The callback and sign-out URLs come from DEMO_HOST (state.env).
# The client secret and the user's password go to files under .local/hosted-demo/<run>/private/ and, for the secret, to the bucket's secrets/ prefix; nothing is
# printed or put on a command line. Usage: 20-cognito.sh <run id>
. "$(dirname "$0")/lib.sh"
check_region_env; check_account
pick_run "${1:-}"; load_state
[ "$ACCOUNT_ID" = "$EXPECTED_ACCOUNT_ID" ] || die "this run belongs to a different account"
within_time_box
umask 077
PRIV="$RUN_DIR/private"; mkdir -p "$PRIV"
[ -z "${COGNITO_POOL_ID:-}" ] || die "this run already has a Cognito pool ($COGNITO_POOL_ID); run teardown to start over"
APP_ORIGIN="https://$DEMO_HOST_NAME"; CALLBACK="$APP_ORIGIN/api/auth/hosted/callback"; SIGNED_OUT="$APP_ORIGIN/login"
PREFIX="hrpdemo-$(openssl rand -hex 5)"
trap 'rc=$?; [ $rc -eq 0 ] || echo "STOPPED (exit $rc). Whatever was created is in $STATE and is removed by: bash ops/hosted-demo/90-teardown.sh $RUN_ID" >&2' EXIT

say "user pool (Essentials, MFA off, admin-create-only)"
rec COGNITO_POOL_ID "$(awsr cognito-idp create-user-pool --pool-name "$NAME" --user-pool-tier ESSENTIALS --mfa-configuration OFF --deletion-protection INACTIVE \
  --admin-create-user-config '{"AllowAdminCreateUserOnly":true}' --account-recovery-setting '{"RecoveryMechanisms":[{"Priority":1,"Name":"admin_only"}]}' \
  --policies '{"PasswordPolicy":{"MinimumLength":12,"RequireUppercase":true,"RequireLowercase":true,"RequireNumbers":true,"RequireSymbols":false,"TemporaryPasswordValidityDays":1}}' \
  --user-pool-tags "Project=$PROJECT" "RunId=$RUN_ID" --query UserPool.Id --output text | tr -d '\r')"
ISSUER="https://cognito-idp.$REGION.amazonaws.com/$COGNITO_POOL_ID"

say "confidential app client (callback $CALLBACK, sign-out $SIGNED_OUT)"
read -r CID CSECRET <<<"$(awsr cognito-idp create-user-pool-client --user-pool-id "$COGNITO_POOL_ID" --client-name "$NAME-client" --generate-secret \
  --allowed-o-auth-flows code --allowed-o-auth-flows-user-pool-client --allowed-o-auth-scopes openid --callback-urls "$CALLBACK" --logout-urls "$SIGNED_OUT" \
  --supported-identity-providers COGNITO --refresh-token-validity 60 --access-token-validity 5 --id-token-validity 5 \
  --token-validity-units '{"AccessToken":"minutes","IdToken":"minutes","RefreshToken":"minutes"}' --prevent-user-existence-errors ENABLED --enable-token-revocation \
  --query '[UserPoolClient.ClientId,UserPoolClient.ClientSecret]' --output text | tr -d '\r')"
printf '%s' "$CSECRET" > "$PRIV/client-secret.txt"; unset CSECRET
rec COGNITO_CLIENT_ID "$CID"

say "domain prefix (managed login v2) and branding"
awsr cognito-idp create-user-pool-domain --user-pool-id "$COGNITO_POOL_ID" --domain "$PREFIX" --managed-login-version 2 >/dev/null
rec COGNITO_DOMAIN_PREFIX "$PREFIX"
rec COGNITO_BRANDING_ID "$(awsr cognito-idp create-managed-login-branding --user-pool-id "$COGNITO_POOL_ID" --client-id "$COGNITO_CLIENT_ID" --use-cognito-provided-values --query ManagedLoginBranding.ManagedLoginBrandingId --output text | tr -d '\r')"

say "one synthetic Admin user (invitation suppressed, no email or phone attribute, permanent password in a private file)"
USERNAME="demo-admin"
awsr cognito-idp admin-create-user --user-pool-id "$COGNITO_POOL_ID" --username "$USERNAME" --message-action SUPPRESS >/dev/null
rec COGNITO_USER_NAME "$USERNAME"
printf '%s' "$(openssl rand -base64 30 | tr -dc 'A-Za-z0-9' | head -c 20)Aa1#" > "$PRIV/admin-password.txt"
printf '{"UserPoolId":"%s","Username":"%s","Password":"%s","Permanent":true}' "$COGNITO_POOL_ID" "$USERNAME" "$(cat "$PRIV/admin-password.txt")" > "$PRIV/set-password.json"
awsr cognito-idp admin-set-user-password --cli-input-json "$(fileurl "$PRIV/set-password.json")" >/dev/null; rm -f "$PRIV/set-password.json"
SUB="$(awsr cognito-idp admin-get-user --user-pool-id "$COGNITO_POOL_ID" --username "$USERNAME" --query "UserAttributes[?Name=='sub'].Value | [0]" --output text | tr -d '\r')"

# What the host needs, in the one object that is removed as soon as the host has read it. Values are format-checked so the file can be sourced safely.
[[ "$COGNITO_CLIENT_ID" =~ ^[a-z0-9]{10,40}$ ]] || die "unexpected client id format"
[[ "$SUB" =~ ^[0-9a-f-]{36}$ ]] || die "unexpected subject format"
[[ "$(cat "$PRIV/client-secret.txt")" =~ ^[A-Za-z0-9]{20,80}$ ]] || die "unexpected client secret format"
{ echo "COGNITO_ISSUER=$ISSUER"; echo "COGNITO_CLIENT_ID=$COGNITO_CLIENT_ID"; echo "COGNITO_CLIENT_SECRET=$(cat "$PRIV/client-secret.txt")"
  echo "COGNITO_DOMAIN_HOST=$PREFIX.auth.$REGION.amazoncognito.com"; echo "ADMIN_SUB=$SUB"; } > "$PRIV/cognito.env"
awsr s3 cp "$(lp "$PRIV/cognito.env")" "s3://$BUCKET/secrets/cognito.env" --only-show-errors
rec COGNITO_ENV_UPLOADED yes
say "Cognito ready. Callback $CALLBACK ; sign-out $SIGNED_OUT ; the Admin's password is in $PRIV/admin-password.txt (local, deleted by teardown)"
echo "NEXT: bash ops/hosted-demo/30-certificate.sh $RUN_ID"
