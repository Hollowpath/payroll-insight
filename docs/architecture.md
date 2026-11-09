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
allocations, requests, approvals), `audit` (append-only events), `seed` (synthetic accounts), `common` (errors, clock).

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

## Not built
Payroll calculation and lifecycle, overtime, payslips, AI features, AWS infrastructure, application container image,
outbound email or notifications, an in-app audit viewer.
