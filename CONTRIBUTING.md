# Contributing to Payroll Insight

Payroll Insight is a personal portfolio demonstration with **synthetic data only**. Contributions are welcome where they fit that scope: bug fixes, tests, accessibility and documentation improvements, and clearly explained refactors. There is no support commitment and response times are best effort.

By contributing you agree that your contribution is licensed under the repository's [MIT License](LICENSE).

## Before you start
- **Open an issue first** for anything larger than a small fix, so scope is agreed before you spend time on it.
- **Never include real data.** No real names, identity numbers, salaries, bank details or email addresses. Use the existing `@example.invalid` synthetic accounts and fixtures.
- **Never commit secrets.** `.env`, `.local/`, keys and credential files are git-ignored; do not work around that. CI runs Gitleaks on every pull request.
- **Report vulnerabilities privately**, not in an issue or pull request: see [SECURITY.md](SECURITY.md).
- This is **not certified payroll software**. Changes to statutory rules, rates or tables need a cited source and recorded checks; unsupported cases should block payroll rather than be estimated. Read [Scope and limits](README.md#scope-and-limits), [docs/payroll-scope.md](docs/payroll-scope.md) and [docs/statutory-data.md](docs/statutory-data.md) first.

## Set up
Follow [Getting started](docs/getting-started.md) (Java 21, Node 24, Docker). The default setup calls no AWS service, and AWS features stay off unless you deliberately enable them ([docs/configuration.md](docs/configuration.md)).

## Checks to run before opening a pull request
```bash
(cd backend && sh ./mvnw -B verify)    # Docker must be running: Testcontainers starts real PostgreSQL
(cd frontend && npm ci && npm run lint && npm test && npm run typecheck && npm run build)
```
Add or update tests with behaviour changes. Frontend lint allows zero warnings. Coverage notes are in [docs/testing.md](docs/testing.md).

CI also runs dependency review and OSV-Scanner, workflow lint, the offline operational suites, CodeQL and a documentation link check (every relative link and anchor in the Markdown must resolve). What each check covers, and why some must not be made required, is in [docs/repository-security.md](docs/repository-security.md).

## Pull requests
- Branch from `main`; keep one logical change per pull request, with a short description of what changed and why.
- Describe how you verified it, and say plainly what you did **not** verify (for example, "not run on AWS").
- Keep claims in documentation accurate: state the command, date and revision behind a result, and distinguish local checks from CI and from the AWS rehearsal.
- Do not change files under `.github/workflows/` unless the pull request is specifically about CI.
- Use the pull request template; maintainers merge when checks pass and the change is reviewed.

## Style
- Match the surrounding code and the existing design system (light and dark themes, shared components); do not add one-off styles.
- Keep access control on the server: role checks belong in `SecurityConfig` and `@PreAuthorize`, never only in the interface.
- Documentation: plain, specific language; no unverifiable claims.
