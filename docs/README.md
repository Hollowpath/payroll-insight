# Documentation

The [project README](../README.md) is the short tour. This index groups everything else by what it is for. Pages in **current guides** describe the application as it is now; **engineering evidence** records what was checked, when and how; **operations** covers the optional hosted mode and AWS rehearsals (maintained separately from the application guides); **historical records** explain decisions already carried out and are kept for their reasoning, not as current instructions.

Decision identifiers such as `D-56` or `D-81` in code comments and API descriptions refer to the project owner's private planning notes, which are not published. These pages describe the behaviour they protect in plain words.

## Current guides
| Page | Read it for |
|---|---|
| [Getting started](getting-started.md) | Running the app locally from a fresh clone (bash and PowerShell), optional seed settings, the container stack |
| [Demo walkthrough](demo-walkthrough.md) | A validated path to two Paid payroll months, then Explain my pay, the month comparison, the calculator and the payroll review |
| [Architecture](architecture.md) | Components, the payroll run lifecycle and explanation flow (diagrams), roles and permissions, the data model by module |
| [Payroll Calculator](payroll-calculator.md) | The what-if calculator: who sees what, engine reuse, limits |
| [AI Payroll Review](ai-payroll-review.md) | Investigating a run, the model's limited part, what a provider receives, fallback, limits |
| [Payroll scope and limits](payroll-scope.md) | What the payroll workflow implements, what it deliberately does not, and the compliance limits |
| [Statutory data](statutory-data.md) | The five statutory tables: sources, SHA-256 checksums, how the app verifies them, what that does not prove |
| [Explain my pay and Bedrock](bedrock-explanations.md) | Deterministic insights, the optional model adapter, the asynchronous job, the daily attempt cap |
| [Configuration](configuration.md) | Environment variables and what each one does |
| [Browser flows](browser-flows.md) | Manual walk-throughs for each role, and the dated browser runs recorded so far |
| [Container stack](containers.md) | The local, synthetic-data container stack |
| [Screenshots](screenshots/README.md) | Which captures are current, which are replays or fallbacks, and which screens still need one |
| [Contributing](../CONTRIBUTING.md) · [Security policy](../SECURITY.md) | How to contribute; how to report a vulnerability |

## Engineering evidence
| Page | Read it for |
|---|---|
| [Testing](testing.md) | What the suites cover, the latest local results, dated history |
| [Repository security and CI](repository-security.md) | The automated checks, GitHub security settings, and open code-scanning alerts |
| [Engineering readiness](engineering-readiness.md) | Scope, implemented controls, known gaps and deferred controls |
| [AWS and AI evidence](aws-and-ai-evidence.md) | Every owner-run AWS and live-AI observation, and what remains unverified |
| [Deployment verification, 2027-01-01](deployment-verification-2027-01-01.md) | The rehearsal of revision `ffbe9fa` and the usability review on it |
| [Deployment verification, 2026-12-20](deployment-verification-2026-12-20.md) | The record of the first full AWS rehearsal (revision `963c5d0`) |
| [Dependency advisories](dependency-advisories.md) | Advisory assessments and their dates |
| [Third-party notices](third-party-notices.md) | Bundled fonts and their licence |
| [Release notes v0.2.0](release-notes/v0.2.0.md) | The calculator and payroll review, and the dependency updates since v0.1.0 |
| [Release notes v0.1.0](release-notes/v0.1.0.md) | What the first release contains and how each claim was verified |

## Operations (hosted mode and AWS rehearsals)
| Page | Read it for |
|---|---|
| [**Hosted mode and AWS documentation guide**](hosted-and-aws-guide.md) | Start here: which hosted, Cognito, RDS, Bedrock and deployment document is current, which is a design contract, which is a recorded outcome, and what is live, offline, pending or untested |
| [Hosted runbook](hosted-runbook.md) | Starting hosted mode, sessions, the first Admin, cleanup |
| [Hosted account management](hosted-account-management.md) · [lifecycle contract](hosted-account-lifecycle-contract.md) · [Employee invitations](hosted-employee-invitations.md) | Invitations, suspension, email change and the identity-provider settings they need |
| [Hosted containers](hosted-containers.md) | The container shape of hosted mode and its local rehearsal |
| [Hosted demo runbook](hosted-demo-runbook.md) · [launch plan](hosted-demo-launch-plan.md) | The owner-run temporary AWS demo: stages, costs, teardown |
| [RDS rehearsal plan](rds-rehearsal-plan.md) · [runbook](rds-rehearsal-runbook.md) | The earlier database-only AWS rehearsal |

## Historical records
| Page | Status |
|---|---|
| [Rehearsal fixes proposal](rehearsal-fixes-proposal.md) | Approved and implemented; the reasoning behind the session limits, substitute-day, audit-refresh, password-reset wording and explanation changes |
| [Visual redesign direction](visual-redesign-direction.md) | Approved and implemented; the design reasoning behind the current interface |
| [Hosted sign-in smoke test](hosted-smoke-test.md) · [Cognito spike](hosted-cognito-spike.md) | Disposable test runs that preceded the hosted mode as built |
