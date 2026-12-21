# Hosted account lifecycle: configuration contract (deployment side)

> **Document type: configuration contract (deployment side), with recorded live results (sections 8 and 9).** Map of the hosted documents: [hosted-and-aws-guide.md](hosted-and-aws-guide.md).
>
> **Status as of 2026-12-21.**
> - Scripts and docs are implemented and covered by offline tests with a stand-in `aws`.
> - The Cognito-only verification harness (section 6) ran live **three** times: `v2612191755-f4d11d` stopped at the RESEND check (section 9, superseded); `v2612200441-48bee5` was the full plan and recorded the Q4 failure; after the fix, the targeted run `v2612200545-c18d46` at commit `b409d12` passed (47 PASS, 0 FAIL; sections 8 and 9).
> - The launch scripts, host stages and application also ran live in the 2026-12-20 rehearsal ([deployment-verification-2026-12-20.md](deployment-verification-2026-12-20.md)); earlier wording of this page said they had not run against AWS.
> - The AWS recheck was done on 2026-12-21 (30 PASS, 0 FAIL) and Cost Explorer was reviewed that day (account-wide, net USD 0.00 after credits); the final invoice is **pending**; the ledger is at the top of [hosted-demo-runbook.md](hosted-demo-runbook.md).

Hosted mode only. This page is the single place where the application's needs (backend and frontend, `docs/hosted-employee-invitations.md`)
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
| describe (state, resend lookup, cleanup check, **address lookup before a resend and before an email-change request**) | `AdminGetUser` | `cognito-idp:AdminGetUser` |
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

- `ops/hosted-demo/verify-accounts.sh`, `verify-checks.sh` and `verify-accounts-teardown.sh` check the plan's ten questions in `docs/hosted-account-management.md` against a throwaway pool (runbook, "Cognito-only account verification"). They make Cognito calls only. They have run offline against stand-ins and live (section 9); the Q4 and email-change lookups were proven live by the targeted run, the other checks by the full run.
- The pool and the client are created by the **same functions** the hosted launch uses (`ops/hosted-demo/pool-lib.sh`: `invitation_pool_create`, `app_client_create`, `LIFECYCLE_SCOPES`), and are read back. If the application needs a different pool or client setting, change `pool-lib.sh` once: the launch and the verification follow, and the offline suites compare them.
- Address validation (`valid_real_email`/`norm_email` in `ops/hosted-demo/lib.sh`, and the shape check in `host-stages.sh`) now follows the backend: lower-case, at most 254 characters, local part 1 to 64 and domain 1 to 185 characters from `[a-z0-9._%+-]` and `[a-z0-9.-]`. If the backend regex changes, change these together.
- The harness exercises exactly the eight actions of section 2 plus `VerifyUserAttribute` (holder's own access token with `aws.cognito.signin.user.admin`), `GetUser` (access-token liveness) and the token endpoint's refresh and revoke calls. It needs credentials that can create and delete a pool in the account; that is the owner's own, not the host role.
- Step-up (verified against `HostedLoginService` and `IdTokenValidator` on `feat/employee-invitations`): the harness sends `nonce` on every sign-in and `prompt=login` plus the extra scope on a step-up, and checks the ID token the way the backend does: nonce equal, one audience equal to the client id, issuer of this pool, `token_use=id`, the account's subject, and for a step-up an `auth_time` from (start - 60 s) to (now + 60 s). If the backend's rule changes, change `verify-accounts.sh` (`AUTH_SKEW` and the checks after the token exchange) with it.

## 7. RESEND takes the address, not the subject (seen against live Cognito)

**Correction to earlier versions of this page and the harness.** They assumed Cognito accepted the subject as the `Username` of a RESEND; that was only ever proven against the offline stand-in, and the live check was incomplete. The first live attempt showed `AdminCreateUser` with `MessageAction=RESEND` is **rejected with `InvalidParameterException` when `Username` is the subject** (an earlier note of this page named `UserNotFoundException`, which was wrong) and **accepted when it is the account's sign-in address**. Every other admin call in section 2 still takes the subject. The application's provider (`CognitoInvitationProvider.resend`, hardened in `e7b4a8c`) and the harness follow the same safeguards, so identity does not weaken:

1. Read the account **by subject**: it carries that subject, is pending (`FORCE_CHANGE_PASSWORD`) and has `email_verified=true`. Take the address from Cognito's record for that subject, never from the application's copy or from input.
2. **Look that address up** in the pool: it must resolve to an account that is pending and has the **same subject**. Any failure sends nothing.
3. Send `RESEND` with the address, only inside a private JSON input file (never a command-line argument, log or report), and require the answer's `sub` to equal the subject.

The harness does this in `resend_member` (`ops/hosted-demo/verify-checks.sh`). The stand-in (`tests/fake-cognito.sh`) always rejects a subject for RESEND, and `test-verify-accounts-offline.sh` fails if that is reversed or if a failed precondition still sends. The Administrator recovery steps (runbook, "Initial Administrator invitation: recovery") apply the same three checks by hand. The offline results do not replace a live run: the whole harness has since run live (section 9), including the address-based RESEND, which passed.

## 8. Duplicate login-email requests: what live Cognito did, and the guard (Q4)

**Original live Q4 failure (kept on purpose).** The live run `v2612200441-48bee5` recorded `Q4 FAIL AdminUpdateUserAttributes accepted ANOTHER ACCOUNT'S address as a login-email change`. Creation of a duplicate was refused (`UsernameExistsException`) but, with verify-before-update on, `AdminUpdateUserAttributes` for an address another account holds was **accepted**: no error, the requester's existing verified address stayed in force and the change stayed pending. An upper-case variant of an existing address was also accepted as a **new** user by `AdminCreateUser`. So Cognito does not stop two accounts from claiming one address on an email change; a check before the request must.

**The safeguard (backend `6dedd9d`).** `requestEmailChange` first calls `AdminGetUser` with the new address; if **any** account holds it (including the requester's own, or one whose subject cannot be read), it refuses with `ADDRESS_IN_USE` and requests nothing; a failed lookup also requests nothing. The database claim checks are unchanged.

**What the harness and stand-in do now.**
- `check <id> email-change-start` first looks the new address up the same way and continues **only** on `UserNotFoundException`; an account that holds it, or any other answer, requests nothing and records no change. `check <id> duplicates` also confirms the member's `email_verified` is still `true`.
- `check <id> duplicates` performs the same lookup (private JSON file, never an argument) for the Administrator's address, requires it to resolve to the Administrator's subject, and **does not send** the duplicate update. A lookup that finds nothing is a FAIL.
- The raw Cognito behaviour can be re-observed with `VERIFY_RAW_DUPLICATE_UPDATE=1` (it mails a verification code to the held address). Accepted is recorded as INFO; the member's verified address must stay unchanged or Q4 fails.
- `tests/fake-cognito.sh` models the live behaviour (a duplicate update is accepted and left pending; the verified address stays). The quirks `address-unresolvable` and `immediate-email` make it misbehave, and `test-verify-accounts-offline.sh` proves no `admin-update-user-attributes` call is made by the default check.

## 9. Recorded results of the live lifecycle run (verification run `v2612200441-48bee5`)

This is the second live run, after the RESEND and verify fixes of sections 7 and 8; the first (`v2612191755-f4d11d`) stopped at the RESEND check (`InvalidParameterException` for the subject) and is superseded. Recorded from the run's report; no address, subject or token is stored here.

| Area | Result |
|---|---|
| Pool and client read back identical to the hosted deployment | PASS |
| B bootstrap (real-email Administrator, verified, invitation email arrived, first sign-in confirmed) | PASS |
| I invitation and resend (address-based RESEND after the section 7 checks; second email arrived) | PASS |
| Q4 duplicates | create refused; update to a held address **accepted** by Cognito (the failure in section 8, then guarded by the lookup) |
| Q7 plus addressing | PASS (default sender, limit noted) |
| Q1, Q2, Q3, Q9 verified email change, step-up scope, `VerifyUserAttribute`, `prompt=login` | PASS |
| Q5 suspension and reinstatement; Q6 recovery; Q8 global sign-out; Q10 refresh-token revocation | PASS |
| Sign-in that stopped on a state mismatch | rejected as designed, nothing stored; repeated successfully |

**Teardown.** The owner ran `verify-accounts-teardown.sh` for this run and reported it successful. The run directory under `.local/hosted-demo/` holds only the report and the state file; the private directory (tokens, client secret, address) is gone, which the script does only after it has verified that the pool and domain are gone. These results are from the owner's live run; the offline suites do not reproduce them. The section 8 guard (the Q4 lookup in `check duplicates` and the same lookup in `email-change-start`) was **implemented AFTER live run `v2612200441-48bee5`**, so that run did not exercise it; it was first proven live by the targeted run below.

### Targeted live run `v2612200545-c18d46` (commit `b409d12`, after the Q4 fix)

Result: **47 PASS, 0 FAIL.** It re-ran the checks the fix touches, from the pool read-back through the invitation, Q4, Q1, Q2, Q3, Q9 and Q10, with these outcomes:

| Check | Result |
|---|---|
| I: RESEND with the preconditions of section 7 (subject, pending, verified, address lookup, returned subject) | PASS; the second email arrived |
| Q4: duplicate creation | refused (`UsernameExistsException`) |
| Q4: lookup of an address another account holds | PASS: it finds that account (the `ADDRESS_IN_USE` check) and the duplicate update is **not sent** |
| Q4: member's address afterwards | PASS: unchanged and `email_verified` still `true` |
| Q1: lookup of the new (plus-addressed) address | PASS: free, answered `UserNotFoundException`; the change was then requested and stayed pending with the old address verified |
| Q2, Q3, Q9 | PASS (step-up scope, verification, fresh `auth_time`) |
| Q10 | PASS: `VerifyUserAttribute` succeeded with an access token issued alongside a refresh token. The revocation endpoint itself (refresh token revoked, access token then unusable) was **not** exercised here; it was last tested in the full run `v2612200441-48bee5`. |

**Resolution of the original Q4 failure.** The failure recorded in section 8 (`Q4 FAIL AdminUpdateUserAttributes accepted ANOTHER ACCOUNT'S address`) is kept as it happened. It was resolved by the lookup before the request, not by Cognito refusing the update: Cognito still accepts such a request, so the guard is what prevents it. An upper-case variant of an existing address is still accepted by Cognito as a new user; the application's lower-casing and claim check cover that.

**Teardown.** Completed, and the private files were deleted (reported by the owner; the run directory again holds only the report and the state file). The checks not in the targeted run (Q5, Q6, Q7, Q8 and the bootstrap check B) rest on the full run `v2612200441-48bee5`. At that commit the offline verification suite had 113 checks and the account-lifecycle documentation suite 42 (counts at the current revision: runbook ledger).
