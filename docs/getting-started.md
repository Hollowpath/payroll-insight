# Getting started

Run Payroll Insight locally with synthetic data. These steps use only files in the repository; no AWS account or cloud credential is needed, and the default setup calls no AWS service. For a walkthrough that ends with two Paid payroll months, continue with [demo-walkthrough.md](demo-walkthrough.md).

## Prerequisites
Java 21, Node 24.15 or later in the 24 line (tested on 24.21; see `frontend/package.json` engines) with npm, and Docker with Compose. Maven is provided by the wrapper (`backend/mvnw`).
The default local setup needs no AWS account or cloud credential; AWS is used only if the owner deliberately enables the optional Bedrock adapter
([docs/bedrock-explanations.md](bedrock-explanations.md)) or runs the hosted demo.


## Run locally
Run commands from the repository root. Steps 3 and 4 use the **database owner** credentials and are separate from step 5,
which gives the running backend only the restricted runtime role.

**1. Create `.env` with generated secrets.** Copy `.env.example` to `.env` (git-ignored) and fill the three empty values with
random strings of at least 32 characters (hex avoids quoting problems). Never reuse a real password.
```bash
openssl rand -hex 24                      # run three times: POSTGRES_PASSWORD, APP_DB_PASSWORD, APP_AUTH_LOCAL_JWT_SECRET
```
```powershell
# Windows PowerShell alternative (prints a 48-character hex string; run three times)
$b = New-Object byte[] 24; [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b); -join ($b | % { $_.ToString('x2') })
```

**2. Start PostgreSQL 16** (bound to 127.0.0.1 only):
```bash
docker compose up -d
```

**3. Provision the restricted runtime role (owner-only).** The password reaches PostgreSQL through standard input only. `-o /dev/null` (inside the container) discards the result of the `set_config` query, which would otherwise echo the password; errors still print and the command exits non-zero on failure.
```bash
set -a; . ./.env; set +a
{ printf "SELECT set_config('app.runtime_role_password', '%s', false);\n" "$APP_DB_PASSWORD"
  cat backend/src/main/resources/db/provisioning/runtime_role.sql; } \
  | docker compose exec -T postgres psql -v ON_ERROR_STOP=1 -q -o /dev/null -U "$POSTGRES_USER" -d "$POSTGRES_DB"
```
```powershell
$e = @{}; Get-Content .env | ? { $_ -match '^\s*[A-Za-z_]\w*=' } | % { $k,$v = $_ -split '=',2; $e[$k.Trim()] = $v.Trim() }
$sql = "SELECT set_config('app.runtime_role_password', '$($e.APP_DB_PASSWORD)', false);`n" + (Get-Content backend\src\main\resources\db\provisioning\runtime_role.sql -Raw)
$sql | docker compose exec -T postgres psql -v ON_ERROR_STOP=1 -q -o /dev/null -U $e.POSTGRES_USER -d $e.POSTGRES_DB
if ($LASTEXITCODE -ne 0) { throw "Provisioning the runtime role failed." }
```

**4. Apply migrations (owner-only, one process).** The owner credentials exist only in this command's environment.
```bash
(cd backend && MIGRATION_DB_URL="jdbc:postgresql://localhost:${POSTGRES_PORT:-5432}/$POSTGRES_DB" \
  MIGRATION_DB_USER="$POSTGRES_USER" MIGRATION_DB_PASSWORD="$POSTGRES_PASSWORD" sh ./mvnw -B -q flyway:migrate)
```
```powershell
$env:MIGRATION_DB_URL = "jdbc:postgresql://localhost:$(if ($e.POSTGRES_PORT) { $e.POSTGRES_PORT } else { 5432 })/$($e.POSTGRES_DB)"
$env:MIGRATION_DB_USER = $e.POSTGRES_USER; $env:MIGRATION_DB_PASSWORD = $e.POSTGRES_PASSWORD
Push-Location backend; .\mvnw.cmd -B -q flyway:migrate; Pop-Location
Remove-Item Env:MIGRATION_DB_URL, Env:MIGRATION_DB_USER, Env:MIGRATION_DB_PASSWORD
```

**5. Start the backend as the restricted role** (port 8080). The owner variables are removed from the process environment (`env -u`); do not set `MIGRATION_*` here.
`APP_SEED_ENABLED=true` creates the synthetic accounts on first start and writes their random
passwords to `.local/seed-credentials.txt` (git-ignored, never logged).
```bash
(cd backend && env -u POSTGRES_PASSWORD -u POSTGRES_USER SPRING_PROFILES_ACTIVE=local DB_URL="jdbc:postgresql://localhost:${POSTGRES_PORT:-5432}/$POSTGRES_DB" \
  DB_USERNAME="${APP_DB_USER:-hrpayroll_app}" DB_PASSWORD="$APP_DB_PASSWORD" \
  APP_AUTH_LOCAL_JWT_SECRET="$APP_AUTH_LOCAL_JWT_SECRET" APP_SEED_ENABLED=true sh ./mvnw spring-boot:run)
```
```powershell
$env:SPRING_PROFILES_ACTIVE = 'local'
$env:DB_URL = "jdbc:postgresql://localhost:$(if ($e.POSTGRES_PORT) { $e.POSTGRES_PORT } else { 5432 })/$($e.POSTGRES_DB)"
$env:DB_USERNAME = if ($e.APP_DB_USER) { $e.APP_DB_USER } else { 'hrpayroll_app' }; $env:DB_PASSWORD = $e.APP_DB_PASSWORD
$env:APP_AUTH_LOCAL_JWT_SECRET = $e.APP_AUTH_LOCAL_JWT_SECRET; $env:APP_SEED_ENABLED = 'true'
Push-Location backend; .\mvnw.cmd spring-boot:run; Pop-Location
```
Any profile other than `local` refuses to start (local authentication is development-only).

**6. Start the frontend** in a second terminal (http://localhost:5173, proxies `/api` to the backend):
```bash
(cd frontend && npm ci && npm run dev)
```

Sign in with the accounts listed in `.local/seed-credentials.txt` (one Admin, one Payroll Officer, three Employees, all
`@example.invalid`). There is no sign-up, invitation or outbound email. Re-running with the same file is safe: nothing is
created twice and passwords are never rotated implicitly. To rotate them deliberately, start the backend once with
`APP_SEED_RESET_PASSWORDS=true` (this writes a new file and a `PASSWORD_RESET` audit event per account). To start from scratch:
stop the backend, `docker compose down -v`, and repeat from step 2.

API documentation (local profile): http://localhost:8080/swagger-ui.html


## Optional seed settings
- `APP_SEED_PAYROLL_FIXTURES=true` (together with `APP_SEED_ENABLED=true`) seeds the synthetic payroll fixtures: settings, the 2026 forfeiture policy, declarations for the Officer and Employee A, and twelve Draft holidays. They are insert-if-missing, audited, never change an existing row, and are reported in the startup log (lines beginning `Payroll fixture [...]`).
- `APP_DEMO_TIME_ENABLED=true` with `APP_DEMO_TIME_OFFSET=<ISO-8601 offset>` (local profile only, at most 400 days either way) runs the **business clock** in the past or future so you can reach payroll months that are not yet current. Every page then shows the demo business date banner. Leases, backoff and file ages always use real time.
- `APP_SEED_PAYROLL_DEMO=true` adds the six-employee demo plan, but only against a database named exactly `hrpayroll_demo`, and it also needs `APP_SEED_PAYROLL_DEMO_CREDENTIALS_FILE` (the property has no default). See [demo-walkthrough.md](demo-walkthrough.md) and [configuration.md](configuration.md).
- `HRPAYROLL_DOCUMENTS_WORKER_ENABLED=true` starts the payslip document worker; until it runs, a Paid month shows "Your payslip is being prepared".

## Run in containers (local, synthetic)
An optional container stack (PostgreSQL, one-shot migration, backend, frontend on `127.0.0.1:8081`) is described in
[docs/containers.md](containers.md). It is separate from the workflow above, local and synthetic-only, and not
production-ready or internet-safe.


## Run the checks
```bash
(cd backend && sh ./mvnw -B verify)    # Docker must be running: Testcontainers starts real PostgreSQL
(cd frontend && npm ci && npm run lint && npm test && npm run typecheck && npm run build)
```
See [testing.md](testing.md) for what the suites cover.
