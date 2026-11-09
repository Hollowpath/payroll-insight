# HR & Payroll: local foundation, company calendar and leave

A local, synthetic-data-only HR application: sign-in with role-based access, employee records with audit, a company holiday
calendar, yearly annual-leave allocations, annual/unpaid leave requests and a unified approvals inbox.

**Not implemented:** payroll calculation or lifecycle, overtime, payslips, AI features, payroll month locks, AWS deployment,
Docker packaging of the application. It is a demonstration, not certified payroll software, and must not hold real data.
See [docs/engineering-readiness.md](docs/engineering-readiness.md) for scope, evidence, gaps and deferred controls.

| Role | Can do |
|---|---|
| Admin (exactly one, management-only) | Create/edit employees, salary history, holidays, yearly leave entitlements (reason required), decide the Payroll Officer's leave |
| Payroll Officer (exactly one, also an employee) | Masked read-only employee directory, decide Employees' leave, own leave |
| Employee | Own profile, own leave balance and requests |

## Prerequisites
Java 21, Node 24.15 or later in the 24 line (tested on 24.21; see `frontend/package.json` engines) with npm, and Docker with Compose. Maven is provided by the wrapper (`backend/mvnw`).
No AWS account or cloud credential is used.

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

## Tests and checks
```bash
(cd backend && sh ./mvnw -B verify)    # Testcontainers starts real PostgreSQL; Docker must be running
(cd frontend && npm ci && npm run lint && npm test && npm run typecheck && npm run build)
```
Details, scope and limits: [docs/testing.md](docs/testing.md).

## Documentation
[Architecture](docs/architecture.md) · [Configuration](docs/configuration.md) · [Testing](docs/testing.md) ·
[Engineering readiness](docs/engineering-readiness.md) · [Dependency advisories](docs/dependency-advisories.md) · [Collaboration playbook](docs/collaboration-playbook.md) ·
[Security policy](SECURITY.md)
