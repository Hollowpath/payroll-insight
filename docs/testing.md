# Testing

## Commands
```bash
(cd backend  && sh ./mvnw -B verify)                                  # needs Docker (Testcontainers, PostgreSQL 16)
(cd frontend && npm ci && npm run lint && npm test && npm run typecheck && npm run build)
```
Test totals drift; run the commands. The suites were migrated to Spring Boot 4 without changing assertions (imports, starters and Jackson 3 types only); the backend now builds on Spring Boot 4.2.1. CI runs these commands on every pull request and `main`, alongside the other checks listed in [repository-security.md](repository-security.md).

## Latest local evidence (2027-01-01)
Branch `feature/answer-first-explanations` (local commits, not CI, not merged, not deployed). Frontend: 32 files, 490 tests, lint and production build passing at `f8539ca`; no frontend code changed afterwards. Backend: focused tests only, 251 passing and 1 skipped at `158101a` (payslip explanation, payroll management and review), and the Review tests again at `efcba8a`. **The full backend `verify` was not run.**

## Earlier local evidence (2026-12-21)
At revision `704e870` (merged into `main`; ahead of `963c5d0`, the revision of the 2026-12-20 AWS rehearsal; local only, not CI, not deployed): backend `./mvnw -B verify` ran 1,003 tests, including 3 skipped (0 failures, 0 errors) and frontend 28 files, 320 tests. At `3abf439` (the dependency update): `npm audit` 0 vulnerabilities, then a frontend regression run (lint, typecheck, 28 files, 320 tests, production build) passing. The frontend count was 319 before the redesign, 316 after it (14 account-menu placement tests for deleted positioning code removed, 11 added for the new overlays, dialog and status tones) and 320 after the polish pass. Point-in-time figures that will drift.

## Earlier evidence (payroll merge, 2026-11-16; historical)
| Source | Result |
|---|---|
| GitHub CI, pull request #7 final commit `608fdf8` -> merged as `main` commit `4421c78` | Passed on `608fdf8` (the pull request's final commit) and on the resulting `main` push `4421c78`. The previous pull-request run on `76435a1` failed because `GlossaryReleaseIT` pinned raw-byte hashes of migrations that a Windows checkout holds with CRLF line endings; `608fdf8` hashes canonical LF content |
| GitHub CI, pull request #8 (Maven wrapper line endings) final commit `8a7b61e` -> merged as `main` commit `d4257d8` | Passed on `8a7b61e` (the pull request's final commit) and on the resulting `main` push `d4257d8` |
| `main` evidence at the time: GitHub CI on `d4257d8` (the `main` head after #7 and #8), 2026-11-16 | Passed. Backend `verify`: 645 tests, 0 failures, 0 errors, 3 skipped (the skipped tests are opt-in demo tools that run only with a system property: the review-pack generator, the downloaded-payslip inspection and the one-off demo credential rotation). Frontend lint, test and build: 167 tests in 12 files passed. These totals were read from the `d4257d8` run only; the other runs above are recorded as passed without totals |
| Local full backend `./mvnw -B verify`, 2026-11-16 (Windows, Docker Desktop, PostgreSQL 16) | BUILD SUCCESS: 643 tests, 0 failures, 0 errors, 2 skipped. Two tests were added afterwards (one in `GlossaryReleaseIT`, plus the skipped rotation tool), which accounts for the CI total of 645 |

Not every historical section below was re-run at these totals; each section says what and when it covers. The frontend was not
changed by the glossary release, the demo run or the credential rotation. Test counts above are point-in-time and will drift.

## Overtime release verification (2026-11-15; historical, superseded by the totals above)
Windows, Java 21, Node 24, Docker Desktop with PostgreSQL 16 through Testcontainers. Each result below was produced by the command shown, in this working tree, on this date.

**Automated checks (2026-11-15):**
| Command | Result |
|---|---|
| `cd backend && sh ./mvnw -B verify` | BUILD SUCCESS. 204 tests in 21 classes: 0 failures, 0 errors, 0 skipped |
| `cd frontend && npm ci` | 203 packages installed |
| `npm run lint` (`eslint . --max-warnings 0`) | clean, 0 warnings |
| `npm test` (`vitest run`) | 5 files, 70 tests passed, 0 failed, 0 skipped |
| `npm run typecheck` (`tsc --noEmit`) | clean |
| `npm run build` | exit 0 |

The backend 204 includes `OvertimePayIT` (the approvals status filter now also rejects an explicitly empty `?status=` with 400 and `errors.status`; only an absent parameter defaults to PENDING). A separate review reported the same frontend result (5 files, 70 tests, lint and typecheck passing), a passing empty-status test against PostgreSQL/Testcontainers, and no blocking findings.

**Backend coverage of overtime** (`Overtime*IT`, `ClassificationIT`, `CalendarYear*IT`, `OvertimePayCalculatorTest`, `OvertimeSupportRuleTest`): schema and grants; submission validation and the eligibility rules; one live entry per date; the daily and 104-hour monthly limits (with a test-only lower policy); effective-dated classification and salary (including the exact RM4,000.00 boundary); approval and rejection routing, one-time decisions, trimmed notes, refusal audit; Draft/Complete behavior for submission, approval, rejection and holiday edits; revalidation on salary, classification and employment-date changes; concurrency; a response-shape regression asserting no pay-like field in any overtime response; and the pay arithmetic against fixtures and an independent oracle. The payroll-month guard is exercised only through a controllable test guard (`StubMonthGuardConfig`), **not** against payroll runs, which did not exist on 2026-11-15 (historical: the real guard is now exercised by `PayrollLifecycleIT` and the other payroll integration tests).

**Frontend coverage of overtime** (`Overtime.test.tsx`, mocked `fetch`): role-based navigation and routes (the Admin has no link and gets the not-available message without any overtime request); the submission form including every client-side boundary (missing date; 0, 241, fractional, negative, non-numeric and exponent minutes; blank and whitespace reasons; a 501-character reason blocked with no request; 1, 240 and 500-character values accepted); trimmed submission and list refresh; server 400 field errors and 409 conflicts; no pay-like words or currency figures in the overtime or approvals UI; approval without a note; blank rejection blocked with no request; trimmed approval and rejection notes; list, section-count and combined-badge refresh after decisions; Pending versus All/history; a stale 409 and a 500 on decision; the employee's own classification and the "Not declared" state. Existing leave, calendar, classification and application tests still pass (four existing tests were adjusted: the Employee navigation now lists Overtime, two leave tests mock the overtime approvals endpoint, and a classification test now targets only another employee's classification URL).

**Reported browser observations (2026-11-15, real Chrome, local stack, synthetic accounts; not automated, repeatable or recorded evidence).** Passwords were pasted from the clipboard and the clipboard was cleared afterwards. Observed:
- *Admin:* the employee page shows the classification and the declare form; the holidays page shows 2026 as Draft with Mark Complete, then Complete with a Reopen control and reason box and the guidance that holiday dates need Draft and renaming is always allowed. While Complete, adding a holiday showed the "Complete, so a holiday cannot be added…" refusal and added nothing. No Overtime link; opening the overtime route showed "This page is not available for your role." Admin Approvals showed empty leave and overtime sections (the Officer had no entry).
- *Employee A:* Profile showed "Standard non-manual · in force from 2025-02-03"; the Overtime link and page were present. An empty form, minutes 241, minutes 1.5 and a whitespace reason each showed field messages and the network log showed no overtime POST. A valid submission with a padded reason listed it as Pending with the trimmed reason "Browser check A: month-end close" (POST 201); no salary, rate, pay or currency text appeared. While the year was Draft a further submission was refused (409) with "The 2026 holiday calendar has not been marked Complete…".
- *Employee B and Employee C:* Employee C's submission was refused (409, "Unsupported salary level on this date") because the seeded salary is above RM4,000; the seeded Officer's was refused the same way. Employee B's rejected date could be submitted again.
- *Officer:* with one pending leave request and two pending overtime entries the navigation badge showed 3, and the Approvals page showed "Leave requests (1 pending)" and "Overtime (2 pending)" as separate sections (the Officer's own entry never appears). Approve with no note: POST 200, the overtime count and the badge went to 2, then to 1 after the rejection. Reject with an empty note showed "Enter a reason before rejecting…" and no request was sent. Reject with "   not worked that day   " (POST 200) showed "not worked that day" in All / history. Pending showed only undecided entries and All / history showed both decided entries with the decider and time. The leave section and the badge refreshed after each decision. While Draft, Approve returned 409 with "…cannot be approved until the Admin marks it Complete. It can still be rejected." and the entry stayed Pending; Reject with a padded reason then succeeded.
- *Final database state (read with psql as the owner):* 5 employees, 7 leave requests, 1 holiday (the baseline); 3 overtime entries (one APPROVED for Employee A on 2026-11-10; two REJECTED for Employee B on 2026-11-11 with reasons "not worked that day" and "closed during Draft check"); the 2026 calendar row left in DRAFT; migration V4 applied to the local database.

**Not tested in the browser:** the Admin deciding an Officer overtime entry, the Admin being unable to submit overtime beyond the missing link and route, and self-decision or wrong-approver attempts (the UI offers no path to them; they are covered only by `OvertimeDecisionIT`). The Officer could not submit overtime in the local data because the seeded Officer salary is above RM4,000, and salary history is append-only, so no change was made. The pending-leave approve and reject paths were not exercised. Responsive layout, accessibility and other browsers were not checked.

## Rejection-reason requirement, checks run on 2026-11-09
Only the checks below were run for this change; the older totals above were not re-run.
- Frontend: `npx vitest run src/Leave.test.tsx` (11 passed, including blank-rejection prevention, approval without a note and a trimmed-reason rejection with list and count refresh), `npm run typecheck` and `npm run lint` (both clean).
- Backend `LeaveIT` (adds `rejectionRequiresANonblankReasonAndApprovalNoteStaysOptional`; existing rejections now send a reason): run against PostgreSQL 16 on 2026-11-09, 23 tests passed, 0 failures, 0 errors, 0 skipped. (An earlier attempt that day could not start Testcontainers because Docker was not running; it executed no assertions.)
- Browser check of the rejection flow (blank/whitespace rejection blocked, approval without a note, reasoned rejection, list and count refresh, reason visible in history): **Reported browser observation (2026-11-09, real Chrome, local stack, synthetic accounts; not automated, repeatable or recorded evidence).** As the Officer on the Approvals page: the page text said the note is required to reject and optional to approve; Reject with an empty note, then with a whitespace-only note, showed "Enter a reason before rejecting …" and the network log showed no `/api/` request; Approve with no note succeeded (POST 200) and the list and the navigation badge went from 3 to 2 pending; Reject with the note "  coverage gap  " succeeded, the list and badge went to 1 pending, and under All requests the history showed "Synthetic Payroll Officer: coverage gap" (trimmed). Only the Employee A and Officer synthetic accounts were used. The holiday and approved-cancellation policies were not browser-tested.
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
Role-appropriate navigation, masked views, form validation, and the leave, approvals, entitlement, holiday and substitute-day screens including
refused-action messages and draft preservation; payroll run, declarations, lifecycle, comparison and payslip screens; the deterministic explanation cards and their evidence links (`PayslipInsights.test.tsx`); the employee audit history refreshing after every change (`AuditRefresh.test.tsx`); the hosted session warnings, activity reporting and expiry (`SessionWarning.test.tsx`, `HostedAuth.test.tsx`); header overlays, dialogs and focus handling (`ShellOverlays.test.tsx`, `AccountMenu.test.tsx`); status tones and the locked Complete-year calendar (`StatusTone.test.tsx`, `CalendarYear.test.tsx`). These do not exercise the real backend; layout and contrast are checked separately by the browser audit recorded in [engineering-readiness.md](engineering-readiness.md).

## Explanations, hosted sessions and statutory data (backend)
- Explanations: `ExplanationProviderIT`, `ExplanationEvaluationIT`, `ExplanationBudgetIT`, `ExplanationSqsIT`, `ExplanationUnavailableIT` and `ExplanationWorkerOnlyIT` run the real worker and endpoints with a fake provider: validation of types and evidence ids, the daily attempt cap, fallback, and that no provider call happens when it should not.
- Hosted sessions: `HostedSessionIT` covers the inactivity and absolute limits, background polling not counting as activity, and revocation.
- Statutory tables: `StatutoryResourceTest` checks the loader's checksum, structure and boundary rules against the shipped CSVs ([statutory-data.md](statutory-data.md)).

## Payroll (Steps 1 to 16, plus the glossary release)
Backend integration tests against PostgreSQL cover the schema and privileges, the calculators, the statutory catalog, runs and
revisions, the lifecycle, the management views and masking, notifications and their rollback, the payslip document pipeline (leases
with ownership tokens, crash-safe writes, retries, the janitor, fail-closed rendering), the fixture seeder run twice with
byte-for-byte unchanged rows and counts, and the business clock being offset while the operational clock stays real. After the
glossary release: `GlossaryReleaseIT` (migration V14 on a fresh database, the released version, reviewer, time, checksum, all 31
fields in both languages, append-only and runtime privileges, and V1 to V13 pinned by canonical LF hash), `PayslipRendererTest`
(embedded fonts, exact text, RM formatting, fail-closed glyph and surrogate handling, deterministic bytes independent of map order,
wrapping without overlap) and `PayslipDocumentIT`. On 2026-11-16 the real downloaded payslip from `hrpayroll_demo` was also
inspected (layout, labels, values and fonts) by an opt-in test and by eye. The frontend
tests cover the run list, readiness, declarations, every lifecycle action with Idempotency-Key reuse, revisions, substitute days, the
calendar adoption forms, notifications, the employee breakdown, company payroll and the payslip self-service screens (JSON and Blob
paths, polling bounds). The documented browser flows in [browser-flows.md](browser-flows.md) are manual and have not been recorded
as run in a browser.

## Evidence classes
| Class | Meaning | Where it stands |
|---|---|---|
| Locally verified | Commands above run by the owner's tooling on one machine | Full backend verify run locally on 2026-11-16 (643 tests); the frontend total of record is CI's 167 tests (2026-11-16); the last complete local frontend run before the payroll screens was 2026-11-15 (70 tests), and local frontend runs during the payroll steps were focused |
| Reported browser observations | Chrome observations were reported from a local run with synthetic accounts; no script or recording is in the repository, so it is **not repeatable evidence** | Phase 2 leave flows, the employment-date and entitlement fixes, and the Spring Boot 4 migration smoke test (2026-11-09); the overtime, classification and calendar-status flows (2026-11-15) |
| GitHub CI | `.github/workflows/ci.yml` | **Verified**: runs on pull requests and `main`; passed for pull requests #7 and #8 and the `main` pushes (see the table above), and CI, Documentation links, Workflow lint and security, Operational scripts (offline) and CodeQL succeeded on `main` at `b48ed04`, the v0.1.0 tag, on 2026-12-21 (Dependency checks last ran on `fa37c51`, success). Repository settings are recorded in [repository-security.md](repository-security.md) |

## Explanation evaluation
`ExplanationEvaluationIT` checks what an employee sees from "Explain my pay" on the synthetic January fixtures: a regular payslip, one with approved
overtime and one with approved unpaid leave. A fake provider picks every approved statement with every saved figure; the real worker and endpoints
store and render it. Each statement is compared with the saved payslip (amounts, wording, and that every evidence link is `/payslips?payslip=<run>`),
and the overtime and unpaid-leave cases check the figures that change (overtime pay; reduced basic pay and gross). Unsafe or invalid selections are
covered once, in `ExplanationProviderIT`, not repeated. Needs Docker (Testcontainers); no AWS call. Run from `backend`:
`./mvnw test -Dtest=ExplanationEvaluationIT`.

## Not covered
No automated browser (end-to-end) suite (the opt-in, owner-run `smoke/` harnesses are not one: not in CI; the local hosted sign-in run is reported as passing 12 of 12 again after the harness update now in `main`, but not rerun for this documentation, and real Cognito is untested, see [repository-security.md](repository-security.md#what-the-browser-smoke-harnesses-are-and-are-not)), no load tests, no screen-reader or manual accessibility tests, and no mutation checks of the concurrency tests. The
browser flows in [browser-flows.md](browser-flows.md) are manual. The AI adapter is tested only with a fake provider, and the AWS features only offline with stand-ins (no AWS call in any automated test); live results are owner-run observations in [aws-and-ai-evidence.md](aws-and-ai-evidence.md). The
payroll tests demonstrate behavior for the supported 2026 profile with synthetic data; they are implementation evidence, not legal,
statutory or payroll-compliance assurance, and the glossary release is an owner self-review.
