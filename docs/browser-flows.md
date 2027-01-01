# Documented browser flows (payroll demonstration)

These are manual, repeatable walk-throughs for a person using the local application with the **synthetic** seed accounts. They
are **not automated end-to-end tests**. The browser runs recorded so far are two owner-observed sample-mode runs: a smoke test of "Explain my
pay" and the February-minus-January comparisons (see [Recorded manual browser runs](#recorded-manual-browser-runs) and
[Flow 8](#flow-8-compare-two-paid-months-separate-demo-database)); the other flows are not recorded as run in a browser. The automated
evidence is the Vitest screen tests (mocked `fetch`) and the backend integration tests listed in [testing.md](testing.md).
Where a flow cannot be completed with the evidence the owner has supplied, that is stated rather than worked around.

## Setup (once)
1. Follow [getting-started.md](getting-started.md) steps 1 to 6 with `APP_SEED_ENABLED=true`, and start the backend once more with
   `APP_SEED_PAYROLL_FIXTURES=true` (it can be set on the same start). Check the startup log for the lines starting
   `Payroll fixture [...]`: they list, step by step, what was created, what already existed (and was left alone) and what was skipped.
2. Sign in with the accounts in `.local/seed-credentials.txt`. The synthetic **Payroll Officer** and **Employee A** are fully
   supported; **Employee B** is deliberately incomplete and **Employee C** deliberately unsupported (they block payroll, on purpose).
3. Optional, local only: to look at other months, start the backend with `APP_DEMO_TIME_ENABLED=true` and
   `APP_DEMO_TIME_OFFSET=-P320D` (an advancing offset, at most 400 days either way, local profile only). Every page then shows
   the **demo business date** banner. Leases, backoff and file ages always use real time.

## Current interface (Payroll Insight design system)
The flows below describe behaviour; the screens now look like this (a later redesign replaced the earlier Tailwind theme). Navigation is a top bar with the same role-based links
(the table in Flow 1 is unchanged). Where the role's links no longer fit, they collapse into a **Menu** sheet (the Administrator's eight links do at tablet width); Notifications (a bell with an unread
count) and the **light/dark toggle** stay in the header. **Sign out** is in the account menu (inside the **Menu** sheet when the links are
collapsed). The toggle follows the system theme on first visit and then saves
your choice in the browser. Payslips on a narrow screen expand the chosen month directly under its own row; on a wide screen the
details open below the table. The company comparison leads with the **company net-pay change**, has **Show changes only** and a
**Largest net-pay change** sort, and scrolls sideways inside its own labelled region at 390px. Local synthetic screenshots of three of these
screens are in [docs/screenshots/](screenshots/) and are used in the README; they are scripted captures of presentation, not a
recorded run, and none was taken on AWS. Viewport captures are in that folder and full-page versions in `docs/screenshots/full/`.

**Changes of 1 January 2027** (verified by tests and local captures, not a recorded run of these flows):
- **Explain my pay** opens with **What changed**; the points and the full earnings and deductions are collapsed.
- **AI Payroll Review** puts follow-ups under the answer and collapses evidence under **Show evidence and calculations**.
- **Readiness** tells the Officer what to ask an Admin to do, and the Admin what to ask the Officer to do.
- **Leave, holidays and leave entitlements** warn when the year shown is not 2026 and offer **Show 2026**.
- Overtime submission and decision times are shown in Malaysia time.
- The compare button on a payslip says to choose a month first, and the calculator no longer has an **Update figures** button.

Current captures of some of these screens are listed in [screenshots/README.md](screenshots/README.md).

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
be changed or reopened. Missing the window (the wage month itself) shows the **blocked** state with the server's explanation and no actions.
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

## Flow 8: compare two Paid months (separate demo database)
> **Owner-only worked example.** Flow 8 records how the owner reached and compared two Paid months on the private `hrpayroll_demo` database using the owner's helper script `scripts\demo-db.ps1`, which is git-ignored and **not published**; the commands that call it do not work in a fresh clone. Public readers should use the validated [demo walkthrough](demo-walkthrough.md), which reaches two Paid months from published files and public configuration, and then use the comparison steps below. The business-clock method in Path B uses public backend settings (`APP_DEMO_TIME_ENABLED`, `APP_DEMO_TIME_OFFSET`, see [configuration](configuration.md)) but is written around the private script.

Sample mode only: use the separate synthetic `hrpayroll_demo` database with **Bedrock disabled** (the default; no AWS credentials are used).
The comparisons are read-only, use fixed wording from saved results and show "Sample explanation — no AI model called."; they need only that both
months are **Paid**, not that a PDF exists (the document worker may be off). Start the backend with
`scripts\demo-db.ps1 -Action Run -Port 8080` (owner-only and unpublished: the `scripts/` folder is git-ignored; see [the demo database](#the-separate-demo-database-hrpayroll_demo-and-what-it-can-and-cannot-show)).
**Port 8080 is the default** so the browser's existing `/api` proxy (the frontend dev server on http://localhost:5173) reaches this synthetic backend; stop any
other backend on 8080 first. The base accounts are in `.local\demo-credentials.txt`.

**Path A: January and February are already Paid.** Go straight to the comparisons below.

**Path B: only January is Paid (owner-only worked example; the private helper script is unavailable to public readers).** Take February to Paid first, as follows.
1. **Place the business time on Friday 27 February 2026 after 18:00 Asia/Kuala_Lumpur** (the final scheduled working day; submission opens at
   that time). This is the method that worked in the owner's run: aim the advancing demo clock at **2026-02-27T19:00:00+08:00** by computing the
   seconds from the current time to that moment and using them as the offset. In PowerShell, in the same window you start the backend from
   (do not pass `-OffsetDays`; the script then leaves these variables as you set them):
   ```powershell
   $target = [DateTimeOffset]::Parse('2026-02-27T19:00:00+08:00')
   $seconds = [long][math]::Floor(([DateTimeOffset]::Now - $target).TotalSeconds)
   $env:APP_DEMO_TIME_ENABLED = 'true'
   $env:APP_DEMO_TIME_OFFSET = "-PT${seconds}S"
   scripts\demo-db.ps1 -Action Run -Port 8080      # owner-only, unpublished script; Bedrock stays disabled: set nothing for it
   Remove-Item Env:APP_DEMO_TIME_ENABLED, Env:APP_DEMO_TIME_OFFSET    # afterwards, so later runs use real time
   ```
   The clock advances from 19:00 once the backend starts, so begin soon after it is up. **Before submitting, confirm two things:** the **demo
   business date banner** shows **February 27, 2026** (the banner shows the date only, not the time), and the February run's readiness list shows
   the **Submission window** check confirming that submission is open (that check, not the banner, confirms the time is after 18:00). If either is
   not true, stop the backend and start it again (the offset is limited to 400 days).
2. **Admin: add Employee A's salary of RM 3,900.00, effective 1 February 2026**, in the employee's salary history, **before** calculating
   (January's saved figures use the earlier salary and do not change).
3. **Officer: Prepare a run** for 2026-02 with an intended payment date inside the month, open it and **Calculate** (Flow 4). Each month needs the
   earlier month Paid first. Calculating creates the revision that is later approved.
4. **Declarations:** Officer **Declare month-end inputs**, Admin **Declare no unsupported wage items** (Flow 4, step 3). Recalculating clears both.
5. **Submit and approve:** Officer **Submit for approval**; Admin **Approve** the exact reviewed revision (Flow 5).
6. **Record payment:** Admin **Record payment** with the actual payment date. February is then Paid.

**Then compare, February minus January.**
- **Employee A:** Payslips, open the February payslip, choose **January 2026** in **Compare with** (listed as `2026-01`), then click
  **Why did my net pay change?**. The button is disabled until a month is selected. The page labels both months and states "selected minus
  comparison".
- **Company (Admin or Payroll Officer):** open the February run on the Payroll page. In **What changed in this month's company payroll?**, choose
  **January 2026** in **Compare with** (listed as `2026-01`, with its status and revision), then click **Show what changed**, which is also disabled
  until a month is selected. It shows each month, its status and its revision number, then company and per-employee changes.

## The separate demo database (`hrpayroll_demo`) and what it can and cannot show
Created on the owner's explicit approval by the owner-only, unpublished `scripts/demo-db.ps1` (see [demo-walkthrough.md](demo-walkthrough.md) for the published alternative; the script is not available in a fresh clone). With the demo plan applied:

| Flow | Status with the current owner inputs |
|---|---|
| Role navigation, restrictions and neutral messages (Flow 1) | **Possible** |
| Company payroll settings, forfeiture declaration, glossary status (Flow 2) | **Possible** (settings and a "does not apply" policy are seeded; after V14 the glossary reads "PSG-2026-01 in force and verified") |
| Calendar page, notice confirmation and Complete, binding and optional-adoption forms, substitute-day scheduling (Flow 3) | **Possible**: the approved demo calendar satisfies the completion rules; only the Admin completes it |
| Prepare and calculate **January** 2026, readiness, both declarations, employee breakdown, revision comparison (Flow 4) | **Possible** with `-OffsetDays 300` (a business date inside January; otherwise the real date is after the window and the run is blocked). Calculated January figures match WE-01 (net 2,296.15) and WE-04 (net 4,704.35, PCB 152.50) |
| Readiness blockers | **Shown** while the year is still Draft (the calendar check blocks) and for Employees B and C in their months; once the Admin completes the year that check is met |
| Submit, send back, approve, reopen, record payment (Flow 5) and notifications for them | **Demonstrated for January through the API on 2026-11-16** (submission needs the demo clock at or after 18:00 Asia/Kuala_Lumpur on the final working day, 30 January); not exercised by an automated browser run, and the demo database now holds a Paid January run |
| Any month after January (August joiner, unpaid-leave and leaver months) in the UI | **Blocked** until each earlier month is Paid. February was taken to Paid on 2026-12-06 ([Flow 8](#flow-8-compare-two-paid-months-separate-demo-database)); later months still need each earlier month Paid. The August basic-pay figures (1,600.00, 2,900.00, 1,600.00) are proven only at the source-reader level by `PayrollDemoPlanIT` |
| The overtime case (WE-02) | **Seeded by re-running the demo plan after the Admin completes the year** (overtime needs a Complete year; until then it is reported "not seeded") |
| Payslip list and PDF for a Paid month (Flow 7) | **Demonstrated end to end on `hrpayroll_demo` on 2026-11-16** (V14 applied there only, document worker on, `-OffsetDays 290`): January calculated, both declarations, submitted, approved, payment recorded through the API, seven payslips issued, one downloaded by its employee, rendered and inspected (see the plan, section 37). Requires the worker; a name outside Latin, Greek and Cyrillic stays pending by design |
| Employee and Officer self-service empty state, role restrictions | **Possible** |

## Recorded manual browser runs
These are owner-observed, not automated, and cover only what is written here. Earlier evidence in this guide (for example the
2026-11-16 January run through the API) is kept as history and was not a browser run.

| Date | Run | Observed |
|---|---|---|
| 2026-12-05 | Local sample-mode smoke test of "Explain my pay" for **Synthetic Employee A's January 2026 payslip** (Bedrock disabled, as by default) | The explanation page showed **Paid** and "Sample explanation — no AI model called." Gross pay **RM 3,800.00**, total deductions **RM 454.95** and net pay **RM 3,345.05** matched the payslip and the downloaded bilingual PDF. "Back to this payslip" reopened January's details. |
| 2026-12-11 | Theme check (the earlier theme, since replaced by the Tailwind redesign) on the **live local app** signed in as the synthetic **Payroll Officer** (sample mode, Bedrock disabled) | Desktop and narrow **Payslips** views and the **sample explanation** ("Sample explanation — no AI model called.") were checked after the visual theme change. Presentation only: no amounts or behaviour were assessed. The **exact 390px check was not live**: it used a static fixture with the real stylesheet and the app's markup. |
| 2026-12-06 | Owner-observed **February-minus-January comparisons** on the separate synthetic `hrpayroll_demo` database, Bedrock disabled ([Flow 8](#flow-8-compare-two-paid-months-separate-demo-database)) | See the results below. |

**Observed on 2026-12-06 (February minus January; both months Paid; January revision 1, February revision 2):**

| Scope | Gross | Deductions | Net pay |
|---|---|---|---|
| Employee A (salary RM 3,900.00 effective 1 February) | +RM 100.00 | +RM 14.70 | +RM 85.30 |
| Company total | +RM 62.50 | +RM 14.00 | +RM 48.50 |

The February PDF was still **pending** during the check; the comparisons do not need it. The January API evidence from 2026-11-16 (in the demo database table above) is kept as
history and was not changed.

These runs do not cover other months, other roles, the statement view with accepted provider output, or any other flow in this guide. The separate live SQS API smoke test and the saved SQS/Mantle result viewed in the local browser (both 2026-12-10) are recorded in [aws-and-ai-evidence.md](aws-and-ai-evidence.md) and [bedrock-explanations.md](bedrock-explanations.md). **Browser submission and polling of the asynchronous flow remain unverified, and so does billing.**

## AWS status of these flows
Every flow here was run locally. **Running them against the current app on AWS is pending**: the plan is a temporary deployment with synthetic
data, each module tested by role, browser submission and polling of the asynchronous Bedrock explanation checked, teardown verified and billing
reviewed, then recorded in a dated file. Earlier, limited AWS evidence is kept as it was: a hosted Cognito Admin sign-in over
verified HTTPS with teardown verified by the owner ([runbook section 17](hosted-demo-runbook.md#17-fifth-live-run-admin-sign-in-and-https-reached-two-host-fixes-made-permanent-no-identifiers); date unspecified; sign-out and billing unconfirmed), and the separate London SQS/Bedrock Mantle API smoke test (2026-12-10) with a saved result
viewed in the local browser. See [engineering-readiness.md](engineering-readiness.md#aws-and-ai-evidence). The 2026-12-10 smoke test and the saved-result
view are not repeated in this file's table of browser runs; they are recorded in [aws-and-ai-evidence.md](aws-and-ai-evidence.md) and [bedrock-explanations.md](bedrock-explanations.md).

## Evidence status
| Item | Status |
|---|---|
| Statutory tables (EPF Third Schedule Oct 2025, SOCSO/EIS Act A1788 schedules), PCB 2026 table | Source documents retained in unpublished local source and research records (not available to public readers) and parsed with recorded checks; not an assurance of compliance |
| 2026 holidays (twelve approved entries; 2 Jun derived) | Owner-approved synthetic-demo calendar; the supporting official documents are retained in unpublished local source and research records (not available to public readers); **not an assurance** for any real employer |
| Selangor State's own 2026 holiday list and the other open items (tracked in the unpublished local research notes) | **Missing: official Selangor evidence not retrievable.** Not guessed; they do not change the approved demo rows |
| Bilingual payslip glossary `PSG-2026-01`, reviewer and release (V14) | **Released on the owner's instruction as an owner self-review** (`PROJECT_OWNER_SELF_REVIEW`, 2026-11-16 22:25:44 +08:00) after the owner approved the wording and the rendered layout. **Not an independent translation, not legal certification, not an assurance of statutory compliance.** Applied to `hrpayroll_demo` only; the ordinary database is migrated only when the owner runs `scripts\migrate.ps1` |
| Payslip fonts and licence | **Bundled**: Noto Sans Regular and Bold 2.015, SIL OFL 1.1, from the official Noto project (hashes in `backend/src/main/resources/fonts/SOURCES.txt`). Coverage is Latin, Greek and Cyrillic; other scripts fail closed |
| Separate full-year demo database (`hrpayroll_demo`) | **Created and seeded on the owner's approval** (local only); it can show only what the table above lists |
