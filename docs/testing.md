# Testing

## Commands
```bash
(cd backend  && sh ./mvnw -B verify)                                  # needs Docker (Testcontainers, PostgreSQL 16)
(cd frontend && npm ci && npm run lint && npm test && npm run typecheck && npm run build)
```
Test totals are not published here because they drift; run the commands. The suites were migrated to Spring Boot 4.1.2 without changing assertions (imports, starters and Jackson 3 types only). As of the last local run (2026-11-09, Windows, Java 21,
Node 24) the backend suite had 74 tests and the frontend 24; `AuthenticationChannelsIT` (authentication boundaries, see engineering-readiness.md) was added afterwards, bringing the backend to 79.

## Rejection-reason change (D-29), checks run on 2026-11-09
Only the checks below were run for this change; the older totals above were not re-run.
- Frontend, run by Claude: `npx vitest run src/Leave.test.tsx` (11 passed, including blank-rejection prevention, approval without a note and a trimmed-reason rejection with list and count refresh), `npm run typecheck` and `npm run lint` (both clean).
- Backend `LeaveIT` (adds `rejectionRequiresANonblankReasonAndApprovalNoteStaysOptional`; existing rejections now send a reason): run by Codex against PostgreSQL 16 on 2026-11-09, 23 tests passed, 0 failures, 0 errors, 0 skipped. (An earlier Claude attempt that day could not start Testcontainers because Docker was not running; it executed no assertions.)
- Browser check of the rejection flow (blank/whitespace rejection blocked, approval without a note, reasoned rejection, list and count refresh, reason visible in history): **Claude-reported browser observation (2026-11-09, real Chrome, local stack, synthetic accounts; not automated, repeatable or recorded evidence).** As the Officer on the Approvals page: the page text said the note is required to reject and optional to approve; Reject with an empty note, then with a whitespace-only note, showed "Enter a reason before rejecting …" and the network log showed no `/api/` request; Approve with no note succeeded (POST 200) and the list and the navigation badge went from 3 to 2 pending; Reject with the note "  coverage gap  " succeeded, the list and badge went to 1 pending, and under All requests the history showed "Synthetic Payroll Officer: coverage gap" (trimmed). Only the Employee A and Officer synthetic accounts were used. The holiday and approved-cancellation policies were not browser-tested.
- The holiday and approved-cancellation behavior is unchanged and was not re-tested for this change.

## Backend (JUnit 6, Spring Boot 4 test starters, Testcontainers 2, real PostgreSQL)
No H2. Each test class starts from an empty schema, provisions the restricted runtime role, migrates as the owner and then runs
the application **as that role**, so every test also proves the role's privileges suffice.
- Database error logging (`DatabaseErrorLoggingIT`): duplicate identity numbers and emails reach the logs neither as values nor as database detail.
- Access control and masking, single Admin/Officer (including concurrency), runtime-role limits, audit rollback when the
  audit write fails, validation, join-date correction, local seeding and its recovery paths, non-local profile refusal.
- Leave (`LeaveIT`): authorization, balances and the reservation lifecycle, overlap (application check and database
  constraint), concurrent submissions, duplicate/stale decisions, decision-versus-cancellation races, entitlement floor and
  versioning, calendar-year and employment-date boundaries (including edits versus concurrent submissions), calendar edits
  against existing requests, audit rollback of every transition, history immutability.

## Frontend (Vitest, React Testing Library, mocked `fetch`)
Role-appropriate navigation, masked views, form validation, and the leave, approvals, entitlement and holiday screens including
refused-action messages. These do not exercise the real backend.

## Evidence classes
| Class | Meaning | Where it stands |
|---|---|---|
| Locally verified | Commands above run by the owner's tooling on one machine | Backend verify, frontend lint/test/typecheck/build were run locally by Claude on 2026-11-09 |
| Claude-reported browser observations | An AI agent drove Chrome with synthetic accounts and reported what it saw; no script or recording is in the repository, so it is **not repeatable evidence** | Phase 2 leave flows, the employment-date and entitlement fixes, and the Spring Boot 4 migration smoke test (2026-11-09) |
| GitHub CI | `.github/workflows/ci.yml` | **Unverified** until it has run after publication and its result has been inspected |

## Not covered
No automated browser (end-to-end) tests, no load or accessibility tests, no mutation checks of the concurrency tests, and no
tests for payroll, AI or month locks because none exist.
