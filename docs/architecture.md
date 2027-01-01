# Architecture

What is built today: the HR and payroll application (Flyway migrations V1 to V27), an optional hosted mode with Amazon Cognito, and an optional Amazon Bedrock adapter for "Explain my pay", both off by default. Everything runs locally with synthetic data, for a supported 2026 profile only. There is **no standing AWS deployment**; what has been observed on AWS is in [aws-and-ai-evidence.md](aws-and-ai-evidence.md). This is not certified payroll software or legal or statutory assurance.

## Overview
- **Backend:** Java 21, Spring Boot 4.2 (Spring Framework 7, Spring Security 7, Hibernate 7, Jackson 3; the versions in `backend/pom.xml` are authoritative), stateless bearer tokens in local mode and a server-side session cookie in hosted mode, Spring
  Data JPA plus `JdbcClient` for the leave module, Flyway (migrations only, never on the runtime classpath), springdoc OpenAPI
  (local profile).
- **Frontend:** React 19 and TypeScript (pinned to 6.0.x, see [engineering-readiness](engineering-readiness.md)), Vite, Tailwind CSS 4 and React
  Router, with one design system for all three roles in light and dark themes. In local mode the access token lives only in memory (lost on reload); Vite proxies `/api` to the backend.
- **Database:** PostgreSQL 16 (Docker Compose, loopback only). Tests use the same image through Testcontainers. The demo plan runs only against a database named exactly `hrpayroll_demo`; the ordinary database is never seeded by it.
- **PDF and fonts:** Apache PDFBox 3 with the bundled Noto Sans Regular and Bold (SIL OFL 1.1), embedded as subsets
  ([third-party notices](third-party-notices.md)).

Backend packages under `com.portfolio.hrpayroll`: `security` (local JWT, role gates), `identity` (login identities, one Admin
and one Officer enforced by unique indexes), `employee` (records, salary history, masked projections), `leave` (holidays,
allocations, requests, approvals, calendar-year status), `overtime` (entries, eligibility, decisions, the pay calculator used by payroll),
`audit` (append-only events), `notification` (in-app notifications), `seed` (synthetic accounts, payroll fixtures, the demo plan and its
calendar reconciler, which refuses any database not named exactly `hrpayroll_demo`), `common` (errors, the business and operational
clocks). The `payroll` package holds `calc` (wage bases, basic pay, day counts, EPF, SOCSO, EIS, SKBBK and PCB calculators),
`statutory` (versioned rule catalogue loaded from classpath CSV resources), `source` (reads leave, overtime, salary and
declarations into per-employee month inputs), `run` (runs, revisions, readiness, lifecycle, wage register, locks, idempotency,
missed-window rule), `web` (payroll views and the employee payslip endpoints) and `document` (glossary registry, document service
and worker, local document store, PDF renderer, fonts).

## Diagrams

### Components
```mermaid
flowchart LR
    subgraph Browser
        SPA["React SPA<br/>(Admin, Payroll Officer, Employee)"]
    end
    subgraph Backend["Spring Boot backend"]
        SEC["Security: roles checked in URL rules<br/>and method security on every request"]
        MOD["Modules: employee, leave, overtime,<br/>payroll (calc, run, source), audit, notification"]
        DOC["Document worker<br/>(payslip PDFs, off by default)"]
        EXP["Explanation service and worker<br/>(deterministic insights; optional model)"]
        STAT["Statutory rule catalogue<br/>(CSV tables, checksum-verified at startup)"]
    end
    DB[("PostgreSQL 16<br/>restricted runtime role")]
    FS[("Private local<br/>document store")]
    COG["Amazon Cognito<br/>(hosted mode only)"]
    BR["Amazon Bedrock and SQS<br/>(optional, off by default)"]
    SPA -->|"/api, bearer token (local)<br/>or session cookie + CSRF (hosted)"| SEC
    SEC --> MOD
    MOD --> STAT
    MOD --> DB
    DOC --> DB
    DOC --> FS
    EXP --> DB
    EXP -.->|"chooses the order of points; receives no amounts"| BR
    SEC -.->|"OIDC sign-in"| COG
```
The runtime role cannot migrate, alter the schema or change audit rows; migrations run separately as the database owner. Solid arrows are always present; dotted arrows exist only when the optional integration is switched on.

### Payroll run lifecycle
```mermaid
stateDiagram-v2
    state "Blocked (BLOCKED_UNSUPPORTED)" as Blocked
    [*] --> Draft: Officer prepares the month, earlier months Paid
    Draft --> Draft: Officer calculates, new immutable revision
    Draft --> Submitted: Officer submits after both declarations
    Submitted --> Draft: Admin sends back with a reason
    Submitted --> Approved: Admin approves the exact reviewed revision
    Approved --> Draft: Admin reopens with a reason
    Approved --> Paid: Admin records the external payment
    Draft --> Blocked: payment window missed
    Submitted --> Blocked: payment window missed
    Approved --> Blocked: payment window missed
    Paid --> [*]
```
Submission opens at 18:00 Asia/Kuala_Lumpur on the final scheduled working day of the wage month. Only the Officer submits, and only the Admin approves, reopens or records payment, so no one approves their own submission. A Paid month is never rewritten, and a Submitted, Approved or Paid month locks the leave, overtime, calendar and employee changes that feed it. Nothing executes a payment or writes a bank file.

### Explain my pay
```mermaid
sequenceDiagram
    participant E as Employee
    participant API as Backend
    participant DB as PostgreSQL
    participant W as Explanation worker (optional)
    participant M as Bedrock model (optional)
    E->>API: GET explanation for own Paid payslip
    API->>DB: read the saved payslip result
    API-->>E: server-written points from saved figures, with evidence links
    opt AI-assisted explanation enabled
        E->>API: POST request (queued once per run and employee)
        W->>DB: claim the job under a lease
        W->>M: point types and evidence ids only (no amounts)
        M-->>W: which existing points to show first
        W->>DB: store the validated choice (or a fallback)
    end
```
The server writes every word and number, including the opening **What changed** sentences computed from the two saved payslips; a model, when enabled, only orders existing points. Details: [bedrock-explanations.md](bedrock-explanations.md).

## Authentication and authorization
- Local profile only: HS256 tokens (15 minutes; hosted sessions are separate: 30 minutes idle, 8 hours absolute, see [hosted-runbook.md](hosted-runbook.md#session-lifetime)) signed with a locally generated secret. Any other Spring profile refuses to start.
- The role is re-read from the database on every request; the token carries no authority.
- Roles are enforced on the server twice: URL rules in `SecurityConfig` and `@PreAuthorize` on controllers. Responses are
  role-specific projections: the Payroll Officer receives a masked identity number and no contact details or date of birth.
- **Hosted authentication** is built and was exercised in a temporary AWS rehearsal on 2026-12-20, where all three roles signed in and the account lifecycle was used ([record](deployment-verification-2026-12-20.md)); it is **not a standing deployment**, and later changes to it (session limits, for example) were verified locally only. A second mode (profile `hosted`) uses a
  confidential OIDC client (Amazon Cognito), an opaque server-side session cookie (ends after 30 minutes without activity or 8 hours after sign-in, whichever comes first; activity never moves the 8-hour end), a CSRF token, and
  explicit `(issuer, subject)` identity links. Exactly one mode starts; hosted has no local password, bearer, seeding or demo path.
  The first Admin and Officer link come from a one-shot operator command, and a one-shot cleanup command (dedicated `hrpayroll_maint`
  role, 24-hour retention) removes finished sessions and transactions while keeping links and audit rows. It has run against
  PostgreSQL with a local provider stub, in disposable real-Cognito runs and in that rehearsal; nothing is deployed. See
  [hosted-runbook.md](hosted-runbook.md) and [hosted-account-lifecycle-contract.md](hosted-account-lifecycle-contract.md).
- Not implemented: login throttling, MFA, a standing identity-provider deployment, and replacement or recovery of the Admin or Officer link
  (pending the owner's recovery decision).

## Roles and permissions
| Role | Can do |
|---|---|
| Admin (exactly one, management-only) | Create/edit employees, salary history, holidays and their classification, mark a calendar year Complete or reopen it, company payroll settings and the one-time forfeiture-policy declaration, declare occupational classifications, yearly leave entitlements (reason required), decide the Payroll Officer's leave and overtime; in payroll: declare that no unsupported wage items apply, send back, approve, reopen, and record the external payment. Cannot submit overtime or payroll |
| Payroll Officer (exactly one, also an employee) | Masked read-only employee directory, decide Employees' leave and overtime, own leave and overtime; in payroll: prepare and calculate runs, declare the month-end inputs, submit a run for approval, see readiness, revisions and breakdowns; [AI Payroll Review](ai-payroll-review.md) (also the Admin); own payslips. Cannot approve or record payment |
| Employee | Own profile (including own classification), own leave balance and requests, own overtime entries, own Paid-month payslips and PDF, own notifications |


## Database roles and migrations
- The **owner** creates the restricted role (`db/provisioning/runtime_role.sql`) and runs Flyway (`db/migration`). The running
  backend connects only as the **runtime role**: it owns no objects, cannot alter the schema, and has no TRUNCATE and no DELETE
  except on `holiday` (configuration whose changes are audited) and `leave_request_month` (granted by V8; the earlier text here
  said leave-month rows could not be deleted, which was out of date). It cannot update or delete audit, salary history or allocation
  history. Flyway is disabled at runtime.
- A separate **maintenance role** (`hrpayroll_maint`, V18, NOLOGIN until the owner runs `db/provisioning/maintenance_role.sql`) has only
  SELECT and DELETE on the two hosted session tables and runs the one-shot hosted cleanup command; the runtime role cannot delete them.
- `audit_event` is also protected by a trigger that rejects UPDATE/DELETE.
- Every business change writes its audit row in the same transaction (`AuditService` uses MANDATORY propagation).

## Leave model
- Counted days (Monday to Friday, minus holidays) are fixed on each request at submission, with the payroll month of each
  day recorded in `leave_request_month`. Calendar edits never recompute them.
- Balances are derived from request rows: approved = used, pending = reserved, so reservations cannot drift.
- Concurrency: submissions take a shared advisory calendar lock and the employee row lock; holiday edits take the exclusive
  calendar lock; employment-date edits take the employee row lock; decisions and cancellations lock the request row and
  move it from PENDING exactly once. A database exclusion constraint backs up the overlap check.
- Rejecting a request requires a nonblank reason (trimmed, at most 500 characters, stored and audited); the check runs
  after the authorization and stale-state checks and before any write. The approval note is optional. Holiday changes that
  would affect pending or approved leave are refused, and approved leave cannot be cancelled.
- `PayrollMonthGuard` is the payroll month lock. Its implementation, `PayrollRunMonthGuard`, is called inside each source change's
  own transaction (leave, overtime, calendar, substitute-day, salary, classification, employment-date, jurisdiction, tax and
  contribution-history changes), takes the month advisory locks in ascending order, applies the missed-window rule, and refuses
  the change when the month's run is SUBMITTED, APPROVED or PAID (a Submitted or Approved month must be sent back or reopened
  first; a Paid month is never rewritten). A month with no run or a DRAFT run stays open and the Draft is recalculated.

## Overtime model (normal working days only)
Implementation description, not legal advice or assurance. Migration `V4__overtime_foundation.sql` adds `overtime_entry`,
`employee_classification` and `holiday_calendar_year` with least-privilege grants (no DELETE; the entry's submission columns
are not updatable).
- **Scope:** normal working days only (Monday to Friday, not a configured holiday, within employment). Rest-day, public-holiday
  and attendance-based overtime are not modelled.
- **Supported employees:** an effective classification of *standard non-manual* and a monthly basic salary of at most
  **RM4,000.00** (exactly RM4,000.00 is supported; above is not). Manual-labour, vehicle-operator, manual-labour-supervisor and
  domestic-employee classifications, an undeclared classification and any higher salary are unsupported and refused (409).
- **Effective dates:** the classification and the salary are looked up as at the entry's **work date** (latest value effective on
  or before it), at submission and again at approval. Salary versions and classification declarations are append-only.
  A salary or classification change, or an employment-date change, that would make a pending or approved entry unsupported
  is refused (409, nothing written).
- **Calendar completeness:** a holiday-calendar year is Draft until the Admin marks it Complete (a missing row is Draft). Overtime
  can be submitted and approved only while the entry's year is Complete; rejection works in either state. Adding, deleting or
  moving a holiday needs the year to be Draft; a name-only correction does not. Reopening needs a reason and leaves existing
  entries untouched. A holiday cannot be added or moved onto a date with a pending or approved entry.
- **Limits** (constants in code, no configuration property): whole minutes, 1 to 240 per entry, one live (pending or approved)
  entry per date, at most 6,240 minutes (104 hours) pending plus approved per employee per calendar month. A rejected entry
  releases its date and its monthly reservation.
- **Approval routing:** the Officer decides Employees' entries, the Admin decides the Officer's; nobody decides their own and
  there is no fallback approver. Rejection requires a trimmed reason of 1 to 500 characters; an approval note is optional.
  Each entry is decided exactly once (conditional update under row locks); refused attempts are audited separately.
  Lock order: shared calendar lock, employee row, overtime row.
- **API:** `POST /api/overtime/requests` and `GET /api/overtime/my/requests` (Employee, Officer), `GET /api/overtime/approvals`
  (`status` absent = PENDING, `PENDING` or `ALL` in any case; an empty or other value is 400), approve/reject endpoints
  (Officer, Admin by routing), and the `overtimePendingCount` on `GET /api/approvals`. Responses carry hours and status only.
- **Pay arithmetic** lives in a pure calculator (`OvertimePayCalculator`, `OvertimePayInputs`) that the payroll calculation now
  calls for approved overtime; the overtime endpoints themselves still expose hours and status only and never an amount. One
  line is worth monthly basic ÷ 26 ÷ 8 × 1.5 × minutes ÷ 60,
  computed exactly as basic cents × 3 × minutes ÷ 24,960 cents. A month's lines are summed as an exact integer numerator over
  that single denominator and **rounded up once to the next sen** (never per line); an empty month is RM0.00.
- **Payroll month lock:** `PayrollMonthGuard` has `SUBMIT_OVERTIME`/`APPROVE_OVERTIME` hooks. In production they are enforced by
  `PayrollRunMonthGuard` (see the leave model); some overtime tests still use a controllable test guard, and the lifecycle
  integration tests exercise the real guard against payroll runs.
- **Frontend:** an Overtime page (Employee, Officer; the Admin has neither the link nor the page), overtime and leave in
  separate sections of the Approvals page with a navigation badge that adds the two pending counts, the read-only own
  classification on the profile, classification management on the Admin's employee page, and Draft/Complete controls on the
  holidays page.

## Payroll model (calendar year 2026, supported profile only)
Implementation description, not legal advice or assurance. Migrations: V5 (company settings, forfeiture policy, work jurisdiction, tax
declarations, contribution history), V6 (notifications), V7 and V8 (typed holidays, calendar completion, substitute days), V9
(administrative overtime invalidation), V10 (statutory rule versions), V11 (runs, revisions, employee results, component lines,
idempotency records), V12 (declarations, wage-register records, payment records, run events), V13 (glossary registry, payslip
documents, document jobs), V14 (release of glossary `PSG-2026-01`).
- **Scope:** the supported profile is a monthly-paid employee in the confirmed 2026 profile; basic pay, approved normal-day overtime,
  EPF, SOCSO, EIS, SKBBK and PCB only. Allowances, bonuses, advances, rest-day or public-holiday work and other cases are not
  modelled; an employee outside the profile blocks readiness rather than being estimated. Employer contributions are shown for
  information only and are not deducted.
- **Statutory rules:** EPF, SOCSO (before and after the SKBBK phase), EIS and the PCB table are classpath CSV resources with recorded
  source checks and a `statutory_rule_versions` row each; startup validates them against their SHA-256. They have not been reviewed by an authority. Sources, checksums and limits: [statutory-data.md](statutory-data.md).
- **Runs and revisions:** the Payroll Officer prepares a Draft run for a month (earlier months must be Paid first) and calculates it
  into a new immutable revision with a canonical checksum; earlier revisions are kept and can be compared. Recalculation clears
  the declarations. Lifecycle calls carry an `Idempotency-Key` and replay the stored response.
- **Readiness and lifecycle:** readiness lists every check with its reason and the employees it concerns (settings, forfeiture
  policy, complete calendar, prior months paid, classification, jurisdiction, pending requests, substitute days, declarations).
  The Officer declares the month-end inputs and the Admin declares no unsupported wage items; the Officer submits (from 18:00 on
  the final scheduled working day, inside the wage month); the Admin approves the exact reviewed revision (creating the
  wage-register record), may send back or reopen with a reason, and records the actual payment date of the **external** payment.
  A month whose payment window (the wage month itself) is missed becomes `BLOCKED_UNSUPPORTED`, with no actions available. Nothing executes a payment or writes a bank file.
- **Notifications:** transactional in-app notifications (the Admin on submission; the Officer on send-back, approval, reopening and
  payment; Employees when a payslip is available), written in the same transaction as the event.
- **Payslips:** a payslip document row is created PENDING in the payment transaction. The durable document worker (off by default;
  `HRPAYROLL_DOCUMENTS_WORKER_ENABLED`) claims jobs with leases and tokens, renders the PDF from the immutable snapshot and the
  released glossary, writes it to the private local document store with a conditional finalisation, and notifies the Employee. The
  employee downloads only their own document; the first view is recorded once. Retries never change an issued document.
- **Glossary and renderer:** the glossary registry (`payslip_glossary_version`) is append-only reference data with no runtime write
  path; a release is usable only while its classpath resource's SHA-256 equals the recorded checksum and it defines both languages
  for all 31 fields. `PSG-2026-01` (V14, reviewer `PROJECT_OWNER_SELF_REVIEW`) is the owner's self-review of AI-assisted wording.
  PDFBox sets Noto Sans (embedded subsets, hash-checked), prints every money value as `RM <amount>`, wraps rather than overlaps, and
  fails closed on any character the fonts lack, control characters or malformed text: the document stays pending, nothing is
  substituted. Output is deterministic from the snapshot, glossary and issue timestamp.
- **Clocks:** a business clock (offsettable in the local profile only, for demonstrations) decides payroll dates and cut-offs; an
  operational clock (always real) is used for leases, backoff and file ages.
- **Synthetic demonstration:** `seed` holds the payroll fixture seeder, the demo plan and a calendar reconciler; the plan and
  reconciler refuse any database whose live `current_database()` is not exactly `hrpayroll_demo`. A reproducible two-month demonstration on that database is in [demo-walkthrough.md](demo-walkthrough.md).

## Calculator and payroll review
Both are read-only and add no tables. The [Payroll Calculator](payroll-calculator.md) (every role) runs unsaved scenarios through `EmployeeMonthCalculator`. [AI Payroll Review](ai-payroll-review.md) (Admin and Officer) compares saved, immutable revisions; its optional model, off by default, only chooses among fixed checks.

## Explanations and audit history
- **Explain my pay** (read-only): the server writes the explanation from the saved payslip result, with or without a model, including day counts, how basic pay was worked out, overtime, contribution wages, PCB inputs and the change from the previous Paid month. Points are included only when their arithmetic reconciles. The opening sentences name which saved amounts make up a change in net pay; nothing states why an amount or record changed. The optional Bedrock adapter only chooses the order of existing points. See [bedrock-explanations.md](bedrock-explanations.md).
- **Audit history:** `audit_event` is append-only. The Admin's employee page lists recent audit entries for that employee and refreshes after every change made on the page (declarations, salary, classification and the other employee mutations).

## Not built
AWS infrastructure as code and a standing deployment (container images and owner-run AWS scripts exist but are not a deployment), payment execution and bank
files, outbound email from the application, MFA, login throttling, a company-wide audit viewer,
payroll beyond the supported 2026 profile (other years, rest-day and public-holiday work, allowances and other wage items,
statutory returns and forms), independent translation or legal review of the glossary, fonts for scripts other than Latin, Greek and
Cyrillic, and screen-reader, load or backup/restore verification.
