# CI checks and repository security settings

What automated checks run on this repository, which GitHub security features are switched on, and what is still open. Settings and run results were read from the GitHub API (read-only) on 2026-12-21; they are repository settings, not code, so they can change without a commit. Re-check before relying on them.

## Automated checks
| Workflow (badge in the README) | When it runs | What it checks |
|---|---|---|
| **CI** (`ci.yml`) | every pull request, push to `main`, manual | Backend `./mvnw verify` against real PostgreSQL (Testcontainers) and fails on unexpected skips; frontend lint (zero warnings), tests, typecheck and production build; Gitleaks on the commits a push or pull request adds; Semgrep Community Edition (Java and TypeScript); ShellCheck on the hosted-demo and RDS scripts (advisory, report-only) |
| **Dependency checks** (`dependency-checks.yml`) | when `pom.xml` or the frontend manifests change, weekly | GitHub dependency review on pull requests; OSV-Scanner over the frontend lockfile and the backend dependency tree |
| **Workflow lint and security** (`workflow-lint.yml`) | when a workflow changes, weekly | actionlint (syntax and embedded shell) and zizmor (workflow security audits) |
| **Operational scripts (offline)** (`ops-offline.yml`) | when the scripts, docs or files they read change | The hosted-demo and RDS rehearsal test suites, using stand-ins for the AWS CLI and `curl`: no AWS call and no credentials. 957 checks pass across 16 suites |
| **Documentation links** (`docs-links.yml`) | when any Markdown changes | Every relative link and anchor between the repository's Markdown files exists |
| **Documentation external links** (`docs-external-links.yml`) | weekly, manual | External links; never on pull requests, and it needs the network, so a red run is a prompt to look |
| **CodeQL** (GitHub default setup, no workflow file) | per GitHub's default setup (the repository reports a weekly schedule) | Code scanning for Java, JavaScript and TypeScript, and the workflows themselves; results are on the repository's [code scanning page](https://github.com/Hollowpath/payroll-insight/security/code-scanning) |

Path-filtered workflows report no status on pull requests that touch none of their paths, so they must not be made required checks. The reasoning and the safe pattern are in [`.github/CI-CHECKS.md`](../.github/CI-CHECKS.md). All workflows run with read-only repository permissions and pin their tool images and actions by digest or commit.

**Latest recorded results.** On `main` at `fa37c51` (2026-12-21) CI, Dependency checks, Documentation links, Workflow lint and security, Operational scripts (offline) and CodeQL all succeeded. The application test counts behind CI are in [testing.md](testing.md).

## GitHub security settings (as read on 2026-12-21)
| Setting | State |
|---|---|
| Repository visibility and licence | **Public**, MIT |
| Secret scanning and push protection | Enabled. Non-provider patterns and validity checks: disabled |
| Dependabot alerts and security updates | Enabled; version-update pull requests are configured in `.github/dependabot.yml` (no auto-merge). 0 open Dependabot alerts |
| Private vulnerability reporting | Enabled (see [SECURITY.md](../SECURITY.md)) |
| Code scanning | CodeQL default setup, query suite `default`, weekly schedule; languages `actions`, `java-kotlin`, `javascript-typescript` |
| Open secret-scanning alerts | 0 |
| Rules for `main` | A ruleset named "Protect main" is active and **blocks deletion and force pushes**. It does **not** require pull requests, reviews or passing status checks, so the checks above inform review but do not gate a merge |
| GitHub Actions | All actions allowed; the default token is read-only; workflows cannot approve pull requests; SHA pinning is not enforced by the setting (the workflows pin themselves) |

## Open findings
Code scanning reported **7 open alerts, all rated high**, on 2026-12-21. None has been dismissed or accepted in this repository; they need an owner decision.

| Alerts | Rule | Location | Context |
|---|---|---|---|
| 6, 7 | `java/spring-disabled-csrf-protection` | `HostedSecurityChain.java`, `SecurityConfig.java` | Spring's built-in CSRF filter is disabled. Local mode authenticates with a bearer token in a header and has no cookies or sessions. Hosted mode uses a server-side session cookie, so it relies on its own CSRF token check rather than the framework filter ([architecture.md](architecture.md#authentication-and-authorization)); that custom check is what should be reviewed |
| 1 to 5 | `js/disabling-certificate-validation` | `smoke/cognito-spike.mjs`, `cognito-checks.mjs`, `run.mjs`, `hosted-rehearsal.mjs`, `hosted-rehearsal-clock.mjs` | Test harnesses that call a loopback listener with `rejectUnauthorized: false` because the local stack uses a throwaway test CA. They are not part of the application image; the alternative is to trust the test CA explicitly |

## Not covered
No container image scanning, no automated end-to-end browser tests, no load testing, and no required-status enforcement on merges. Dependency data is a point-in-time scan ([dependency-advisories.md](dependency-advisories.md)).
