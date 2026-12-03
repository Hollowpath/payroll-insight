# Hosted mode runbook

Hosted mode is a cookie-session application behind an external OIDC provider (Amazon Cognito, confidential client). It starts through
the normal application path, but **nothing is deployed**: this is the local and operational contract. Design:
`planning/HOSTED_AUTH_DESIGN.md` (section 16). Synthetic data only until the deployment blockers below are closed.

## Modes

Exactly one profile decides the mode; there is no default and no fallback.

| Profile | Meaning |
|---|---|
| `local` | Local development (synthetic users, bearer token). Unchanged. |
| `hosted` | Cookie-session server. Local sign-in, seeders and demo tooling do not exist in this mode. |
| `hosted` + `operator` | One-shot operator command: no HTTP listener, one run, then the process ends. |

Neither profile, `local` with `hosted`, `operator` without `hosted`, or an `app.auth.mode` that disagrees with the profile: startup is
refused.

## Required settings (profile `hosted`)

Every value is required and has no default; a missing or invalid one fails startup and names the setting (never the value). Secrets come
from the environment or a secret store, never from a file in the repository. All addresses are https and not loopback.

| Setting (env var `APP_HOSTED_...`) | Notes |
|---|---|
| `issuer` | The provider's issuer, exactly as in its tokens. |
| `client-id`, `client-secret` | The confidential client. |
| `app-origin` | The deployment's own https origin. |
| `redirect-uri` | Exactly `app-origin` + `/api/auth/hosted/callback`. |
| `authorize-endpoint`, `token-endpoint`, `revocation-endpoint`, `logout-endpoint` | Provider endpoints; revocation shares the token endpoint's host. |
| `signed-out-uri` | A page on `app-origin`. |
| `discovery-uri`, `jwks-uri` | The provider's discovery document and key set. |
| `pkce-key`, `csrf-key` | Different base64 values of at least 32 random bytes each. |

Optional (ISO-8601 durations): `exchange-timeout` PT5S, `clock-skew` PT60S, `key-cache-ttl` PT10M, `key-max-stale` PT5M,
`key-min-refresh` PT30S, `key-fetch-timeout` PT4S, `revocation-timeout` PT3S (at most 5 s).

Also refused in hosted mode if present: `app.auth.local.jwt-secret`, any `app.seed.*` switch, `app.demo.time.*`.

## Dedicated database

The hosted database must never have run local mode. Startup (and the operator command) refuse it if there is any password hash, or any
audit evidence of local seeding or password changes. Run the migrations first (V15 adds the hosted tables); the application connects as
the restricted runtime role, not the owner.

## Operator command

Run once per step, with `SPRING_PROFILES_ACTIVE=hosted,operator` and the database settings. Input is environment variables (so a subject
is never on a command line):

| Variable | Meaning |
|---|---|
| `APP_HOSTED_ISSUER`, `APP_HOSTED_OPERATOR_ISSUER` | Must be the same issuer. |
| `APP_HOSTED_OPERATOR_EVIDENCE_CODES` | The owner's explicit allowlist of evidence codes, comma-separated. Required. |
| `APP_HOSTED_OPERATOR_COMMAND` | `provision-admin` or `link-officer`. Nothing else exists. |
| `APP_HOSTED_OPERATOR_SUBJECT` | The provider subject (`sub`) of the person. |
| `APP_HOSTED_OPERATOR_ADMIN_EMAIL`, `APP_HOSTED_OPERATOR_DISPLAY_NAME` | `provision-admin` only. |
| `APP_HOSTED_OPERATOR_LABEL`, `APP_HOSTED_OPERATOR_EVIDENCE_CODE`, `APP_HOSTED_OPERATOR_ATTESTATION_REFERENCE`, `APP_HOSTED_OPERATOR_CONFIRMED=true` | The attestation. The code must be on the allowlist. |

The output is one line, `command=<name> result=CREATED|NO_CHANGE` or `refused reason=<CODE>`; the subject and email are never printed. Exit
code 0 done, 2 refused, 3 unknown command. Repeating the same input changes nothing. **Replacing or revoking an Admin or Officer link
is not a command**; it stays pending the owner's recovery decision (OQ-H-9).

## First Admin and Officer sequence

1. **Operator:** `provision-admin` with the Admin's provider subject, email and name.
2. **Admin:** signs in through the application, then creates the Payroll Officer in the normal employee screen. The account is
   **passwordless** in hosted mode (no initial password is returned).
3. **Operator:** `link-officer` with the Officer's provider subject. The Officer can then sign in.
4. **Admin:** links Employee accounts in the application (`POST /api/identity-links`); Admin and Officer links are operator-only.

## Cleanup command

Finished hosted-auth rows are removed by a second one-shot command ('hosted' + 'maintenance' profiles; no HTTP listener, no provider
settings, one run, then the process ends). It is not scheduled by this repository; a scheduler is deployment work.

- **Role.** It connects as `hrpayroll_maint`, never the web runtime role or the owner, and refuses (exit 2,
  `refused reason=NOT_MAINTENANCE_ROLE`) if the session is any other role. Migration V18 makes sure the role exists (`NOLOGIN`) and
  grants it exactly SELECT and DELETE on `auth_session` and `auth_login_transaction` in that database; nothing else (no access to
  links, accounts or audit rows). V18 grants no CONNECT and no login.
- **Provisioning boundary.** A role is cluster-wide, a database is not. In the **hosted database only**, a privileged user runs
  `db/provisioning/maintenance_role.sql` with `SELECT set_config('app.maintenance_role_password', '<random 16+ characters>', false);`
  set on the same session (same pattern as the runtime role; the password is in no migration). It creates the role if missing, sets
  the login and password (idempotent), and grants CONNECT on that database alone. Run it before or after the migrations.
  Creating the role inside V18 needs CREATEROLE or superuser: the supported developer, demo and container paths migrate as the
  PostgreSQL superuser, so V18 just works there; a migration owner without CREATEROLE must run the script **first**, otherwise V18
  stops with a message naming it. If a local or demo database shares the cluster, V18 still applies there (the role and its table
  grants exist) but the role cannot connect to it, and the single cluster-wide password is the only shared secret; prefer a dedicated
  cluster for the hosted database. The web runtime role's grants are unchanged and it still cannot delete these rows.
- **Retention: 24 hours** after a session's expiry or revocation, whichever happened first (a row exactly 24 hours past is eligible).
  A live session is never deleted.
- **Order.** Sessions first; then login transactions that are 24 hours past their own expiry and that no remaining session references
  (the foreign key has no cascade). An unconsumed, unexpired transaction is never deleted. Identity links and audit rows are never touched.
- **Clock and batches.** Time is the operational (real) clock. Deletes run in batches: `APP_HOSTED_CLEANUP_BATCH_SIZE` (default 500,
  1-5000) rows per statement and `APP_HOSTED_CLEANUP_MAX_BATCHES` (default 200, 1-10000) statements per table per run. A run that
  hits the bound prints `complete=false`; the next run continues. Repeating a finished run deletes nothing.
- **Run:** `SPRING_PROFILES_ACTIVE=hosted,maintenance` with the database URL and the maintenance role's credentials. Output is one line,
  `command=cleanup sessions=<n> transactions=<n> batches=<n> complete=<true|false>`; exit 0 done, 2 refused. The command writes no
  audit row (the maintenance role cannot); the counts are in the process log.

## Tested behavior and pending deployment work

| Area | Status |
|---|---|
| Hosted startup refusals, settings validation, operator command, sign-in, Officer link and logout with the stub | Tested (`HostedStartupTest`, `HostedStartupIT`, `HostedRuntimeSettingsTest`, `HostedStartupChecksTest`) |
| Cleanup retention, order, batches, privileges; V18 fresh, V17 upgrade, shared cluster, owner without CREATEROLE | Tested (`HostedCleanupIT`, `HostedMigrationPathsIT`) |
| Real Cognito sign-in, validation, revocation, logout | Two disposable spikes (`docs/hosted-cognito-spike.md`); cost unverified in billing |
| Real pool, domain and callback configuration; production secrets; TLS and proxy; scheduling the cleanup; Admin/Officer replacement; `return_path` restoration | **Pending**, not done |

## Local check

`docs/hosted-smoke-test.md` runs the real-browser smoke test (local HTTPS, stub provider); `docs/hosted-cognito-spike.md` records the
real-Cognito spike. The automated startup checks are `HostedRuntimeSettingsTest`, `HostedStartupChecksTest`, `HostedStartupTest` and
`HostedStartupIT`; the cleanup and its privileges by `HostedCleanupIT`.

## Deployment blockers (not done)

Billing confirmation for both Cognito spikes (unverified); scheduling the cleanup command and provisioning its role in the hosted database; Admin and Officer
replacement (OQ-H-9); the real pool, domain and callback configuration and production secret handling; production TLS and reverse
proxy; `return_path` is not restored after sign-in. No AWS resource is created by this repository's change.
