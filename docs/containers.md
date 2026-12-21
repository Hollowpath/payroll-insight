# Container stack (local, synthetic data only)

`docker-compose.containers.yml` runs PostgreSQL, a one-shot migration job, the Spring backend and the React frontend in
containers. **It is local and synthetic-only. It is not production-ready and not internet-safe:** authentication is
development-only (no hosted identity provider, MFA, token revocation or login throttling), there is no TLS, and nothing here
touches AWS. The backend still runs with `SPRING_PROFILES_ACTIVE=local`; `NonLocalProfileGuard` is unchanged.

## Two workflows
| | Developer workflow ([getting-started.md](getting-started.md)) | Container workflow (this page) |
|---|---|---|
| Compose file | `docker-compose.yml` (PostgreSQL only, published on 127.0.0.1) | `docker-compose.containers.yml` (project `hrpayroll-containers`) |
| Backend / frontend | `mvnw spring-boot:run` / `npm run dev` on the host | Images built from `backend/Dockerfile` and `frontend/Dockerfile` |
| Database volume | `hrpayroll-pgdata` | Its own `pgdata` volume; the two never share data |
| Provision and migrate | Manual owner-only steps 3 and 4 | The one-shot `migrate` service |

The existing workflow is unchanged. Hosted mode has its own Compose files: `docs/hosted-containers.md`. Run one workflow at a time unless the ports differ.

## Configuration
Values come from the git-ignored `.env` (names in `.env.example`; generate the three secrets as in [getting-started.md](getting-started.md), hex only).
Compose fails if `POSTGRES_PASSWORD`, `APP_DB_PASSWORD` or `APP_AUTH_LOCAL_JWT_SECRET` is missing; there are no secret defaults.

| Variable | Default | Effect |
|---|---|---|
| `WEB_PORT` | `8081` | Host port of the frontend, published on **127.0.0.1 only** |
| `APP_SEED_ENABLED` | `false` | Optional synthetic accounts (see below) |
| `HRPAYROLL_DOCUMENTS_WORKER_ENABLED` | `false` | Optional payslip document worker |

PostgreSQL and the backend publish no ports; only the other services on the project network can reach them.

## Build, start, stop
```bash
docker compose -f docker-compose.containers.yml up -d --build   # build images, start, wait for ordering
docker compose -f docker-compose.containers.yml ps -a           # -a is needed to list the exited migrate job: "Exited (0)"; the others "healthy"
# open http://127.0.0.1:8081 (or your WEB_PORT)
docker compose -f docker-compose.containers.yml stop            # stop, keep data
docker compose -f docker-compose.containers.yml down            # remove containers and network, keep volumes
```
Startup order: healthy PostgreSQL, then the `migrate` job exits successfully, then a healthy backend, then the frontend. The
backend never starts if provisioning or migration fails.

## Credential separation
- The PostgreSQL owner credentials (`POSTGRES_*`) reach only the `postgres` service and the one-shot `migrate` service.
- `migrate` first runs `runtime_role.sql` (through the shared `provision-role.sh`, which also requires the session's secret-safe
  logging settings and stops without them) to create or re-sync `hrpayroll_app` (its password arrives through standard input,
  never a command-line argument), then applies all pending Flyway migrations as the owner (these include the hosted-authentication tables and an unreachable, login-less cleanup role, which the local stack never uses). Application-startup Flyway stays off.
- The backend receives only `DB_URL`, `DB_USERNAME` (`hrpayroll_app`), `DB_PASSWORD` and `APP_AUTH_LOCAL_JWT_SECRET`, plus
  non-secret settings. Secrets are never build arguments and are not baked into images. `APP_DB_USER` must be
  `hrpayroll_app`; the migration job refuses anything else.
- The frontend receives no credentials; its web server proxies `/api` to the backend so the browser keeps one origin.
- All services run with a read-only root filesystem, all capabilities dropped (PostgreSQL adds back only those its entrypoint
  needs), `no-new-privileges`, and small `tmpfs` mounts. The backend runs as uid 10001 and the web server as uid 101.

## Optional flags
- **Seeds (`APP_SEED_ENABLED=true`).** Creates the synthetic accounts on first backend start. The container's credentials file
  is `/run/seed/seed-credentials.txt` on the `seed-credentials` volume; read it with
  `docker compose -f docker-compose.containers.yml exec backend cat /run/seed/seed-credentials.txt` (this prints passwords, so
  do it only in a private terminal). **This path has not been tested in the container stack.** Payroll and demo seeding flags are not passed through.
- **Document worker (`HRPAYROLL_DOCUMENTS_WORKER_ENABLED=true`).** Starts the payslip PDF worker. Off by default, so a Paid
  month shows "being prepared". Also untested in the container stack.

## Document volume
Payslip PDFs live in the `documents` volume mounted at `/app/data/documents`, the only writable application path. It survives
`stop`, `down` and image rebuilds.

## Reset
**`docker compose -f docker-compose.containers.yml down -v` permanently deletes this Compose project's database
(`pgdata`), generated payslips (`documents`) and seed credentials (`seed-credentials`).** It does not touch the developer
workflow's `hrpayroll-pgdata` volume. To start from scratch, run `down -v` and then `up -d --build`. Use a different project
name (`-p <name>`) for a disposable parallel copy; remove it with the same `-p <name> down -v`.

## Troubleshooting
- *"required variable ... is missing"*: create `.env` from `.env.example` and fill the three secrets.
- *`migrate` failed*: `docker compose -f docker-compose.containers.yml logs migrate`, and `ps -a` for its exit code.
  `APP_DB_PASSWORD` is checked before anything is sent to the database: at least 16 characters, only letters, digits and
  `. _ ~ -` (use random hex); a rejected value gives a message that does not include it. If provisioning itself fails, the job
  prints a generic message and exits non-zero. It turns off PostgreSQL's statement and context logging for its session before
  sending the password, so the failed statement is not written to either log (checked with a synthetic canary password, see
  Known limits). This covers this job only; do not enable server-wide statement logging on this database.
- *Changed `POSTGRES_PASSWORD` after first start*: PostgreSQL keeps the original owner password in `pgdata`; restore the old
  value or reset (see above).
- *Rotating `APP_DB_PASSWORD`* is not picked up by `up` alone. Put the new value in `.env`, then run these in order:
  ```bash
  docker compose -f docker-compose.containers.yml run --rm migrate    # re-syncs the role password; require exit code 0
  docker compose -f docker-compose.containers.yml up -d --force-recreate --no-deps backend   # restart with the same new value
  ```
  Do not recreate the backend if the first command failed; it would start with a password the database does not have.
- *Port already in use*: set `WEB_PORT` in `.env`.
- *Backend unhealthy*: `docker compose -f docker-compose.containers.yml logs backend`.
- *Sign-in impossible*: no accounts exist unless seeding is enabled (untested path above).

## Image versions
Pinned by tag and digest in the Dockerfiles and Compose file: `eclipse-temurin:21.0.13_9-jdk-alpine-3.24` (build) and
`21.0.13_9-jre-alpine-3.24` (runtime, and the JRE copied into the migration image), `node:24.21.0-alpine3.24`,
`nginxinc/nginx-unprivileged:1.31.7-alpine3.24`, `postgres:16.15-alpine3.24`, and `flyway/flyway:12.4.0-alpine` (the CLI copied
into the migration image; it matches the Spring Boot-managed Flyway version).

## Known limits
Local only. No TLS, no content security policy, no backup of the volumes, no hosted authentication and no AWS deployment.
The smoke test (fresh project: migration exit 0, healthy services, SPA fallback, `/api` proxy, non-root users, credential
isolation, read-only root with a writable document directory) was run once on 2026-12-03; the full test suites were not run for this change.

Verified on 2026-12-03 with synthetic canary passwords in disposable projects: a successful provisioning run, early rejection of
a too-short password, a provisioning failure after validation (the owner role was made the bootstrap superuser so
`ALTER ROLE ... NOSUPERUSER` fails), and the `APP_DB_PASSWORD` rotation sequence above. In each case the canary appeared 0 times
in the migrate and PostgreSQL logs (and the backend log for the rotation). Without the session's logging settings, PostgreSQL did
write a failing statement containing the canary, and the `CONTEXT:` line of a failing `ALTER ROLE ... PASSWORD` block, to its log.
Only the migration job's provisioning step was checked; other statements, other tools and server-wide logging settings were not.
