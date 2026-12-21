# AWS and AI evidence

What has, and has not, been observed on AWS and with a live AI model. Every item is an owner-run manual observation or a recorded rehearsal, not an automated test, and none came from a standing deployment (there is none). The default local setup calls no AWS service.

- **Three guided sample explanations** are built. They are read-only, use fixed wording from saved payroll results, never infer causes, and show
  "Sample explanation — no AI model called.": **Explain my pay** (one Paid payslip), **Why did my net pay change?** (two of the caller's own
  Paid months) and **What changed in this month's company payroll?** (Admin and Payroll Officer only).
- **Optional Amazon Bedrock adapter (off by default)** for "Explain my pay" only, run as an asynchronous PostgreSQL-backed job: a POST queues it,
  a worker (separately switched on) calls the provider once, and the page polls a read-only GET. A model may only choose which approved statements and saved
  figures to show; the server validates the choice and renders every amount and link, and any failure gives the saved breakdown. Delivery is
  PostgreSQL polling by default, or optionally SQS (off by default). Owner-observed live results: Nova Micro failed in Sydney (2026-12-05, HTTP 429) and
  London (2026-12-06, HTTP 403); **Bedrock Mantle (`openai.gpt-oss-20b`, London) succeeded** in API smoke tests of the synchronous path and the
  asynchronous flow (2026-12-09), and **London SQS delivery with Mantle passed** an API-level smoke test (2026-12-10). A saved SQS/Mantle result was
  also viewed in the local browser (2026-12-10). These are single manual observations, not automated tests. On 2026-12-20 an employee's AI-assisted explanation of February pay was requested and displayed in the browser of the temporary AWS rehearsal with the correct figures (the backend job diagnostics and the attempt-budget record were not checked; see the [record](deployment-verification-2026-12-20.md)). **Still unverified: Nova Micro output,
  polling of the asynchronous flow as a separate step, the backend diagnostics and budget for the rehearsal attempt, and billing (unconfirmed for every live attempt).** Runbook: [docs/bedrock-explanations.md](bedrock-explanations.md).
  Provider attempts are capped by a **shared limit of 10 per UTC day** (configurable), counted in PostgreSQL and reserved in the same transaction as the
  attempt marker, so the polling and SQS workers draw from one budget. When it is used up, the record is saved as the breakdown with a "daily limit reached" label,
  no provider is called and nothing is retried. This is verified by automated tests only; no live use of the cap has been observed, and it bounds attempts, not billing.
- **Historical hosted smoke test (separate from the above):** an owner-run temporary AWS demo with synthetic data reached Cognito Admin sign-in over verified
  HTTPS, and the owner verified teardown afterwards (reported by the owner; [section 17 of the hosted demo runbook](hosted-demo-runbook.md#17-fifth-live-run-admin-sign-in-and-https-reached-two-host-fixes-made-permanent-no-identifiers)). Its date is unspecified, and it was not a
  standing deployment. **Sign-out and billing remain unconfirmed.** Nothing else was verified on AWS in that run (the 2026-12-20 rehearsal below covers the current app).
- **Temporary AWS rehearsal of the current app (2026-12-20, commit `963c5d0`): recorded.** An owner-run temporary deployment with synthetic data was exercised by all three roles
  (sign-in, the account lifecycle, leave, overtime and substitute days, January and February payroll with a comparison, a payslip PDF and summary CSV checked by an independent reviewer,
  and an AI-assisted explanation: Bedrock was configured for Mantle in London, and AI-assisted output was observed in the browser, but the provider invocation itself was not independently verified), then torn down with `95-verify-gone.sh` reporting 30 PASS. Recovered problems, open findings and the visual QA are in
  [docs/deployment-verification-2026-12-20.md](deployment-verification-2026-12-20.md). **Still pending: billing verification and the 24-hour AWS recheck. Not tested: backup restore,
  an outside-the-allowed-address connection, production-scale load, and the Bedrock backend diagnostics and budget records.** This is one manual run, not an automated test result.
- **Tested on AWS versus verified locally since.** Revision `963c5d0` was the one used for the full AWS rehearsal of 2026-12-20; earlier, narrower AWS checks are described above and in the linked records. The later application changes, now merged into `main` but not deployed, were verified **locally only**, by automated tests and local browser checks, and none has run on AWS or against real Cognito: the 30-minute idle and 8-hour session limits with their warnings, the substitute-day form keeping its dates and messages, the employee audit history refreshing after every change, the Administrator-reset wording that mentions a second code (Cognito's behaviour is unchanged and still unverified), the richer deterministic payslip explanations and the visual redesign. Hosted-mode screens were checked against a local fixture of sign-in mode and session timing, not a real Cognito session. Dependencies were also updated locally (`npm audit`: 0 vulnerabilities, 2026-12-21).

**Earlier milestones (historical).** The payroll workflow (pull request #7) and the Maven wrapper line-ending fix (pull request #8) were merged on 2026-11-16, with GitHub CI passing at the time on 645 backend and 167 frontend tests; current figures are in [Tests and checks](testing.md). Those numbers are history, not the current state.

