# Hosted container stack and local rehearsal

> **Document type: description of the hosted container stack and its local rehearsal** (current for the Compose files). Map: [hosted-and-aws-guide.md](hosted-and-aws-guide.md).
>
> **Status as of 2026-12-21.** The sentences below that say nothing is deployed describe the Compose file and the local rehearsal they were written for. The same stack was later deployed on a temporary EC2 host with RDS in the demo runs and torn down; see `docs/hosted-demo-runbook.md` and `docs/deployment-verification-2026-12-20.md`. The "Not verified here" list is the state of the local rehearsal and carries a dated note.

`docker-compose.hosted.yml` is the container shape of hosted mode: an HTTPS proxy, the web server, the backend under
`SPRING_PROFILES_ACTIVE=hosted`, and the one-shot database and operator commands of `docs/hosted-runbook.md` ("Database setup
order"). **Nothing is deployed from it and no AWS resource is created.** The database is external to this file (RDS later).
`docker-compose.hosted-rehearsal.yml` is a test-only overlay that adds a disposable PostgreSQL, the existing provider stub and trust
for a throwaway certificate, so the whole path can be rehearsed on one machine with synthetic data. The local stack
(`docker-compose.containers.yml`, `docs/containers.md`) and `docker-compose.yml` are unchanged.

## Shape
| Service | Role | Published |
|---|---|---|
| `proxy` | nginx, TLS termination; `/api/` to the backend, everything else to the web server: **one origin** | `HOSTED_PUBLISH`, default `127.0.0.1:8443` |
| `frontend` | the built SPA only | no |
| `backend` | the normal `java -jar` entry point, profile `hosted`, as `hrpayroll_app` | no |
| `migrate`, `provision-maintenance`, `operator`, `cleanup` | explicit one-shots (profiles `setup` / `ops`); `up` never starts them | no |

The proxy logs the request **path only** (`$uri`), so the callback's `code` and `state` never reach a log; its error log is limited to
critical events because nginx error lines quote the full request line. All services run read-only, all capabilities dropped,
`no-new-privileges`. The payslip volume `documents` is mounted by the backend only.

## Secret inputs
Names are in `.env.hosted.example`; values come from a secret store, in a git-ignored file. Every variable is empty by default and
each command checks its own inputs, so a one-shot can run with a file holding only its credentials.

| Command | Receives |
|---|---|
| `migrate` (step 1; `migrate flyway` runs the Flyway part alone) | `HOSTED_DB_HOST/NAME/CA_DIR`, `HOSTED_MIGRATION_USER/PASSWORD`, `APP_DB_PASSWORD` |
| `provision-maintenance` (step 2) | the same connection variables, `HOSTED_MIGRATION_USER/PASSWORD`, `MAINT_DB_PASSWORD` |
| `operator` | `hrpayroll_app` (`APP_DB_PASSWORD`), `APP_HOSTED_ISSUER`, and the `APP_HOSTED_OPERATOR_*` values of the runbook |
| `cleanup` | `hrpayroll_maint` (`MAINT_DB_PASSWORD`) only |
| `backend` | `hrpayroll_app` (`APP_DB_PASSWORD`) and the `APP_HOSTED_*` provider settings and keys |
| `proxy` | the certificate files only |

The rehearsal checks the resolved Compose model for this (variable names only).

## Certificate and origin (later deployment)
- **Certificate.** Put `fullchain.pem` and `privkey.pem` in a directory and set `HOSTED_TLS_DIR` to it; it is bind-mounted read-only at
  `/tls`. The proxy runs as uid 101, so the key must be readable by it. Nothing is baked into an image. The bind is configured not to
  create a missing directory (`create_host_path: false`; that refusal was not exercised).
- **Origin.** The proxy accepts any host name; the application's own origin is `APP_HOSTED_APP_ORIGIN` (exact `https://host[:port]`),
  with `APP_HOSTED_REDIRECT_URI` = origin + `/api/auth/hosted/callback` and `APP_HOSTED_SIGNED_OUT_URI` a page on the origin, all
  enforced at startup. The provider is told the same redirect URI. Publish with `HOSTED_PUBLISH` (for example `0.0.0.0:443`: the Compose file appends the container port, so the value is the host side only, and
  `443:8443` would resolve to the invalid `443:8443:8443`; the proxy listens on 8443 inside the container). A public certificate must cover the host name.
- **Database TLS (required, not configurable).** Every hosted database connection verifies the server certificate against the CA in
  `HOSTED_DB_CA_DIR/ca.pem` (mounted at `/dbca`) **and** the host name: JDBC consumers (web, operator, cleanup, Flyway) use
  `sslmode=verify-full&sslrootcert=/dbca/ca.pem`, the psql scripts `PGSSLMODE=verify-full` with `PGSSLROOTCERT`. `HOSTED_DB_HOST`
  must be a name on the server certificate and has no default. The compose file hard-codes these; `DB_TLS_REQUIRED=true` makes
  `provision-role.sh`, `provision-maintenance.sh` and `migrate.sh` refuse anything weaker, or a missing CA file, before connecting.
  The local stack sets none of this and is unchanged. The application itself does not check its own `DB_URL` for `verify-full`: the
  guarantee is the Compose file, not a startup refusal.

## Start, stop, cleanup (deployment shape; the database is yours)
```bash
F="-f docker-compose.hosted.yml --env-file .env.hosted"
docker compose $F build
docker compose $F run --rm migrate                  # step 1: hrpayroll_app + Flyway
docker compose $F run --rm provision-maintenance    # step 2: hrpayroll_maint login and CONNECT
APP_HOSTED_OPERATOR_COMMAND=provision-admin ... docker compose $F run --rm operator   # values from the environment, not arguments
docker compose $F up -d --wait                      # backend, frontend, proxy; worker off
docker compose $F run --rm cleanup                  # schedule this; not scheduled by the repository
docker compose $F stop                              # keep data      |   docker compose $F down   # remove containers, keep volumes
```
Order matters: the backend refuses a database without the hosted tables. Enable the payslip worker only by setting
`HRPAYROLL_DOCUMENTS_WORKER_ENABLED=true` for `up`; it is off by default, and hosted mode refuses seed and demo switches.

## Local rehearsal (disposable, synthetic)
Prerequisites: Docker (Docker Desktop: the proxy reaches the stub through `host.docker.internal`), Chrome (`SMOKE_BROWSER`), Node,
`openssl`, a JDK. First time: `cd smoke && npm install`.
```bash
cd smoke && node hosted-rehearsal.mjs          # whole run, then tears everything down
node hosted-rehearsal.mjs --keep               # leave the stack up afterwards
```
It generates random synthetic secrets and a two-day certificate under `.local/hosted-rehearsal/` (git-ignored), builds the images,
starts `HostedRehearsalStub` (test code, loopback), and runs the checks below; the report is `.local/hosted-rehearsal/report.json`
(names, flags, counts; no secrets). **Cleanup:** the run ends with `down -v` and deletes the generated environment file. After
`--keep`, stop with `docker compose -p hrpayroll-hosted-rehearsal -f docker-compose.hosted.yml -f docker-compose.hosted-rehearsal.yml
--env-file .local/hosted-rehearsal/hosted.env --profile setup --profile ops down -v` (`-v` deletes the database and payslip
volumes) and delete `.local/hosted-rehearsal/`.

Rehearsal-only additions: PostgreSQL with TLS from a test CA (`db.rehearsal.test`, `log_statement=ddl` so the provisioning scripts' secret-safe logging is observable), and `hosted/rehearsal/paid-fixture.sql`, synthetic SQL
that leaves a Paid January 2026 run and a queued payslip job for one employee. The fixture is run by the rehearsal script only; no fixture or clock override exists in the hosted runtime configuration, and the real clock is used.

Stub-specific exceptions, all outside the application: a JVM trust store for the throwaway certificate (`JAVA_TOOL_OPTIONS` in the
overlay), the provider host `idp.rehearsal.test` as a proxy alias (Chrome maps it to loopback), the stub's key endpoints under the issuer
path as the application requires, and the stub itself.

## What the rehearsal checks
1. Step 0 (non-superuser migration account owning the database), then `migrate`, `provision-maintenance` and the `operator` Admin
   command as separate one-shots; a repeat of the Admin command returns `NO_CHANGE`; operator output carries no subject or email; `cleanup` runs as `hrpayroll_maint`.
2. **Database TLS.** With the right CA and host name every consumer connected (psql runtime and maintenance steps, Flyway, operator, cleanup, web; the web
   application's sessions are all TLS in `pg_stat_ssl`). A wrong CA and a wrong host name (`postgres`, not on the certificate) were refused with a verification
   error by the psql steps, Flyway (`migrate flyway`), operator, cleanup and the web application; `PGSSLMODE=prefer` was refused before connecting by both scripts. With the server logging every DDL statement, no generated secret appears in any service or one-shot log.
3. Only the proxy publishes a port, on loopback; each service's credential variables are its own; the SPA and API answer on one origin; the backend is uid 10001, worker off, no seed variable.
4. The 12 browser checks of `docs/hosted-smoke-test.md` through the proxy (callback binder cookie, session cookie attributes, CSRF header and refusal, Officer link, logout, copied-cookie replay). The backend has since stopped deleting cookies on sign-out and callback replies (`docs/hosted-runbook.md`, "Cookies after a session or sign-in ends").
5. Proxy log: the callback appears by path and status only; no query, code, state or credential marker; none of the captured code, state, session and XSRF values appears in any service or one-shot log.
6. **Payslip.** With the worker explicitly enabled, the real worker rendered and issued a PDF for the fixture's Paid run; the employee, signed in through the proxy, listed
   it and downloaded it from `/api/me/payslips/{run}/document` (`application/pdf`, `no-store`; unauthenticated: 401); the sha-256 of the response equals the stored checksum
   and the file in the volume. After the backend container was recreated (worker off) the same employee session downloaded it again with an identical checksum and size.
7. Volume: a synthetic file written as the backend user reads back identically; the janitor removes an aged unreferenced file and keeps a fresh one; only `backend` mounts the volume.

## Not verified here
> **Update 2026-12-21:** RDS for PostgreSQL 16 and `verify-full` against RDS's CA bundle were exercised by the live RDS rehearsal runs (`docs/rds-rehearsal-plan.md` section 9b); real DNS and a public certificate were **not** used (the demo used a hosts-file name and a local CA); the other items below remain as written.
- **RDS for PostgreSQL 16**: the whole list in `docs/hosted-runbook.md` ("Still to verify on real RDS"), including whether RDS's certificate names and CA bundle work with
  `verify-full` as configured. The rehearsal database is a plain PostgreSQL 16 container with a test CA.
- A real provider, real DNS, a public certificate, real secret handling, the scheduler for `cleanup`, and the proxy under a load balancer. No AWS resource was touched.
- **Fixture, not a payment.** The Paid run is inserted as SQL; the payroll lifecycle (calculation, submit, approve, record payment and its enqueue transaction) was not exercised in the container. The worker and renderer are real; the PDF content was not inspected beyond its type, size and checksum.
- **Proxy error log trade-off (decision for later).** The proxy logs critical events only, because nginx error lines quote the full request line (including the callback's `code` and `state`). Upstream failures therefore appear only as 502/504 statuses in the access log. Whether that is acceptable operationally is a deployment decision.
- Linux hosts: the stub is reached through `host.docker.internal`, and the rehearsal ran on Windows with Docker Desktop only.
