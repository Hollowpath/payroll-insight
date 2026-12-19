#!/usr/bin/env bash
# CREATES Cognito resources (USD 0 within the free tier per the pricing page; the plan's section 7). Same settings as the spike (smoke/cognito-aws.mjs):
# Essentials pool, MFA off, admin-create-only, one CONFIDENTIAL app client (code flow, scope openid, 5-minute ID/access tokens, 60-minute refresh,
# revocation on), a prefix domain with managed login v2, one synthetic Admin user. The callback and sign-out URLs come from DEMO_HOST (state.env).
# OPT-IN (EMPLOYEE_INVITATIONS=yes at launch, recorded as INVITATIONS_USED): the pool is instead created for Employee invitations: email as the sign-in name (fixed at creation),
# admin-only user creation, verified-email recovery, an invitation email that points to the demo site, and a temporary-password validity equal to the app's invitation expiry
# (INVITATION_VALIDITY_DAYS_USED). Right after the pool exists the host role gets the eight account-lifecycle actions (lib.sh LIFECYCLE_ACTIONS) on that exact pool ARN, as a second inline policy
# (derived name, so teardown removes it even after a partial launch). The grant is the eight account-lifecycle actions (lib.sh LIFECYCLE_ACTIONS). The pool also holds a login-email change until the NEW
# address is verified (--user-attribute-update-settings AttributesRequireVerificationBeforeUpdate=email), and the app client may also request the scope aws.cognito.signin.user.admin, which the account
# holder's own step-up sign-in needs to confirm that code (VerifyUserAttribute takes the holder's access token). By default the bootstrap Admin is created here, operator-side, with a permanent
# password and no invitation email.
# REAL-EMAIL BOOTSTRAP (ADMIN_EMAIL=<real inbox>, given again here; only with the opt-in): the Administrator is created with that address, marked verified, and Cognito itself emails the temporary
# password: no password is generated, stored or set by this script, and the address goes only into the private cognito.env (for the one provision-admin command), never into state.env or run.env.
# The client secret and the user's password go to files under .local/hosted-demo/<run>/private/ and, for the secret, to the bucket's secrets/ prefix; nothing is
# printed or put on a command line. Usage: 20-cognito.sh <run id>
. "$(dirname "$0")/lib.sh"
. "$(dirname "$0")/branding-lib.sh"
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

INV="${INVITATIONS_USED:-no}"
REAL=no
if [ -n "${ADMIN_EMAIL:-}" ] || [ "${ADMIN_EMAIL_REAL_USED:-}" = yes ]; then
  [ "$INV" = yes ] || die "ADMIN_EMAIL belongs to the invitations mode, which this run was not launched with"
  [ "${ADMIN_EMAIL_REAL_USED:-}" = yes ] || die "this run was launched without ADMIN_EMAIL; the Administrator cannot be switched to a real address now (run teardown to start over)"
  [ -n "${ADMIN_EMAIL:-}" ] || die "this run was launched for a real-email Administrator: give ADMIN_EMAIL again (it is deliberately not stored)"
  valid_real_email "$ADMIN_EMAIL" || die "ADMIN_EMAIL must be one real, deliverable address"
  REAL=yes
fi
if [ "$INV" = yes ]; then
  DAYS="${INVITATION_VALIDITY_DAYS_USED:-}"; [[ "$DAYS" =~ ^[1-7]$ ]] || die "the run has no valid invitation validity recorded"
  [ -n "${ROLE_CREATED:-}" ] || die "the host role does not exist (the launch did not finish creating it): nothing to grant"
  say "user pool (Essentials, MFA off, EMAIL sign-in, admin-create-only, verified-email recovery, temporary password valid $DAYS day(s), invitation points to $APP_ORIGIN/)"
  INVITE_CFG="$(printf '{"AllowAdminCreateUserOnly":true,"InviteMessageTemplate":{"EmailSubject":"Your Payroll Insight demo sign-in","EmailMessage":"You have been invited to the Payroll Insight demo at %s/ . Sign in with this email address ({username}) and the temporary password {####} . You will choose your own password the first time you sign in. The temporary password works for %s day(s); if it has expired, ask the administrator to send the invitation again."}}' "$APP_ORIGIN" "$DAYS")"
  rec COGNITO_POOL_ID "$(awsr cognito-idp create-user-pool --pool-name "$NAME" --user-pool-tier ESSENTIALS --mfa-configuration OFF --deletion-protection INACTIVE \
    --username-attributes email --auto-verified-attributes email --email-configuration EmailSendingAccount=COGNITO_DEFAULT \
    --admin-create-user-config "$INVITE_CFG" --account-recovery-setting '{"RecoveryMechanisms":[{"Priority":1,"Name":"verified_email"}]}' \
    --policies "{\"PasswordPolicy\":{\"MinimumLength\":12,\"RequireUppercase\":true,\"RequireLowercase\":true,\"RequireNumbers\":true,\"RequireSymbols\":false,\"TemporaryPasswordValidityDays\":$DAYS}}" \
    --user-attribute-update-settings AttributesRequireVerificationBeforeUpdate=email \
    --user-pool-tags "Project=$PROJECT,RunId=$RUN_ID" --query UserPool.Id --output text | tr -d '\r')"
  say "host role: the eight account-lifecycle Cognito actions on this pool only (second inline policy $INVITE_POLICY_NAME; the S3 and optional Bedrock statements are untouched)"
  invitation_policy_json "$COGNITO_POOL_ID" > "$RUN_DIR/invitations.json"
  awsr iam put-role-policy --role-name "$ROLE_NAME" --policy-name "$INVITE_POLICY_NAME" --policy-document "$(fileurl "$RUN_DIR/invitations.json")"
  rec ROLE_INVITATIONS_PUT "$INVITE_POLICY_NAME"
else
say "user pool (Essentials, MFA off, admin-create-only)"
rec COGNITO_POOL_ID "$(awsr cognito-idp create-user-pool --pool-name "$NAME" --user-pool-tier ESSENTIALS --mfa-configuration OFF --deletion-protection INACTIVE \
  --admin-create-user-config '{"AllowAdminCreateUserOnly":true}' --account-recovery-setting '{"RecoveryMechanisms":[{"Priority":1,"Name":"admin_only"}]}' \
  --policies '{"PasswordPolicy":{"MinimumLength":12,"RequireUppercase":true,"RequireLowercase":true,"RequireNumbers":true,"RequireSymbols":false,"TemporaryPasswordValidityDays":1}}' \
  --user-pool-tags "Project=$PROJECT,RunId=$RUN_ID" --query UserPool.Id --output text | tr -d '\r')"
fi
ISSUER="https://cognito-idp.$REGION.amazonaws.com/$COGNITO_POOL_ID"

say "confidential app client (callback $CALLBACK, sign-out $SIGNED_OUT)"
# The sign-in scope: openid only, as the spike. In the lifecycle mode the holder's own step-up sign-in (the app asks for it only on /account/email) also needs aws.cognito.signin.user.admin, because
# VerifyUserAttribute takes the holder's access token and Cognito accepts it only with that scope. It lets a signed-in person act on their OWN account through Cognito's self-service API; the pool's
# verify-before-update setting still keeps a changed address unverified until its code is confirmed, and no custom or other attribute exists.
SCOPES="openid"; [ "$INV" != yes ] || SCOPES="openid aws.cognito.signin.user.admin"
read -r CID CSECRET <<<"$(awsr cognito-idp create-user-pool-client --user-pool-id "$COGNITO_POOL_ID" --client-name "$NAME-client" --generate-secret \
  --allowed-o-auth-flows code --allowed-o-auth-flows-user-pool-client --allowed-o-auth-scopes $SCOPES --callback-urls "$CALLBACK" --logout-urls "$SIGNED_OUT" \
  --supported-identity-providers COGNITO --refresh-token-validity 60 --access-token-validity 5 --id-token-validity 5 \
  --token-validity-units '{"AccessToken":"minutes","IdToken":"minutes","RefreshToken":"minutes"}' --prevent-user-existence-errors ENABLED --enable-token-revocation \
  --query '[UserPoolClient.ClientId,UserPoolClient.ClientSecret]' --output text | tr -d '\r')"
printf '%s' "$CSECRET" > "$PRIV/client-secret.txt"; unset CSECRET
rec COGNITO_CLIENT_ID "$CID"

say "domain prefix (managed login v2) and Payroll Insight branding"
awsr cognito-idp create-user-pool-domain --user-pool-id "$COGNITO_POOL_ID" --domain "$PREFIX" --managed-login-version 2 >/dev/null
rec COGNITO_DOMAIN_PREFIX "$PREFIX"
# Payroll Insight's own managed-login style (sign-in, first-time password change, every recovery step), from ops/hosted-demo/branding/. Never AWS's default theme; read back and checked.
apply_branding "$COGNITO_POOL_ID" "$COGNITO_CLIENT_ID"

if [ "$REAL" = yes ]; then
  say "the Administrator: your real address, marked verified; Cognito emails the temporary password (valid $DAYS day(s)); no password is created or stored here"
  # The address is the browser sign-in name only. Everything afterwards uses the subject from the create response. The invitation is NOT suppressed: the pool's message names the demo site.
  SUB="$(awsr cognito-idp admin-create-user --user-pool-id "$COGNITO_POOL_ID" --username "$ADMIN_EMAIL" --user-attributes "Name=email,Value=$ADMIN_EMAIL" Name=email_verified,Value=true \
    --desired-delivery-mediums EMAIL --query "User.Attributes[?Name=='sub'].Value | [0]" --output text | tr -d '\r')"
  [[ "$SUB" =~ ^[0-9a-f-]{36}$ ]] || die "AdminCreateUser returned no valid subject for the Administrator; run teardown"
  rec COGNITO_USER_NAME bootstrap-admin; rec_quiet COGNITO_USER_SUB "$SUB"      # a label only: the address is deliberately not recorded; teardown deletes by the subject
else
say "one synthetic Admin user (invitation suppressed, no email or phone attribute, permanent password in a private file)"
USERNAME="demo-admin"; USER_ATTRS=()
# An email-sign-in pool takes the email address as the username. The bootstrap Admin keeps its operator-side path: a permanent password, no invitation email (example.invalid never delivers).
if [ "$INV" = yes ]; then USERNAME="demo-admin@example.invalid"; USER_ATTRS=(--user-attributes "Name=email,Value=$USERNAME" Name=email_verified,Value=true); fi
USER_ID="$USERNAME"
if [ "$INV" = yes ]; then
  # In an email-sign-in pool the email is only the BROWSER sign-in name. Every follow-up admin call and the cleanup use the stable identifier (sub) that AdminCreateUser returns.
  SUB="$(awsr cognito-idp admin-create-user --user-pool-id "$COGNITO_POOL_ID" --username "$USERNAME" "${USER_ATTRS[@]}" --message-action SUPPRESS \
    --query "User.Attributes[?Name=='sub'].Value | [0]" --output text | tr -d '\r')"
  [[ "$SUB" =~ ^[0-9a-f-]{36}$ ]] || die "AdminCreateUser returned no valid subject for the Admin user; run teardown"
  rec COGNITO_USER_NAME "$USERNAME"; rec_quiet COGNITO_USER_SUB "$SUB"; USER_ID="$SUB"
else
  awsr cognito-idp admin-create-user --user-pool-id "$COGNITO_POOL_ID" --username "$USERNAME" ${USER_ATTRS[@]+"${USER_ATTRS[@]}"} --message-action SUPPRESS >/dev/null
  rec COGNITO_USER_NAME "$USERNAME"
fi
printf '%s' "$(openssl rand -base64 30 | tr -dc 'A-Za-z0-9' | head -c 20)Aa1#" > "$PRIV/admin-password.txt"
printf '{"UserPoolId":"%s","Username":"%s","Password":"%s","Permanent":true}' "$COGNITO_POOL_ID" "$USER_ID" "$(cat "$PRIV/admin-password.txt")" > "$PRIV/set-password.json"
awsr cognito-idp admin-set-user-password --cli-input-json "$(fileurl "$PRIV/set-password.json")" >/dev/null; rm -f "$PRIV/set-password.json"
fi
[ "$INV" = yes ] || SUB="$(awsr cognito-idp admin-get-user --user-pool-id "$COGNITO_POOL_ID" --username "$USERNAME" --query "UserAttributes[?Name=='sub'].Value | [0]" --output text | tr -d '\r')"

# What the host needs, in the one object that is removed as soon as the host has read it. Values are format-checked so the file can be sourced safely.
[[ "$COGNITO_CLIENT_ID" =~ ^[a-z0-9]{10,40}$ ]] || die "unexpected client id format"
[[ "$SUB" =~ ^[0-9a-f-]{36}$ ]] || die "unexpected subject format"
[[ "$(cat "$PRIV/client-secret.txt")" =~ ^[A-Za-z0-9]{20,80}$ ]] || die "unexpected client secret format"
{ echo "COGNITO_ISSUER=$ISSUER"; echo "COGNITO_CLIENT_ID=$COGNITO_CLIENT_ID"; echo "COGNITO_CLIENT_SECRET=$(cat "$PRIV/client-secret.txt")"
  echo "COGNITO_DOMAIN_HOST=$PREFIX.auth.$REGION.amazoncognito.com"; echo "ADMIN_SUB=$SUB"
  [ "$REAL" != yes ] || echo "ADMIN_EMAIL=$ADMIN_EMAIL"; } > "$PRIV/cognito.env"
awsr s3 cp "$(lp "$PRIV/cognito.env")" "s3://$BUCKET/secrets/cognito.env" --only-show-errors
rec COGNITO_ENV_UPLOADED yes
if [ "$REAL" = yes ]; then
  say "Cognito ready. Callback $CALLBACK ; sign-out $SIGNED_OUT ; check your inbox (and spam) for the temporary password; you choose your own at the first sign-in. Nothing was written to a password file."
else
  [ "$INV" != yes ] || echo "   email sign-in pool: the Admin signs in as $USERNAME; Employees are invited from the Employee record in the app (runbook section 24)"
  say "Cognito ready. Callback $CALLBACK ; sign-out $SIGNED_OUT ; the Admin's password is in $PRIV/admin-password.txt (local, deleted by teardown)"
fi
echo "NEXT: bash ops/hosted-demo/30-certificate.sh $RUN_ID"
