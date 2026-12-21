# Payroll Insight

> A synthetic-data HR and payroll demonstration for a supported 2026 Malaysian profile: monthly payroll with immutable, checksummed revisions, role-based access, bilingual payslips and a read-only "Explain my pay" that never invents a cause.

[![CI](https://github.com/Hollowpath/payroll-insight/actions/workflows/ci.yml/badge.svg)](https://github.com/Hollowpath/payroll-insight/actions/workflows/ci.yml)
[![Dependency checks](https://github.com/Hollowpath/payroll-insight/actions/workflows/dependency-checks.yml/badge.svg)](https://github.com/Hollowpath/payroll-insight/actions/workflows/dependency-checks.yml)
[![Documentation links](https://github.com/Hollowpath/payroll-insight/actions/workflows/docs-links.yml/badge.svg)](https://github.com/Hollowpath/payroll-insight/actions/workflows/docs-links.yml)
[![Operational scripts (offline)](https://github.com/Hollowpath/payroll-insight/actions/workflows/ops-offline.yml/badge.svg)](https://github.com/Hollowpath/payroll-insight/actions/workflows/ops-offline.yml)
[![Workflow lint and security](https://github.com/Hollowpath/payroll-insight/actions/workflows/workflow-lint.yml/badge.svg)](https://github.com/Hollowpath/payroll-insight/actions/workflows/workflow-lint.yml)
[![CodeQL: default setup, see the code scanning page](https://img.shields.io/badge/CodeQL-default%20setup%20%E2%86%92%20code%20scanning-lightgrey.svg)](https://github.com/Hollowpath/payroll-insight/security/code-scanning)

[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
[![Java 21](https://img.shields.io/badge/Java-21-orange.svg)](backend/pom.xml)
[![Spring Boot 4](https://img.shields.io/badge/Spring%20Boot-4-6db33f.svg)](backend/pom.xml)
[![React 19 + TypeScript](https://img.shields.io/badge/React%2019-TypeScript-3178c6.svg)](frontend/package.json)
[![PostgreSQL 16](https://img.shields.io/badge/PostgreSQL-16-336791.svg)](docker-compose.yml)
[![Synthetic data only](https://img.shields.io/badge/data-synthetic%20only-lightgrey.svg)](#scope-and-limits)
[![XERJ Corpus Hub contributor](https://hub.xerj.org/contributors/Hollowpath/badge.svg)](https://hub.xerj.org/contributors/Hollowpath)

[Screenshots](#screenshots) · [Quick start](#try-the-central-flow) · [What is verified, and how](#what-is-verified-and-how) · [Engineering decisions](#engineering-decisions-a-reviewer-can-inspect) · [Scope and limits](#scope-and-limits) · [Documentation](#documentation) · [Contributing](CONTRIBUTING.md)

Payroll Insight is a local, synthetic-data HR and payroll demonstration for a supported 2026 Malaysian profile. A Payroll Officer prepares and calculates a monthly run, the Admin approves it and records the external payment, and each employee then sees their own payslip and can ask **Explain my pay**: a read-only explanation whose wording, amounts and links come from the saved payslip, never from a model. Besides the totals it explains day counts, how basic pay was worked out, overtime, what contributions were based on, PCB inputs and the change from the previous Paid month, without ever stating a cause. The Officer and Admin can also compare two paid months and see what changed, company-wide and per employee. Calculations come from versioned statutory rules and are kept as immutable, checksummed revisions.

**This is a demonstration, not certified payroll software, and it must not hold real data** (see [Scope and limits](#scope-and-limits)).

## What is verified, and how

| Area | Status |
|---|---|
| Automated tests | Backend: 1,003 tests run, of which 3 were skipped (opt-in demo tools), 0 failures and 0 errors; frontend: 320 tests, all passing; both run locally at revision `704e870` (2026-12-21). Offline operational checks: 957 passing across 16 suites (scripts exercised without any AWS call). GitHub CI runs the same checks on pull requests and `main`: see the badge above and the [Actions page](https://github.com/Hollowpath/payroll-insight/actions). Details and limits: [Tests and checks](#tests-and-checks), [docs/testing.md](docs/testing.md). |
| Temporary AWS rehearsal | One owner-run rehearsal on 2026-12-20 of revision `963c5d0` with synthetic data, then torn down. Later application changes (session limits, redesign, richer explanations and others) were **verified locally only** and have not run on AWS. See [AWS and AI status](#aws-and-ai-status) and the [rehearsal record](docs/deployment-verification-2026-12-20.md). |
| Not deployed | There is no standing deployment, and nothing here is production software. |
| Not verified | Backup restore, load and production-scale behaviour, screen-reader accessibility, billing for the AWS runs, and real Cognito behaviour for the later changes. |

Release notes: [v0.1.0](docs/release-notes/v0.1.0.md).

## Tech stack
Java 21 and Spring Boot 4 (REST, Spring Security, Flyway migrations), PostgreSQL 16 with a restricted runtime role, React 19 with TypeScript, Vite and Tailwind CSS 4, Vitest, Testcontainers, Docker Compose for local services, and optional, off-by-default AWS integrations (Cognito sign-in, Amazon Bedrock and SQS). Structure: [docs/architecture.md](docs/architecture.md).

## Screenshots

Local synthetic demo screenshots from the completed redesign (captured 20 and 21 December 2026 from the running local application on the separate `hrpayroll_demo` database, Payroll Insight design system, light and dark themes). They are not from AWS and contain only synthetic names and figures. Earlier screenshots of the pre-redesign interface were removed.

![Explain my pay for February 2026 at desktop width in light mode: a Net pay RM 3430.35 summary with a +RM 85.30 change from 2026-01 and a Compare the two months link, then cards titled How your gross pay is made up, What was deducted, Your net pay, Working days and leave, What your contributions were based on, Your monthly tax deduction (PCB), Compared with the previous month and What each deduction is, each with one View in payslip link and an expandable list of saved figures, then saved earnings and deductions.](docs/screenshots/explain-my-pay-desktop-light.png)

**Explain my pay** at desktop width for the employee's February payslip. Net pay and the month-over-month change lead; each card has a descriptive heading, one link to the payslip and a collapsed list of the saved figures behind it. This capture shows a **legacy saved AI-assisted result** (the banner labels it AI-assisted; its three composition cards for gross pay, deductions and net pay are the stored model-chosen statements) displayed **alongside the newer deterministic insights** the server now writes from the saved payslip (working days, contributions, PCB, month comparison and the deduction glossary). The screenshot made and verified no AWS request. A model may only choose which points to show first, and the server renders every amount and link.

![The same Explain my pay page on a 390px-wide screen in dark mode: net pay and the change from 2026-01 in a summary panel, then the same cards stacked in one column.](docs/screenshots/explain-my-pay-mobile-dark.png)

The same page (the same legacy saved AI result with the newer insights) on a phone-width screen in dark mode: one column, the same order and the same wording.

![The company payroll comparison for February against January at desktop width in light mode: a large +RM 48.50 company net-pay change, the two runs, company totals, and a per-employee table with record links.](docs/screenshots/company-comparison-desktop-light.png)

The Payroll Officer's and Admin's February-versus-January comparison: the company net-pay change leads, then the two runs, the totals and the employees matched by employee ID. This capture is from 20 December 2026, before the table-scroll polish of 21 December.

## Try the central flow

An employee opens February's payslip and asks **Explain my pay**; the Payroll Officer then compares February with January. Allow about five minutes once the demo is running and both months are Paid (see the note below the steps). No AWS account is needed: the default setup calls no AWS service.

**Before you start: a fresh clone has no Paid months.** Steps 2 to 5 of the walkthrough after the setup list assume January and February are Paid, which is the state of the owner's private local demo database (`hrpayroll_demo`). That database was built with owner-only helper scripts in a private `scripts/` folder that is git-ignored and **not part of the public repository**, so it cannot be recreated from a clone by one command. A fresh clone can still run everything else (leave, overtime, substitute days, the payroll workflow). Reaching Paid months yourself means taking January through the payroll flow and then February through [Flow 8, Path B](docs/browser-flows.md#flow-8-compare-two-paid-months-separate-demo-database), which takes much longer than five minutes. The screenshots below show the end state.

**Start the app from a fresh clone** (needs Java 21, Node 24 and Docker; the full commands for bash and Windows PowerShell are in [Run locally](#run-locally)):
1. Copy `.env.example` to `.env` and fill the three empty values with random secrets.
2. `docker compose up -d` starts PostgreSQL 16 on 127.0.0.1.
3. Provision the restricted runtime role and apply the migrations (Run locally, steps 3 and 4).
4. Start the backend with `SPRING_PROFILES_ACTIVE=local`, `APP_SEED_ENABLED=true` and, for the payroll fixtures, `APP_SEED_PAYROLL_FIXTURES=true` (step 5); it writes the synthetic accounts to `.local/seed-credentials.txt` (git-ignored, never printed).
5. `cd frontend && npm ci && npm run dev` serves http://localhost:5173, proxying `/api` to port 8080 (step 6).

The document worker is off by default, so a payslip PDF shows "being prepared".

1. Sign in as **Synthetic Employee A** (`employee.a@example.invalid`, created by the seeder in every fresh installation, with its password in `.local/seed-credentials.txt`; the Paid months and the exact figures below exist only once you have taken January and February through the payroll workflow, or in the owner's private demo database) and open **Payslips**.
2. On the **2026-02** row choose **View details**. Net pay is RM 3,430.35 (gross RM 3,900.00, deductions RM 469.65) with the PDF status beside it.
3. Choose **Explain my pay**. In sample mode (the default, AI adapter off) the page displays "Based on your saved payslip" (the server's internal label for a sample explanation, shown with that wording) and shows the month, that it is Paid, and the saved breakdown: earnings, deductions and net pay matching the payslip. Use **Back to this payslip** to return. The page leads with net pay and the change from the previous Paid month, then shows descriptive cards written by the server from saved figures (the demo's AI adapter being off, none is model-chosen). Each card has one **View in payslip** link and an expandable list of the saved figures behind it; month-to-month points add **Compare the two months**. An AI-assisted result, like the one in the screenshots below, differs only in that a model chose which points to show first.
4. Sign out and sign in as the **Payroll Officer**. Open **Payroll**, open the **2026-02** run, and under **What changed in this month's company payroll?** choose **2026-01** in **Compare with**, then **Show what changed**.
5. Expect a company net-pay change of **+RM 48.50** (gross +62.50, deductions +14.00): Employee A +85.30 and one overtime-case employee −36.80. Try **Show changes only** and the **Largest net-pay change** sort, and follow a record link back to a breakdown.

**What is checked how.**
- *Not asserted by any test:* the exact figures in steps 2 to 5 are what the local demo database showed on the dates recorded in [docs/browser-flows.md](docs/browser-flows.md#recorded-manual-browser-runs); they are observations, not test results.
- *Asserted by tests:* the comparison arithmetic and wording (`RunChangeComparisonTest`, `PayslipChangeComparisonTest`), the comparison screen's controls and totals (`frontend/src/PayrollChange.test.tsx`), and the payslip screen (`frontend/src/Payslips.test.tsx`).
- *Recorded browser run:* on 2026-12-05 the owner opened the Paid January payslip as Synthetic Employee A, chose **Explain my pay**, and found gross RM 3,800.00, deductions RM 454.95 and net RM 3,345.05 matching the payslip and the downloaded bilingual PDF. This is one recorded run, not a full browser test of every flow ([details](docs/browser-flows.md#recorded-manual-browser-runs)).

## Engineering decisions a reviewer can inspect

- **Payroll revisions are immutable.** Each calculation creates a checksummed revision; approval binds the exact revision the Admin reviewed; a recalculation clears both declarations; Submitted, Approved and Paid months lock leave, overtime and calendar changes. Tests: `PayrollRunIT`, `PayrollLifecycleIT`, `PayrollConcurrencyIT`.
- **Explanations point to saved figures and never invent causes.** The server writes the explanation from the saved payslip, with or without an AI model: besides the totals it can state day counts, how basic pay was derived, overtime minutes and pay, the wages contributions were based on, PCB inputs and the change from the previous Paid month. A point is included only when the server re-checks that its arithmetic reconciles, money, days, minutes and counts are labelled separately, and no point states why an amount changed. Every statement carries evidence ids that resolve to saved figures and links to the payslip (or, for the earlier month, that month's own payslip and the comparison). When the optional Bedrock adapter is on, the model is sent only the month, the point types that apply and fixed evidence ids, no amounts, and may only choose which existing points to show first; the server validates the choice and renders every word and number, and any failure falls back to the saved breakdown. Explanations saved before this change still render as before, and an employee can read only their own Paid payslip. Tests: `ExplanationProviderIT`, `ExplanationEvaluationIT`, the `Explanation*IT` integration tests and `frontend/src/PayslipInsights.test.tsx`; design in [docs/bedrock-explanations.md](docs/bedrock-explanations.md).
- **Hosted sessions end on inactivity or an absolute limit.** In hosted mode a session ends 30 minutes after the last activity or 8 hours after sign-in, whichever comes first, enforced by the server. Background polling never counts as activity, a delayed or concurrent update cannot revive an expired or revoked session, and logout, revocation and suspension still end a session at once. The page warns five minutes before either end and says plainly when the 8-hour limit cannot be extended. Detail in [docs/hosted-runbook.md](docs/hosted-runbook.md#session-lifetime); not yet re-verified on AWS.
- **One visual identity for all three roles.** A single Payroll Insight design system (blue accent, wordmark, light and dark themes, shared tables, status pills, dialogs and navigation sheets) replaced the earlier mix of styles. Wide tables scroll inside themselves with a visible cue and keyboard access, narrow screens get labelled cards, overlays and dialogs close on Escape and restore focus, and the Holidays page is list-first with actions locked, with a reason, where a Complete calendar year disallows them. Mandatory declarations, confirmations and calendar restrictions are unchanged. An automated audit of 204 page captures (three roles, both themes, three widths) found no page-wide overflow and no enabled text below WCAG AA contrast; this is not a screen-reader test.
- **One shared Bedrock attempt cap.** At most 10 provider attempts per UTC day (configurable), reserved in PostgreSQL in the same transaction that marks the attempt, so the polling and SQS workers draw from one budget; when it is used up the record is saved as the breakdown with a "daily limit reached" label and nothing is retried. Tests: `ExplanationBudgetIT` (concurrent workers at the cap, UTC rollover, zero provider calls on fallback). No live use of the cap has been observed.
- **Least privilege in the database.** The app runs as a restricted role that cannot migrate, alter schema, or change audit rows. Tests: `RuntimeRoleIT`, `LeaveIT`.
- **Checks in CI.** Backend verify against real PostgreSQL, frontend lint, tests, typecheck and build, plus Gitleaks and Semgrep (blocking) and ShellCheck (advisory); see [Tests and checks](#tests-and-checks).

Reachable detail: [setup](#run-locally), [roles and permissions](#roles-and-permissions), [supported-profile limits](#payroll-demonstration-local-synthetic), [engineering readiness](docs/engineering-readiness.md), [browser flows](docs/browser-flows.md).

## Scope and limits
A local, synthetic-data-only HR and payroll application: sign-in with role-based access, employee records with audit, a company
holiday calendar, annual and unpaid leave, normal-day overtime, and an end-to-end **monthly payroll workflow for the year 2026 for
a supported employee profile**: statutory calculations from versioned rules, immutable calculation revisions, readiness checks,
declarations, submit, approve, wage-register records, recorded external payment, in-app notifications, and bilingual (Bahasa
Malaysia / English) employee payslip PDFs. The Flyway migrations in `backend/src/main/resources/db/migration` are the implemented schema (V1 to V14 are the payroll and glossary baseline; later ones add hosted authentication).

**This is a demonstration, not certified payroll software, and it is not legal, employment-law or statutory-compliance
assurance. It must not hold real data.** The limits that matter most:
- **Synthetic data only**, local only, no real employees or employers.
- **Supported 2026 profiles only**: unsupported employees and cases block payroll instead of being estimated.
- **No payment is made and no bank file is produced**: the Admin records that an external payment happened.
- The bilingual payslip glossary `PSG-2026-01` is the **project owner's self-review** of AI-assisted wording, not an independent
  translation or a legal certification.
- The **document worker is off by default** (`HRPAYROLL_DOCUMENTS_WORKER_ENABLED=true` starts it); until it runs, a Paid month shows
  "being prepared".
- The bundled payslip fonts (Noto Sans) cover **Latin, Greek and Cyrillic only**; a name in another script stays pending, never
  substituted.
- Local authentication is development-only. A hosted (Cognito, cookie-session) mode now starts through the normal path (`docs/hosted-runbook.md`) and was exercised in two temporary AWS runs: an earlier smoke test (Admin sign-in only) and the 2026-12-20 rehearsal, where the Administrator, Payroll Officer and Employee signed in and the account lifecycle (invitations, suspension, email change, reset, revocation) was used ([record](docs/deployment-verification-2026-12-20.md)). It is **not deployed as a standing service**; **no MFA or login throttling**. Hosted sessions end after 30 minutes idle or 8 hours, whichever comes first (the AWS rehearsal ran the earlier fixed 15-minute session; see [AWS and AI status](#aws-and-ai-status)).
- **No standing AWS deployment exists.** Live AI output was observed through owner-run API smoke tests (Bedrock Mantle, plus London SQS delivery) and, on 2026-12-20, in the browser of a temporary AWS rehearsal, never in a standing deployment. See [AWS and AI status](#aws-and-ai-status). A local-only container stack exists ([docs/containers.md](docs/containers.md)); it is not a deployment.
- **Verification is partial.** Accessibility has only automated checks in one browser (no screen reader); a matched database and volume snapshot pair was created in the 2026-12-20 rehearsal but **restore was not tested**; **no load or production-scale testing** has been done.

See [docs/engineering-readiness.md](docs/engineering-readiness.md) for scope, evidence, gaps and deferred controls, and
[docs/architecture.md](docs/architecture.md) for what is built.

## AWS and AI status
- **Three guided sample explanations** are built. They are read-only, use fixed wording from saved payroll results, never infer causes, and show
  "Sample explanation — no AI model called.": **Explain my pay** (one Paid payslip), **Why did my net pay change?** (two of the caller's own
  Paid months) and **What changed in this month's company payroll?** (Admin and Payroll Officer only).
- **Optional Amazon Bedrock adapter (off by default)** for "Explain my pay" only, run as an asynchronous PostgreSQL-backed job: a POST queues it,
  a worker (separately switched on) calls the provider once, and the page polls a read-only GET. A model may only choose which approved statements and saved
  figures to show; the server validates the choice and renders every amount and link, and any failure gives the saved breakdown. Delivery is
  PostgreSQL polling by default, or optionally SQS (off by default). Owner-observed live results: Nova Micro failed in Sydney (2026-12-05, HTTP 429) and
  London (2026-12-06, HTTP 403); **Bedrock Mantle (`openai.gpt-oss-20b`, London) succeeded** in API smoke tests of the synchronous path and the
  asynchronous flow (2026-12-09), and **London SQS delivery with Mantle passed** an API-level smoke test (2026-12-10). A saved SQS/Mantle result was
  also viewed in the local browser (2026-12-10). These are single manual observations, not automated tests. On 2026-12-20 an employee's AI-assisted explanation of February pay was requested and displayed in the browser of the temporary AWS rehearsal with the correct figures (the backend job diagnostics and the attempt-budget record were not checked; see the [record](docs/deployment-verification-2026-12-20.md)). **Still unverified: Nova Micro output,
  polling of the asynchronous flow as a separate step, the backend diagnostics and budget for the rehearsal attempt, and billing (unconfirmed for every live attempt).** Runbook: [docs/bedrock-explanations.md](docs/bedrock-explanations.md).
  Provider attempts are capped by a **shared limit of 10 per UTC day** (configurable), counted in PostgreSQL and reserved in the same transaction as the
  attempt marker, so the polling and SQS workers draw from one budget. When it is used up, the record is saved as the breakdown with a "daily limit reached" label,
  no provider is called and nothing is retried. This is verified by automated tests only; no live use of the cap has been observed, and it bounds attempts, not billing.
- **Historical hosted smoke test (separate from the above):** an owner-run temporary AWS demo with synthetic data reached Cognito Admin sign-in over verified
  HTTPS, and the owner verified teardown afterwards (reported by the owner; [section 17 of the hosted demo runbook](docs/hosted-demo-runbook.md#17-fifth-live-run-admin-sign-in-and-https-reached-two-host-fixes-made-permanent-no-identifiers)). Its date is unspecified, and it was not a
  standing deployment. **Sign-out and billing remain unconfirmed.** Nothing else was verified on AWS in that run (the 2026-12-20 rehearsal below covers the current app).
- **Temporary AWS rehearsal of the current app (2026-12-20, commit `963c5d0`): recorded.** An owner-run temporary deployment with synthetic data was exercised by all three roles
  (sign-in, the account lifecycle, leave, overtime and substitute days, January and February payroll with a comparison, a payslip PDF and summary CSV checked by an independent reviewer,
  and an AI-assisted explanation: Bedrock was configured for Mantle in London, and AI-assisted output was observed in the browser, but the provider invocation itself was not independently verified), then torn down with `95-verify-gone.sh` reporting 30 PASS. Recovered problems, open findings and the visual QA are in
  [docs/deployment-verification-2026-12-20.md](docs/deployment-verification-2026-12-20.md). **Still pending: billing verification and the 24-hour AWS recheck. Not tested: backup restore,
  an outside-the-allowed-address connection, production-scale load, and the Bedrock backend diagnostics and budget records.** This is one manual run, not an automated test result.
- **Tested on AWS versus verified locally since.** Revision `963c5d0` was the one used for the full AWS rehearsal of 2026-12-20; earlier, narrower AWS checks are described above and in the linked records. The later application changes, now merged into `main` but not deployed, were verified **locally only**, by automated tests and local browser checks, and none has run on AWS or against real Cognito: the 30-minute idle and 8-hour session limits with their warnings, the substitute-day form keeping its dates and messages, the employee audit history refreshing after every change, the Administrator-reset wording that mentions a second code (Cognito's behaviour is unchanged and still unverified), the richer deterministic payslip explanations and the visual redesign. Hosted-mode screens were checked against a local fixture of sign-in mode and session timing, not a real Cognito session. Dependencies were also updated locally (`npm audit`: 0 vulnerabilities, 2026-12-21).

**Earlier milestones (historical).** The payroll workflow (pull request #7) and the Maven wrapper line-ending fix (pull request #8) were merged on 2026-11-16, with GitHub CI passing at the time on 645 backend and 167 frontend tests; current figures are in [Tests and checks](#tests-and-checks). Those numbers are history, not the current state.

## Roles and permissions

| Role | Can do |
|---|---|
| Admin (exactly one, management-only) | Create/edit employees, salary history, holidays and their classification, mark a calendar year Complete or reopen it, company payroll settings and the one-time forfeiture-policy declaration, declare occupational classifications, yearly leave entitlements (reason required), decide the Payroll Officer's leave and overtime; in payroll: declare that no unsupported wage items apply, send back, approve, reopen, and record the external payment. Cannot submit overtime or payroll |
| Payroll Officer (exactly one, also an employee) | Masked read-only employee directory, decide Employees' leave and overtime, own leave and overtime; in payroll: prepare and calculate runs, declare the month-end inputs, submit a run for approval, see readiness, revisions and breakdowns; own payslips. Cannot approve or record payment |
| Employee | Own profile (including own classification), own leave balance and requests, own overtime entries, own Paid-month payslips and PDF, own notifications |

## Prerequisites
Java 21, Node 24.15 or later in the 24 line (tested on 24.21; see `frontend/package.json` engines) with npm, and Docker with Compose. Maven is provided by the wrapper (`backend/mvnw`).
The default local setup needs no AWS account or cloud credential; AWS is used only if the owner deliberately enables the optional Bedrock adapter
([docs/bedrock-explanations.md](docs/bedrock-explanations.md)) or runs the hosted demo.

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

## Run in containers (local, synthetic)
An optional container stack (PostgreSQL, one-shot migration, backend, frontend on `127.0.0.1:8081`) is described in
[docs/containers.md](docs/containers.md). It is separate from the workflow above, local and synthetic-only, and not
production-ready or internet-safe.

## Payroll demonstration (local, synthetic)
Payroll for the single year 2026 is implemented for a **supported profile only**: the screens are Payroll, Company payroll,
Substitute days, Payslips and the notification bell. Start the backend with `APP_SEED_PAYROLL_FIXTURES=true` (alongside
`APP_SEED_ENABLED=true`) to seed the synthetic payroll fixtures; they are insert-if-missing, audited, never change an existing row
and are reported in the startup log. Walk-throughs for each role: [docs/browser-flows.md](docs/browser-flows.md).

**What is built:** versioned statutory rules (EPF, SOCSO, EIS, SKBBK and PCB tables as classpath resources with recorded checks);
pure calculators and a source reader; Draft runs with immutable, checksummed calculation revisions and a comparison between
revisions; readiness checks that name the employees a check is about; the Officer's and Admin's audited declarations; submit
(opening at 18:00 Asia/Kuala_Lumpur on the final scheduled working day), send back, approve (the exact reviewed revision, creating a
wage-register record), reopen, and record the **external** payment; payroll month locks that refuse leave, overtime, calendar and
employee changes in a Submitted, Approved or Paid month; idempotent lifecycle calls; in-app notifications; and employee payslips
generated as PDFs by a durable document worker.

**What is deliberately not supplied, and what that means**
- **The 2026 demo calendar is the owner-approved synthetic set, not an assurance.** The fixtures seed twelve Draft holidays (five
  mandatory, six selected and the 20 March additional day; 2 June is derived by the rules). The seeder never declares the notice or
  completes the year: the Admin confirms the notice and completes it through the normal flow. It does not claim the calendar meets
  the Employment Act for any real employer; the Selangor State holiday list and other unresolved evidence details are retained in
  unpublished local research notes, which public readers cannot inspect.
- **Payslip PDFs.** The bilingual glossary `PSG-2026-01` is released by the forward-only migration V14 (reviewer
  `PROJECT_OWNER_SELF_REVIEW`, review time 2026-11-16 22:25:44 Asia/Kuala_Lumpur). **That is the project owner's self-review of
  AI-assisted wording, not an independent translation, legal certification or assurance of statutory compliance.** The PDF fonts are
  bundled: Noto Sans Regular and Bold 2.015 under the SIL Open Font License 1.1 (see
  [docs/third-party-notices.md](docs/third-party-notices.md)), embedded in each PDF. Every money value prints as `RM <amount>`. The
  document worker is off by default, so until it runs a Paid month shows "being prepared". The renderer fails closed on a character
  the fonts lack (for example Chinese, Arabic or Thai names): the document stays pending and nothing is substituted or dropped.
  V14 was applied to the separate demo database; it reaches the ordinary owner database only when the owner runs
  the owner-only `scripts\migrate.ps1` (private, unpublished; a fresh clone migrates with Run locally step 4).
- A payslip appears only after the **external** payment is recorded; this application does not execute payments or produce bank
  files, and it is **not a guarantee of statutory compliance** (the statutory tables are taken from retained sources with recorded
  checks and have not been reviewed by an authority).
- Employees B and C stay deliberately incomplete or unsupported and block payroll for the months they join.

## The separate demo database (`hrpayroll_demo`): owner-only procedure
> **Owner-only.** The commands below call `scripts\demo-db.ps1`, which lives in the private `scripts/` folder (git-ignored, deliberately not published). They are recorded to explain how the owner's demo database was made; they **do not work in a fresh clone**. The backend settings they rely on (`APP_SEED_PAYROLL_DEMO` and the others in [docs/configuration.md](docs/configuration.md)) are public, but the helper that sets them is not.

A second, local-only database for a fuller synthetic demonstration, created beside (never inside) the ordinary one on the owner's
approval. It exists on the owner's machine, with the migrations applied (V1 to V14 when last observed), the demo plan seeded and the 2026 calendar completed
through the Admin flow. The script's target name is a constant and it fails closed on anything else; it never drops, truncates,
recreates or seeds the ordinary database.
```powershell
docker compose up -d
scripts\demo-db.ps1 -Action Create     # creates hrpayroll_demo if absent, applies pending migrations to it alone
scripts\demo-db.ps1 -Action Run [-Port 8080] [-OffsetDays 300]   # backend against the demo database (default port 8080, which the frontend proxy uses), seeds the demo plan
scripts\demo-db.ps1 -Action Status     # exists? migrations applied? accounts? (no secrets)
```
Its credentials live in `.local\demo-credentials.txt` (base accounts) and `.local\demo-plan-credentials.txt` (the six plan
employees), both git-ignored, never overwritten and never printed. The plan adds a full-year RM2,600 and RM5,500 employee, a RM3,100
mid-month joiner (16 August), a RM3,100 employee with two approved unpaid working days in August, a RM2,600 overtime-case employee and
a RM3,100 leaver (last day 16 August), reproducing the reviewed worked examples WE-01, WE-04, WE-P01 to WE-P03 and WE-02.
Employees B and C stay deliberately incomplete or unsupported. On 2026-11-16 the demo database was taken end to end through the
API: January 2026 calculated, both declarations, submitted, approved and recorded as paid, seven payslips generated by the document
worker (enabled for that run only), and one downloaded by its employee and inspected. That run is a synthetic demonstration, not
evidence of compliance. Which flows can and cannot be demonstrated, and why, is in [docs/browser-flows.md](docs/browser-flows.md).

## Tests and checks
**Latest local results (2026-12-21, one Windows machine, not CI).** At revision `704e870`: backend `./mvnw verify` ran 1,003 tests, including 3 skipped (0 failures, 0 errors) and frontend 28 files with 320 tests. At `3abf439`: `npm audit` reported 0 vulnerabilities, followed by a frontend regression run (lint, typecheck, 28 files with 320 tests, production build), all passing. These are point-in-time local figures; the repository's GitHub Actions page holds CI results.

```bash
(cd backend && sh ./mvnw -B verify)    # Testcontainers starts real PostgreSQL; Docker must be running
(cd frontend && npm ci && npm run lint && npm test && npm run typecheck && npm run build)
```
Coverage notes and dated test history: [docs/testing.md](docs/testing.md). GitHub CI (`.github/workflows/ci.yml`) runs the same backend and
frontend checks on pull requests and on `main`. **Current CI results are on the repository's GitHub Actions page (the latest runs); the
November figures above are history and are not repeated here.** CI also runs, and these are merged:

- **Gitleaks** (blocking): scans only the commits a push or pull request adds, including merge-commit patches, with values redacted.
- **Semgrep Community Edition** (blocking): Java and TypeScript, metrics off. The local baseline had 0 findings.
- **ShellCheck** (advisory, report-only): the hosted-demo and RDS rehearsal scripts. Findings produce a warning and do not fail the job (any other error still does); the baseline still has warnings to clean up before it can block.

**Two different secret scans.** A *local* Gitleaks scan of the whole Git history (all refs, redacted, 2026-12-11) reported 1 finding, a likely false positive:
a test-fixture string, not a real credential. The *CI* scan does not repeat that: it covers new commits only. Neither proves the absence of secrets.

## Contributing and licence
Contributions are welcome within the demonstration's scope; read [CONTRIBUTING.md](CONTRIBUTING.md) first (synthetic data only, no secrets, tests with changes). Report vulnerabilities privately as described in [SECURITY.md](SECURITY.md). Licensed under the [MIT License](LICENSE).

## Documentation
[Architecture](docs/architecture.md) · [Configuration](docs/configuration.md) · [Containers](docs/containers.md) · [Testing](docs/testing.md) · [Browser flows](docs/browser-flows.md) ·
[Third-party notices](docs/third-party-notices.md) ·
[Engineering readiness](docs/engineering-readiness.md) · [Deployment verification, 2026-12-20](docs/deployment-verification-2026-12-20.md) · [Dependency advisories](docs/dependency-advisories.md) ·
[Security policy](SECURITY.md) · [Contributing](CONTRIBUTING.md) · [Release notes v0.1.0](docs/release-notes/v0.1.0.md)

Historical design records, both implemented and kept for their reasoning: [rehearsal fixes proposal](docs/rehearsal-fixes-proposal.md) and [visual redesign direction](docs/visual-redesign-direction.md).
