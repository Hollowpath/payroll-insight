# Proposal: functional fixes from the 2026-12-20 AWS rehearsal

> **Historical record.** This proposal was approved and implemented locally and merged into `main` (verified locally, not deployed to AWS; the first implementing commit is `5c609ed`). Read it for the reasoning; the current behaviour is described in the [README](../README.md), [hosted-runbook.md](hosted-runbook.md#session-lifetime) and [bedrock-explanations.md](bedrock-explanations.md). Where it differs (for example the 5-minute warning window and the richer statement set), the code and those documents win.

Status when written: **a proposal for review; nothing was yet implemented, deployed or pushed.** Source of the findings: rows 2, 3, 4, 6 and the owner's
explanation finding in [deployment-verification-2026-12-20.md](deployment-verification-2026-12-20.md). The visual redesign is out of scope.
Everything below was read from the code at `14a4c11`; no AWS or Cognito call was made, so Cognito behaviour in section 4 is **unverified** and says so.

Suggested order (smallest blast radius first): 3, 2, 4, 5, 1. Session handling (1) is last because it needs a migration and has the most security review.

---

## 1. Fixed 15-minute sessions: inactivity expiry plus an absolute limit

**Root cause.** The lifetime is absolute by design and enforced in four places that all agree:
`SessionStore.LIFETIME = 15 min`; `issue()` writes `expires_at = now + LIFETIME`; the cookie `Max-Age` (`HostedAuthEndpoints:64-66`, session and CSRF cookies);
and V15's `ck_auth_session_lifetime CHECK (expires_at = created_at + interval '15 minutes')`. The update trigger `auth_session_update_guard` makes every
column except the revocation columns immutable, and the runtime role has `UPDATE (revoked_at, revoked_reason)` only. So nothing can slide today, by construction.
There is no activity signal and no keep-alive.

**Design.** Keep `expires_at` as the **absolute** limit and add an **inactivity** clock beside it.

Migration `V27__session_inactivity.sql`:
- `ALTER TABLE auth_session ADD COLUMN last_seen_at timestamptz`; backfill `= created_at`; then `SET NOT NULL`.
- Drop `ck_auth_session_lifetime` (an equality to 15 minutes) and add `expires_at > created_at AND expires_at <= created_at + interval '8 hours'` in its place. It is a ceiling, not an equality, so existing 15-minute rows and new 8-hour rows both satisfy it, and a code bug still cannot issue more than 8 hours.
- Add `CHECK (last_seen_at >= created_at)`.
- Update guard: still reject any change to a revoked session; allow `last_seen_at` to change **only forward** (`NEW.last_seen_at >= OLD.last_seen_at`); every other column stays immutable.
- `GRANT UPDATE (last_seen_at) ON auth_session TO hrpayroll_app`. No other grant changes. `hrpayroll_maint` is unchanged (SELECT, DELETE).
- Idle window is **application-side** (a constant), not in the schema, so it can be tuned without a migration. The absolute ceiling stays in the schema.

Code:
- `SessionStore`: `IDLE = 30 min`, `ABSOLUTE = 8 h` (**owner decision**; these are my defaults for a workday tool, not requirements). `issue()` writes `expires_at = now + ABSOLUTE`, `last_seen_at = now`.
- `resolve()` and `isLive()` add `AND s.last_seen_at > :now - IDLE`. Everything else in those queries (revoked, link ACTIVE, issuer, account active, no open suspension) is untouched, so **revocation, suspension and logout still take effect on the next request**; there is no cache.
- New `touch(sessionId)`: one statement, `UPDATE auth_session SET last_seen_at = :now WHERE id = :id AND revoked_at IS NULL AND last_seen_at < :now - interval '60 s'`. The 60 s throttle caps writes at about one per minute per session. The `revoked_at IS NULL` predicate is re-evaluated after the row lock, so a concurrent revoke wins and the guard trigger is never tripped. A failure to touch is logged (class only) and **never fails the request**; the session simply does not slide.
- `HostedSessionFilter`: call `touch` once per authenticated request, after `resolve()` and after the CSRF check (a rejected request is not activity).
- `HostedAuthEndpoints`: session and CSRF cookie `Max-Age = ABSOLUTE`. The browser cookie is only a carrier; the server row is the authority, and `HostedSessionFilter` already clears a cookie that no longer authenticates. (Later change: it no longer does; see [hosted-runbook.md](hosted-runbook.md#cookies-after-a-session-or-sign-in-ends).)
- `HostedAuthCleanup`: **no change needed.** Retention is keyed on `least(expires_at, coalesce(revoked_at, expires_at))` plus 24 h, which is now up to 8 h later for an idle-expired row. That is only longer retention, never early deletion. Stated here so a reviewer does not look for a bug.
- Step-up (`signInStepUp` / `isLive(..., lock=true)`) gets the idle check for free through `isLive`. The step-up does not slide the initiating session.

Frontend (small): `/api/auth/me` additionally returns `sessionEndsAt` (the absolute limit, a timestamp the server already has). `AuthProvider` shows a non-blocking notice about 5 minutes before it, so a user can finish a form. The existing 401 handler still covers every expiry. Optional; the backend change stands without it.

**Review points raised with the proposal.**
- Background polling must not keep a session alive. Today the only timers are `PayslipExplanationPage` and `PayslipsPage` (one-minute, capped polls), so there is no leak; if a poll is added later it would count as activity. Noted in the code comment rather than solved with a header, to avoid a spoofable "this is a poll" signal.
- Cognito's own browser session is separate and longer. After an app-session expiry, "Sign in" may complete without a password prompt. That is expected and unchanged.
- `RehearsalClock`/`OperationalClock`: use the same `now()` the store already uses so the rehearsal offset clock behaves as today.

**Regression coverage.**
- `HostedSessionIT` (clock-driven, existing style): active use past 15 min stays signed in; no activity for `IDLE` gives 401 even before the absolute limit; at `ABSOLUTE` gives 401 even with constant activity; the boundary second on each side.
- Touch throttle: two requests 10 s apart produce one write; a request after 60 s produces another (count by reading `last_seen_at`).
- Revocation still immediate while sliding: logout, link revoke, account suspend and account deactivate each give 401 on the very next request, and a `touch` racing a revoke leaves the row revoked with `last_seen_at` unchanged.
- CSRF-rejected and unauthenticated requests do not slide.
- `HostedAuthPersistenceIT`: replace `theSessionLifetimeIsFixedAtFifteenMinutesByTheDatabase` (line 212) and the `interval '15 minutes'` assertion (line 269) with: `expires_at` above 8 h is refused by `ck_auth_session_lifetime`; `last_seen_at` can be advanced by the runtime role and cannot go backwards; the runtime role still cannot update `expires_at`, `token_hash`, `created_at`; a revoked session's `last_seen_at` cannot change.
- `HostedMigrationPathsIT`: V27 applies over an existing database that holds a live 15-minute session; that row backfills `last_seen_at = created_at` and still expires at its old `expires_at`.
- `HostedLoginFlowIT:255`: `Max-Age=900` becomes `Max-Age=28800` for both cookies.
- `StepUpLoginFlowIT:376` (14 min advance): re-check the comment and expectation against the new windows.
- Frontend: expiry notice appears near `sessionEndsAt` and not before; a 401 still shows "Your session has ended".
- Docs to update: `architecture.md:36`, `hosted-runbook.md` (retention paragraph), `hosted-cognito-spike.md:38` (historical, annotate rather than rewrite), `deployment-verification` row 3 gets a pointer once fixed.

---

## 2. Substitute-day scheduling clears the entered dates and gives thin feedback

**Root cause (confirmed in `SubstituteDaysPage.tsx`).**
1. `ScheduleRow.save()` calls `onDone()` on any **409**. `onDone` is `reloadAll`, which calls `useLoad.reload()`. `useLoad` sets `loading = true` and the page renders the tables only under `!all.loading`, so **every table unmounts and remounts**. All `ScheduleRow` state (the typed date of every row, and the error message just set) is destroyed. This is why "both date inputs" cleared and no message was visible.
2. The backend returns 409 for two different things: a stale `version` (a reload is right) and business clashes that the Admin can fix by choosing another date (leave, overtime, a company holiday, another substitute day, the origin date, same date). The clashes carry `errors.scheduledDate` (`SubstituteHolidayService.conflict`); the stale-version cases do not. The page treats both as "reload".
3. No client-side validation beyond "not empty", although the server's rules are knowable up front: the year 2026, Monday to Friday, within employment.

**Design.**
- Decide by the **response shape, not the status**: a 409 with `fieldErrors.scheduledDate` is a clash: show the message, keep the date, do **not** reload. A 409 without it (stale version, `ObjectOptimisticLockingFailure`) means the row is out of date: reload **without unmounting**, and say so ("This entitlement was changed by someone else; the list has been refreshed. Check the date and save again.").
- `useLoad`: add an option to keep `data` during a reload (stale-while-revalidate; only the first load shows `Loading`). Audit other `reload` callers for the same unmount; the same defect pattern is in any page that gates content on `!loading` and reloads after a mutation. `AuditList` (section 3) is one.
- Keep each row's draft date in the page (a `Map<id, string>` in `SubstituteDaysPage`) instead of row-local state, so a refresh, a version bump (`key={id-version}` currently forces a remount) and both tables (all-entitlements and own list) cannot discard it. On a successful save, drop that row's draft only.
- Client checks before the request, using the same wording as the server: not empty; the year 2026; Monday to Friday; equal to the origin date; equal to the current scheduled date. Set `min`/`max` on the date input (2026-01-01 and 2026-12-31). The server stays authoritative; the client checks only save a round trip and give the message beside the input.
- Message placement: `role="alert"` stays, add `aria-invalid` and `aria-describedby` on the input so the message is tied to it; keep the message until the date is edited.
- Do not read the SPA's year constant from nowhere: `SCHEDULE_YEAR = 2026` is server-side (`SubstituteHolidayService:42`). Expose it as `scheduleYear` on the list response, or hard-code with a comment and a test that pins both. Recommend adding the field (smallest honest option).

**Regression coverage (Vitest, existing `NotificationsAndCalendar.test.tsx` / `App.test.tsx` style).**
- 409 with `errors.scheduledDate`: the typed value is still in the input, the message is visible, `substitute-holidays` GET is **not** re-requested.
- 409 without field errors: list is re-requested, the typed value in **another** row is preserved, a refresh notice shows.
- 400 with `errors.scheduledDate`: value kept, message shown.
- Two rows with different drafts; fail one; the other draft survives.
- Client checks: empty, wrong year, Saturday/Sunday each block the request (no POST) and show the same text the server uses.
- Successful save clears only that row's draft and shows the new scheduled date.
- Backend (`SubstituteHolidayIT`): pin the contract the SPA now relies on: every business clash is 409 **with** `errors.scheduledDate`; a stale version is 409 **without** it. If the stale-version path is not already asserted that way, add it.

---

## 3. Employee audit history does not refresh after declaration changes

**Root cause (confirmed).** `EmployeeDetailPage.tsx:320` passes `refreshKey={`${view.version}-${view.salaryHistory.length}`}` to `AuditList`. That key moves only when the employee row version or the salary count changes (edit form, add salary). The three declaration families (work jurisdiction, tax declaration, contribution history, and the classification) are separate sibling sections, each with its own `useLoad` and its own `reload`. Their backend services write `EMPLOYEE_*_DECLARED` audit events under the **same** target (`TARGET = "EMPLOYEE"`) and do **not** bump `employee.version`, so the audit key never changes and the list never refetches. The backend is correct: a manual page reload shows the entries (consistent with "did not refresh immediately").

**Design.** Make the signal explicit rather than inferring it from unrelated fields.
- `AdminDetail` holds `const [auditTick, setAuditTick] = useState(0)` and `bump = () => setAuditTick(n => n + 1)`.
- `PayrollDeclarationsSection` and `ClassificationSection` take `onChanged?: () => void`, called after a **successful** declare (in the existing `onDone` of `JurisdictionForm`, `TaxForm`, `ContributionForm` and the classification form, beside their own `reload`). `AddSalaryForm`'s and the edit flow's changes keep working through `bump` as well, so the old composite key is removed.
- `refreshKey` becomes `String(auditTick)`; `AuditList` uses the stale-while-revalidate `useLoad` from section 2, so the list does not flash to "Loading" and lose scroll position.
- Officer view has no audit list (Admin only); nothing changes there.
- Ordering: bump **after** the declare call resolved, so the request cannot read before the commit.

**Regression coverage.**
- For each of the four declare actions: declare, then assert a second `GET /employees/{id}/audit` happened and the new event name appears **without remounting the page**.
- A failed declare does not refetch the audit list.
- Refetch keeps the previous rows on screen until the new ones arrive (no empty "Loading" flash).
- Backend `ValidationAndAuditIT`: each declaration produces exactly one audit entry visible through `/api/employees/{id}/audit` immediately after the call (guards the premise the frontend depends on, and the ordering `occurredAt desc`).

---

## 4. Administrator-triggered password reset: a second code confuses the user

**What the code does.** The button calls `CognitoInvitationProvider.resetPassword`, which is `AdminResetUserPassword`. Per the code's own comment and the lifecycle docs it "puts the account into reset-required, which sends the verified address a code". The UI says only "Password reset started. The sign-in provider sends a code to the person's verified email." Nothing tells the person what to do with the code, and nothing tells the Admin what the person will then see.

**Observed (owner, 2026-12-20).** The reset worked, but Cognito's managed "forgot password" flow then generated a second code.

**Root cause: not proven, and I will not assert it.** The most plausible mechanism is that `AdminResetUserPassword` sends code #1 immediately, the user then signs in at managed login, is redirected into the forgot-password step, and that step sends code #2 (which probably supersedes #1). That cannot be confirmed from this repo. `hosted-account-management.md:78` lists "does 'Forgot your password' work in that state?" as an open question and the harness has never recorded the answer. **Do not change the flow on a guess.**

**Options.**
- **A (recommended first step; no behaviour change).** Fix the wording on every surface that describes the reset, and make the Admin's expectation match what actually happens:
  - Admin result text: "A password reset was started. The person receives a code by email. When they next sign in they will be asked to reset their password and may receive a **second, newer code**: they should use the **most recent** email."
  - Add a short line to the Employee-facing sign-in help and the runbook (`hosted-demo-runbook.md` recovery steps).
  - Cost: wording only, no Cognito change, no new risk. It does not remove the second email; it removes the confusion.
- **B (flow change, needs a live check first).** Make the reset **person-initiated**: the Admin button does not call Cognito's reset at all; it records the audit event, ends the person's tokens (`AdminUserGlobalSignOut`, already used by suspend) and tells them to use "Forgot your password?", which produces exactly one code. This removes the second code by construction and removes a provider call, but it changes what "Send password reset" means (it no longer pushes an email) and it is only worth doing if the live check shows A is not enough.
- **C (not recommended).** Replace with `AdminSetUserPassword` and share a temporary password: moves a secret through the Admin. Rejected.

**Proposed plan.** Ship A now. Add the live check to the next targeted run (throwaway pool, harness in `ops/hosted-demo`, as in the lifecycle contract sections 7 to 9): reset, count emails, then sign in through managed login and count again; record whether code #1 still works after #2. Decide on B from that evidence.

**Regression coverage.**
- `EmployeeAccess.test.tsx`: the success text after "Send password reset" contains the "most recent code" guidance; the button's confirmation (if one is added) names the same.
- A test that pins the wording in the one shared string (a constant), so docs, runbook and UI cannot drift apart.
- Existing `AccountLifecycleIT` password-reset cases are unchanged under A (no backend change). Under B, add: audit event written, tokens ended, no `AdminResetUserPassword` call (provider fake records zero calls).

---

## 5. AI-assisted payslip explanations say too little

**Root cause.** Three separate things, all in this repo:
1. **The evidence is nine totals.** `PayslipExplanationService.facts()` projects only `earn.basicPayable`, `earn.overtimePay`, `total.gross`, the five `ded.*`, `total.deductions` and `total.net`. The saved payroll record holds far more (day counts, proration inputs, overtime minutes, wage bases, ceilings and whether they applied, the year-to-date figures behind PCB); `ownPayslip()` already loads day counts and the contractual rate into `OwnPayslipView`, then `facts()` ignores them.
2. **The model's job is trivial by design.** It picks among three statement types (`GROSS_PAY_COMPOSITION`, `DEDUCTIONS_COMPOSITION`, `NET_PAY_SUMMARY`), and `render()` prints "Gross pay for 2026-02: Basic pay payable RM 3900.00; Overtime pay RM 0.00." That repeats the figures already shown in the saved breakdown directly above it. The safety design (the model never writes text, amounts or links) is right and should be kept; the **catalogue it chooses from** is what is empty.
3. **No "why".** The month-to-month comparison (`PayslipChangeComparison`) is a separate page and is not part of the explanation.

**Design: richer saved evidence, more statement types, still server-written.** The no-invented-causes rule is enforced by construction: a statement may only state a saved figure, or a saved figure's saved relation to another (arithmetic the calculator itself defines). Never "because you…" about anything not stored.

New evidence ids (projection stays numbers only; no name, id, employer or dates of leave go to the provider):
`days.calendar`, `days.employed`, `days.scheduled`, `days.paid`, `days.annualLeave`, `days.unpaid`, `basic.contractual`, `basic.reduction`, `ot.minutes`, `wage.epf`, `wage.socsoEis`, `ceiling.socso`, `ceiling.eis`, `ceilingApplied.socso`, `ceilingApplied.eis`, `pcb.accGross`, `pcb.accEpf`, `pcb.accPcb`.

New approved statement types (each with a headline id and a deterministic template; a template renders only if its precondition on saved data holds):
| Type | Says (from saved data only) | Precondition |
|---|---|---|
| `BASIC_PAY_DERIVATION` | Basic payable = contractual monthly RM X × eligible days ÷ days in month; names the **saved** inputs: employed days of the month and approved unpaid working days. Per the calculator, reduction comes only from those two inputs, so naming them is a stated relation, not a guess. | `basic.reduction > 0` |
| `DAYS_SUMMARY` | Scheduled, paid, annual-leave and unpaid working days for the month. | always |
| `OVERTIME_SUMMARY` | Overtime minutes and the saved pay; if zero, "no overtime was included in this month's saved result". | always |
| `CONTRIBUTION_BASIS` | The wage each of EPF and SOCSO/EIS was computed on, and, if `ceilingApplied`, "the wage was capped at the ceiling RM Y". | always |
| `PCB_CONTEXT` | PCB for the month beside the saved year-to-date gross, EPF and PCB it was computed from. States the figure, not the tax rule. | PCB present |
| `MONTH_COMPARISON` | Net pay against the previous **Paid** month the caller already has, and which saved amounts differ, reusing `PayslipChangeComparison`. Ends with the existing `NO_CAUSE` sentence. | a previous Paid month exists |
| (existing three) | Unchanged, so every stored `SUCCEEDED` row still validates. | |

Plain-language gloss for each deduction (EPF, SOCSO, SKBBK, EIS, PCB) as **fixed server text** keyed by code, in the same register as the payslip glossary, and no figure in it. Rendered with the matching statement.

Model role: unchanged contract (choose types and evidence ids; strict JSON; server validates). `MAX_STATEMENTS` rises from 3 to 6 and the prompt (`BedrockExplanationProvider.SYSTEM`) lists the new types and says to prefer statements that explain differences (unpaid days, ceilings, month comparison) over repeating totals. Because the text is server-rendered, the same richer statements can also be offered by the no-model "sample" path, so the feature is useful even when Bedrock is off or the daily cap is used; that is a deliberate product choice for Codex to confirm, since it changes the sample label's meaning slightly.

Frontend: `PayslipExplanationPage` renders each statement as its own short section with its evidence list (it already receives `statements[]`), instead of one joined paragraph.

**Stored-result compatibility.** `payslip_explanation.result_choices` stores only `{type, evidenceIds}`; the old three types stay approved, so existing rows still re-validate and render as before. New types appear only for new requests. No migration.

**Honesty limits (to keep in the docs).** The model chooses and orders; it does not add insight. Nearly all the usefulness comes from the richer evidence and templates. Wording is only as good as the templates, so Codex's review should focus there. Month-to-month "why" is limited to which saved amounts differ; the saved results do not record causes, and the explanation must keep saying so.

**Regression coverage.**
- Unit, per template: the rendered sentence for fixed fixtures (full month; partial month from employment dates; unpaid days; overtime zero and non-zero; ceiling applied and not; no previous month; PCB present).
- **No-invented-cause guard:** a test that renders every statement over a set of payslips and asserts each number in the text appears in the saved evidence (parse the amounts out of the text and check membership), and that no template contains causal words outside an allow-list (a lint-style test over the template constants, e.g. "because", "due to", "as a result of", except the three approved relations).
- `validate()`: unknown id for a type, missing headline, duplicates, more than the cap, each rejects the whole answer (existing tests extended to the new types).
- Stored-compatibility: a stored three-type result from before the change still renders identical text.
- Privacy: `input()` carries only numeric evidence and the month; assert no name, identity, employer, employee id, run id or date list is in the serialized provider prompt (`BedrockExplanationProviderTest`).
- Preconditions: `BASIC_PAY_DERIVATION` is absent when there is no reduction; `MONTH_COMPARISON` is absent with one Paid month and is built only from the caller's own runs (neutral 404 behaviour from `ownPayslip` unchanged).
- `ExplanationEvaluationIT` / provider IT: a fake provider choosing the new types produces the new statements; one choosing an id outside a type's approved list is rejected to `FALLBACK`.
- Frontend: statements render as separate sections with their evidence; the saved-breakdown fallback still renders.
- **Not testable offline, owner-side:** that a live model picks sensible statements. The rehearsal showed Bedrock works; quality of choice is judged by the owner on one real request after this lands.

---

## Decisions taken before implementing

All three were approved: (1) a 30-minute idle window and an 8-hour absolute limit; (2) password-reset option A, wording only now, with the live Cognito check deferred; (3) the richer statements are shown on the no-model path as well as the AI-assisted one.

## Verification plan
Backend: unit and `*IT` classes named above (Testcontainers PostgreSQL, as the existing hosted tests). Frontend: `npm run typecheck`, `npm run lint`, `npm test`. No AWS, no Cognito calls, no push, no deploy.
