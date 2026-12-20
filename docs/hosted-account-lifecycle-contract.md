# Hosted account lifecycle: configuration contract (deployment side)

Hosted mode only. **Status: scripts and docs implemented and covered by offline tests with a stand-in `aws`. Nothing here has run against AWS, real
email or a real Cognito pool.** This page is the single place where the application's needs (backend and frontend, `docs/hosted-employee-invitations.md`)
and the launch scripts (`ops/hosted-demo/`) meet. If either side changes one of these values, change this page and the matching offline test together.

## 1. What the application needs from the pool

| Need | Where it comes from in the code | Where the launch provides it |
|---|---|---|
| Email as the sign-in name; admin-only creation; verified-email recovery; temporary-password validity = app invitation expiry | `CognitoInvitationProvider`, `InvitationSettings` | `20-cognito.sh` (invitations mode), validity from `INVITATION_VALIDITY_DAYS` |
| Login-email change held until the new address is verified | `requestEmailChange` calls `AdminUpdateUserAttributes` **without** `email_verified` | `--user-attribute-update-settings AttributesRequireVerificationBeforeUpdate=email` |
| App client may request `aws.cognito.signin.user.admin` | `HostedLoginService.STEP_UP_SCOPE`, asked only for the step-up sign-in; `VerifyUserAttribute` takes the holder's access token | `--allowed-o-auth-scopes openid aws.cognito.signin.user.admin` (invitations mode only; default mode stays `openid`) |
| Pool and region equal the issuer's | `InvitationSettings` refuses startup otherwise | `invitation_kv` in `host-stages.sh` derives them from `COGNITO_ISSUER` |

## 2. IAM: exactly these actions, on the run's pool ARN only

| Provider method (`AccountProvider` / `EmployeeInvitationProvider`) | Cognito call | IAM action |
|---|---|---|
| send / resend invitation | `AdminCreateUser` (resend: `MessageAction=RESEND`, **`Username` = the sign-in address**, after the checks in section 7) | `cognito-idp:AdminCreateUser` |
| describe (state, resend lookup, cleanup check) | `AdminGetUser` | `cognito-idp:AdminGetUser` |
| cancel invitation (remove unused account) | `AdminDeleteUser` | `cognito-idp:AdminDeleteUser` |
| suspend | `AdminDisableUser` | `cognito-idp:AdminDisableUser` |
| reinstate | `AdminEnableUser` | `cognito-idp:AdminEnableUser` |
| end tokens | `AdminUserGlobalSignOut` | `cognito-idp:AdminUserGlobalSignOut` |
| reset password | `AdminResetUserPassword` | `cognito-idp:AdminResetUserPassword` |
| start login-email change | `AdminUpdateUserAttributes` | `cognito-idp:AdminUpdateUserAttributes` |
| holder confirms the code | `VerifyUserAttribute` (holder's own access token) | **none** |

One inline policy `<run name>-invitations`, one statement, `Resource` = `arn:aws:cognito-idp:<region>:<account>:userpool/<pool id>`. No wildcard, no
`AdminSetUserPassword`, no pool-level or list action. It is written only by `20-cognito.sh` after the pool exists and removed by `90-teardown.sh` by its
derived name (also after a partial launch). **If a new provider call is added, add its action here, in `LIFECYCLE_ACTIONS` (`ops/hosted-demo/lib.sh`)
and in `tests/test-invitations-offline.sh`, in the same change.**

## 3. Application settings the host writes

Unchanged names (`APP_HOSTED_INVITATIONS_ENABLED`, `_USER_POOL_ID`, `_REGION`, `_VALIDITY`), written by the `provision` stage only for an invitations run.
The account lifecycle (suspend, reinstate, reset, email change, Officer invitations) has **no separate switch**: it is on whenever invitations are enabled,
because it uses the same provider and the same permissions. The reconcile loop and step-up tokens add no environment variable.

## 4. Real-email Administrator bootstrap

`ADMIN_EMAIL=<real inbox>` is **required** whenever `EMPLOYEE_INVITATIONS=yes` and refused otherwise (validated at launch, refused for reserved or example domains). With invitations off the legacy synthetic flow is unchanged.

| Step | Behaviour |
|---|---|
| `10-launch.sh` | Refuses an invitations launch without a valid `ADMIN_EMAIL`. Records only `ADMIN_EMAIL_REAL_USED=yes`. The address is **not** written to `state.env`, `run.env`, the bucket's `run.env` or any log. |
| `20-cognito.sh` | Needs `ADMIN_EMAIL` again. `AdminCreateUser` from a private JSON input file (`private/create-admin.json`, deleted at once and on any exit; the address is never a command-line argument) with the address, `email_verified=true`, **no `MessageAction=SUPPRESS`**, `DesiredDeliveryMediums=["EMAIL"]`: Cognito emails the temporary password. No `admin-set-user-password`, no password file. The subject comes from the create response; state records the label `bootstrap-admin` and the subject. The address goes only into the private `cognito.env`. |
| `40-stages.sh provision` (host) | Reads `ADMIN_EMAIL` from the one-shot `cognito.env` and passes it as `APP_HOSTED_OPERATOR_ADMIN_EMAIL` to `provision-admin`. The default stays `admin@example.invalid`. The file is deleted with the other private files. |
| `25-accounts.sh` | Creates no user. The Officer and Employees are invited by the Admin in the application; there is no `officer.env` and no `link-officer` stage. |
| `90-teardown.sh` | Unchanged: deletes the Admin by the recorded subject, then the domain, app client and pool (which removes every invited user). |

## 5. Outstanding for the application side

- Nothing in the scripts depends on a new backend variable. If the backend adds one (for example a reconcile interval), add it to
  `docker-compose.hosted.yml`, `.env.hosted.example`, `invitation_kv` and the "the names written are names Compose passes" offline check.
- The scripts assume the operator command `provision-admin` accepts any syntactically valid address in `APP_HOSTED_OPERATOR_ADMIN_EMAIL` and that the
  address stored for the Admin must equal the pool user's address (otherwise the first email change would compare against a stale value).

Recovery of an expired or undelivered initial invitation is in `docs/hosted-demo-runbook.md`, section 24 ("Initial Administrator invitation: recovery").

## 6. Cognito-only verification harness (deployment side)

- `ops/hosted-demo/verify-accounts.sh`, `verify-checks.sh` and `verify-accounts-teardown.sh` check the plan's eight questions in `docs/hosted-account-management.md` against a throwaway pool (runbook, "Cognito-only account verification"). They make Cognito calls only and have run offline against stand-ins only.
- The pool and the client are created by the **same functions** the hosted launch uses (`ops/hosted-demo/pool-lib.sh`: `invitation_pool_create`, `app_client_create`, `LIFECYCLE_SCOPES`), and are read back. If the application needs a different pool or client setting, change `pool-lib.sh` once: the launch and the verification follow, and the offline suites compare them.
- Address validation (`valid_real_email`/`norm_email` in `ops/hosted-demo/lib.sh`, and the shape check in `host-stages.sh`) now follows the backend: lower-case, at most 254 characters, local part 1 to 64 and domain 1 to 185 characters from `[a-z0-9._%+-]` and `[a-z0-9.-]`. If the backend regex changes, change these together.
- The harness exercises exactly the eight actions of section 2 plus `VerifyUserAttribute` (holder's own access token with `aws.cognito.signin.user.admin`), `GetUser` (access-token liveness) and the token endpoint's refresh and revoke calls. It needs credentials that can create and delete a pool in the account; that is the owner's own, not the host role.
- Step-up (verified against `HostedLoginService` and `IdTokenValidator` on `feat/employee-invitations`): the harness sends `nonce` on every sign-in and `prompt=login` plus the extra scope on a step-up, and checks the ID token the way the backend does: nonce equal, one audience equal to the client id, issuer of this pool, `token_use=id`, the account's subject, and for a step-up an `auth_time` from (start - 60 s) to (now + 60 s). If the backend's rule changes, change `verify-accounts.sh` (`AUTH_SKEW` and the checks after the token exchange) with it.

## 7. RESEND takes the address, not the subject (seen against live Cognito)

**Correction to earlier versions of this page and the harness.** They assumed Cognito accepted the subject as the `Username` of a RESEND; that was only ever proven against the offline stand-in, and the live check was incomplete. The first live attempt showed `AdminCreateUser` with `MessageAction=RESEND` is **rejected with `InvalidParameterException` when `Username` is the subject** (an earlier note of this page named `UserNotFoundException`, which was wrong) and **accepted when it is the account's sign-in address**. Every other admin call in section 2 still takes the subject. The application's provider (`CognitoInvitationProvider.resend`, hardened in `e7b4a8c`) and the harness follow the same safeguards, so identity does not weaken:

1. Read the account **by subject**: it carries that subject, is pending (`FORCE_CHANGE_PASSWORD`) and has `email_verified=true`. Take the address from Cognito's record for that subject, never from the application's copy or from input.
2. **Look that address up** in the pool: it must resolve to an account that is pending and has the **same subject**. Any failure sends nothing.
3. Send `RESEND` with the address, only inside a private JSON input file (never a command-line argument, log or report), and require the answer's `sub` to equal the subject.

The harness does this in `resend_member` (`ops/hosted-demo/verify-checks.sh`). The stand-in (`tests/fake-cognito.sh`) always rejects a subject for RESEND, and `test-verify-accounts-offline.sh` fails if that is reversed or if a failed precondition still sends. The Administrator recovery steps (runbook, "Initial Administrator invitation: recovery") apply the same three checks by hand. The offline results still do not replace a live run of the whole harness, which has not happened.
