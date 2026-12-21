# CI checks and which of them may be required

> **Document type: reference for repository maintainers.** Map of the hosted and AWS documents: [docs/hosted-and-aws-guide.md](../docs/hosted-and-aws-guide.md).
>
> **Status as of 2026-12-21.** The workflows below were added in one change set and ran on GitHub for commit `7e34c01` (pull request event); all five workflow runs for that commit, including **Operational scripts (offline)**, concluded `success`. The configuration was checked by static analysers (actionlint, zizmor) and reviewed with AI assistance (Claude Code and Codex); it has not had a separate human security review. This repository does not change any branch-protection or ruleset setting.

This describes the workflows in `.github/workflows/` and, above all, **which of their statuses must never be made unconditionally required**. It is guidance for whoever configures branch protection or rulesets; the workflows do not change any repository setting.

## Why path filtering matters for required statuses

A workflow with a `paths:` filter does not run at all on a pull request that touches none of those paths, so it reports **no status**. If that check is required, GitHub shows it as "Expected — waiting for status" and the pull request can never merge. A pull-request-only job (`if: github.event_name == 'pull_request'`) has the same problem on pushes and schedules. Only a check that runs on **every** pull request may be required unconditionally.

## Workflows

| Workflow | Triggers | Path filter | May be required? |
|---|---|---|---|
| `ci.yml` (backend, frontend, Gitleaks, Semgrep, ShellCheck) | every pull request, push to `main`, manual | none | **Yes**, per job. ShellCheck is report-only and always passes, so requiring it has no effect |
| `workflow-lint.yml` (actionlint, zizmor) | pull request, push to `main`, weekly, manual | `.github/workflows/**` | **No.** Absent on pull requests that do not touch workflows |
| `dependency-checks.yml` (`dependency-review`, `osv-scan`) | pull request, push to `main`, weekly, manual | `backend/pom.xml`, `frontend/package.json`, `frontend/package-lock.json`, the workflow file | **No.** Absent on pull requests that do not touch manifests. `dependency-review` also only exists on pull requests |
| `ops-offline.yml` (hosted-demo and RDS offline suites, plus the smoke harness TLS-trust test) | pull request, push to `main`, manual | `ops/**`, `docs/**`, `hosted/**`, `smoke/**`, compose files, `.env*.example`, the two Dockerfiles, the `hostedauth` package, the migrations, `frontend/src/styles.css`, the workflow file | **No.** Absent on most application pull requests |
| `docs-links.yml` (relative links and anchors) | pull request, push to `main`, manual | `**/*.md`, the workflow file | **No.** Absent on pull requests that change no Markdown |
| `docs-external-links.yml` (external links) | weekly, manual | not applicable (never on pull requests) | **No, never.** It needs the network and fails for transient reasons; it has no status on a pull request |

## If you want any of the filtered checks to be required

Do not require the filtered workflow itself. Add a small always-running workflow with a single job that detects whether the filtered workflows were expected to run and reports success when they were legitimately skipped, then require only that job. That job is not part of this change.

## What the path filters cover

- `ops-offline.yml` lists the files the offline suites actually read (found by searching the suites for their `$ROOT`, `$OPS/../..` and `../../` references): scripts and tests under `ops/`, the documentation they guard against drift (`docs/`), `hosted/proxy.conf` and the login and callback pages, `smoke/cognito-callback.mjs` (the harness's loopback sign-in listener), the compose files and `.env.hosted.example`, the Dockerfiles, the `hostedauth` Java package (the local-CA suite compiles `HostedEndpointPolicy`, and other suites read `HostedRuntimeSettings` and `CognitoInvitationProvider`), migration `V22`, and `frontend/src/styles.css` (the Cognito branding colours are compared with it). When a suite starts reading a new file, add it to **both** the `push` and `pull_request` lists in that workflow.
- The scheduled runs (`workflow-lint`, `dependency-checks`, `docs-external-links`) exist because their findings can appear without any change in the repository (new advisories, moved links).

## Visibility of scheduled failures

- `docs-links.yml` is the documentation status badge and covers only relative links and anchors, which the repository controls. External links live in `docs-external-links.yml` so that a transient network error cannot turn that badge red. Its findings are written to the run's job summary, and a failing run is listed in the Actions tab and notifies the person who last edited its schedule.
- Findings from the weekly `osv-scan` and `workflow-lint` runs do fail those workflows: a new advisory is meant to be noticed.
