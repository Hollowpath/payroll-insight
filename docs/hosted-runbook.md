# Hosted mode runbook

> **Document type: current operational contract for hosted mode** (local and deployment behaviour of the application). Map: [hosted-and-aws-guide.md](hosted-and-aws-guide.md).
>
> **Status as of 2026-12-21.** "Nothing is deployed" below is the original opening and describes the repository's own change. The hosted stack has since been deployed in temporary AWS demo runs (`docs/hosted-demo-runbook.md`; rehearsal record in `docs/deployment-verification-2026-12-20.md`) and torn down. The section "Still to verify on real RDS" carries a dated note.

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

Also refused in hosted mode if present: `app.auth.local.jwt-secret`, any `app.seed.*` switch, `app.demo.time.*`. The isolated synthetic rehearsal clock (`app.rehearsal.*`) is a separate, heavily gated exception for a disposable domain-free rehearsal only: see `hosted-demo-runbook.md`, section 20.

## Dedicated database

The hosted database must never have run local mode. Startup (and the operator command) refuse it if there is any password hash, or any
audit evidence of local seeding or password changes. Run the migrations first (V15 adds the hosted tables); the application connects as
the restricted runtime role, not the owner.

## Database setup order

The same order serves a fresh database and an upgrade (the migrations are forward-only; an upgrade just applies the newer ones). It was
rehearsed on disposable PostgreSQL 16 with a **non-superuser** migration account (`HostedDatabaseSetupIT`); the real RDS check is at the end.

**The migration account** is a normal login role that owns the hosted database and has `CREATEROLE`, and nothing else (no superuser, no
`CREATEDB`, no replication). On RDS this is the master user, or a role it creates. Creating it, the dedicated database, and the grant below
is privileged, one-time work done outside this repository (it is an AWS and database-administration step, not an application one).
**Before any password is sent, `pg_stat_statements.track_utility` must be `off`** (found on the RDS rehearsal: with it on, a top-level `CREATE ROLE ... PASSWORD` is stored verbatim in `pg_stat_statements` even with `log_statement=none`). Set it in the DB parameter group, and also verify it in the privileged session that sends the step-0 password and stop if it is not `off` (`pgss_guard_sql` in `ops/rds-rehearsal/probe-lib.sh` is the tested guard). Provisioning through `set_config` and a `DO` block is not stored.
PostgreSQL 16 lets such an account alter only roles it created or holds `ADMIN OPTION` on; if a role was created by anyone else, a
privileged user must run `GRANT hrpayroll_app TO <account> WITH ADMIN OPTION` (or `hrpayroll_maint`) first.

| Step | Who | What | Notes |
|---|---|---|---|
| 0 | privileged user, once | Create the migration account and the hosted database (owned by it). `GRANT SET ON PARAMETER log_min_error_statement, log_error_verbosity, log_statement, log_min_duration_statement TO <account>` (PostgreSQL 15+). | Not needed for a superuser. See "Secret-safe logging". |
| 1 | migration account | **`migrate` image, default entrypoint**: provisions `hrpayroll_app` (`runtime_role.sql`, password from `APP_DB_PASSWORD`), then runs Flyway. | Every database, local stack included. Needs `POSTGRES_HOST`, `POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD`, `APP_DB_PASSWORD`. |
| 2 | migration account | **Explicit hosted step**: `--entrypoint sh <migrate image> /usr/local/bin/provision-maintenance.sh` with `MAINT_DB_PASSWORD` and the same connection variables. Gives `hrpayroll_maint` its login and `CONNECT` on this one database. | Hosted database only; never run by `migrate.sh`, the local stack or CI paths. Safe before or after step 1's Flyway. Repeatable (also rotates the password). |
| 3 | deployment | Start the web application as `hrpayroll_app` and schedule the cleanup command as `hrpayroll_maint` (see Cleanup command). | The application never receives migration or maintenance credentials except the cleanup job, which gets only its own. |

Passwords are at least 16 characters of letters, digits and `. _ ~ -` (random hex is recommended); anything else is rejected before a
single byte reaches the database. Flyway migrations V1–V14 and every other released migration are unchanged. V2 revokes `PUBLIC` access to the database it
migrates, so a database is isolated from `hrpayroll_maint` once its migrations have run.

**Non-superuser behavior (found in the rehearsal).** `ALTER ROLE` by a `CREATEROLE` account cannot restate `SUPERUSER`, `REPLICATION` or
`BYPASSRLS`, even to switch them off. So when the connecting account is not a superuser, the provisioning SQL changes only the login and
password of an existing role and then **refuses** a role that has any privileged attribute (nothing is changed), instead of silently
repairing it. A superuser keeps the earlier behavior (it re-states every restriction).

### Secret-safe logging

Provisioning sends a password inside SQL, which PostgreSQL could write to its log (the statement, or the statement in an error). Each run
therefore first sets `log_min_error_statement='panic'`, `log_error_verbosity='terse'`, `log_statement='none'` and
`log_min_duration_statement=-1` for the session. Changing these needs superuser or, on PostgreSQL 15 and later, `GRANT SET ON PARAMETER`
for the migration account (step 0). **There is no way to skip them: if they cannot be applied, the run stops before the password is
sent**, exits 1, and says which privilege is missing (the message names only parameters). The script's own psql output is discarded
afterwards, so a later failure prints only a generic message. The rehearsal runs the server with `log_statement=all` and proves the
passwords are absent from its log after a successful run, a refusal, and a failure after the password was sent, and that the same log
does reveal a secret when the protections are absent.

Limits: this covers the provisioning step's statements. It does not cover other tools, a log that records connections or parameters
at the platform level, or extensions that keep query text; check the target platform's logging (see the RDS check below).

### Rehearsal result and the remaining RDS check

Tested on disposable PostgreSQL 16 with a non-superuser migration account: fresh installation and an upgrade from V14 (the last
release before hosted authentication) to the latest, runtime-role provisioning, Flyway, the explicit maintenance step, a password
rotation, the web application starting as `hrpayroll_app`, the cleanup command running as `hrpayroll_maint`, and `hrpayroll_maint`
being refused by a second database in the same cluster that never received step 2.

**Still to verify on real RDS for PostgreSQL 16** (nothing here had run on RDS when this list was written):

> **Update 2026-12-21:** four live RDS rehearsal runs on 2026-12-04 followed (`docs/rds-rehearsal-plan.md` section 9b). The fourth passed migrations, role provisioning, verified TLS, plaintext refusal and zero password matches in the RDS log, container output and `pg_stat_statements`, and the 2026-12-20 rehearsal ran the application on RDS. The numbered items are **not individually ticked here**; consult those records before relying on any one of them. Billing for the runs is pending.

1. The master user (a member of `rds_superuser`, not a superuser) can create `hrpayroll_app` and `hrpayroll_maint`, alter them afterwards,
   and run `GRANT CONNECT ON DATABASE` (steps 1 and 2).
2. Which of the four log settings the migration account may set, or have granted with `GRANT SET ON PARAMETER`. If RDS refuses, the scripts
   stop (fail closed); the options are then an RDS-supported grant, or fixing the values in the DB parameter group (an owner decision;
   the script would still check by trying to set them).
3. V3's `CREATE EXTENSION btree_gist` and V2's `REVOKE ... ON DATABASE` work for the database owner on RDS.
4. What the RDS log configuration does with statements: log parameters in the DB parameter group, the log export to CloudWatch, and
   `pg_stat_statements` (which keeps query text) must not retain a password.
5. TLS to the database: the hosted Compose stack requires `verify-full` against a mounted CA (`docs/hosted-containers.md`) for the scripts, Flyway and every JDBC consumer, rehearsed against a test CA; still to check on RDS: its certificate names and CA bundle.
6. Network path from the migration job and the cleanup job to the private instance.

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

**Owner decision (2026-12-04): the solo demo keeps privileged-link replacement disabled.** No replace, revoke or recovery command exists in the demo, and none will be added for it: the owner's direction is an independent second approver for every replacement, which a single-person demo cannot provide. A lost Admin or Officer sign-in in the demo is handled by rebuilding the disposable environment. The two-approver recovery design (`planning/HOSTED_AUTH_DESIGN.md`, section 17) applies only to a deployment with the people it needs; it is not built.

## First Admin and Officer sequence

1. **Operator:** `provision-admin` with the Admin's provider subject, email and name.
2. **Admin:** signs in through the application, then creates the Payroll Officer in the normal employee screen. The account is
   **passwordless** in hosted mode (no initial password is returned).
3. **Operator:** `link-officer` with the Officer's provider subject. The Officer can then sign in.
4. **Admin:** links Employee accounts in the application (`POST /api/identity-links`); Admin and Officer links are operator-only.
   Or, with the optional invitation feature, **sends an invitation from the Employee record** and later revokes access there: see
   [hosted-employee-invitations.md](hosted-employee-invitations.md). It is off by default and needs a Cognito pool set up for it.

## Cleanup command

Finished hosted-auth rows are removed by a second one-shot command ('hosted' + 'maintenance' profiles; no HTTP listener, no provider
settings, one run, then the process ends). It is not scheduled by this repository; a scheduler is deployment work.

- **Role.** It connects as `hrpayroll_maint`, never the web runtime role or the owner, and refuses (exit 2,
  `refused reason=NOT_MAINTENANCE_ROLE`) if the session is any other role. Migration V18 makes sure the role exists (`NOLOGIN`) and
  grants it exactly SELECT and DELETE on `auth_session` and `auth_login_transaction` in that database; nothing else (no access to
  links, accounts or audit rows). V18 grants no CONNECT and no login.
- **Provisioning boundary.** (The deployment path is "Database setup order" above: `provision-maintenance.sh` wraps the same SQL.)
  A role is cluster-wide, a database is not. In the **hosted database only**, a privileged user runs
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

## Upgrading from V28 to V29, and rolling back

**Never executed against a real hosted stack.** The commands are assembled from `ops/hosted-demo/` and the Compose files. There is **no scripted
in-place upgrade**: `host-stages.sh` has no `migrate` stage (migration is inside `provision`, which creates the role and database and cannot be re-run),
and `40-stages.sh` does not expose `quiesce`. The demo stack is disposable; building a new one is the scripted route.

Two prerequisites for an in-place upgrade are manual:

- **Migration password.** `provision` generates it and deletes it. A database administrator must set a new one for `hrpayroll_migrator`, with the
  protections of "Secret-safe logging" (including `pg_stat_statements.track_utility = off`). No script here does that.
- **New images.** Build with `bash ops/hosted-demo/05-build-images.sh` (it overwrites its previous archives, so keep a copy or the old commit). Upload each
  `migrate`, `backend` and `frontend` archive to `s3://<bucket>/images/<name>.tar.gz` as `10-launch.sh` does.

On the host, as root (Session Manager):

```bash
dc() { docker compose -p hrpayroll-hosted -f /opt/hrp/docker-compose.hosted.yml -f /opt/hrp/docker-compose.hosted-demo.yml "$@"; }
```

1. **Back up** (from the owner's machine): `bash ops/hosted-demo/60-backup.sh <run>`. It stops the backend, snapshots, then **starts it again**, so do
   this before stopping.
2. **Stop the backend:** `dc --env-file /etc/hrp/stack.env stop backend` (what the `quiesce` stage runs).
3. **Confirm it is stopped:** `dc --env-file /etc/hrp/stack.env ps -a backend` must show it exited, not running. Stop here if it does not. Also check that
   no other backend uses this database.
4. **Load the new images** (the line `prep` uses; do not re-run `prep`):
   `for i in migrate backend frontend; do aws s3 cp "s3://<bucket>/images/$i.tar.gz" - --region ap-southeast-1 --only-show-errors | gunzip | docker load; done`
5. **Migrate, Flyway only** (`flyway` skips runtime-role provisioning). Create `/run/hrp/migrate.env`, mode 600, with `HOSTED_DB_HOST`,
   `HOSTED_DB_NAME=hrpayroll`, `HOSTED_DB_CA_DIR=/etc/hrp/dbca`, `HOSTED_MIGRATION_USER=hrpayroll_migrator` and `HOSTED_MIGRATION_PASSWORD`, then
   `dc --env-file /run/hrp/migrate.env --profile setup run --rm migrate flyway`. It must exit 0 and end with `migrate: done`.
6. **Verify the schema.** Create `/run/hrp/mig.env`, mode 600, with `PGHOST`, `PGPORT=5432`, `PGUSER=hrpayroll_migrator`, `PGPASSWORD`,
   `PGDATABASE=hrpayroll`, `PGSSLMODE=verify-full`, `PGSSLROOTCERT=/dbca/ca.pem`, then:

   ```bash
   docker run --rm -i --env-file /run/hrp/mig.env -v /etc/hrp/dbca:/dbca:ro --entrypoint psql hrpayroll-hosted-migrate:local -v ON_ERROR_STOP=1 <<'SQL'
   SELECT version, description, success FROM flyway_schema_history WHERE version IN ('28', '29') ORDER BY installed_rank;
   SELECT indexname, indexdef FROM pg_indexes WHERE schemaname = 'public' AND tablename = 'auth_login_transaction' AND indexname = 'ix_login_tx_binder';
   SQL
   ```

   Expect versions 28 and 29 with `success = t`, and one index row on `(binder_hash)`. Then delete both files: `rm -f /run/hrp/migrate.env /run/hrp/mig.env`.
7. **Start** the new backend and frontend together: `bash ops/hosted-demo/40-stages.sh <run> up` from the owner's machine (a rehearsal run also needs
   `REHEARSAL_TARGET`). It runs `up -d --no-build --wait`, then checks HTTPS. Do not use the `resume` stage: it starts the old container.
8. **Verify healthy:** `dc --env-file /etc/hrp/stack.env ps -a` shows backend, frontend and proxy running and healthy. On failure read
   `dc --env-file /etc/hrp/stack.env logs backend`.

**Rollback** to the V28 application. V29 is only an index, so **leave the schema and `flyway_schema_history` as they are**; do not drop the index or
restore a snapshot for this.

1. Repeat steps 2 and 3.
2. Put back the previous `backend` **and** `frontend` archives (or rebuild them from the previous commit) and load them as in step 4. Roll both back
   together: a V28 backend ignores `X-Expected-Attempt` and sends no `signed-out` problem type, which the new frontend relies on.
3. Repeat steps 7 and 8. Do not run `migrate`.

A rollback past V28 is different: see **Rollback** under "Cookies after a session or sign-in ends".

## Tested behavior and pending deployment work

| Area | Status |
|---|---|
| Hosted startup refusals, settings validation, operator command, sign-in, Officer link and logout with the stub | Tested (`HostedStartupTest`, `HostedStartupIT`, `HostedRuntimeSettingsTest`, `HostedStartupChecksTest`) |
| Cleanup retention, order, batches, privileges; V18 fresh, V17 upgrade, shared cluster, owner without CREATEROLE | Tested (`HostedCleanupIT`, `HostedMigrationPathsIT`) |
| Setup order with a non-superuser migration account: fresh and V14 upgrade, runtime and maintenance provisioning, log protections (required, fail closed), startup, cleanup, shared-cluster isolation | Tested on disposable PostgreSQL 16 (`HostedDatabaseSetupIT`); **not yet on RDS** (checklist under "Database setup order") |
| Real Cognito sign-in, validation, revocation, logout | Two disposable spikes (`docs/hosted-cognito-spike.md`); cost unverified in billing |
| Real pool, domain and callback configuration; production secrets; TLS and proxy; scheduling the cleanup; Admin/Officer replacement; `return_path` restoration | **Pending**, not done |

## Local check

`docs/hosted-containers.md` is the container shape of hosted mode and its local rehearsal (disposable PostgreSQL, the stub, an HTTPS proxy; not RDS). `docs/hosted-smoke-test.md` runs the real-browser smoke test (local HTTPS, stub provider); `docs/hosted-cognito-spike.md` records the
real-Cognito spike. The automated startup checks are `HostedRuntimeSettingsTest`, `HostedStartupChecksTest`, `HostedStartupTest` and
`HostedStartupIT`; the cleanup and its privileges by `HostedCleanupIT`.

## Deployment blockers (not done)

Billing confirmation for both Cognito spikes (unverified); the RDS verification of the database setup path (see "Database setup order"); scheduling the cleanup command (its role provisioning is the explicit step 2, tested on disposable PostgreSQL only); Admin and Officer
replacement (OQ-H-9); the real pool, domain and callback configuration and production secret handling; production TLS and reverse
proxy; `return_path` is not restored after sign-in. No AWS resource is created by this repository's change.

## Session lifetime

A session ends **30 minutes after the last activity** or **8 hours after sign-in**, whichever comes first. Both are enforced on the server for every request
(`auth_session.last_seen_at` and the fixed `expires_at`); the browser only warns five minutes before either end.

- Activity is any request the person caused, plus a report of their own keyboard or pointer use at most every five minutes (so a long form is not idle).
  Periodic status checks the page makes on its own (payslip and explanation polling, the session-timing read) carry `X-Background-Poll` or use
  `GET /api/auth/session`, and are **never** activity: an abandoned page cannot keep a session alive.
- Activity is written at most once a minute per session, by one conditional UPDATE that cannot revive a revoked, expired or idle-expired session; the database
  guard refuses the same thing independently. Logout, link revocation and suspension still end a session immediately.
- The 8-hour end is fixed when the session is issued (`expires_at`, immutable) and activity never moves it. "Stay signed in" (`POST /api/auth/activity`) therefore
  helps only against the inactivity end; the page says so when the 8-hour end is the nearer.
- The proof cookie carries `Max-Age=28800` and the secret 29400; the server, not the cookie, decides when the session is over (see "Cookies after a session or sign-in ends" below).
- Migration V27 keeps every existing session's original `expires_at` (15 minutes) and backfills `last_seen_at = created_at`, including revoked rows.

### Cookies after a session or sign-in ends

A session needs the start secret and the proof, so that no single late reply and no single copied cookie is enough. The browser must also still hold
the attempt marker of that sign-in.

| Cookie | Written by | Purpose |
|---|---|---|
| `__Host-hrp_session` (Strict) | starting a sign-in, only | the secret chosen at the start; alone it authenticates nothing |
| `__Host-hrp_tx` (Lax, 10 minutes) | starting a sign-in or an email re-authentication | the binder, derived from the secret |
| `__Host-hrp_p_<sign-in>` (Strict) | a successful callback, only | the proof; a session needs the secret and the proof |
| `__Host-hrp_attempt` (Strict, script-readable, 24 hours) | the app, on the **Sign in** click, only | not a credential; a session works only while it holds the value its sign-in started with |

- **Starting a new sign-in signs this browser out**, even if the new one is then cancelled, abandoned or fails. Use **Sign in** only when you mean to
  replace the session, and close other tabs on a shared computer.
- **Sign-out** revokes the sessions and cancels the pending sign-ins named by the secret, on the server, even if its reply is lost. A cancelled
  sign-in can never issue a session (`auth_login_transaction.cancelled_at`, migration V28).
- **Stale pages** send the account they show in `X-Expected-Account`; a different account gets 409 `account-changed` before any side effect.
- **Only the app can start a sign-in.** The server requires `Sec-Fetch-Site: same-origin`, and an `attempt` parameter equal to the marker cookie, and
  otherwise changes and revokes nothing. A typed or bookmarked sign-in URL, a link from another site, and a tab still running the old frontend land
  on the sign-in screen; click the button there (reload an old tab first).
- **Browsers:** Chrome and Edge 76 or later, Firefox 90 or later, Safari 16.4 or later. Older browsers do not send `Sec-Fetch-Site` and cannot sign in.
- **Cookie limit.** Sign-in start and sign-out expire the proof cookies the browser presents, at most 10 per reply, so ordinary use holds one. The
  earlier design, one session cookie per sign-in, failed at about 90 real sign-ins without a successful page load; a lockout at 95 cookies was
  reached only with injected cookies. Cookies left from that design are ignored and expire within 8 hours, but count toward the header limit until then.
  With injected leftover proofs, measured in Chrome behind the test nginx: up to 79, everything works; at 80 to 82 the app loads but sign-in and
  sign-out fail with HTTP 400; at 83 or more the app cannot sign the browser in. Clear the site's cookies, or wait up to 8 hours.
- **Deployment.** Stop the old application first, and keep it stopped until the new one is up. On the demo host run the `quiesce` stage of
  `ops/hosted-demo/host-stages.sh`, which runs `docker compose -p hrpayroll-hosted -f /opt/hrp/docker-compose.hosted.yml
  -f /opt/hrp/docker-compose.hosted-demo.yml --env-file /etc/hrp/stack.env stop backend`; elsewhere stop the `backend` service of your stack. Nothing
  enforces this: a backend left running can create sessions after V28 revokes them. Then apply V28 and start the new backend and frontend together. Full steps: [Upgrading from V28 to V29](#upgrading-from-v28-to-v29-and-rolling-back).
- **V28** revokes every unrevoked session (reason `OPERATOR`), with **no audit events**, so everyone signs in once. Pending sign-in rows are kept,
  but one started on the old version cannot sign the user in. The backend refuses to start on a schema without V28's column (`HOSTED_SCHEMA_OUTDATED`).
- **V28 audit gap.** V28 changed those session rows and wrote nothing to the audit trail: there is no audit record of which sessions it revoked, or
  that it revoked them. **Do not reconstruct or infer those events** from `auth_session` rows with `revoked_reason = 'OPERATOR'`: the reason does not
  identify the migration, so such a row is not evidence that V28 revoked it. V29 adds no audit rows. Cleanup also deletes revoked sessions after 24 hours.
- **V29** (`V29__login_transaction_binder_index.sql`) adds one index, `ix_login_tx_binder` on `auth_login_transaction (binder_hash)`. No data, column,
  grant or session changes. The startup check does **not** look for it, so verify it as below.
- **Rollback.** Redeploy the old code; the column stays and is ignored. Sessions from before the upgrade stay revoked, sessions made by the new
  code do not resolve, and a sign-in cancelled before the rollback stays unusable. Sessions created while rolled back survive a later roll-forward,
  because V28 does not run again: revoke all sessions before rolling back a second time.

### The attempt marker: refused by the browser, not revoked

Clicking **Sign in** writes a new marker before the browser leaves the page. If that request never reaches the server (for example, offline), an older
sign-in that completes afterwards is **refused in this browser**. The server has not revoked anything:

- The older session stays live on the server until the inactivity limit (30 minutes), and a `SIGN_IN` audit event exists with no `SIGN_OUT`.
- **Putting the old marker value back makes it work again.** The value is not secret: it is in the sign-in URL and the OAuth `state`, so it can be in
  history and server or provider logs, and script on this origin can write it.
- Sign-out, or a later sign-in start, that reaches the server revokes it.
- A late email re-authentication callback can still create a session; its provider tokens are held in server memory for up to about 4.5 minutes.
- **Blocked writes.** If the browser does not keep the new marker, the app shows a message and does not navigate. The old marker stays, so an existing
  session remains usable and an older sign-in in flight can still complete.
- A failed **Sign in** click leaves this browser signed out, although the server has ended nothing.

**What this does not cover**

- **A Sign out that never reaches the server** ends nothing on the server. See "Sign out that cannot be confirmed" below.
- **A very late sign-in start**, or two started at once, can replace the secret and sign the newer session out. It never switches accounts. The
  unreachable session ends by the inactivity timeout.
- **A very late email re-authentication start** can replace a newer sign-in's binder, so that sign-in fails and the browser stays signed out.
- **A copied secret** cannot authenticate, but with a forged `Origin` header it can sign that browser's session out.

### Sign out that cannot be confirmed

App sign-out is **confirmed** only by a 200, or by a 401 of type `urn:hrpayroll:problem:signed-out`. A network error, a time limit, a 5xx, a 403 or any
other 401 is **unconfirmed**. (409 `account-changed` still shows the "different account" screen.)

- Payroll pages are removed and the app shows "Sign-out could not be confirmed. Your session may still be active." with **Try sign-out again**.
  Nothing retries by itself or is queued.
- Under the browser's Web Lock `hrp-attempt` (which **Sign in** also takes), the tab replaces the attempt marker if the cookie still holds the marker its
  session was restored under; otherwise it writes nothing. A newer sign-in is left alone.
- The warning survives a reload through one `localStorage` entry that holds marker values only (no credential, no payroll data). While the recorded marker
  is current the app does not restore pages. Other open tabs hide their data. A confirmed sign-out, or a session restored under a different marker, clears it.
- A retry sends nothing if a newer sign-in was started in this browser. Otherwise it sends `POST /api/auth/logout` with `X-Expected-Attempt`; the server
  answers 409 `urn:hrpayroll:problem:attempt-changed`, changing nothing, if that differs from the marker cookie in the same request. A 401 from
  `/api/auth/me` is never taken as signed out: the POST is still sent.
- The provider logout follows only a confirmed app sign-out. A failure there is reported as a provider failure.
- While a sign-out is unconfirmed, no email re-verification is started: it would be a new sign-in under the same marker, which a late failure could not
  tell apart. One started before **Sign out** was clicked is older, and the sign-out is meant to end it.
- **A warning without its own token, over an unchanged marker, sends nothing.** After a reload, or on a screen that never held the token, a marker that
  could not be replaced may already cover a newer session. The page offers only **Reopen the app**: no token is read and no logout is sent. Choosing it
  gives the warning up and shows who is signed in now, from where **Sign out** works as usual. A reply lost while the page was being closed or reloaded
  ends up here too, because the marker had not been replaced yet.
- **A refused CSRF token is never retried for a sign-out.** It means the session in this browser is not the one the page holds a token for, such as a newer
  email re-verification. The tab hides payroll, sends nothing more and offers **Reopen the app**, which shows who is signed in now without signing anyone
  out. This includes the first **Sign out** from a tab left open across a later sign-in of the same account: it no longer signs the browser out.
- **A browser without Web Locks, working site storage or cookie writes** gets no hosted sign-in and no email re-verification. A session it already holds
  restores no payroll page, only **Sign out**. A lock request the browser rejects at sign-in or re-verification is reported the same way.

Limits:

- **This is not sign-out until confirmed.** The server session stays live until a sign-out reaches the server or it reaches its inactivity or 8-hour
  limit. On a shared computer, do not leave until sign-out is confirmed.
- **No new sign-in from the app while unconfirmed.** A tab opened or reloaded shows the warning without a **Sign in** button, for anyone using this
  browser, until a retry is confirmed, someone chooses **Reopen the app** where it is offered, or a newer sign-in is started by other means. While a
  warning offers only a retry and the server cannot be reached, it stays.
- The marker change is a browser-side refusal, not revocation; as described above, the marker is not secret and restoring its old value undoes it.
- **A capability lost under an open page** (Web Locks, storage or cookie writes): the marker may not be replaced, so the older session or an older sign-in
  in flight can still become usable in this browser, and the warning may not survive a reload or reach other tabs.
- **A retry after the marker was replaced** still reads a token for whatever session the browser has under the new marker. The old session is bound to
  the old one, and the app's buttons start nothing under the new one while the warning is stored. A sign-in or re-verification started by other means, such
  as a typed start address, keeps the current marker: a later **Try sign-out again** could end that session.

### Sign-in and sign-out at the provider

The provider keeps its own sign-in session (documented by AWS as one hour for Cognito managed login), separate from the application's.

- **Every sign-in asks for credentials again.** The authorization request carries `prompt=login`, and the callback requires an ID-token `auth_time` no
  earlier than the start of that login transaction, less the clock skew. A missing or older value is refused with no session. A provider authentication
  made within the skew allowance before the transaction would pass that check, so `prompt=login` is the control inside that window.
- **The server and provider clocks must agree.** If the application's clock is ahead of the provider's by more than the allowed skew, every sign-in is refused.
- **prompt=login needs Cognito managed login.** The classic hosted UI does not honour it. `ops/hosted-demo/20-cognito.sh` creates a managed login (version 2) domain.
- A 401 of type `urn:hrpayroll:problem:nothing-to-end` means the request named no sign-in (the start secret is gone): no retry is offered, only a new
  sign-in and the provider sign-out.
- **Sign out that gets 401** continues to the provider's logout page only when the problem type is `urn:hrpayroll:problem:signed-out`, which the server
  sends when the start secret was presented and the sign-in was cancelled or revoked. Any other 401 is unconfirmed (see "Sign out that cannot be confirmed").
- **Every hosted sign-in screen offers "Sign out of the sign-in service"**, for a session that ended before anyone clicked Sign out.
- Both use `GET /api/auth/hosted/provider-logout`. It returns only the configured logout URL, takes no destination from the caller, answers 409 while the
  browser still has a live application session, and never counts as activity.
- **A session restored from another tab** (that 409) makes the page abort any Sign out still waiting for an answer and ignore its late result, so the
  restored session can be signed out straight away. Aborting does not undo a sign-out the server has already carried out. If the session ends while
  it is being restored, the page says so and asks the person to sign in again.

Limits: a person who leaves without using either control stays signed in at the provider until its session ends, although this application will ask for
credentials again. Other applications that share the provider are not covered.

**Still to confirm with real Cognito** (tested here only against the local stub):

1. `prompt=login` asks for credentials while a provider session exists, including the first-password and forgot-password flows.
2. The ID token carries a numeric `auth_time` for that new authentication, within the clock skew.
3. The logout URL ends a live provider session when the application session is already gone, and redirects back when there is no provider session.

The cookie and late-reply behaviour above has likewise not been verified against real Cognito.
