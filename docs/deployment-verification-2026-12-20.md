# Deployment verification, 2026-12-20

A dated record of one temporary AWS rehearsal of Payroll Insight commit `963c5d0a338a29c0780b12f0abfd494a10835002` (short form `963c5d0`) and the checks run against it. The environment was destroyed afterwards; nothing described here is running. This is evidence about that single run, not a claim about production readiness, availability, cost or security. See [engineering-readiness.md](engineering-readiness.md).

**How to read the evidence.** Each statement comes from one of three sources, named where it matters: the **owner's** live observation, **Codex's** independent AI-assisted review of the same day, or the **run's own script output** (host stages, payslip verification, `95-verify-gone.sh`). **Codex is an AI coding assistant, and the visual QA findings were produced by an AI assistant (Claude) driving a browser: neither is an independent human audit, and the owner's observations are a single operator's.** Nothing here was measured by an automated browser test of the payroll flows. All people, employers, salaries and payments are synthetic rehearsal data. No account identifier, resource identifier, host name, address, email address or credential is recorded in this document.

> **Later fixes.** Rows 2, 3, 4, 6 (wording only) and 7 of the table below, and the explanation finding, were addressed afterwards, integrated locally and verified **locally only**; this record is unchanged evidence about `963c5d0`. See the README section on AWS and AI status.

## Scope

- **Source:** commit `963c5d0` on the integration branch (the account-lifecycle and Cognito resend work merged on top of the hosted-demo scripts). 
- **Regions (two):** the host, database and Cognito user pool ran in **Singapore** (`ap-southeast-1`). Bedrock was **configured for London** (`eu-west-2`) with the Mantle model `openai.gpt-oss-20b`. The infrastructure is therefore not a single-region deployment. That the provider invocation itself reached London was **not independently verified** (backend diagnostics were not checked; see Bedrock).
- **Method:** the hosted-demo launch in [hosted-demo-runbook.md](hosted-demo-runbook.md): launch, Cognito pool, certificate, host stages, accounts, backup pair, teardown, then `95-verify-gone.sh`. The owner ran every AWS-touching step.
- **Shape of the deployment:** one small EC2 host (Docker Compose: backend, frontend, TLS proxy), one private RDS PostgreSQL instance (engine 16.16), a separate data volume for generated payslip files, one Cognito user pool with invitations on and a real-address Administrator, the documents worker on, and AI-assisted explanations on through Bedrock Mantle.
- **Conditions:** HTTPS only, reachable from the owner's single `/32` address, a locally issued certificate authority trusted on the owner's machine, synthetic data, and a teardown deadline about four hours after launch. A **rehearsal business clock** was aimed at 30 January 2026 before first boot and later at 27 February 2026, so that January and February payroll could be run inside one session. The backend refuses to start with the clock if its run marker is missing, belongs to another run or has expired.

## Result at a glance

| | Count | Detail |
|---|---|---|
| Checked and passed | infrastructure, sign-in, payroll workflow, documents, account lifecycle, backup creation, teardown | sections below |
| Recovered failures and findings | seven items | "Recovered problems and findings" |
| Not tested | restore, outside-CIDR access, scale, negative cases, most accessibility | "What this does not show" |
| Checked and passed (follow-up) | the AWS recheck on 2026-12-21: 30 PASS, 0 FAIL; the tagging-index warning corroborated as stale | "Follow-up recheck" |
| Reviewed (account-wide) | Cost Explorer for 2026-12-20 to 2026-12-21: net USD 0.00 after credits; not an isolated rehearsal cost | "Billing review" |
| Pending | the final invoice, which AWS billing updates may still change | "Pending" |

## Infrastructure observed (run output)

From the host-stage output of this run (every line below was a PASS):

- Docker and the compose plugin ready; the three images loaded; free disk above the requirement; the instance role's credentials worked.
- Stack up and healthy (backend, frontend, proxy). HTTPS answered 200 from the host with the certificate and host name **verified** (never `-k`). **Nothing listened on port 80.** The proxy configuration was mode 644 and the TLS private key mode 640.
- The database endpoint resolved to a **private** address. A master login over `verify-full` by host name succeeded over TLS 1.3. RDS **refused plaintext**, `verify-full` against the private IP (host name mismatch) and `verify-full` with a wrong CA.
- Flyway applied: 26 history rows, all successful, highest version V26. The runtime and maintenance roles could log in over `verify-full`; neither had superuser, create-role, create-database, replication or bypass-RLS. The runtime role could read the rehearsal marker and could not write it.
- The operator `provision-admin` command created the Administrator on first run and reported no change on the repeat.
- **Password hygiene:** statement logging was off before any password was sent; the statistics view held no migration, runtime, maintenance or master password; container output contained none of them. The **temporary provisioning secrets were removed** from the host. The host **retained `stack.env` and `cleanup.env`**, both mode 600, and the run output reported that they hold no migration password variable. The retained files are restricted, not secret-free, and were not read for this record.
- The generated-payslip volume was mounted with the application's owner.
- Memory was tight on the small host (about 1.1 GiB available after start, the backend using about 330 MiB). It was enough for this run; it is a margin to watch, not a sizing recommendation.

The scoped Windows curl workaround in "Recovered problems" was needed for the 13-check smoke test (below), which passed.

## Authentication and account lifecycle (owner)

- The Administrator, Payroll Officer and Employee **all signed in** through Cognito managed login.
- The lifecycle was exercised in the application and worked: invitations, resend, first password setup, suspension, reinstatement, verified login-email change, rejection of a duplicate email, password reset, cancellation of a pending invitation, a replacement invitation and permanent revocation.
- **Denials worked:** credentials from a cancelled invitation were rejected; suspended and revoked accounts were refused at sign-in.
- Recovered: one first-password challenge failed once with an **invalid challenge transition**; retrying with the same invitation succeeded. Not diagnosed further.
- Finding: an Administrator-triggered password reset worked, but Cognito's managed "forgot password" flow then generated **a second code**, which confused the user.

The Cognito behaviours behind these (resend by the account's own address, the duplicate-address lookup, step-up verification) were separately checked against throwaway pools by the harness in `ops/hosted-demo`, recorded in [hosted-account-lifecycle-contract.md](hosted-account-lifecycle-contract.md) sections 7 to 9. That harness was not re-run in this rehearsal.

## Payroll and HR workflows (owner)

- The 2026 Selangor holiday calendar was completed and **12 days of annual leave** were assigned to both employees.
- A **four-calendar-day** annual leave request spanning two public holidays was counted as **two leave days**.
- The Payroll Officer **approved** the leave request and **90 minutes of overtime**.
- The Administrator **scheduled both substitute days** (after the recovered attempt below).
- **January and February payroll** each completed calculation, submission, approval and recording of payment, with two employees, **zero blocked results** and every readiness check met.

| | January (revision 1) | February (revision 1) | Change |
|---|---|---|---|
| Total net pay (company) | RM 6,610.37 | RM 6,948.80 | +RM 338.43 |
| Employee A net pay | RM 3,128.02 | RM 3,430.10 | +RM 302.08 |
| Employee A monthly basic salary | RM 3,500 | RM 3,900 | +RM 400 |

Both comparison screens showed the differences correctly. All figures and recorded payments are synthetic.

## Documents (Codex, and run output)

- Codex (an AI coding assistant) opened the **January summary CSV** and Employee A's **January payslip PDF**. Their figures matched the saved payroll results (including Employee A's January net pay of RM 3,128.02).
- The hosted payslip verification script reported **4 READY rows, 4 verified files, 0 missing files, 0 size mismatches, 0 checksum mismatches, 0 malformed rows and 0 orphan files**, so every READY payslip row had a file with the stored size and SHA-256.

## Bedrock (owner)

- **Observed in the browser (owner):** Employee A requested an **AI-assisted explanation** of February pay and the displayed result carried the correct figures: gross RM 3,900.00, deductions RM 469.90, net RM 3,430.10. Earlier live Bedrock output in this project was seen through API smoke tests or as a saved result, so this is the first recorded browser request of a live explanation on AWS.
- **Finding:** the owner judged the explanation **insufficiently informative**. The figures were right; the wording gave little help to a reader.
- **Not independently checked (neither the owner nor Codex looked):** the backend job record and diagnostics for this attempt (its status, whether it was delivered by polling or SQS, any fallback label, any error code) and the daily attempt-budget record. So the displayed result is **observed**; that the job ran through the provider and was counted against the 10-per-day budget is **not verified**. Whether the browser polling steps of the asynchronous flow were exercised is not separated from the displayed result. Bedrock billing is not separately known: the billing review below is account-wide and was not broken down by service here.

## Visual QA

A separate Playwright review of the live site covered the three roles in isolated browser contexts at desktop, tablet and mobile widths in light and dark themes. It read data only and submitted no forms. Its report and about 190 screenshots are kept outside this repository (they show rehearsal data and the host name); this section summarises it.

- **13 findings:** 1 High, 5 Medium, 1 Low-Medium, 6 Low.
  - High: the Administrator's substitute-days table breaks on mobile (sideways scroll, text wrapping a few characters at a time).
  - Medium: disabled buttons look like wireframe placeholders and give no reason; unbalanced content width; a bulky mobile and tablet header where the notification panel and menu can stack; table headers falling to about 10 px on mobile; the Holidays page placing four admin forms far above the list.
  - Low-Medium and Low: flat visual hierarchy from uniformly heavy borders, small touch targets, no selected state on the Approvals filter, inconsistent field widths, sparse sign-in screens, a bare "not available for your role" banner, and one item to verify (a narrow strip beside the header, possibly a capture artefact).
- **Worked well:** dark mode complete and consistent, keyboard focus clearly visible, and automated checks found no text-contrast failures, unlabelled controls, console errors or failed requests.
- **Codex's additional visual findings** (from a Codex review of representative screenshots, beyond the 13 above; the raw screenshots stay private):
  - **Inconsistent payroll page styling.**
  - **Weak information hierarchy.**
  - **Inconsistent branding.**
  - **Mobile table wrapping** (related to the High finding on the substitute-days table).
  These are the reviewer's observations from screenshots, recorded here by name only; their detail is in the private screenshots and review notes, and none was fixed or re-measured in this rehearsal.
- **Limits:** the first capture labelled light and dark the wrong way round and was corrected and spot-checked; email addresses were masked before capture, so those cells' widths are approximate; validation, success and confirmation states were not exercised; accessibility coverage is automated checks and Chrome only, no screen reader; the data set is too small to judge long lists; one mobile run left the notification panel open after Escape and was not isolated.

## Recovered problems and findings

| # | What happened | Outcome |
|---|---|---|
| 1 | Git Bash curl (Schannel) could not establish certificate revocation status for the demo certificate. | A **scoped** `--ssl-revoke-best-effort` allowed all **13 smoke checks to pass with TLS verification still enabled**. Not a general workaround; no `-k`. |
| 2 | An invalid substitute-day scheduling attempt **cleared both date inputs** with no useful visible message. | Valid dates were then scheduled. **Open finding:** the form needs a clear validation message. |
| 3 | The fixed **15-minute application session** repeatedly interrupted active use. | Work continued after signing in again. **Fixed in the application after this rehearsal** (30-minute inactivity expiry, 8-hour absolute limit, warnings before both; not yet re-verified on AWS). |
| 4 | Employee **audit history did not refresh immediately** after some declaration changes. | **Open finding**, cause not investigated. |
| 5 | First-password challenge failed once (invalid challenge transition). | Retry with the same invitation worked. Cause not diagnosed. |
| 6 | Managed password reset produced a second code after an Administrator-triggered reset. | Worked, but confusing. **Open finding.** Follow-up (wording only, no Cognito change, not live-verified): the Admin's confirmation and the sign-in help now say a second code may arrive and to use the newest email. Whether the first code still works, and whether the flow should change, needs a live check on a throwaway pool. |
| 7 | Visual QA findings (13, plus Codex's four additional areas). | Reported; **no fixes were made in this rehearsal**. |

## Backup

- The backend was **quiesced** (stopped, filesystem synced, so there was no writer to the database or the payslip volume) and a **matched RDS and EBS snapshot pair** completed successfully.
- The backend was then restarted, and the visual QA that followed showed the application **available again**.
- **Restore was not tested.** Only the creation of the pair is evidence here; that a snapshot restores into a working application is untested.

## Teardown

- The owner completed AWS teardown **before the deadline**.
- `95-verify-gone.sh` reported **30 PASS** checks and confirmed that **no run resources remained, by ID and by name**.
- A **tagging API warning** remained at teardown; it was read as the tagging index lagging behind deletion, and the individual resource checks all passed. That reading was corroborated by the follow-up recheck below.
- **Both backup snapshots were deleted.**
- **Codex checked** (AI-assisted review of the owner's machine) that the local private directory, the master password file, the certificate-authority directory, the trusted certificate and the hosts-file mapping were removed from the owner's machine.
- The Cognito-only verification pools of earlier days (see the contract page) are separate runs with their own teardown and are not covered here.

## Follow-up recheck (2026-12-21)

The owner repeated the read-only sweep (`95-verify-gone.sh`) on **2026-12-21 at about 20:26 MYT**, the day after the rehearsal. The result was recorded as reported by the owner; I did not see the run output, and the document does not claim that exactly 24 hours had passed since teardown.

| Item | Result |
|---|---|
| `95-verify-gone.sh` | **30 PASS, 0 FAIL** |
| Tagging-index warning | **Still shown**, and it still **listed the deleted Cognito user pool**. This is the same kind of warning as at teardown, now with the pool named (the identifier is not published here). |
| Direct lookup of that user pool | **Not found**: the pool no longer exists |
| An additional `list-user-pools` query, filtered by the deleted pool's ID | **Empty array**: that specific pool is absent. The query was not an unfiltered listing, so it says nothing about other pools in the region. |

**What this shows.** The pool named by the warning is gone. Two independent reads agree: the direct lookup returned not found and the ID-filtered `list-user-pools` query returned an empty array. The tagging index is an eventually consistent, derived view, and it was still showing a resource that had been deleted the day before. The warning is therefore treated as a stale index entry and not as a leftover resource.

**What this does not show.**
- It does not show that the index has cleared; the stale entry was still listed at the time of the recheck. Whether it later disappears has not been observed.
- The two corroborating checks cover only the Cognito pool the warning named. They do not show that the region contains no user pools at all. Other resource types rely on the 30 individual checks, which passed.
- It is not a billing check (see the billing review below).

## Billing review (2026-12-21)

The owner reviewed **AWS Cost Explorer** on **2026-12-21** for the dates **2026-12-20 to 2026-12-21**. The figures are as reported by the owner; I did not see the console.

| Item | Amount (USD) |
|---|---|
| Usage charges | 0.2117278215 |
| Credits | -0.211727828 |
| **Net cost** | **0.00** when rounded to cents (the unrounded sum is a negative fraction of a millionth of a cent) |

**How to read this.**
- These are **account-wide** figures for the selected dates. They are **not an isolated cost of the rehearsal**: anything else the account used on those dates is included, and the figures were not attributed to the rehearsal's resources, to individual services or to the Bedrock calls.
- Credits covered the usage charges for those dates, so nothing was charged to a payment method for them, as far as these figures show.
- **Billing data can still change.** AWS can post usage and adjustments after the date they apply to, so the figures are those visible on 2026-12-21, and the **final invoice remains subject to AWS billing updates**.
- Nothing here covers other dates, such as the earlier live runs listed in the runbook.

## Pending

- **The final invoice** for the period: the review above was made on 2026-12-21 and may be revised by later AWS billing updates. A later look at the month's bill would settle it; none is recorded here.
- The earlier "billing verification" item is replaced by the billing review above, with the account-wide limit stated there.

## What this does not show

- **No independent outside-CIDR connection test.** That access was limited to one address is from the configuration and the host-side checks, not from a connection attempt from another address.
- **No backup restoration test** (see Backup).
- **Partial accessibility coverage:** automated checks and one browser only.
- **No production-scale or concurrent workload,** no load or throttling test, and one small instance with two employees. Nothing here says anything about performance or availability.
- **Not exercised in the browser:** form validation and success states in the visual QA, and failed or denied actions beyond the account-lifecycle denials listed above. A negative-case sweep of the payroll flows (wrong inputs, blocked results, role boundaries) was not run.
- **Bedrock:** backend job diagnostics, the daily attempt budget and billing were not checked; only one explanation was requested.
- **One run, one operator, one address, two regions (infrastructure in Singapore, Bedrock configured for London), synthetic data.** Single manual observations by the owner, with Codex's AI-assisted look at the documents, the visual QA screenshots and the local teardown. It is not an automated test result and does not make a security, privacy or compliance claim.
