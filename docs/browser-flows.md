# Documented browser flows (payroll demonstration)

These are manual, repeatable walk-throughs for a person using the local application with the **synthetic** seed accounts. They
are **not automated end-to-end tests**. The only browser run recorded so far is one owner-observed sample-mode smoke test of "Explain my
pay" (see [Recorded manual browser runs](#recorded-manual-browser-runs)); the other flows are not recorded as run in a browser. The automated
evidence is the Vitest screen tests (mocked `fetch`) and the backend integration tests listed in [testing.md](testing.md).
Where a flow cannot be completed with the evidence the owner has supplied, that is stated rather than worked around.

## Setup (once)
1. Follow the README steps 1 to 6 with `APP_SEED_ENABLED=true`, and start the backend once more with
   `APP_SEED_PAYROLL_FIXTURES=true` (it can be set on the same start). Check the startup log for the lines starting
   `Payroll fixture [...]`: they list, step by step, what was created, what already existed (and was left alone) and what was skipped.
2. Sign in with the accounts in `.local/seed-credentials.txt`. The synthetic **Payroll Officer** and **Employee A** are fully
   supported; **Employee B** is deliberately incomplete and **Employee C** deliberately unsupported (they block payroll, on purpose).
3. Optional, local only: to look at other months, start the backend with `APP_DEMO_TIME_ENABLED=true` and
   `APP_DEMO_TIME_OFFSET=-P320D` (an advancing offset, at most 400 days either way, local profile only). Every page then shows
   the **demo business date** banner. Leases, backoff and file ages always use real time.

## Flow 1: who can see and do what (all three roles)
| Sign in as | Expected |
|---|---|
| Admin | Navigation has Payroll, Company payroll, Substitute days, Holidays, Leave entitlements, Approvals, Employees. **No** Payslips and no My leave. |
| Payroll Officer | Payroll, Substitute days, Payslips, My leave, Overtime, Approvals, Employees. **No** Company payroll, no Holidays. |
| Employee | My leave, Substitute days, Overtime, Payslips, My profile. **No** Payroll. |
Open `/payroll` as the Employee, `/company/payroll` as the Officer, or `/payslips` as the Admin: each shows "This page is not
available for your role." and loads nothing.

## Flow 2: company payroll settings (Admin)
Company payroll shows the employer, the one work jurisdiction, the one-time forfeiture-policy declaration and the **read-only
glossary status**. With the fixtures it shows "Example Sdn Bhd (synthetic)", Selangor, "Does not apply", and, once V14
is applied, **"Release PSG-2026-01 is in force and verified"** (before V14: "No reviewed glossary has been released"). The policy cannot be changed once declared. The glossary cannot be created from the screen.

## Flow 3: calendar (Admin): confirm the notice and complete the year
Holidays shows the **owner-approved synthetic-demo calendar** (twelve entries: Workers' Day 1 May, Agong's Birthday 1 Jun, National
Day 31 Aug, Malaysia Day 16 Sep and the Sultan of Selangor's Birthday 11 Dec as mandatory; 17 and 18 Feb, 31 May, 17 Jun, 25 Aug
and 25 Dec as the selected six; and 20 Mar as the additional federal day) plus the derived replacement 2 Jun. The approved synthetic calendar is
**seeded** by the fixtures, but the seeder leaves the year **Draft** with **no** notice declared: the Admin must still confirm the
notice and complete the year. As the Admin, tick the notice confirmation and choose "Mark 2026 Complete": the
completion rules are met, and the year becomes Complete through the normal audited flow. This is a synthetic choice, not an
assurance for any real employer (see [Evidence status](#evidence-status)). The Binding Federal holiday and optional-adoption forms
and the substitute-day scheduling page can be exercised as well.

## Flow 4: payroll run, readiness, declarations (Officer, then Admin)
Possible once the Admin has confirmed the notice and completed the 2026 calendar (the approved synthetic calendar is already seeded as
Draft; completing it is a precondition for payroll and is never done by the fixtures):
1. Officer: Payroll, **Prepare a run** for 2026-01 with an intended payment date inside the month, open the month, **Calculate**.
2. Readiness lists every check with its reason and names the employees a check is about. With the seed data, Employees B and C
   appear as blocking only for the months from their join dates (March, June). Unfinished items (for example pending requests) are
   listed, not hidden.
3. Officer: confirm and **Declare month-end inputs**. Admin: confirm and **Declare no unsupported wage items**. Each role sees only its
   own control. Recalculating makes a new revision and clears both declarations.
4. Open an employee's name for the **breakdown** (rule identifiers and PCB intermediates; the Officer sees the current identity
   number masked, the Admin in full, and the printed identity is always the snapshot's).
5. Revisions: compare two revisions and see only what changed.

## Flow 5: lifecycle (Officer submit; Admin send back, approve, reopen, pay)
Submission opens at 18:00 Asia/Kuala_Lumpur on the final scheduled working day, so use the demo clock (above) to reach that time.
Officer: confirm and **Submit for approval**. Admin: **Send back** with a reason (the Officer is notified), or **Approve** the exact
reviewed revision (the wage-register record is created), then **Record payment** with the actual payment date, or **Reopen** with a
reason (the approval and register record are withdrawn; a new calculation and both declarations are needed). A Paid month cannot
be changed or reopened. Missing the window shows the **blocked (D-81)** state with the server's explanation and no actions.
Try retrying an action after stopping the backend mid-request: the same Idempotency-Key is reused, so it cannot apply twice.

## Flow 6: notifications
The bell shows the unread count. The Admin is notified of a submission; the Officer of a send-back, approval, reopening and
payment; an Employee never receives payroll lifecycle notifications. **Open** marks the notification read first and moves on only
if that worked; a refusal keeps you where you are with the message shown.

## Flow 7: payslips (Employee, and the Officer as an employee)
Payslips shows only your own **Paid** months, after the Admin has recorded the payment. Details show the employee-safe figures
only. The document says **"Your payslip is being prepared"** until a PDF exists. The reviewed glossary `PSG-2026-01` already ships
with the application through migration V14, so nothing further needs to be supplied. PDF generation needs two things in the target
environment: **V14 applied to the target database** (a database without V14 has no released glossary and every document stays
pending) **and the document worker enabled** (`HRPAYROLL_DOCUMENTS_WORKER_ENABLED=true`). With both, each Paid month's PDF is
generated; without them a Paid month honestly stays "being prepared" and the page stops checking after about two minutes (use "Check
again"). Another employee's or an unpaid month looks identical to an
unknown one ("This payslip is not available."). A payslip appears only after external payment is recorded; this application does
not make payments and is not a guarantee of statutory compliance.

## The separate demo database (`hrpayroll_demo`) and what it can and cannot show
Created on the owner's explicit approval by `scripts/demo-db.ps1` (see the README). With the demo plan applied:

| Flow | Status with the current owner inputs |
|---|---|
| Role navigation, restrictions and neutral messages (Flow 1) | **Possible** |
| Company payroll settings, forfeiture declaration, glossary status (Flow 2) | **Possible** (settings and a "does not apply" policy are seeded; after V14 the glossary reads "PSG-2026-01 in force and verified") |
| Calendar page, notice confirmation and Complete, binding and optional-adoption forms, substitute-day scheduling (Flow 3) | **Possible**: the approved demo calendar satisfies the completion rules; only the Admin completes it |
| Prepare and calculate **January** 2026, readiness, both declarations, employee breakdown, revision comparison (Flow 4) | **Possible** with `-OffsetDays 300` (a business date inside January; otherwise the real date is after the window and the run is D-81 blocked). Calculated January figures match WE-01 (net 2,296.15) and WE-04 (net 4,704.35, PCB 152.50) |
| Readiness blockers | **Shown** while the year is still Draft (the calendar check blocks) and for Employees B and C in their months; once the Admin completes the year that check is met |
| Submit, send back, approve, reopen, record payment (Flow 5) and notifications for them | **Demonstrated for January through the API on 2026-11-16** (submission needs the demo clock at or after 18:00 Asia/Kuala_Lumpur on the final working day, 30 January); not exercised by an automated browser run, and the demo database now holds a Paid January run |
| Any month after January (August joiner, unpaid-leave and leaver months) in the UI | **Blocked**: each earlier month must be Paid first. The August basic-pay figures (1,600.00, 2,900.00, 1,600.00) are proven only at the source-reader level by `PayrollDemoPlanIT` |
| The overtime case (WE-02) | **Seeded by re-running the demo plan after the Admin completes the year** (overtime needs a Complete year; until then it is reported "not seeded") |
| Payslip list and PDF for a Paid month (Flow 7) | **Demonstrated end to end on `hrpayroll_demo` on 2026-11-16** (V14 applied there only, document worker on, `-OffsetDays 290`): January calculated, both declarations, submitted, approved, payment recorded through the API, seven payslips issued, one downloaded by its employee, rendered and inspected (see the plan, section 37). Requires the worker; a name outside Latin, Greek and Cyrillic stays pending by design |
| Employee and Officer self-service empty state, role restrictions | **Possible** |

## Recorded manual browser runs
These are owner-observed, not automated, and cover only what is written here. Earlier evidence in this guide (for example the
2026-11-16 January run through the API) is kept as history and was not a browser run.

| Date | Run | Observed |
|---|---|---|
| 2026-12-05 | Local sample-mode smoke test of "Explain my pay" for **Synthetic Employee A's January 2026 payslip** (Bedrock disabled, as by default) | The explanation page showed **Paid** and "Sample explanation — no AI model called." Gross pay **RM 3,800.00**, total deductions **RM 454.95** and net pay **RM 3,345.05** matched the payslip and the downloaded bilingual PDF. "Back to this payslip" reopened January's details. |

This single run does not cover other months, other roles, the statement view with accepted provider output, or any other flow in this guide.

## Evidence status
| Item | Status |
|---|---|
| Statutory tables (EPF Third Schedule Oct 2025, SOCSO/EIS Act A1788 schedules), PCB 2026 table | Source documents retained in unpublished local source and research records (not available to public readers) and parsed with recorded checks; not an assurance of compliance |
| 2026 holidays (twelve approved entries; 2 Jun derived) | Owner-approved synthetic-demo calendar; the supporting official documents are retained in unpublished local source and research records (not available to public readers); **not an assurance** for any real employer |
| Selangor State's own 2026 holiday list and the other open items (tracked in the unpublished local research notes) | **Missing: official Selangor evidence not retrievable.** Not guessed; they do not change the approved demo rows |
| Bilingual payslip glossary `PSG-2026-01`, reviewer and release (V14) | **Released on the owner's instruction as an owner self-review** (`PROJECT_OWNER_SELF_REVIEW`, 2026-11-16 22:25:44 +08:00) after the owner approved the wording and the rendered layout. **Not an independent translation, not legal certification, not an assurance of statutory compliance.** Applied to `hrpayroll_demo` only; the ordinary database is migrated only when the owner runs `scripts\migrate.ps1` |
| Payslip fonts and licence | **Bundled**: Noto Sans Regular and Bold 2.015, SIL OFL 1.1, from the official Noto project (hashes in `backend/src/main/resources/fonts/SOURCES.txt`). Coverage is Latin, Greek and Cyrillic; other scripts fail closed |
| Separate full-year demo database (`hrpayroll_demo`) | **Created and seeded on the owner's approval** (local only); it can show only what the table above lists |
