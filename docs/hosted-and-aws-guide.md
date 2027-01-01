# Hosted mode and AWS documentation guide

A map of the documents about hosted mode, Amazon Cognito, the temporary AWS demo, RDS, Bedrock explanations and the verification records, so that current instructions are not confused with historical plans or recorded rehearsal outcomes. Synthetic data only. No account identifier, resource identifier, host name, address, email address or credential is recorded in these documents.

## Status words used in these documents

| Word | Meaning |
|---|---|
| **Live** | Observed against real AWS by the owner, or in a script's own output from a live run. The source is named. |
| **Offline** | Proven only by the offline test suites, which use stand-ins for the AWS CLI, Cognito and `curl` and make no AWS call. |
| **Pending** | Not yet done or not yet seen: at this revision, **the final invoice** (the AWS recheck and an account-wide Cost Explorer review were done on 2026-12-21; AWS billing updates may still change the figures). |
| **Untested** | Never exercised, for example a backup restore, an outside-address connection test, expiry of a Cognito temporary password and load. |
| **Recorded outcome** | A dated record of what happened, kept as written, failures included. It is evidence, not an instruction. |

The current ledger of what is live, offline, pending and untested is at the top of [hosted-demo-runbook.md](hosted-demo-runbook.md).

## Which document to read

| Document | Type | Read it for |
|---|---|---|
| [hosted-demo-runbook.md](hosted-demo-runbook.md) | **Current operational instructions** with recorded run history | Launching, smoke-testing, backing up and tearing down the temporary demo; the verification ledger |
| [hosted-account-lifecycle-contract.md](hosted-account-lifecycle-contract.md) | **Design contract** (deployment side) with recorded live results | What the launch must give the application from Cognito; the RESEND and duplicate-email findings |
| [hosted-account-management.md](hosted-account-management.md) | **Design contract** (application side) | Invite, suspend, reinstate, revoke, login-email change; the answered Cognito questions |
| [hosted-employee-invitations.md](hosted-employee-invitations.md) | **Design contract** with a verification status table | Employee invitations, first sign-in, recovery and revocation |
| [hosted-runbook.md](hosted-runbook.md) | **Current operational contract** for hosted mode | Database setup order, roles, logging rules, session lifetime |
| [hosted-containers.md](hosted-containers.md) | Description of the container stack | The Compose files and the local rehearsal |
| [hosted-smoke-test.md](hosted-smoke-test.md) | Local test procedure, one recorded run | The browser smoke test against a stand-in provider |
| [hosted-cognito-spike.md](hosted-cognito-spike.md) | **Recorded outcome** of a test-only spike | The first live confidential-client run (2026-12-03) |
| [rds-rehearsal-plan.md](rds-rehearsal-plan.md) | **Historical plan** with a result log | Why the RDS rehearsal was designed this way; four live runs (section 9b) |
| [rds-rehearsal-runbook.md](rds-rehearsal-runbook.md) | Current instructions with run history | Running the RDS rehearsal scripts |
| [hosted-demo-launch-plan.md](hosted-demo-launch-plan.md) | **Historical plan**, partly superseded | The scope, cost and decisions behind the demo launch |
| [bedrock-explanations.md](bedrock-explanations.md) | Design and operations reference with dated live attempts | The optional AI explanation: contract, settings, daily cap, recorded attempts |
| [deployment-verification-2026-12-20.md](deployment-verification-2026-12-20.md) | **Recorded outcome** of one rehearsal | What was and was not verified on 2026-12-20, for commit `963c5d0` |
| [deployment-verification-2027-01-01.md](deployment-verification-2027-01-01.md) | **Recorded outcome** of one rehearsal | Revision `ffbe9fa`: the usability review, both AI features, teardown and what is still pending |
| [rehearsal-fixes-proposal.md](rehearsal-fixes-proposal.md) | Historical proposal (implemented locally) | The reasoning behind the post-rehearsal fixes |
| [../.github/CI-CHECKS.md](../.github/CI-CHECKS.md) | Maintainer reference | The CI workflows and which statuses must not be required unconditionally |

## The temporary demo, in one picture

```mermaid
flowchart LR
  V["Viewer PC<br/>hosts-file name, demo CA trusted locally<br/>one allowed address"] -->|"HTTPS 443"| P
  subgraph H["One EC2 host (Singapore), Docker Compose"]
    P["TLS proxy"] --> W["Web server"]
    P --> B["Backend, hosted profile"]
    B --- F[("Payslip file volume")]
  end
  B -->|"verify-full TLS"| R[("RDS PostgreSQL 16<br/>private subnets")]
  V -.->|"Cognito managed login pages"| C["Amazon Cognito user pool<br/>(Singapore)"]
  B -->|"OIDC code flow and admin API<br/>(instance role, one pool)"| C
  B -.->|"optional, off by default"| BR["Amazon Bedrock<br/>(configured for London)"]
```

The host, database and user pool were in Singapore; Bedrock was configured for London. Everything is created by `ops/hosted-demo/` scripts for one run and deleted by `90-teardown.sh`, and `95-verify-gone.sh` checks that nothing remains. Bedrock use and the invitation and account lifecycle are opt-in launch modes.

## How the evidence fits together

```mermaid
flowchart TD
  O["Offline suites<br/>stand-in AWS CLI, Cognito and curl"] --> L["Live runs by the owner<br/>RDS rehearsal x4, harness x3, full rehearsal 2026-12-20"]
  L --> X["Pending: final invoice (recheck and Cost Explorer review done 2026-12-21)"]
  L --> U["Untested: restore, outside-address test, temporary-password expiry, load"]
```

The offline suites are the first gate for every change; they cannot show how real AWS behaves, which is why two findings (RESEND by address, duplicate login-email requests) came only from live runs and are kept as recorded failures.

## The offline checks, and what they cover

`bash ops/hosted-demo/tests/run-all.sh` runs the hosted-demo suites (and the rehearsal create-order, readiness and `pg_stat_statements` suites it shares); `bash ops/rds-rehearsal/tests/run-all.sh` runs the RDS rehearsal suites. **Neither makes an AWS call.**

Counts below come from one GitHub Actions run: workflow "Operational scripts (offline)", pull request event, commit `7e34c01`, 2026-12-21, run id 50749185371, conclusion `success`. They are the runner's own output, not a re-run for this page. A different revision can have different counts.

| Suite | What it proves | Passed |
|---|---|---|
| inputs, certificate, payslip | Input validation, certificate checks (real `openssl` certificates), payslip file verification | 98 |
| launch and teardown | Launch order, partial failures, stage gates, backup and teardown against a stand-in `aws` | 165 |
| invitation wiring | The opt-in invitation pool, IAM statement and settings the launch writes | 61 |
| account-lifecycle wiring | Pool and client settings, the real-email Administrator bootstrap, and the documentation guards for the lifecycle contract | 42 |
| verification harness | The Cognito-only harness against a stateful fake Cognito, including the RESEND and duplicate-email safeguards and that offline runs never prompt | 116 |
| branding | Cognito branding settings against the application's own colour tokens | 32 |
| preview | The Cognito-only preview scripts and their teardown | 52 |
| local CA | The hosts-file name, name-constrained demo CA and smoke-test verification rules (1 check skipped on Linux: PowerShell) | 90 (+1 skipped) |
| provision (local PostgreSQL) | The provisioning stage against a disposable PostgreSQL 16 | 42 |
| host stages | Officer and employee account stages | 19 |
| explanation wiring | The Bedrock Mantle launch input and its IAM statement | 9 |
| host fixes | Published-port mapping and proxy file modes, using real `docker compose config` | 20 |
| create order | The RDS rehearsal creates nothing before the runner passes its readiness check | 68 |
| ready HTTPS | The runner's readiness gate | 43 |
| `pg_stat_statements` counters and utility | The audit that no password reaches statement statistics (needs the PostgreSQL 16 image; the CI job pulls it and fails if the suite skips) | 31 and 69 |
| RDS rehearsal only | The setting probe and the network verifier's carriage-return handling | 48 and 20 |

## About AI-assisted review

Parts of the code, tests, scripts and documentation were produced and reviewed with AI assistants (Claude Code and Codex). Where these documents say "Codex checked" or "Claude's visual QA", that is an AI-assisted review of material the owner supplied or of the repository; it is not an independent human audit, and the live observations are the owner's, as one operator. The AWS rehearsal evidence is a single run on synthetic data and says nothing about production readiness, availability, cost or security.
