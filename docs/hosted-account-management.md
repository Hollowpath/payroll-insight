# Hosted account management

How hosted-mode accounts are invited, suspended, reinstated, revoked and given a new login email, and what the identity provider (Cognito) must be configured to allow. The deployment scripts and runbook are maintained separately; this page states the contracts they must meet.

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
| Reset password | Provider starts its own recovery (`AdminResetUserPassword`) for an active person | provider only; sends a code only if the person has a verified email |
| Re-check provider | Re-derives desired provider state (enabled only while the link is `ACTIVE` and no suspension is open), up to 3 passes | provider reads and writes |

Provider state is tracked in `account_provider_sync` (`IN_SYNC`, `PENDING`, `FAILED`). The Administrator cannot be suspended (trigger) and the last active Administrator link cannot be ended without a replacement in the same transaction (deferred constraint trigger `admin_link_must_remain`).

## Login-email change

1. The holder (any role, including the sole Administrator) or the Admin (for an Employee or the Officer) starts a change. The row in `account_email_change` is written first (one open change per account, one open claim per address), then the provider is asked to change the email with **verify-before-update**: Cognito emails a code to the **new** address and keeps the old address in force.
2. Only the holder can finish it. The holder signs in again with a **step-up** (`/api/auth/hosted/login?step_up=true`), which requests the extra scope `aws.cognito.signin.user.admin`. The backend keeps the resulting access token **in memory only**, bound to that session, for 4 minutes (max 5 code attempts), and uses it for `VerifyUserAttribute`. It is never stored, logged or returned.
3. After confirming, the backend reads the provider (`AdminGetUser`) and commits the new address to `user_identity` only if the provider now has that address, verified. A timeout after the provider applied the change is healed by `reconcile`. A provider email that differs from the database with no open change is reported as **diverged** and never adopted.
4. Duplicates are refused with one generic message (database claim, then the provider's own refusal). Audit rows hold ids and a short hash fingerprint, never an address. The `(issuer, sub)` link is never touched.
5. The employee edit form no longer changes the login email of a person who has an active sign-in link (it would desynchronise the provider); it points to "Change login email".

**Lost access.** If the holder cannot receive the code at the new address, the change expires after 24 hours or is cancelled by the holder or Admin; the old address keeps working throughout. If the Administrator loses the mailbox entirely, the owner-assisted path is: use Cognito's account recovery or the owner's AWS access to reset the Administrator user. There is **no operator command to replace the Administrator's link** (only `provision-admin` and `link-officer` exist, and a replacement is deliberately not one of them); adding one is an open decision for the owner. The database already permits it (a link replacement in one transaction satisfies the deferred guard).

## Contracts the deployment must meet

**Cognito pool and app client**
- `UserAttributeUpdateSettings.AttributesRequireVerificationBeforeUpdate = ["email"]` (required so the old address stays in force until the new one is verified; the documentation says it also applies to `AdminUpdateUserAttributes`, which is to be confirmed by the Cognito-only verification below).
- App client allowed OAuth scopes: `openid` **and** `aws.cognito.signin.user.admin`. Ordinary sign-in still requests only `openid`; the extra scope is requested only by the step-up sign-in. Whether Cognito's managed login v2 and a confidential client accept this scope is unverified.
- Access token validity at least 5 minutes (unchanged). Email as the sign-in name, admin-create-only, verified-email recovery (unchanged).
- The Administrator must be created with a **real, owner-controlled, verified email** (the current `admin@example.invalid` placeholder and permanent-password path cannot receive recovery or change codes), and `provision-admin` must be given that same address. Created without `--message-action SUPPRESS`, Cognito sends the temporary password.

**IAM (host role, on the run's own pool ARN only)**: `cognito-idp:AdminCreateUser`, `AdminGetUser`, `AdminDeleteUser` (existing) plus `AdminEnableUser`, `AdminDisableUser`, `AdminUserGlobalSignOut`, `AdminResetUserPassword`, `AdminUpdateUserAttributes`. `VerifyUserAttribute` uses the holder's own token and needs no IAM permission.

**Application configuration**: no new properties. The new beans (`StepUpTokens`, `AccountEmailChangeService`, the `/api/account/email-change` endpoints) are created in the hosted runtime profile only. Migration **V24** must run with the owner role; the runtime role `hrpayroll_app` is granted exactly the privileges V24 lists.

**HTTP API** (all hosted runtime, JSON, `Cache-Control: no-store`, CSRF as for other POSTs)
- Admin only: `GET /api/employees/{id}/access` (now includes `canSuspend`, `canReinstate`, `canResetPassword`, `providerSync`, status `SUSPENDED`); `POST .../access/{suspend|reinstate}` body `{reason}`; `POST .../access/{reset-password|reconcile}`; `GET|POST .../access/email-change` (body `{newEmail}`), `POST .../access/email-change/{cancel|reconcile}`.
- Any signed-in role: `GET|POST /api/account/email-change` (body `{newEmail}`), `POST /api/account/email-change/{confirm|cancel|reconcile}` (confirm body `{code}`).
- `GET /api/auth/hosted/login?step_up=true` (return path is fixed to `/account/email`).
- Errors: provider failures are 502, a wrong code 400, a missing step-up token 403 ("sign in again").

## Routine workflows that still needed a terminal or console

| Workflow | Status |
|---|---|
| Employee and Officer sign-in links | Replaced by invitations from the Employee record. `POST /api/identity-links` and the operator `link-officer` remain as legacy paths for compatibility. |
| Work jurisdiction, payroll tax declaration, contribution history | Now in the UI (Admin edits, Officer reads, the person sees their own). |
| First Administrator | Still `provision-admin` run by the operator with a placeholder email; contract above. |
| Replacing a lost Administrator link | No supported path (see above). |
| Rehearsal-only stages (`rehearsal-clock`, `employee-account`, `verify-payslips`) | Terminal, not routine. |

## Cognito-only verification plan (before another full rehearsal)

Run against a throwaway pool created only for this check, with two real mailboxes, then delete the pool. Record each answer.

1. Does `AdminUpdateUserAttributes` on `email` with verify-before-update send a code to the new address, and does the old address still sign in until it is verified?
2. Does `VerifyUserAttribute` succeed with an access token that carries `aws.cognito.signin.user.admin`, obtained through managed login v2 with a confidential client and the code flow? Is the scope accepted at all?
3. After verification, does `AdminGetUser` show the new email with `email_verified=true`, and does sign-in work only with the new address?
4. Does a duplicate address fail at the provider (and with what error) in a pool with email as the username?
5. Does `AdminDisableUser` block sign-in and make existing access tokens unusable; does `AdminEnableUser` restore sign-in?
6. Does `AdminResetUserPassword` need a verified email, and does it work for a user still in `FORCE_CHANGE_PASSWORD`? Does "Forgot your password" work in that state?
7. Are plus-addressed emails accepted, and what is the default email sending limit?
8. Does `AdminUserGlobalSignOut` revoke refresh tokens as documented?

Until these are answered, the provider operations are covered only by tests with a controllable fake provider.
