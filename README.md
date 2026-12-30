# Payroll Insight

> Monthly payroll for a supported 2026 Malaysian profile, built to be inspected: immutable checksummed revisions, server-enforced roles, bilingual payslips, a what-if payroll calculator, a payroll review that answers questions from saved revisions, and an "Explain my pay" that states saved figures and never invents a cause. Synthetic data only.

[![CI](https://github.com/Hollowpath/payroll-insight/actions/workflows/ci.yml/badge.svg)](https://github.com/Hollowpath/payroll-insight/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
[![XERJ Corpus Hub contributor](https://hub.xerj.org/contributors/Hollowpath/badge.svg)](https://hub.xerj.org/contributors/Hollowpath)

**This is a demonstration, not certified payroll software, and it must not hold real data.** Nothing here is legal, employment-law or statutory-compliance assurance: see [scope and limits](#scope-and-limits).

A Payroll Officer prepares and calculates a month, the Admin approves it and records the external payment, and each employee then sees their own payslip and can ask **Explain my pay**. The Officer and Admin can compare two Paid months, company-wide and per employee, and ask **AI Payroll Review** why figures changed; every signed-in user can try pay scenarios in the **Payroll Calculator**, which saves nothing. Calculations use versioned statutory tables whose [sources and checksums](docs/statutory-data.md) are recorded.

## Calculator and payroll review
These two features are part of [v0.2.0](docs/release-notes/v0.2.0.md); [v0.1.0](docs/release-notes/v0.1.0.md) does not contain them.

<p align="center"><img src="docs/screenshots/officer-payroll-review-desktop-light.png" alt="AI Payroll Review answer: company net pay rose by RM338.43 from January to February 2026, with Test Employee A contributing RM302.08 and Test Officer RM36.35, and the note that no AI model was used." width="900"><br><sub><b>Payroll review:</b> February against January on a synthetic test fixture: who contributed, and how the change adds up.</sub></p>

<p align="center"><img src="docs/screenshots/employee-calculator-desktop-light.png" alt="Payroll calculator for March 2026: a scenario with estimated take-home pay of RM 3,456.68, RM 102.72 lower than the personal baseline, with the totals compared side by side." width="900"><br><sub><b>Calculator:</b> a scenario against the employee's own baseline. It is an estimate and nothing is saved.</sub></p>

- **AI Payroll Review uses built-in rules by default.** No model is called; the server computes every figure and writes every sentence. An optional model planner is **disabled** and has **never been run against a live model**. [How it works](docs/ai-payroll-review.md).
- **Date reading is limited.** A date such as `14 January` is answered from that day's saved records. The review recognises some relative expressions, such as ‘yesterday’, and asks for a specific date. In v0.2.0, phrases such as ‘last week’ can return monthly figures. Changed since v0.2.0 and not yet released: questions about a week, weekend or several days, such as ‘last week’, ‘last weekend’, ‘the last few days’, ‘week 3’, ‘minggu lepas’ and ‘minggu sudah’, get no figures, only a request for a work date that shows the employee already being discussed; ‘And last week?’ works as a follow-up. Also not yet released: ‘on the weekend’, ‘hujung minggu’, ‘recently’, ‘lately’ and ‘the other day’ ask for a work date too, and ‘9 and 10 February’ or ‘9 dan 10 Februari’ asks which date to check. Also not yet released: several dates with a comparison, such as revision 2 with 1, offer the comparison and each date, and the named revisions are kept. Also not yet released: a question about the weekend overtime rate is answered that overtime is supported only on normal working days, Monday to Friday, so there is no weekend rate; no figures are shown (the previously merged behaviour showed month figures). Wording outside these rules can still return monthly figures.
- **The calculator** reuses the payroll engine for the supported 2026 profile only. [Who sees what, and limits](docs/payroll-calculator.md).

The figures above come from the test fixture, not from the demo database; the [demo walkthrough](docs/demo-walkthrough.md#6-try-the-payroll-calculator) gives the demo database's own figures. The captures are cropped and are from the local application, not AWS.

## Screenshots
<p align="center"><a href="docs/screenshots/full/employee-explain-my-pay-desktop-light-full.png"><img src="docs/screenshots/employee-explain-my-pay-desktop-light.png" alt="Explain my pay, desktop, light: net pay RM 3430.35 with a +RM 85.30 change from the previous month, then the first explanation card." width="900"></a><br><sub><b>Employee:</b> Explain my pay leads with net pay and the change from last month, then headed cards written from saved figures.</sub></p>

<table>
<tr>
<td width="50%" valign="top"><a href="docs/screenshots/full/officer-payroll-run-desktop-light-full.png"><img src="docs/screenshots/officer-payroll-run-desktop-light.png" alt="Payroll Officer view of the Paid 2026-02 run with net pay RM 22,096.15 and the compliance notice."></a><br><sub><b>Payroll Officer:</b> a Paid run with its status, revision and net pay, under the standing compliance notice.</sub></td>
<td width="50%" valign="top"><a href="docs/screenshots/full/admin-company-comparison-desktop-dark-full.png"><img src="docs/screenshots/admin-company-comparison-desktop-dark.png" alt="Admin company payroll comparison in dark mode: a +RM 85.30 company net-pay change between February and January."></a><br><sub><b>Admin, dark theme:</b> the February-versus-January company comparison.</sub></td>
</tr>
<tr>
<td width="50%" valign="top"><a href="docs/screenshots/full/admin-holidays-desktop-light-full.png"><img src="docs/screenshots/admin-holidays-desktop-light.png" alt="Admin Company holidays page for a Complete 2026 calendar year, with a note that removal and moving are locked."></a><br><sub><b>Admin:</b> holidays are list-first; a Complete year locks what it disallows and says why.</sub></td>
<td width="50%" align="center" valign="top"><a href="docs/screenshots/full/employee-payslips-mobile-dark-full.png"><img src="docs/screenshots/employee-payslips-mobile-dark.png" alt="Employee payslips on a 390 pixel wide screen in dark mode: stacked month cards with net pay and a Your payslip is being prepared status." width="250"></a><br><sub><b>Employee, phone width, dark theme:</b> stacked payslip cards.</sub></td>
</tr>
</table>

Captured from the local application on the [demo database](docs/demo-walkthrough.md) (synthetic names and figures only; the red banner is the demo business-date clock). Click a capture for the full-page version; more full-page evidence is in [docs/screenshots/full/](docs/screenshots/full/). None was taken on AWS.

## Engineering decisions worth inspecting
- **Immutable, checksummed payroll revisions.** Each calculation is a new revision; approval binds the exact revision the Admin reviewed; recalculation clears both declarations; Submitted, Approved and Paid months lock the leave, overtime, calendar and employee changes that feed them. Tests: `PayrollRunIT`, `PayrollLifecycleIT`, `PayrollConcurrencyIT`.
- **Payroll review uses saved evidence.** The server checks the requested months, revisions and employees. Pay figures come from saved revisions. The current account role identifies the Payroll Officer. The review asks for clarification when it detects ambiguity, but it can misread unusual wording. The optional model planner is disabled by default; if enabled, it receives only approved codes and a yes/no context flag. Tests: `PayrollReview*IT`, `PayrollReviewPlanningTest`.
- **One calculation engine.** The calculator runs scenarios through the same engine as payroll runs and writes nothing. Tests: `CalculatorApiIT`, `CalculatorCompareTest`.
- **Separation of duties, enforced twice.** The Officer submits and the Admin approves and records payment; roles are checked in URL rules and method security and re-read from the database on every request. Tests: `AccessControlIT`, `SingleAdminOfficerIT`.
- **Explanations that cannot invent causes.** The server writes each point from the saved payslip, re-checks the arithmetic before stating it, labels money, days and minutes separately, and never states why an amount changed. An optional model may only order existing points and is sent no amounts. Tests: `Explanation*IT`, `PayslipInsights.test.tsx`; design in [docs/bedrock-explanations.md](docs/bedrock-explanations.md).
- **Statutory data with provenance.** EPF, SOCSO, EIS and PCB tables are versioned CSV resources whose SHA-256 is verified at startup against recorded source metadata; history rows never change. See [docs/statutory-data.md](docs/statutory-data.md).
- **Least privilege in the database.** The app runs as a role that cannot migrate, alter the schema or change audit rows. Tests: `RuntimeRoleIT`.
- **Hosted sessions with an inactivity and an absolute limit.** 30 minutes idle or 8 hours after sign-in, enforced by the server; background polling never extends them; a late update cannot revive an expired or revoked session.
- **One accessible design system** for all three roles in light and dark themes: responsive tables with visible scroll cues, dialogs and menus that trap or restore focus, and an automated audit of 204 page captures with no page-wide overflow and no enabled text below WCAG AA contrast (run for v0.1.0, before the calculator and review pages; not a screen-reader test).

```mermaid
flowchart LR
    D["Draft<br/>Officer prepares and calculates<br/>(new immutable revision each time)"] -->|"both declarations, Officer submits"| S[Submitted]
    S -->|"Admin approves the reviewed revision"| A[Approved]
    A -->|"Admin records the external payment"| P[Paid]
    S -.->|"Admin sends back"| D
    A -.->|"Admin reopens"| D
    D & S & A -.->|"payment window missed"| B["Blocked<br/>(BLOCKED_UNSUPPORTED)"]
```
The payroll run lifecycle. Component and explanation-flow diagrams are in [docs/architecture.md](docs/architecture.md#diagrams).

## Quick start
Needs Java 21, Node 24 and Docker. No AWS account or cloud credential is needed; the default setup calls no AWS service.
```bash
cp .env.example .env        # then fill POSTGRES_PASSWORD, APP_DB_PASSWORD and APP_AUTH_LOCAL_JWT_SECRET with random 48-hex-character values (openssl rand -hex 24)
docker compose up -d        # PostgreSQL 16 on 127.0.0.1
# provision the restricted runtime role, then apply migrations: steps 3 and 4 of docs/getting-started.md
# start the backend with APP_SEED_ENABLED=true (and APP_SEED_PAYROLL_FIXTURES=true): step 5
cd frontend && npm ci && npm run dev      # http://localhost:5173
```
The full bash and Windows PowerShell commands are in [docs/getting-started.md](docs/getting-started.md); the synthetic accounts are written to `.local/seed-credentials.txt` (git-ignored, never printed). For **two Paid payroll months, an explanation and a comparison** from a fresh clone, follow the validated [demo walkthrough](docs/demo-walkthrough.md) (it uses its own `hrpayroll_demo` database, and its business-clock method works only until 2027-03-05, a 400-day limit explained there).

## Verification
[![CI](https://github.com/Hollowpath/payroll-insight/actions/workflows/ci.yml/badge.svg)](https://github.com/Hollowpath/payroll-insight/actions/workflows/ci.yml)
[![Dependency checks](https://github.com/Hollowpath/payroll-insight/actions/workflows/dependency-checks.yml/badge.svg)](https://github.com/Hollowpath/payroll-insight/actions/workflows/dependency-checks.yml)
[![Documentation links](https://github.com/Hollowpath/payroll-insight/actions/workflows/docs-links.yml/badge.svg)](https://github.com/Hollowpath/payroll-insight/actions/workflows/docs-links.yml)
[![Operational scripts (offline)](https://github.com/Hollowpath/payroll-insight/actions/workflows/ops-offline.yml/badge.svg)](https://github.com/Hollowpath/payroll-insight/actions/workflows/ops-offline.yml)
[![Workflow lint and security](https://github.com/Hollowpath/payroll-insight/actions/workflows/workflow-lint.yml/badge.svg)](https://github.com/Hollowpath/payroll-insight/actions/workflows/workflow-lint.yml)
[![CodeQL](https://github.com/Hollowpath/payroll-insight/actions/workflows/github-code-scanning/codeql/badge.svg)](https://github.com/Hollowpath/payroll-insight/actions/workflows/github-code-scanning/codeql)

| Evidence | What it covers | What it does not |
|---|---|---|
| **Local, 2026-12-21** | Backend `verify` at `704e870`: 1,003 tests run, 3 skipped (opt-in demo tools), 0 failures, 0 errors; frontend 28 files, 320 tests; at `3abf439` `npm audit` 0 vulnerabilities and lint, typecheck, tests and build passing; offline operational checks 957 passing across 16 suites | Not CI, not AWS, no screen reader, no load testing |
| **GitHub CI, release `b48ed04`** | CI, Documentation links, Workflow lint and security, Operational scripts (offline) and CodeQL all succeeded on `main` at `b48ed04`, the commit tagged as the [v0.1.0 release](https://github.com/Hollowpath/payroll-insight/releases/tag/v0.1.0) (Dependency checks last ran on `fa37c51`, also success; read 2026-12-21). **CodeQL: 0 open alerts** (5 fixed, 2 dismissed as false positives) and **Dependabot: 0 open alerts**: [docs/repository-security.md](docs/repository-security.md) | The `main` ruleset requires a pull request and four CI checks (no approvals); its enforcement is unexercised. CI is not AWS and not compliance assurance |
| **Local and GitHub CI, calculator and review, 2026-12-30** | At `2775010`: backend `verify` 1,070 tests run, 3 skipped (opt-in tools), 0 failures, 0 errors; frontend 354 tests, lint, typecheck and build passing. All 11 checks passed on [pull request #75](https://github.com/Hollowpath/payroll-insight/pull/75), and CI passed again on the merge commit `1e90ca4` | No live model, not AWS, no screen reader; the review page was not checked in the desktop dark theme |
| **Temporary AWS rehearsal, 2026-12-20, revision `963c5d0`** | All three roles on a temporary, synthetic-data deployment: account lifecycle, leave, overtime, substitute days, January and February payroll with a comparison, a payslip PDF and CSV, and an AI-assisted explanation (Bedrock configured for Mantle in London; AI-assisted output observed in the browser; the provider invocation itself not independently verified). Torn down, 30 PASS; the 2026-12-21 recheck of leftover resources again gave **30 PASS, 0 FAIL** (a stale tagging-index entry for the deleted Cognito user pool was corroborated absent by a direct lookup and an ID-filtered listing; owner-reported). [Record](docs/deployment-verification-2026-12-20.md) | Cost Explorer for 20-21 Dec showed about USD 0.21 of account-wide usage, fully credit-offset, USD 0.00 net (not attributable to this rehearsal alone; not an invoice reconciliation); backup restore, load; **later application changes** (session limits, redesign, richer explanations, the calculator, payroll review and other fixes) were verified locally and by CI only and have not run on AWS or against real Cognito |

No standing AWS deployment exists. Evidence detail: [docs/aws-and-ai-evidence.md](docs/aws-and-ai-evidence.md), [docs/testing.md](docs/testing.md), [release notes v0.1.0](docs/release-notes/v0.1.0.md), published as the [v0.1.0 release](https://github.com/Hollowpath/payroll-insight/releases/tag/v0.1.0).

## Tech stack
[![Java 21](https://img.shields.io/badge/Java-21-orange.svg)](backend/pom.xml)
[![Spring Boot 4](https://img.shields.io/badge/Spring%20Boot-4-6db33f.svg)](backend/pom.xml)
[![React 19 + TypeScript](https://img.shields.io/badge/React%2019-TypeScript-3178c6.svg)](frontend/package.json)
[![PostgreSQL 16](https://img.shields.io/badge/PostgreSQL-16-336791.svg)](docker-compose.yml)
[![Synthetic data only](https://img.shields.io/badge/data-synthetic%20only-lightgrey.svg)](#scope-and-limits)

Java 21 and Spring Boot 4 (REST, Spring Security, Flyway), PostgreSQL 16, React 19 with TypeScript, Vite and Tailwind CSS 4, Vitest and Testcontainers, Docker Compose, PDFBox for payslips. Optional and off by default: Amazon Cognito sign-in, Amazon Bedrock and SQS for explanations. Structure: [docs/architecture.md](docs/architecture.md).

## Scope and limits
- **Synthetic data only**, local only, one supported 2026 profile; unsupported employees and cases block payroll instead of being estimated.
- **No payment is made and no bank file is produced**; the Admin records that an external payment happened.
- **Statutory tables are not authority-reviewed**; the payslip glossary `PSG-2026-01` is the owner's self-review of AI-assisted wording, not an independent translation.
- **No standing deployment, MFA or login throttling.** Local authentication is development-only. The document worker is off by default, and payslip fonts cover Latin, Greek and Cyrillic only.
- **The payroll review is rule-based and can misread unusual wording**, including relative dates; its optional model planner is unverified against any live model.
- **Verification is partial:** no screen-reader testing, backup restore or load testing.

Full list: [docs/payroll-scope.md](docs/payroll-scope.md) and [docs/engineering-readiness.md](docs/engineering-readiness.md).

## Documentation
Start at the [documentation index](docs/README.md): current guides, engineering evidence, operations and historical design records. Contributing: [CONTRIBUTING.md](CONTRIBUTING.md). Report vulnerabilities privately: [SECURITY.md](SECURITY.md). Licensed under the [MIT License](LICENSE).
