# Payroll scope and limits

## Scope and limits
A local, synthetic-data-only HR and payroll application: sign-in with role-based access, employee records with audit, a company
holiday calendar, annual and unpaid leave, normal-day overtime, and an end-to-end **monthly payroll workflow for the year 2026 for
a supported employee profile**: statutory calculations from versioned rules, immutable calculation revisions, readiness checks,
declarations, submit, approve, wage-register records, recorded external payment, in-app notifications, and bilingual (Bahasa
Malaysia / English) employee payslip PDFs. The Flyway migrations in `backend/src/main/resources/db/migration` are the implemented schema (V1 to V14 are the payroll and glossary baseline; later ones add hosted authentication).

**This is a demonstration, not certified payroll software, and it is not legal, employment-law or statutory-compliance
assurance. It must not hold real data.** The limits that matter most:
- **Synthetic data only**, local only, no real employees or employers.
- **Supported 2026 profiles only**: unsupported employees and cases block payroll instead of being estimated.
- **No payment is made and no bank file is produced**: the Admin records that an external payment happened.
- The bilingual payslip glossary `PSG-2026-01` is the **project owner's self-review** of AI-assisted wording, not an independent
  translation or a legal certification.
- The **document worker is off by default** (`HRPAYROLL_DOCUMENTS_WORKER_ENABLED=true` starts it); until it runs, a Paid month shows
  "being prepared".
- The bundled payslip fonts (Noto Sans) cover **Latin, Greek and Cyrillic only**; a name in another script stays pending, never
  substituted.
- Local authentication is development-only. A hosted (Cognito, cookie-session) mode now starts through the normal path (`docs/hosted-runbook.md`) and was exercised in two temporary AWS runs: an earlier smoke test (Admin sign-in only) and the 2026-12-20 rehearsal, where the Administrator, Payroll Officer and Employee signed in and the account lifecycle (invitations, suspension, email change, reset, revocation) was used ([record](deployment-verification-2026-12-20.md)). It is **not deployed as a standing service**; **no MFA or login throttling**. Hosted sessions end after 30 minutes idle or 8 hours, whichever comes first (the AWS rehearsal ran the earlier fixed 15-minute session; see [AWS and AI status](aws-and-ai-evidence.md)).
- **No standing AWS deployment exists.** Live AI output was observed through owner-run API smoke tests (Bedrock Mantle, plus London SQS delivery) and, on 2026-12-20, in the browser of a temporary AWS rehearsal, never in a standing deployment. See [AWS and AI status](aws-and-ai-evidence.md). A local-only container stack exists ([docs/containers.md](containers.md)); it is not a deployment.
- **Verification is partial.** Accessibility has only automated checks in one browser (no screen reader); a matched database and volume snapshot pair was created in the 2026-12-20 rehearsal but **restore was not tested**; **no load or production-scale testing** has been done.

See [docs/engineering-readiness.md](engineering-readiness.md) for scope, evidence, gaps and deferred controls, and
[docs/architecture.md](architecture.md) for what is built.


## What the payroll workflow implements
Payroll for the single year 2026 is implemented for a **supported profile only**: the screens are Payroll, Company payroll,
Substitute days, Payslips and the notification bell. Start the backend with `APP_SEED_PAYROLL_FIXTURES=true` (alongside
`APP_SEED_ENABLED=true`) to seed the synthetic payroll fixtures; they are insert-if-missing, audited, never change an existing row
and are reported in the startup log. Walk-throughs for each role: [docs/browser-flows.md](browser-flows.md).

**What is built:** versioned statutory rules (EPF, SOCSO, EIS, SKBBK and PCB tables as classpath resources with recorded checks);
pure calculators and a source reader; Draft runs with immutable, checksummed calculation revisions and a comparison between
revisions; readiness checks that name the employees a check is about; the Officer's and Admin's audited declarations; submit
(opening at 18:00 Asia/Kuala_Lumpur on the final scheduled working day), send back, approve (the exact reviewed revision, creating a
wage-register record), reopen, and record the **external** payment; payroll month locks that refuse leave, overtime, calendar and
employee changes in a Submitted, Approved or Paid month; idempotent lifecycle calls; in-app notifications; and employee payslips
generated as PDFs by a durable document worker.

**What is deliberately not supplied, and what that means**
- **The 2026 demo calendar is the owner-approved synthetic set, not an assurance.** The fixtures seed twelve Draft holidays (five
  mandatory, six selected and the 20 March additional day; 2 June is derived by the rules). The seeder never declares the notice or
  completes the year: the Admin confirms the notice and completes it through the normal flow. It does not claim the calendar meets
  the Employment Act for any real employer; the Selangor State holiday list and other unresolved evidence details are retained in
  unpublished local research notes, which public readers cannot inspect.
- **Payslip PDFs.** The bilingual glossary `PSG-2026-01` is released by the forward-only migration V14 (reviewer
  `PROJECT_OWNER_SELF_REVIEW`, review time 2026-11-16 22:25:44 Asia/Kuala_Lumpur). **That is the project owner's self-review of
  AI-assisted wording, not an independent translation, legal certification or assurance of statutory compliance.** The PDF fonts are
  bundled: Noto Sans Regular and Bold 2.015 under the SIL Open Font License 1.1 (see
  [docs/third-party-notices.md](third-party-notices.md)), embedded in each PDF. Every money value prints as `RM <amount>`. The
  document worker is off by default, so until it runs a Paid month shows "being prepared". The renderer fails closed on a character
  the fonts lack (for example Chinese, Arabic or Thai names): the document stays pending and nothing is substituted or dropped.
  V14 was applied to the separate demo database; it reaches the ordinary owner database only when the owner runs
  the owner-only `scripts\migrate.ps1` (private, unpublished; a fresh clone migrates with Run locally step 4).
- A payslip appears only after the **external** payment is recorded; this application does not execute payments or produce bank
  files, and it is **not a guarantee of statutory compliance** (the statutory tables are taken from retained sources with recorded
  checks and have not been reviewed by an authority).
- Employees B and C stay deliberately incomplete or unsupported and block payroll for the months they join.

