# Engineering readiness

What this project is scoped to do, what evidence exists for its quality, and which controls are deliberately deferred until a
stated trigger occurs. Nothing here claims more than the repository shows.

## Scope
- Built by a single owner with AI assistance (see the [collaboration playbook](collaboration-playbook.md)). No production
  traffic, real users or service levels. Runs locally only.
- Implemented: sign-in with role-based access, employee records with audit and salary history, company holidays, yearly
  annual-leave allocations, annual/unpaid leave requests and a unified approvals inbox.
- **Not implemented:** payroll calculation and lifecycle, overtime, payslips, AI features, AWS infrastructure or deployment,
  application container image, payroll month locks. Month-lock enforcement is only a seam (`PayrollMonthGuard`, which allows
  everything today), so no claim of frozen-month protection is made.
- Synthetic data only. Do not load real personal, salary or identity data.

## Evidence policy
Documentation states what the code or a repeatable command shows. Check results are tied to a command and date, not asserted as
standing facts. Agent-reported browser observations are labelled as such and are not repeatable evidence. GitHub CI and
repository settings are **unverified** until inspected after publication. See [testing.md](testing.md).

## Implemented controls
| Area | Control | Evidence |
|---|---|---|
| Access | Server-enforced roles (URL rules plus method security); role re-read from the database each request; exactly one Admin and one Officer enforced by unique indexes | `AccessControlIT`, `SingleAdminOfficerIT`, `LeaveIT` |
| Data exposure | Role-specific projections; Officer sees masked identity numbers and no contact details; leave responses carry no identity numbers, contacts or pay amounts | `AccessControlIT`, `LeaveIT` |
| Database least privilege | Application runs as a restricted role that owns nothing, cannot migrate or alter schema, and cannot update or delete audit/history rows | `RuntimeRoleIT`, `LeaveIT` |
| Audit | Every business transition writes its audit row in the same transaction; refused approval attempts are audited separately; append-only trigger | `ValidationAndAuditIT`, `LeaveIT` |
| Integrity | Overlap exclusion constraint; one-calendar-year annual requests; balance floor on entitlement changes; optimistic versions; advisory/row locks against concurrent submissions and edits | `LeaveIT` (including concurrent cases) |
| Secrets | `.env`, `.local/`, key/credential patterns are git-ignored; no committed secret found by the scope-limited scan below | Publication review |
| CI definition | Read-only token, no persisted checkout credentials, actions pinned to full commit SHAs (resolved against the GitHub API when written), timeouts, concurrency cancellation, no deployment or AWS steps | `.github/workflows/ci.yml` (not yet run) |
| Dependencies | Dependabot version updates (Maven, npm, GitHub Actions, Compose image), no auto-merge; Maven distribution pinned with a checksum | `.github/dependabot.yml`, `backend/.mvn/wrapper` |
| Checks | Backend verify (real PostgreSQL), frontend lint (zero warnings), tests, typecheck, build | [testing.md](testing.md) |

## Known gaps
- No payroll, overtime, AI or month-lock enforcement (see Scope).
- Authentication is local-development only: no login throttling, token refresh or revocation, MFA or hosted identity provider.
- Unresolved product policies, deliberately not decided in code: whether a rejection reason is mandatory (optional today),
  whether holiday changes may affect pending/approved requests (refused today), and cancellation of approved requests (not
  supported).
- No automated browser tests; no load, accessibility or backup/restore testing.
- One dependency advisory remains open: `minimatch` in lint tooling (development only). See [dependency-advisories.md](dependency-advisories.md).
  Nothing is risk-accepted. The backend has no open advisory after the Spring Boot 4.1.2 migration, but that rests on a
  point-in-time OSV.dev query.

## Dependency and publication review (2026-11-09)
- **npm advisory GHSA-g3hv-75wg-m249 (`minimatch`, moderate denial of service via glob patterns), reassessed 2026-11-09.** `npm audit` still reports 7 moderate findings, all one chain: `typescript-eslint` to `@typescript-eslint/typescript-estree` to `minimatch` 10.2.6 (fixed in 11.0.1). Current evidence: the latest `typescript-eslint`/`typescript-estree` (8.72.1, the version installed) still depend on `minimatch` `^10.2.2`, so no tooling release removes it yet, and `npm audit fix --force` would install an older `typescript-eslint`. The package is development tooling only (`npm audit --omit=dev` reports 0); ESLint patterns here are fixed strings and no untrusted glob is supplied. Not suppressed and not accepted: the risk decision stays with the owner. Revisit when `typescript-eslint` depends on `minimatch` 11 or later.
- **TypeScript is pinned to 6.0.x.** `typescript-eslint` 8.x supports TypeScript below 6.1 only, and the previous 7.x
  compiler could not be linted. Revisit when `typescript-eslint` supports TypeScript 7; Dependabot ignores major updates.
- **Node.** `frontend/package.json` engines is `^24.15.0`: the tested line (24.21) and the tightest requirement among installed dependencies (`jsdom` `^24.15.0` within its `^22.22.2 || ^24.15.0 || >=26`, `vitest` `^22.12.0 || ^24.0.0 || >=26`). Other lines are not tested.
- **Install hooks.** The only npm package with an install script in the lockfile is `fsevents` (optional, macOS). The Maven
  build uses standard plugins only.
- **Licences.** Frontend lockfile packages: MIT (176), Apache-2.0 (18), MPL-2.0 (12), BSD/ISC/BlueOak/Python-2.0 (22). MPL-2.0
  packages are build/development dependencies; whether any ends up in the built bundle was not inspected. Backend
  dependencies are Spring Boot, PostgreSQL JDBC, Flyway Community, springdoc and Testcontainers; their licences were not
  individually audited.
- **Asset provenance.** The publishable tree contains no images, fonts or binary assets.
- **Secret scan (Gitleaks 8.30.1, 2026-11-09).** The official Windows release was downloaded and its SHA-256 matched the published checksums file; the binary and reports were kept outside the repository. Scope: exactly the 109 files that the repository's `.gitignore` leaves publishable, including hidden files such as `.github/`, `.gitignore` and `.env.example` (the file list was derived by applying the real `.gitignore` in a scratch Git repository; live `.env`, `.local/` and the excluded folders were never copied or read). Result: 0 findings in a directory scan and 0 in a scan of a one-commit scratch repository of those files. A planted fake token was detected, so the scanner works in this setup. Limits: default rules only; it cannot prove absence of secrets, did not compare against live credentials, and no real Git history exists to scan (the project is not yet a Git repository). Re-run it on the real repository history after the first commit.
- **Backend dependency advisories (OSV.dev, 2026-11-09), after the Spring Boot 4.1.2 migration.** The backend moved from Spring Boot 3.5.16 to 4.1.2 (latest stable on Maven Central; 4.2 is release-candidate only), which resolves Spring Framework 7.0.10, Spring Security 7.1.2, Tomcat 11.0.27 (the latest 11.0.x), Jackson 3.1.7 (plus Jackson 2.21.7 transitively for springdoc), Hibernate 7.4.13, Flyway 12.4.0, Testcontainers 2.0.5 and PostgreSQL JDBC 42.7.14. All earlier version overrides were removed because Boot-managed versions meet or exceed each assessed fix; no override is retained. The Spring Framework advisories (CVE-2026-47890, CVE-2026-47884) are fixed in 7.0.9, which is satisfied. A re-query of the resolved Maven list (164 artifacts) and the npm lockfile found **0 backend advisories** and the one development-tooling `minimatch` advisory. Details and history: [dependency-advisories.md](dependency-advisories.md). Limits: OSV.dev data is a point-in-time snapshot queried by name and version; OSV-Scanner was blocked by application control and not worked around; build-plugin classpaths, reachability and other databases were not covered.
- **Spring Boot 4 migration checks (2026-11-09).** `./mvnw -B verify` (73 tests, real PostgreSQL, application as the restricted role) passed; frontend lint, 24 tests, typecheck and build passed; `flyway:validate` and `flyway:migrate` (Flyway 12.4.0) against the existing local database validated all three applied migrations with unchanged checksums and changed nothing; the backend started as the restricted role against that database and served the health, OpenAPI and Swagger UI endpoints. Claude-reported Chrome observations (not repeatable evidence): Employee, Payroll Officer and Admin sign-in and account switching, leave submission, Officer and Admin approvals, Admin employee edit and revert.
- **Licence.** MIT, copyright 2026 Hollowpath (`LICENSE`), the same licence as the owner's other portfolio repositories. No licence metadata was added to `pom.xml` or `package.json`.
- **Dangling comment.** The applied migration `V2__runtime_role_privileges.sql` still mentions a private setup script in a
  comment. It was left unchanged because editing an applied migration changes its Flyway checksum.

## Deferred controls
| Control | Trigger | Today |
|---|---|---|
| Docker packaging of the app, image scanning | When an application image is built or deployed | Not built |
| Automated browser (end-to-end) tests | When a UI regression escapes the component tests, or before a release candidate | Browser checks are agent-reported only |
| Branch protection / required CI checks | After the repository exists and CI has run | Owner action; unverified |
| Secret scanning and push protection, Dependabot alerts, private vulnerability reporting | After the repository exists | Owner action; unverified |
| Login throttling, token refresh, hosted identity provider | Before any use beyond local synthetic data | Not built |
| Month-lock enforcement | When payroll runs are implemented | Seam only |
| AWS runbooks, deployment CI, cost controls | When AWS infrastructure code exists | Not built |
| Accessibility audit, load tests, backup/restore tests | Before any user beyond the owner | Not performed |
| Backend dependency vulnerability scan in CI | When a scanner is chosen or Dependabot alerts prove insufficient | Not built |

## Repository metadata (owner to set)
Proposed GitHub description for the private repository `payroll-insight`: "HR and leave management built with Spring Boot, React and PostgreSQL. Synthetic-data portfolio project; payroll, AI explanations and AWS integration planned." The application and root folder keep their current names.

## Review cadence
Revisit this file whenever a trigger is met or a gap is closed. Update the tables; do not delete the history of what was claimed.
