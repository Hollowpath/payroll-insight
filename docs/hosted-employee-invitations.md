# Hosted Employee invitations, first sign-in, recovery and revocation

> **Document type: design contract for the application's invitation feature, with a verification status table (section 6).** Map of the hosted documents: [hosted-and-aws-guide.md](hosted-and-aws-guide.md).
>
> **Status as of 2026-12-21.** Implemented and covered by local tests with a fake identity provider, and exercised against real Cognito and real e-mail during the 2026-12-20 AWS rehearsal (owner-reported; see [deployment-verification-2026-12-20.md](deployment-verification-2026-12-20.md)) and by the Cognito-only harness ([hosted-account-lifecycle-contract.md](hosted-account-lifecycle-contract.md) sections 7 to 9). Section 6 states which of the owner's live checks that covers and which remain open. Off by default.
>
> *Original status line, kept for the record:* "implemented and covered by local tests with a fake identity provider. Nothing here has run against a real Cognito user pool, real e-mail delivery or AWS."

Hosted mode only.

## 1. What an Admin can do

From an **Employee** record (Admin only). The Payroll Officer's record is managed here the same way (the access service treats the Employee and Payroll Officer roles as invitable); the Administrator never is (operator-provisioned and protected, `hosted-runbook.md`):

| Action | Result |
|---|---|
| **Send invitation** | The application asks Cognito to create the person's account (their login email, marked verified) and send the pool's invitation message. Cognito returns the account's own `sub`. The application binds the Employee account to **the configured issuer and that exact `sub`**, on the server, in the same request. |
| **Resend invitation** | Allowed while access is pending, also after the invitation expired or a send failed. It re-sends to the **one** waiting provider account, found by its stored subject (the provider's own address for that account is then used for the send, because Cognito rejects the subject there), and restarts the expiry. It is refused, with no provider call, if the login email was edited after the invitation was sent. It never creates a second provider account, identity link or application account. |
| **Cancel invitation** | Only while access is **pending** (the person never signed in). Ends the pending link, records it as a cancellation, and removes the unused provider account (best effort, audited). It is the way to correct a mistaken address: afterwards a new invitation can be sent. |
| **Revoke access** | For a person who has signed in. Needs a reason. Ends the identity link, so every live session of that person stops on its **next request**. **Final** (section 5). Employment, salary, payroll and payslip records, the account row and the last working day are not touched. |

The panel shows **Not invited**, **Invitation pending** (or **Invitation expired**), **Active** or **Revoked**, when the invitation was sent
and expires, when the person first signed in, and the fixed reason for a failed send. It never shows an email address, a provider
subject or a password. The last working day is a separate field on the record: recording one does not revoke access, and revoking does
not change it.

Access shows **Active** for an Employee linked earlier by the old console route (`hosted-demo-runbook.md` section 18) and can be revoked the same way.

## 2. How it stays safe

- **No matching by email at sign-in.** The callback still resolves only `(issuer, subject)` through the identity link. The subject is
  taken from the provider's own response to the Admin's invitation, never typed or shown. A provider answer with a different subject for
  an already-bound person, or with a subject already linked to someone else, is refused and recorded (`IDENTITY_MISMATCH`,
  `SUBJECT_IN_USE`) and nothing is linked.
- **Role checks unchanged.** The URL rules require the Admin (`SecurityConfig.roleRules`); the service checks again and audits a refusal
  (`EMPLOYEE_ACCESS_REFUSED`). Administrator records are refused (`TARGET_NOT_EMPLOYEE`, a code name that predates Officer invitations); unsafe requests need the CSRF token and origin as before.
- **No public self-signup.** The pool stays admin-create-only (section 3). The application has no sign-up route.
- **Final revocation, on every route.** After a revoke, no new link can be made for that Employee account: the invitation service refuses (409), the legacy
  `POST /api/identity-links` refuses (409), and a database trigger (V23) refuses a direct insert. The only exception is an Admin's cancellation of a pending invitation (recorded in
  `employee_invitation_cancellation`), because that person never had access.
- **A stable provider identity, and no adoption.** The provider's `sub` is the identity of an invitation. The first send creates the account from the address; lookups and cleanup use the subject.
- **Resend goes through the provider's own address, resolved by subject.** Live Cognito rejects the subject as the username of an `AdminCreateUser` `RESEND` (`InvalidParameterException`), although it accepts it for `AdminGetUser` and `AdminDeleteUser`. So a resend (1) reads the account by its stored subject, (2) requires it to be still waiting for its first sign-in and its `sub` to equal the stored one, (3) takes the sign-in e-mail from that provider account, never from the employee record, so an edited address still cannot redirect it, and requires it to be `email_verified=true` (else `REJECTED`, nothing sent), (3b) looks that e-mail up at the provider and requires it to resolve to the same pending subject (else `IDENTITY_MISMATCH` or `NOT_PENDING`, nothing sent), (4) sends the `RESEND` to that e-mail, and (5) fails closed with `IDENTITY_MISMATCH` unless the subject in the response is the one asked for. A pending account with no e-mail is refused before anything is sent.
  If an account for the address already exists at the provider, the application **fails closed** (`EXISTING_ACCOUNT`): it does not link it, re-send to it, read it or delete it,
  whatever its state. A matching address and a waiting-for-first-sign-in status cannot prove the account belongs to this invitation (a send that timed out looks exactly like an unrelated pending account),
  and there is no provider-side marker to check. The Admin sees a **needs the owner** message; the owner checks the account at the provider. The owner removes it **only after confirming it is an orphan created by this invitation**. If the account is legitimate or ownership is unclear, it is preserved and the address conflict is resolved (for example, the correct address is used or the account's owner is contacted) before the Admin tries again. The application never makes that call itself.
- **Guarded attempts.** Every success and failure write names its attempt number and requires the row to still be `SENDING`. A request that outlived its two-minute lease
  cannot bind a link or overwrite a newer attempt's result; it answers 409 and writes nothing.
- **An edit during a send.** The row keeps a SHA-256 of the address each attempt was prepared for (never the address). If the address changes while a send is in flight, the person it
  reached is not linked, the unbound provider account is removed (best effort) and the failure `RECIPIENT_CHANGED` is recorded.
- **Retries and duplicates.** One `employee_access_invitation` row per account (migration V23), a row lock, a two-minute `SENDING`
  lease so a double click or two Admins cannot send at once (the second gets 409), unique indexes on the link, and a provider call that
  re-sends instead of creating. A crash between the provider call and the database commit heals on the next click.
- **Failed sends** are recorded with a fixed code (`UNAVAILABLE`, `DELIVERY_FAILED`, `REJECTED`, `NOT_PENDING`, `ACCESS_DENIED`,
  `NO_SUBJECT`, `EXISTING_ACCOUNT`, `PROVIDER_ACCOUNT_MISSING`, `IDENTITY_MISMATCH`, `SUBJECT_IN_USE`, `ACCESS_REVOKED`, `RECIPIENT_CHANGED`) and answered 502 with its fixed message. Provider text and addresses are never stored, logged or returned.
- **Expiry.** The application records `expiresAt = send time + app.hosted.invitations.validity` and shows **Invitation expired** after it.
  The provider enforces the real limit, so the two must match (section 3). Resend restarts both.
- **Audit** (`EMPLOYEE_ACCESS_INVITE_SENT`, `_INVITE_FAILED`, `_INVITE_CANCELLED`, `_INVITE_CLEANUP`, `_ACCEPTED`, `_REVOKED`, `_REFUSED`, plus `IDENTITY_LINK_CREATED`): attempt numbers, ids,
  fixed codes and a 12-character subject fingerprint only. They appear in the employee's audit history.

## 3. Cognito user pool requirements (owner)

Create these when the pool is created; two cannot be changed afterwards. The change that wrote this section ran nothing; the pool the demo launch creates from these settings was read back identical to them in the live harness runs (lifecycle contract section 9).

| Requirement | Why |
|---|---|
| `UsernameAttributes = email` (**fixed at creation**) | The application invites by login email; the person signs in with it. The demo's **default** pool (`ops/hosted-demo/20-cognito.sh`: usernames, `admin_only` recovery) does **not** meet this; the opt-in `EMPLOYEE_INVITATIONS=yes` launch mode creates a pool that does (`hosted-demo-runbook.md` section 24; offline-tested, run live by the harness and in the 2026-12-20 rehearsal). |
| `AdminCreateUserConfig.AllowAdminCreateUserOnly = true` | No public self-signup. |
| `AccountRecoverySetting = verified_email` (priority 1) | "Forgot your password?" sends a code to the verified address. The invitation marks the address verified. |
| Email delivery: Cognito default sender (small daily limit) or SES | A real, deliverable mailbox is needed to test. The demo's `example.invalid` addresses cannot receive. |
| Invitation message template containing `{username}` and `{####}`, and the sign-in address of the application | The person needs the temporary password and where to use it. |
| Temporary-password validity equal to `app.hosted.invitations.validity` (default 7 days) | The panel's "expired" must match what Cognito enforces. |
| `UserAttributeUpdateSettings.AttributesRequireVerificationBeforeUpdate = [email]` | The account lifecycle's login-email change: Cognito keeps the old address in force and sends the code to the new one. The application never sets `email_verified` itself. |
| App client may request the scope `aws.cognito.signin.user.admin` (in addition to `openid`) | The holder's own step-up sign-in confirms the code with `VerifyUserAttribute`, which takes the holder's access token and needs that scope. The application asks for it only on the email-change page and keeps the token in memory. |
| MFA off (as the spike), app client otherwise unchanged, `prevent-user-existence-errors` enabled | Unchanged from `hosted-cognito-spike.md`. |

Illustrative creation flags (verify against the current AWS CLI reference before use):
`--username-attributes email --auto-verified-attributes email --admin-create-user-config AllowAdminCreateUserOnly=true,InviteMessageTemplate={...}
--account-recovery-setting RecoveryMechanisms=[{Priority=1,Name=verified_email}] --policies PasswordPolicy={TemporaryPasswordValidityDays=7,...}`.

**First sign-in and recovery are Cognito's own screens** (the managed login page): the invited person signs in with the temporary password and
is asked to choose their own; "Forgot your password?" sends the recovery code. The application sees only a normal sign-in for the same
`sub`, so a recovered person lands on the same account. The application's sign-in page says where to look.

## 4. Application settings and permissions

| Variable (`app.hosted.invitations.*`) | Meaning |
|---|---|
| `APP_HOSTED_INVITATIONS_ENABLED` | `true` turns invitations on. Default `false`: the panel then shows state and revoke only, "Invitations are not enabled". |
| `APP_HOSTED_INVITATIONS_USER_POOL_ID`, `APP_HOSTED_INVITATIONS_REGION` | Required when enabled, and **must be the pool behind `APP_HOSTED_ISSUER`** (`https://cognito-idp.<region>.amazonaws.com/<pool id>`). Any mismatch refuses startup, so a returned subject can only be bound to the issuer that issued it. |
| `APP_HOSTED_INVITATIONS_VALIDITY` | ISO-8601, 1 hour to 365 days, default `P7D`. |
| `app.hosted.invitations.timeout` | One provider call, default `PT5S`, at most `PT10S`; one attempt, no SDK retries. |

`docker-compose.hosted.yml` passes the first four to the backend only, with invitations off. AWS credentials come from the SDK's default
chain (the instance role in a deployment). The backend role needs exactly these eight actions on the pool's ARN and nothing else: `cognito-idp:AdminCreateUser`, `AdminGetUser`, `AdminDeleteUser` (cancelling a pending invitation removes its unused account), `AdminDisableUser` and `AdminEnableUser` (suspend and reinstate), `AdminUserGlobalSignOut` (end tokens), `AdminResetUserPassword` (reset) and `AdminUpdateUserAttributes` (login-email change). `VerifyUserAttribute` needs no IAM right (the holder's own token), and `AdminSetUserPassword` is deliberately absent. The resource is that one pool's ARN (never a wildcard), and in a container the instance-metadata hop limit must allow the role (as for the Bedrock option, `hosted-demo-runbook.md` section 21).
**The default launch does not grant this and does not create such a pool.** The opt-in demo mode (`EMPLOYEE_INVITATIONS=yes`, `hosted-demo-runbook.md` section 24) creates the pool and grants these eight actions on that exact pool ARN. In the 2026-12-20 rehearsal the lifecycle operations succeeded with exactly this policy; that shows it is sufficient, and "no wider" holds by construction (one statement, the pool's ARN) and by the offline policy checks, not by a live negative test. Any other deployment is outside this change.

## 5. Limits (deliberate)

- **Revocation is final (deliberate, for offboarding).** After **Revoke access** there is no re-invite or restore, by any route (409). A person who needs access again needs an owner-run step.
- **A mistaken pending invitation is corrected by Cancel invitation, then a new send.** Editing the login email does not move a pending invitation: resend is refused until it is cancelled. Once the person has
  signed in, the address can no longer be corrected this way (only revoked).
- **Cancel's provider cleanup is best effort.** If the provider is unreachable the invitation is still cancelled in the application (so the old link can never sign in) and the audit
  records `EMPLOYEE_ACCESS_INVITE_CLEANUP` with the outcome; a leftover provider account for that address then makes the next first send fail as `EXISTING_ACCOUNT` until the owner has confirmed it is an orphan from this invitation and removed it (or otherwise resolved the address conflict).
- Revoking does not disable the provider account; it only ends the application's link and sessions. The provider account cannot sign in to the application without a link.
- A person who has already set a password at the provider cannot be "re-invited" (`NOT_PENDING`); the Admin sees active access instead.
- The Administrator's link remains operator-only. The Payroll Officer is invited like an Employee (account management: [hosted-account-management.md](hosted-account-management.md)); the operator `link-officer` command and `POST /api/identity-links` remain as legacy paths. Profile edits, payroll declarations and deployment scripts are not part of this change.

## 6. What only the owner can verify (live)

Record each with the date and without addresses or subjects. **Status as of 2026-12-21** (sources: the owner's report of the 2026-12-20 rehearsal and the harness runs; nothing here is a new AWS call):

| # | Check | Status |
|---|---|---|
| 1 | A real invitation email arrives with the temporary password and the application address | **Exercised** in the rehearsal and the harness (invitation and resend emails arrived) |
| 2 | First sign-in prompts for a new password; the new password works; the Admin panel shows **Active** | **Exercised.** One first-password challenge failed once with an invalid challenge transition; a retry with the same invitation succeeded |
| 3 | "Forgot your password?" delivers a code to the verified address; after resetting, the person signs in to the **same** account | **Partly.** An Administrator-triggered password reset worked; Cognito's managed reset then sent a second code, which caused confusion (see [hosted-account-management.md](hosted-account-management.md)). The person's own self-service "Forgot your password?" path was not separately recorded |
| 4 | A resend after the temporary password expired works and the old temporary password stops working | **Untested.** Cognito's minimum validity is one day, so it needs a pool kept past a full day (the demo launch's runs live at most 24 hours, `hosted-demo-runbook.md` section 24) |
| 5 | A resend to an unreachable address shows the recorded failure message and a later retry succeeds | **Not recorded** in the rehearsal evidence |
| 5a | Cancel a pending invitation: the old credentials stop working; a new invitation to a corrected address works. The pool must accept the subject as the admin username for `AdminGetUser`/`AdminDeleteUser` (not for resend, which uses the account's own e-mail) | **Exercised:** cancelled-invitation credentials were rejected and a replacement invitation worked. Removal of the unused Cognito user was not separately recorded |
| 6 | Revoke while the person is signed in: their next click returns to the sign-in page; signing in again is refused | **Partly.** Permanent revocation was exercised and revoked and suspended accounts were denied sign-in; the next-click behaviour of a live session was not separately recorded |
| 7 | The IAM permissions of section 4 are sufficient and no wider | **Sufficient: exercised.** **No wider:** by construction and offline checks only |
| 8 | Billing for the pool and any email service after teardown | **Reviewed account-wide on 2026-12-21** (net USD 0.00 after credits for 2026-12-20 to 2026-12-21; not broken down by service, so not Cognito or email alone); final invoice pending |

Also exercised in the rehearsal and not on the list above: suspension and reinstatement, a verified login-email change, and rejection of a duplicate address (the duplicate guard is described in the lifecycle contract, section 8).

## 7. Local verification (no AWS)

Run from `backend/` (Docker running; the integration tests start PostgreSQL 16) and `frontend/`:

```powershell
cd backend
.\mvnw.cmd -Dtest="EmployeeInvitationIT,HostedInvitationStartupIT,CognitoInvitationProviderTest,InvitationSettingsTest" test
.\mvnw.cmd -Dtest="Hosted*IT,Hosted*Test,RuntimeRoleIT,AccessControlIT,SingleAdminOfficerIT" test
cd ..\frontend
npm ci
npm run typecheck
npm run lint
npm test
```

(`./mvnw` on a POSIX shell.) `EmployeeInvitationIT` covers: onboarding to Active with the subject bound by the provider's answer; retries and
a concurrent send creating no second link, account or provider call; a failed send, an outage and the retry; an expired invitation resent to
the same identity; a different or already-linked subject refused; Officer and Employee callers refused on every verb, the Payroll Officer's record managed like an Employee's,
disabled invitations (and `HostedInvitationStartupIT`: off by default, on only for the pool behind the issuer); a recovered sign-in landing on the same account and a different provider account with the same address getting no session; and revocation ending two
live sessions on their next request while the employee, salary and account rows stay unchanged and the last working day neither revokes nor is changed by it.
