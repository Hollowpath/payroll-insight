# Architecture

What exists today. Planned AWS, AI and payroll components are **not** built and are not described as present.

## Overview
- **Backend:** Java 21, Spring Boot 4.1 (Spring Framework 7, Spring Security 7, Hibernate 7, Jackson 3), stateless bearer tokens, Spring
  Data JPA plus `JdbcClient` for the leave module, Flyway 12 (migrations only, never on the runtime classpath), springdoc 3.2 OpenAPI
  (local profile).
- **Frontend:** React 19 and TypeScript (pinned to 6.0.x, see [engineering-readiness](engineering-readiness.md)), Vite, React
  Router. The access token lives only in memory (lost on reload); Vite proxies `/api` to the backend.
- **Database:** PostgreSQL 16 (Docker Compose, loopback only). Tests use the same image through Testcontainers.

Backend packages under `com.portfolio.hrpayroll`: `security` (local JWT, role gates), `identity` (login identities, one Admin
and one Officer enforced by unique indexes), `employee` (records, salary history, masked projections), `leave` (holidays,
allocations, requests, approvals, calendar-year status), `overtime` (entries, eligibility, decisions, pay calculator seam),
`audit` (append-only events), `seed` (synthetic accounts), `common` (errors, clock).

## Authentication and authorization
- Local profile only: HS256 tokens (15 minutes) signed with a locally generated secret. Any other Spring profile refuses to start.
- The role is re-read from the database on every request; the token carries no authority.
- Roles are enforced on the server twice: URL rules in `SecurityConfig` and `@PreAuthorize` on controllers. Responses are
  role-specific projections: the Payroll Officer receives a masked identity number and no contact details or date of birth.
- Not implemented: login throttling, token refresh/revocation, MFA, a hosted identity provider.

## Database roles and migrations
- The **owner** creates the restricted role (`db/provisioning/runtime_role.sql`) and runs Flyway (`db/migration`). The running
  backend connects only as the **runtime role**: it owns no objects, cannot alter the schema, and has no DELETE/TRUNCATE
  (the single exception is `holiday`, configuration whose changes are audited). It cannot update or delete audit, salary
  history, allocation history or leave-month rows. Flyway is disabled at runtime.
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
- `PayrollMonthGuard` is the seam where future payroll month locks will attach. Its only implementation allows everything,
  so **month-lock enforcement does not exist**.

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
- **Pay arithmetic exists only as a pure calculator** (`OvertimePayCalculator`, `OvertimePayInputs`), unit- and
  integration-tested and called by no endpoint, job or persistence. One line is worth monthly basic ÷ 26 ÷ 8 × 1.5 × minutes ÷ 60,
  computed exactly as basic cents × 3 × minutes ÷ 24,960 cents. A month's lines are summed as an exact integer numerator over
  that single denominator and **rounded up once to the next sen** (never per line); an empty month is RM0.00.
- **Payroll month lock:** `PayrollMonthGuard` has `SUBMIT_OVERTIME`/`APPROVE_OVERTIME` hooks, tested with a controllable
  guard, but the only production implementation allows everything because payroll runs do not exist. **No end-to-end month-lock
  protection exists.**
- **Frontend:** an Overtime page (Employee, Officer; the Admin has neither the link nor the page), overtime and leave in
  separate sections of the Approvals page with a navigation badge that adds the two pending counts, the read-only own
  classification on the profile, classification management on the Admin's employee page, and Draft/Complete controls on the
  holidays page.

## Not built
Payroll calculation and lifecycle, payroll persistence and any pay endpoint or displayed overtime pay, payslips, AI features,
AWS infrastructure, application container image, outbound email or notifications, an in-app audit viewer, month-lock enforcement.
