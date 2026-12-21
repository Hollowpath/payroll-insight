#!/usr/bin/env bash
# The ONE definition of the account-lifecycle (invitations-mode) Cognito pool and app client. Sourced by 20-cognito.sh (the hosted launch) and by verify-accounts.sh (the Cognito-only
# verification of docs/hosted-account-management.md), so a verification run uses exactly the settings the deployment uses and the two cannot drift apart. Needs lib.sh (awsr, PROJECT).
# Nothing here prints a secret: the client secret is returned to the caller on stdout for the caller to put straight into a private file.

# invitation_pool_create <pool name> <temporary-password validity days 1..7> <app origin shown in the invitation email> <RunId tag> -> the pool id on stdout
# Essentials, MFA off, EMAIL sign-in (fixed at creation), auto-verified email, admin-create-only, verified-email recovery, Cognito default sender, an invitation email that names the site,
# a temporary-password validity equal to the app's invitation expiry, and a login-email change that stays unverified (the old address in force) until the new address's code is confirmed.
invitation_pool_create() {
  local name="$1" days="$2" origin="$3" runid="$4" cfg
  cfg="$(printf '{"AllowAdminCreateUserOnly":true,"InviteMessageTemplate":{"EmailSubject":"Your Payroll Insight demo sign-in","EmailMessage":"You have been invited to the Payroll Insight demo at %s/ . Sign in with this email address ({username}) and the temporary password {####} . You will choose your own password the first time you sign in. The temporary password works for %s day(s); if it has expired, ask the administrator to send the invitation again."}}' "$origin" "$days")"
  awsr cognito-idp create-user-pool --pool-name "$name" --user-pool-tier ESSENTIALS --mfa-configuration OFF --deletion-protection INACTIVE \
    --username-attributes email --auto-verified-attributes email --email-configuration EmailSendingAccount=COGNITO_DEFAULT \
    --admin-create-user-config "$cfg" --account-recovery-setting '{"RecoveryMechanisms":[{"Priority":1,"Name":"verified_email"}]}' \
    --policies "{\"PasswordPolicy\":{\"MinimumLength\":12,\"RequireUppercase\":true,\"RequireLowercase\":true,\"RequireNumbers\":true,\"RequireSymbols\":false,\"TemporaryPasswordValidityDays\":$days}}" \
    --user-attribute-update-settings AttributesRequireVerificationBeforeUpdate=email \
    --user-pool-tags "Project=$PROJECT,RunId=$runid" --query UserPool.Id --output text | tr -d '\r'
}

# app_client_create <pool id> <client name> <callback url> <sign-out url> <scopes, space separated> -> "<client id> <client secret>" on stdout
# One CONFIDENTIAL client: code flow, 5-minute ID and access tokens, 60-minute refresh token, revocation on, no user-existence leaks.
app_client_create() {
  local pool="$1" cname="$2" callback="$3" signedout="$4" scopes="$5"
  # shellcheck disable=SC2086   # $scopes is deliberately split into the CLI's list of scopes
  awsr cognito-idp create-user-pool-client --user-pool-id "$pool" --client-name "$cname" --generate-secret \
    --allowed-o-auth-flows code --allowed-o-auth-flows-user-pool-client --allowed-o-auth-scopes $scopes --callback-urls "$callback" --logout-urls "$signedout" \
    --supported-identity-providers COGNITO --refresh-token-validity 60 --access-token-validity 5 --id-token-validity 5 \
    --token-validity-units '{"AccessToken":"minutes","IdToken":"minutes","RefreshToken":"minutes"}' --prevent-user-existence-errors ENABLED --enable-token-revocation \
    --query '[UserPoolClient.ClientId,UserPoolClient.ClientSecret]' --output text | tr -d '\r'
}

# The scopes of the hosted deployment's client in invitations mode: ordinary sign-in asks for openid only; the step-up sign-in alone adds the second (docs/hosted-account-lifecycle-contract.md).
LIFECYCLE_SCOPES="openid aws.cognito.signin.user.admin"
