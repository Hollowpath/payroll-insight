# Configuration

Values live in the git-ignored `.env` (see `.env.example` for names only) or in your shell. Nothing here is a real credential. Setup steps are in [getting-started.md](getting-started.md).

| Variable | Used by | Purpose |
|---|---|---|
| `POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD`, `POSTGRES_PORT` | Docker Compose and the owner-only provisioning/migration steps | Database owner. The backend never receives these. |
| `APP_DB_USER`, `APP_DB_PASSWORD` | Provisioning step; mapped to `DB_USERNAME`/`DB_PASSWORD` when starting the backend | Restricted runtime role, the only database credential the running backend gets. |
| `MIGRATION_DB_URL`, `MIGRATION_DB_USER`, `MIGRATION_DB_PASSWORD` | `flyway:migrate` only | Set for that one process, then unset. Never export them for the backend. |
| `SPRING_PROFILES_ACTIVE` | Backend | `local` for the local setup. Hosted mode uses the `hosted` profile ([hosted-runbook.md](hosted-runbook.md)); any other profile refuses to start. |
| `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` | Backend | Runtime connection (restricted role). |
| `APP_AUTH_LOCAL_JWT_SECRET` | Backend | Required, at least 32 bytes. Signs short-lived local tokens. |
| `APP_SEED_ENABLED` | Backend | `true` creates the synthetic accounts on first start (resumes safely if interrupted). |
| `APP_SEED_RESET_PASSWORDS` | Backend | `true` explicitly rotates the seed passwords and records an audit event per account. |
| `APP_SEED_CREDENTIALS_FILE` | Backend | Where seed passwords are written (default `../.local/seed-credentials.txt` relative to `backend/`). |
| `APP_SEED_PAYROLL_FIXTURES` | Backend (local profile) | `true` runs the separate payroll fixture seeder after the base seed: settings, the 2026 forfeiture policy, supported declarations for the Officer and Employee A, and the twelve owner-approved synthetic Draft holidays of the 2026 demo calendar. Insert-if-missing and audited; it never changes an existing row, never completes the calendar and never seeds a glossary. It logs what it created, left alone and skipped. |
| `APP_DEMO_TIME_ENABLED`, `APP_DEMO_TIME_OFFSET` | Backend (local profile only) | The controlled **business** clock for demonstrations: an advancing ISO-8601 offset from real time (for example `-P320D`), at most 400 days either way, rejected on any other profile or when malformed. Every screen shows the demo business date. It is separate from the always-real operational clock used for leases, backoff and file ages. |
| `APP_SEED_PAYROLL_DEMO`, `APP_SEED_PAYROLL_DEMO_CREDENTIALS_FILE` | Backend (local profile) | Run the demo plan (six synthetic supported employees) after the base seed. It **refuses unless the connected database is exactly `hrpayroll_demo`** (resolved from the live connection; not configurable). Its passwords go to its own file, written before any account exists, never overwritten, never logged. `APP_SEED_PAYROLL_DEMO_CREDENTIALS_FILE` has **no default** and must be set whenever the demo plan is on (for example `../.local/demo-plan-credentials.txt`, relative to `backend/`), or startup fails. The published procedure is [demo-walkthrough.md](demo-walkthrough.md); the owner also used a private helper script that is not part of the repository. |
| `SERVER_PORT` | Backend | Port (the demo script passes `-Port`; default 8080). |
| `HRPAYROLL_DOCUMENTS_ROOT` | Backend | Directory of the private local payslip document store (default `./data/documents`, created on first write, never served publicly). |
| `HRPAYROLL_DOCUMENTS_WORKER_ENABLED` | Backend | `true` starts the scheduled payslip-document worker and janitor (off by default; also see `..._WORKER_INTERVAL_MS`, `..._JANITOR_INTERVAL_MS`, `HRPAYROLL_DOCUMENTS_ORPHAN_MIN_AGE_HOURS`). Generation additionally needs a released, verified glossary (`PSG-2026-01`, released by V14), and a payslip containing a character the bundled fonts lack stays pending. |
| `HRPAYROLL_EXPLANATION_WORKER_ENABLED` | Backend | `true` starts the scheduled "Explain my pay" worker (off by default; also `..._WORKER_INTERVAL_MS`, `..._WORKER_INITIAL_DELAY_MS`). Jobs are accepted only when this **and** `HRPAYROLL_EXPLANATION_BEDROCK_ENABLED` are on; otherwise the endpoints report `UNAVAILABLE`. Separate from the PDF worker. See [bedrock-explanations.md](bedrock-explanations.md). |
| `HRPAYROLL_REVIEW_PLANNER_ENABLED` | Backend | `true` allows the optional [AI Payroll Review](ai-payroll-review.md) planner (off by default; also needs `HRPAYROLL_EXPLANATION_BEDROCK_ENABLED`; also `HRPAYROLL_REVIEW_PLANNER_TIMEOUT`, `HRPAYROLL_REVIEW_PLANNER_DAILY_CALL_CAP`). The hosted demo launch accepts it only with `EXPLANATIONS=bedrock-mantle` ([runbook, section 21](hosted-demo-runbook.md)). |
| `HRPAYROLL_PAYROLL_SWEEP_ENABLED` | Backend | `true` starts the hourly sweep that applies the missed-payment-window rule to months nobody touches (off by default). |

Container stack only ([containers.md](containers.md)): `WEB_PORT` (default `8081`) is the host port of the frontend, published on
127.0.0.1 only. `docker-compose.containers.yml` passes `APP_SEED_ENABLED` and `HRPAYROLL_DOCUMENTS_WORKER_ENABLED` (both default
`false`) to the backend, sets `HRPAYROLL_DOCUMENTS_ROOT=/app/data/documents` and `APP_SEED_CREDENTIALS_FILE=/run/seed/seed-credentials.txt`,
and gives `POSTGRES_*` only to PostgreSQL and the one-shot migration job.

Rules: generate secrets randomly per machine; never commit `.env` or `.local/`; the password reaches PostgreSQL through
standard input, not command-line arguments; logs never contain credentials. The application has no other configuration
surface today (no AWS, email or third-party service settings).

Hosted mode (profile `hosted`) has its own required settings, the operator command and the first-Admin sequence: see [hosted-runbook.md](hosted-runbook.md). Optional Employee invitations (`APP_HOSTED_INVITATIONS_*`, off by default): [hosted-employee-invitations.md](hosted-employee-invitations.md).
