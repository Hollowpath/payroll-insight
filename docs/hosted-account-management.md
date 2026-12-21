# Hosted account management

> **Document type: design contract (application side).** Map of the hosted documents: [hosted-and-aws-guide.md](hosted-and-aws-guide.md).
>
> **Status as of 2026-12-21.** The behaviour below is implemented and covered by local tests with a controllable fake provider. The provider-dependent questions in the final section were answered by two live Cognito-only harness runs, and the lifecycle was exercised through the application in the 2026-12-20 rehearsal; the outcomes are in [hosted-account-lifecycle-contract.md](hosted-account-lifecycle-contract.md) sections 7 to 9 and [deployment-verification-2026-12-20.md](deployment-verification-2026-12-20.md). Statements marked "unverified" below that those runs answer are annotated; the original wording is kept.

How hosted-mode accounts are invited, suspended, reinstated, revoked and given a new login email, and what the identity provider (Cognito) must be configured to allow. The deployment scripts and runbook are maintained separately; this page states the contracts they must meet.

```mermaid
stateDiagram-v2
  [*] --> NotInvited
  NotInvited --> Pending: send invitation
  Pending --> Pending: resend (also after expiry)
  Pending --> NotInvited: cancel invitation
  Pending --> Active: first sign-in
  Active --> Suspended: suspend
  Suspended --> Active: reinstate
  Active --> Revoked: revoke (final)
```

## Principles

- **The database is the authority.** Sign-in resolves only `(issuer, sub)` through `identity_link`; email never matches an account. Cognito and PostgreSQL cannot share a transaction, so every operation is ordered so that a failure at any step fails closed, and a reconcile step re-derives the provider's state from the database.
- **One Administrator and one Payroll Officer** (unique indexes). The Administrator has no employee record and is never reachable by the access service.
- **Revocation is permanent** (V23 trigger, unchanged). **Suspension is reversible** and never touches `identity_link`.

## Lifecycle (Admin, Employee and Payroll Officer records)

| Action | Effect | Order of steps |
|---|---|---|
| Invite / resend / cancel pending invitation | Provider account created, link recorded | unchanged from employee invitations; now also allowed for `PAYROLL_OFFICER` |
| Suspend (reason required) | Every application session ends; sign-in refused; provider user disabled and signed out | **database first**, then provider (best effort; a failure is recorded as `FAILED` and shown) |
| Reinstate (reason required) | Sign-in allowed again; earlier sessions never return | **provider enabled first**, then database; a provider failure leaves the person suspended |
| Revoke (reason required) | Permanent. Link ended, sessions ended, provider disabled best effort | database, then provider |
| Reset password | Provider starts its own recovery (`AdminResetUserPassword`) for an active person | provider only; sends a code only if the person has a verified email. The person may then receive a **second** code from the sign-in page's own recovery step; the app tells the Admin and the person to use the newest email (wording only, see [rehearsal-fixes-proposal.md](rehearsal-fixes-proposal.md) section 4). Whether the earlier code still works is **unverified**; in the 2026-12-20 rehearsal the second code caused confusion, as expected from this design |
| Re-check provider | Re-derives desired provider state (enabled only while the link is `ACTIVE` and no suspension is open), up to 3 passes | provider reads and writes |

Provider state is tracked in `account_provider_sync` (`IN_SYNC`, `PENDING`, `FAILED`). The Administrator cannot be suspended (trigger) and the last active Administrator link cannot be ended without a replacement in the same transaction (deferred constraint trigger `admin_link_must_remain`).

## Login-email change

1. The holder (any role, including the sole Administrator) or the Admin (for an Employee or the Officer) starts a change. The row in `account_email_change` is written first (one open change per account, one open claim per address), then the provider is asked to change the email with **verify-before-update**: Cognito emails a code to the **new** address and keeps the old address in force.
2. Only the holder can finish it, after an explicit **step-up**: `GET /api/account/email-change/step-up` (signed in) creates a step-up login transaction bound to that account and session (V25: `step_up_account_id`, `step_up_session_id`) and redirects to the provider with `prompt=login` and the extra scope `aws.cognito.signin.user.admin`. The callback keeps the provider tokens **only** for such a transaction (an ordinary sign-in that returns to `/account/email` keeps nothing), only if the same account signs in again, only if the session that started it is **still live for that account** (a logout, suspension, revocation or expiry while the authentication was open ends the step-up). The check is repeated inside the same database transaction that issues the session, with the initiating session row share-locked, so a concurrent logout or suspension either commits first (nothing is issued) or waits for the issuance; it cannot fall between the check and the insert, and only if the ID token carries an `auth_time` no earlier than the transaction's start. Otherwise it fails closed and revokes whatever the provider issued.
   - **Token lifecycle.** The access token (for `VerifyUserAttribute`) and its refresh token are held in memory only, 4 minutes, max 5 attempts. The refresh token is **not** revoked at the callback (revoking it ends the access token too). It is revoked once, when the confirmation succeeds, the change is cancelled or expires, the session signs out, the account is suspended or revoked, too many attempts were made, or the 30-second sweeper finds the token expired. A **graceful shutdown** (normal stop or redeploy) revokes every held token. A **crash or kill cannot**: the tokens exist only in memory, so their refresh tokens stay valid at the provider for up to its own refresh-token lifetime (60 minutes in this deployment; the access tokens expire after 5 minutes regardless). That residual window is accepted and cannot be closed without persisting the tokens, which is deliberately not done.
3. Confirmation is a guarded state machine: the change moves `AWAITING_CODE` → `CONFIRMING` (a 60-second lease) before the provider is called, so a concurrent cancel, expiry or second confirmation is refused rather than racing. Every claim stamps a fresh `confirm_attempt` (V26) and every write that depends on a read (release, commit, failure, cancel, expiry, lease-lapse revert) names the exact state and attempt it saw, so a stale release, reconcile or expiry can never overwrite a newer confirmation, and expiry can never move a row a confirmation has claimed. A definitive refusal (wrong code, no access) returns it to `AWAITING_CODE`; an uncertain outcome (timeout, unknown error) stays `CONFIRMING` and is settled by `reconcile`, which reads the provider (`AdminGetUser`) and commits the new address to `user_identity` only if the provider now has it, verified; if the lease lapsed and the provider did not apply it, the change returns to `AWAITING_CODE`. A provider email that differs from the database with no open change is reported as **diverged** and never adopted.
4. Duplicates are refused with one generic message (database claim, then the provider's own address lookup, then the provider's own refusal). Live Cognito accepts an email-change request for an address another account holds, so the backend looks the address up with `AdminGetUser` before `AdminUpdateUserAttributes` and refuses (`ADDRESS_IN_USE`, nothing requested) if any account holds it, including the requester's own or one whose identity cannot be read; a lookup that fails for another reason requests nothing. Audit rows hold ids and a short hash fingerprint, never an address. The `(issuer, sub)` link is never touched.
5. The employee edit form no longer changes the login email of a person who has an active sign-in link (it would desynchronise the provider); it points to "Change login email".

**Lost access.** If the holder cannot receive the code at the new address, the change expires after 24 hours or is cancelled by the holder or Admin (not while a confirmation is in flight); the old address keeps working throughout.

**Owner-assisted Administrator recovery** (the Administrator can no longer sign in): the owner creates a replacement user at the provider (a real, verified email) and runs the one-shot operator command `replace-admin-link`. It needs the usual attestation plus `APP_HOSTED_OPERATOR_SUBJECT` (the NEW subject), `APP_HOSTED_OPERATOR_ADMIN_EMAIL` (the replacement's login email) and `APP_HOSTED_OPERATOR_CURRENT_SUBJECT_FINGERPRINT` (12 hex characters, from the `HOSTED_ADMIN_PROVISIONED` or earlier `HOSTED_ADMIN_LINK_REPLACED` audit row, proving which link is meant). In one transaction it revokes the old link (ending its sessions), creates the new one, sets the email, cancels any open email change and audits fingerprints only; the Administrator account and all history stay. It refuses a wrong fingerprint, the same subject, a subject already linked, an email belonging to another account, or an incomplete attestation, and changes nothing. Output: `command=replace-admin-link result=REPLACED` (exit 0) or `refused reason=<CODE>` (exit 2). A lost Officer link still has no replacement command.

`provision-admin` against an existing Administrator is a no-op only when subject **and** email both match (case-insensitively); the same subject with a different email is refused as `ADMIN_EMAIL_MISMATCH`, so the provider user and the application can never silently disagree about the Administrator's address.

## Contracts the deployment must meet

**Cognito pool and app client**
- `UserAttributeUpdateSettings.AttributesRequireVerificationBeforeUpdate = ["email"]` (required so the old address stays in force until the new one is verified; the documentation says it also applies to `AdminUpdateUserAttributes`. **Confirmed live** by the Cognito-only harness, question 1 below).
- App client allowed OAuth scopes: `openid` **and** `aws.cognito.signin.user.admin`. Ordinary sign-in still requests only `openid`; the extra scope is requested only by the step-up sign-in. *Originally unverified:* whether Cognito's managed login v2 and a confidential client accept this scope. **Confirmed live** by the harness (questions 2 and 3 below).
- Access token validity at least 5 minutes (unchanged). Email as the sign-in name, admin-create-only, verified-email recovery (unchanged).
- The Administrator must be created with a **real, owner-controlled, verified email** (the current `admin@example.invalid` placeholder and permanent-password path cannot receive recovery or change codes), and `provision-admin` must be given that same address. Created without `--message-action SUPPRESS`, Cognito sends the temporary password.

**IAM (host role, on the run's own pool ARN only)**: `cognito-idp:AdminCreateUser`, `AdminGetUser`, `AdminDeleteUser` (existing) plus `AdminEnableUser`, `AdminDisableUser`, `AdminUserGlobalSignOut`, `AdminResetUserPassword`, `AdminUpdateUserAttributes`. `VerifyUserAttribute` uses the holder's own token and needs no IAM permission.

**Database**: migrations **V24**, **V25** (step-up columns on `auth_login_transaction`, the `CONFIRMING` state and lease on `account_email_change`) and **V26** (`confirm_attempt` fencing; it gives any `CONFIRMING` row already present in a V25 database its own attempt id before adding the constraint, so the upgrade neither fails nor loses the row).

**Application configuration**: no new properties for the runtime. The operator command gains `replace-admin-link` and one input, `APP_HOSTED_OPERATOR_CURRENT_SUBJECT_FINGERPRINT`. The new beans (`StepUpTokens`, `AccountEmailChangeService`, the `/api/account/email-change` endpoints) are created in the hosted runtime profile only. Migration **V24** must run with the owner role; the runtime role `hrpayroll_app` is granted exactly the privileges V24 lists.

**HTTP API** (all hosted runtime, JSON, `Cache-Control: no-store`, CSRF as for other POSTs)
- Admin only: `GET /api/employees/{id}/access` (now includes `canSuspend`, `canReinstate`, `canResetPassword`, `providerSync`, status `SUSPENDED`); `POST .../access/{suspend|reinstate}` body `{reason}`; `POST .../access/{reset-password|reconcile}`; `GET|POST .../access/email-change` (body `{newEmail}`), `POST .../access/email-change/{cancel|reconcile}`.
- Any signed-in role: `GET|POST /api/account/email-change` (body `{newEmail}`), `POST /api/account/email-change/{confirm|cancel|reconcile}` (confirm body `{code}`).
- `GET /api/account/email-change/step-up` (signed in; 302 to the provider with `prompt=login` and the extra scope; return path fixed to `/account/email`). The old `?step_up=true` on the login endpoint no longer exists.
- Errors: provider failures are 502, a wrong code 400, a missing step-up token 403 ("sign in again").

## Routine workflows that still needed a terminal or console

| Workflow | Status |
|---|---|
| Employee and Officer sign-in links | Replaced by invitations from the Employee record. `POST /api/identity-links` and the operator `link-officer` remain as legacy paths for compatibility. |
| Work jurisdiction, payroll tax declaration, contribution history | Now in the UI (Admin edits, Officer reads, the person sees their own). |
| First Administrator | `provision-admin` run by the operator. In the default demo launch it uses a placeholder email; in the opt-in invitations mode the launch requires a real, owner-controlled address (`ADMIN_EMAIL`) and Cognito emails the temporary password ([hosted-account-lifecycle-contract.md](hosted-account-lifecycle-contract.md) section 4). |
| Replacing a lost Administrator link | The operator command `replace-admin-link` (owner-assisted recovery above). A lost **Officer** link still has no replacement command. |
| Rehearsal-only stages (`rehearsal-clock`, `employee-account`, `verify-payslips`) | Terminal, not routine. |

## Cognito-only verification plan (originally "before another full rehearsal"): answered

The plan was run against throwaway pools by the harness `ops/hosted-demo/verify-accounts.sh` (runbook, "Cognito-only account verification"): a full run, then a targeted run after the duplicate-address fix. The original questions are kept below, each with its recorded outcome (full detail: [hosted-account-lifecycle-contract.md](hosted-account-lifecycle-contract.md) sections 8 and 9; run ids `v2612200441-48bee5` and `v2612200545-c18d46`). The harness was run by the owner; this page records the owner's report and the run reports, not an independent audit.

| # | Question | Outcome |
|---|---|---|
| 1 | `AdminUpdateUserAttributes` on `email` with verify-before-update: does a code go to the new address, and does the old address keep working until verified? | **PASS** (both runs) |
| 2 | Does `VerifyUserAttribute` succeed with an access token carrying `aws.cognito.signin.user.admin`, from managed login v2 with a confidential client and the code flow? | **PASS** (both runs) |
| 3 | After verification, does `AdminGetUser` show the new email with `email_verified=true`? | **PASS** (both runs) |
| 4 | Does a duplicate address fail at the provider in an email-username pool? | **Not as designed.** Creation of a duplicate is refused (`UsernameExistsException`), but `AdminUpdateUserAttributes` for an address another account holds is **accepted** and left pending; the original live failure is kept in the contract (section 8). The application therefore looks the address up first and refuses (`ADDRESS_IN_USE`); that guard was proven live by the targeted run |
| 5 | Does `AdminDisableUser` block sign-in and existing tokens; does `AdminEnableUser` restore it? | **PASS** (full run) |
| 6 | Does `AdminResetUserPassword` need a verified email, and how does it behave for a user in `FORCE_CHANGE_PASSWORD`? | **PASS** (full run) |
| 7 | Are plus-addressed emails accepted, and what is the default sending limit? | **PASS** (full run; default sender, limit noted) |
| 8 | Does `AdminUserGlobalSignOut` revoke refresh tokens? | **PASS** (full run) |
| 9 | Does managed login v2 honour `prompt=login` and put a fresh `auth_time` in the ID token? | **PASS** (both runs) |
| 10 | Does revoking the refresh token end the access token, and does `VerifyUserAttribute` still work with a token issued alongside a refresh token? | **PASS.** The revocation endpoint was exercised in the full run; the targeted run covered `VerifyUserAttribute` only |

Still not answered by those runs: the behaviour of Cognito after the one-day temporary-password limit, and the application's own callback and invitation links as a separate check (they were exercised only through the rehearsal).
