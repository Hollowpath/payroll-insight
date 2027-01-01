# Demo walkthrough: two Paid months, an explanation and a comparison

This walkthrough takes a fresh clone through two Paid payroll months (January and February 2026). It shows what an employee sees in **Explain my pay**, how the Payroll Officer and Admin compare the two months, and how to use the **Payroll Calculator** and **AI Payroll Review** with the same data. It uses only published files and public configuration; no private script, no AWS and no AI model are involved.

**Validated.** On 2026-12-21 the procedure below was run end to end against a disposable PostgreSQL 16 container and a clean worktree of this repository, with the payroll actions issued through the same API endpoints the screens call (not by clicking through a browser), and the resulting pages were then captured in a browser. The figures in [Expected results](#expected-results) are the ones it produced. Nothing here is a statutory-compliance claim: see [payroll-scope.md](payroll-scope.md).

Sections 6 and 7 were added later and validated on 2026-12-30 the same way, on a disposable database at the code of commit `1e90ca4`: months taken to Paid through the API, then the calculator and review used in a browser. The answer to the weekly question in section 7 changed after that run and has not been re-run on the demo database.

## 1. Set up a database named `hrpayroll_demo`
Follow [getting-started.md](getting-started.md) steps 1 to 4, with one change: in `.env` set `POSTGRES_DB=hrpayroll_demo` before starting PostgreSQL. The demo-plan seeder refuses any other database name, so the ordinary `hrpayroll` database is never seeded by it. Use a throwaway database and a throwaway `.env`.

### Isolation: what the demo touches and what it cannot touch
- **Its own database.** The demo plan runs only when the connected database is named exactly `hrpayroll_demo`; the name is read from the live connection and cannot be configured away. On any other database, including the ordinary `hrpayroll`, startup refuses to seed it. Keep the demo's `.env`, containers and volumes separate from any database you care about, and delete them when finished.
- **Local profile only.** The business clock below (`APP_DEMO_TIME_ENABLED`) is accepted only with `SPRING_PROFILES_ACTIVE=local`; any other profile refuses to start with it set. It moves the application's *business date* only. Leases, retry back-off and file ages still use real time, and the red banner on every page shows the demo date so a screenshot cannot be mistaken for a real day.
- **Synthetic data only.** The six demo employees and their credentials are generated; the credentials go to the git-ignored file named by `APP_SEED_PAYROLL_DEMO_CREDENTIALS_FILE` and are never printed.

### The 400-day limit on the business clock
The offset is fixed once, at startup, and then advances with real time. It must lie **within 400 days either way** of the real date, or the backend refuses to start. The walkthrough starts the clock at 2026-01-30 19:00 (+08:00), so it works only while that moment is no more than 400 days in the past: **until 2027-03-05** (the restart at 2026-02-27 works until 2027-04-02). After that, January 2026 cannot be reached and the steps below fail at startup with an "offset" message.

Past that date, the same method can reach later 2026 months, but this walkthrough and its expected figures were not validated for them: choose two consecutive months, keep the submission-window rule (the final scheduled working day from 18:00, closing at the start of the next month), and expect different totals. The 2026 profile is the only supported year, so no offset can reach 2027 payroll.

## 2. Start the backend with the demo settings and a business clock on 30 January 2026
January's submission window opens at 18:00 Asia/Kuala_Lumpur on the final scheduled working day (Friday 30 January) and the payment window closes at 00:00 on 1 February, the start of the next month. Start the clock at 19:00 that day, which leaves 29 hours to take January to Paid. The offset is the number of seconds between that moment and now, written as a negative ISO-8601 duration.

```bash
set -a; . ./.env; set +a
SECS=$(( $(date +%s) - $(date -d '2026-01-30T19:00:00+08:00' +%s) ))     # GNU date (Linux, Git Bash)
(cd backend && env -u POSTGRES_PASSWORD -u POSTGRES_USER \
  SPRING_PROFILES_ACTIVE=local DB_URL="jdbc:postgresql://localhost:${POSTGRES_PORT:-5432}/$POSTGRES_DB" \
  DB_USERNAME="${APP_DB_USER:-hrpayroll_app}" DB_PASSWORD="$APP_DB_PASSWORD" \
  APP_AUTH_LOCAL_JWT_SECRET="$APP_AUTH_LOCAL_JWT_SECRET" \
  APP_SEED_ENABLED=true APP_SEED_PAYROLL_FIXTURES=true APP_SEED_PAYROLL_DEMO=true \
  APP_SEED_PAYROLL_DEMO_CREDENTIALS_FILE=../.local/demo-plan-credentials.txt \
  APP_DEMO_TIME_ENABLED=true APP_DEMO_TIME_OFFSET="-PT${SECS}S" sh ./mvnw spring-boot:run)
```
```powershell
$secs = [long][math]::Floor(([DateTimeOffset]::Now - [DateTimeOffset]::Parse('2026-01-30T19:00:00+08:00')).TotalSeconds)
# then set the same variables as in getting-started.md step 5 and add:
$env:APP_SEED_PAYROLL_FIXTURES = 'true'; $env:APP_SEED_PAYROLL_DEMO = 'true'
$env:APP_SEED_PAYROLL_DEMO_CREDENTIALS_FILE = '../.local/demo-plan-credentials.txt'
$env:APP_DEMO_TIME_ENABLED = 'true'; $env:APP_DEMO_TIME_OFFSET = "-PT${secs}S"
```
Start the frontend as in getting-started.md step 6. The base accounts are in `.local/seed-credentials.txt` and the six plan employees in `.local/demo-plan-credentials.txt` (both git-ignored). Every page shows a red **Demo business date: 2026-01-30** banner, which is the clock working.

## 3. Take January to Paid
1. **Admin:** *Holidays* → confirm the annual public-holiday notice → **Mark 2026 Complete** (the seeder leaves the year Draft on purpose).
2. **Payroll Officer:** *Payroll* → **Prepare a run** for `2026-01`, intended payment date `2026-01-30` → **Calculate**. Readiness lists the two declarations as the outstanding checks (as it did for February in the validated run).
3. **Officer:** **Declare month-end inputs.** **Admin:** **Declare no unsupported wage items.**
4. **Officer:** **Submit for approval.** **Admin:** **Approve** revision 1, then **Record payment** with actual payment date `2026-01-30`. January is Paid.

## 4. Move the clock to 27 February 2026 and take February to Paid
1. Stop the backend and start it again with the same settings, using `-d '2026-02-27T19:00:00+08:00'` in the offset calculation (February's window opens at 18:00 that day and closes at 00:00 on 1 March). The database keeps everything, and the banner now says 2026-02-27.
2. **Admin:** open *Employees* → Synthetic Employee A → add a salary of RM 3,900.00 effective `2026-02-01` with a reason, **before** calculating (January's saved figures keep the earlier salary).
3. Repeat steps 2 to 4 above for `2026-02` with intended and actual payment date `2026-02-27`.

Employee B joins in March and Employee C in June, so payroll for those months would be blocked on purpose; stop at February.

> **Screen wording updated 1 January 2027.** The figures below were validated as described above. The wording quoted in sections 5 and 7 was updated from the current code and has not been re-run on this demo database.

## Expected results
| | January 2026 | February 2026 |
|---|---|---|
| Employees | 7 included, 0 blocked | 7 included, 0 blocked |
| Gross | RM 25,200.00 | RM 25,300.00 |
| Total deductions | RM 3,189.15 | RM 3,203.85 |
| **Net pay** | **RM 22,010.85** | **RM 22,096.15** |
| Synthetic Employee A net pay | RM 3,345.05 | RM 3,430.35 |

The company comparison (February minus January) reads **+RM 85.30** net pay: gross +100.00 and deductions +14.70, from one employee (Synthetic Employee A) with different saved amounts. Neither screen states a cause, because the saved results do not record one.

## 5. What to look at
- **Employee A → Payslips → 2026-02 → Explain my pay.** With no AI model the page opens with **What changed**: take-home pay is RM 85.30 more than in January 2026, mainly because basic pay was RM 100.00 higher, then the deductions that moved. Below are net pay and the note "Based on your saved payslip". Open **Details behind your pay** for the points and their saved figures, or **All earnings and deductions** for every line. **Compare the two months** shows the component table. A payslip PDF shows "being prepared" unless you also start the document worker.
- **Payroll Officer → Payroll → 2026-02 → What changed in this month's company payroll?** → compare with `2026-01` → **Show what changed.** Try **Show changes only** and the **Largest net-pay change** sort, and follow a record link back to a breakdown. The Admin sees the same comparison from *Company payroll*.
- **Admin → Holidays.** The year is Complete, so removing or moving a holiday is locked with a stated reason; the binding Federal holiday exception remains.

## 6. Try the Payroll Calculator
Sign in as **Synthetic Employee A** and open **Calculator**. Choose **February 2026**: the personal baseline shows estimated take-home pay of **RM 3,430.35**, matching the payslip. Change **Monthly basic salary (RM)** to `4200.00`; the figures update by themselves:

| | Baseline | Scenario | Change |
|---|---|---|---|
| Gross pay | RM 3,900.00 | RM 4,200.00 | RM 300.00 higher |
| Total deductions | RM 469.65 | RM 555.55 | RM 85.90 higher |
| **Net pay** | **RM 3,430.35** | **RM 3,644.45** | **RM 214.10 higher** |
| Total employer cost | RM 4,482.05 | RM 4,826.95 | RM 344.90 higher |

Nothing is saved, and the result is an estimate, not payroll. **Reset to baseline** undoes the edit. See [payroll-calculator.md](payroll-calculator.md).

## 7. Ask AI Payroll Review
Sign in as the **Payroll Officer** (or Admin), open the `2026-02` payroll run and select **Investigate this run** under **AI Payroll Review**. With the default settings **no AI model is used**, and each answer says so.

| Ask | Answer on the demo database |
|---|---|
| Why did net payroll change compared with the previous month? | Company net pay rose by RM 85.30, mainly because basic pay added RM 100.00. Deductions took RM 14.70 more. Largest contributor: Synthetic Employee A (+RM 85.30). |
| Why did Synthetic Employee A's net pay change? | Net pay rose by RM 85.30, mainly because basic pay added RM 100.00; deductions took RM 14.70 more. Open **Show evidence and calculations** for salary RM 3,800.00 to RM 3,900.00 and the EPF, SOCSO, EIS and PCB differences |
| Did that employee work overtime on 14 January? | No approved overtime saved; paid working day. No month figures are shown for a day |
| What about overtime last week? | No figures: it checks one day at a time and asks for a work date, showing the employee from the conversation beside the request; reply with just a date, such as `14 January`. This is newer than v0.2.0, which returns month figures here |

The review reads saved revisions only and does not say why anyone changed a salary. See [ai-payroll-review.md](ai-payroll-review.md).

> **A console message you may see.** In the development server the browser logs `404 (Not Found)` for `/favicon.ico`, because the application ships no icon. It affects nothing else.

## Differences from earlier documentation
Earlier versions of this repository quoted +RM 48.50 (January net RM 22,047.65) for this comparison. That came from the owner's private demo database, which also held January overtime for the overtime-case employee and was built with an unpublished helper script. A clean run from the published files gives the figures above. The history is kept below.

## Appendix: the owner's private demo database (history)
> **Owner-only.** The commands below call `scripts\demo-db.ps1`, which lives in the private `scripts/` folder (git-ignored, deliberately not published). They are recorded to explain how the owner's demo database was made; they **do not work in a fresh clone**. The backend settings they rely on (`APP_SEED_PAYROLL_DEMO` and the others in [docs/configuration.md](configuration.md)) are public, but the helper that sets them is not.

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
evidence of compliance. Which flows can and cannot be demonstrated, and why, is in [docs/browser-flows.md](browser-flows.md).

