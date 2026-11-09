# Configuration

Values live in the git-ignored `.env` (see `.env.example` for names only) or in your shell. Nothing here is a real credential.

| Variable | Used by | Purpose |
|---|---|---|
| `POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD`, `POSTGRES_PORT` | Docker Compose and the owner-only provisioning/migration steps | Database owner. The backend never receives these. |
| `APP_DB_USER`, `APP_DB_PASSWORD` | Provisioning step; mapped to `DB_USERNAME`/`DB_PASSWORD` when starting the backend | Restricted runtime role, the only database credential the running backend gets. |
| `MIGRATION_DB_URL`, `MIGRATION_DB_USER`, `MIGRATION_DB_PASSWORD` | `flyway:migrate` only | Set for that one process, then unset. Never export them for the backend. |
| `SPRING_PROFILES_ACTIVE` | Backend | Must be `local`; any other profile refuses to start. |
| `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` | Backend | Runtime connection (restricted role). |
| `APP_AUTH_LOCAL_JWT_SECRET` | Backend | Required, at least 32 bytes. Signs short-lived local tokens. |
| `APP_SEED_ENABLED` | Backend | `true` creates the synthetic accounts on first start (resumes safely if interrupted). |
| `APP_SEED_RESET_PASSWORDS` | Backend | `true` explicitly rotates the seed passwords and records an audit event per account. |
| `APP_SEED_CREDENTIALS_FILE` | Backend | Where seed passwords are written (default `../.local/seed-credentials.txt` relative to `backend/`). |

Rules: generate secrets randomly per machine; never commit `.env` or `.local/`; the password reaches PostgreSQL through
standard input, not command-line arguments; logs never contain credentials. The application has no other configuration
surface today (no AWS, email or third-party service settings).
