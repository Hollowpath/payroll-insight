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
| **CodeQL** (GitHub default setup, no workflow file) | per GitHub's default setup (the repository reports a weekly schedule) | Code scanning for Java, JavaScript and TypeScript, and the workflows themselves; its runs are listed under the [CodeQL workflow](https://github.com/Hollowpath/payroll-insight/actions/workflows/github-code-scanning/codeql). Alert details are in the repository's Security tab and need a signed-in account with access: the plain code scanning URL answers 404 to anonymous visitors, so this page records the assessment below |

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
| 6, 7 | `java/spring-disabled-csrf-protection` | `HostedSecurityChain.java:38`, `SecurityConfig.java:56` | Spring's built-in CSRF filter is disabled in both chains. **Assessed on 2026-12-21: the rule fires correctly, but neither chain is CSRF-exposed;** see the next section. Left open for the owner to dismiss with a recorded reason, or keep |
| 1 to 5 | `js/disabling-certificate-validation` | `smoke/cognito-spike.mjs`, `cognito-checks.mjs`, `run.mjs`, `hosted-rehearsal.mjs`, `hosted-rehearsal-clock.mjs` | Test harnesses that call a loopback listener with `rejectUnauthorized: false` because the local stack uses a throwaway test CA. They are not part of the application image; the alternative is to trust the test CA explicitly |

### Alerts 6 and 7: assessment against the actual chains
Both alerts are accurate descriptions of the code (Spring's CSRF filter is turned off in two `SecurityFilterChain`s). Whether that is a vulnerability depends on how each chain authenticates. Nothing was changed to silence the checker.

**Alert 7, local chain (`SecurityConfig.filterChain`).** Authentication is an OAuth2 resource server that reads only the `Authorization: Bearer` header. The chain is stateless: it issues no cookie and creates no server-side session, so a browser has no ambient credential for a forged cross-site request to ride on. CSRF protection protects cookie-authenticated requests; there are none here. Evidence from `AuthenticationChannelsIT` (5 tests, 0 failures): valid tokens placed in nine cookie names (including `Authorization`, `JSESSIONID`, `SESSION` and `XSRF-TOKEN`) cannot authenticate Admin or Officer mutations, even mixed with another role's bearer header; HTTP Basic, query-string and form-body tokens are refused; login and authenticated requests set no cookie and start no session. **Verdict: valid as a rule match, not exploitable; a false positive for this design.** The local profile is also development-only and refuses to run as anything else.

**Alert 6, hosted chain (`HostedSecurityChain.build`).** Hosted mode does use a cookie, so it must and does protect unsafe methods itself, in `HostedSessionFilter`, which the chain registers after `SecurityContextHolderFilter`. For every non-GET/HEAD/OPTIONS request it first requires an `Origin` (or, failing that, a `Referer`) equal to the configured application origin; then, when a session cookie is present, it requires the `X-XSRF-TOKEN` header to equal an HMAC-SHA256 of that session's id under a server key (`CsrfTokens`, compared in constant time), so a token from another session is useless. A request that fails either check is refused with 403 before it is counted as activity or reaches a controller. The chain has no bearer-token resolver, and the session cookie is `HttpOnly`, `Secure` and `SameSite=Strict`. Evidence from `HostedSessionIT.unsafeRequestsNeedTheConfiguredOriginAndTheSessionBoundToken`: the correct origin and token reach validation; a missing, wrong or other-session token is 403; a foreign or look-alike origin is 403 even with the right token; no `Origin` and no `Referer` is 403; a same-origin `Referer` is accepted; and with no session an unsafe request is still origin-checked first (403) and then rejected as unauthenticated (401). `aBearerHeaderNeverGrantsAccessInHostedMode` shows a bearer header grants nothing. The only unauthenticated routes in this chain are `GET` (`/api/auth/hosted/login`, `/callback`, `/api/auth/mode`, health), and the only unsafe session routes (`POST /api/auth/activity` and `/logout`) go through the same filter. **Verdict: valid as a rule match, but the protection the rule looks for is replaced by an equivalent, tested custom mechanism.**

**Residual points worth a reviewer's eye (not defects found):** the custom filter is the single CSRF control for hosted mode, so a future change to it, to `HostedAuthSettings.appOrigin`, or to the cookie attributes needs the test above to stay green; the origin and token behaviour is covered by the automated tests above and the local hosted browser smoke harness; it has had no independent penetration test; and the CSRF token cookie is deliberately readable by the page's script (the double-submit design needs that), which is acceptable only while there is no cross-site scripting.

**Tests run on 2026-12-21** (`./mvnw test`, Docker/Testcontainers PostgreSQL 16, no AWS call): `AuthenticationChannelsIT` 5, `HostedSessionIT` 16, `HostedLoginFlowIT` 28; 49 tests, 0 failures, 0 errors, 0 skipped.

## Not covered
No container image scanning, no automated end-to-end browser tests, no load testing, and no required-status enforcement on merges. Dependency data is a point-in-time scan ([dependency-advisories.md](dependency-advisories.md)).
