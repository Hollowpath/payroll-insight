# Dependency advisory assessment

Assessed 2026-11-09, updated after the Spring Boot 4.1.2 migration (see "Current status"), for the backend (Maven, 142 resolved artifacts, all scopes) and the frontend lockfile (228 packages).
Method and limits are at the end. "Vendor" severity is the maintainer's own rating; "DB" is the severity the advisory database
(OSV/GitHub) shows. Aliases (CVE, GHSA, `BIT-` ids) are merged under one row.

> **Update (2026-12-21).** The backend now builds on Spring Boot 4.2.0 (Spring Framework 7.1). The tables and version numbers below record the 2026-11-09 assessment at Spring Boot 4.1.2 and were not re-derived by hand. Current dependency scanning is automated: the Dependency checks workflow runs OSV-Scanner over the backend dependency tree and the frontend lockfile and succeeded on `main` on 2026-12-21 ([repository-security.md](repository-security.md)); the frontend lockfile also audits clean (see the next section).

> **Update (2026-12-30).** Two advisories published since then were fixed: Tomcat GHSA-hjgg-fgrg-v37h (Spring Boot 4.2.1, Tomcat 11.0.30) and `minimatch` GHSA-p9q2-3w37-w9wr (development only). The Dependency checks scan succeeded on `main` at `2db7b33`; details are in the [v0.2.0 notes](release-notes/v0.2.0.md#dependency-updates).

## Current status (after migrating to Spring Boot 4.1.2)
Re-resolved backend: 164 Maven artifacts, all scopes. Re-queried against OSV.dev together with the 228-package npm lockfile: **0 backend advisories**, 1 npm advisory (`minimatch`, below). Boot-managed versions now resolve to Spring Framework 7.0.10, Spring Security 7.1.2, Tomcat 11.0.27 (latest 11.0.x), Jackson 3.1.7 and 2.21.7, PostgreSQL JDBC 42.7.14, commons-lang3 3.20.0, log4j 2.25.5, commons-compress 1.28.0 (test), Hibernate 7.4.13, Flyway 12.4.0. Every fixed version named in the table below is met or exceeded (including Spring Framework 7.0.9, so no paid 6.2 support is needed). No version override is retained. The Tomcat 11 security page was checked for the 11.0.x line: 11.0.27 is the newest release listed.

## History: advisories reported for the versions resolved under Spring Boot 3.5.16 (before the migration)
| ID | Artifact, scope | Maintainer source | Severity (vendor / DB) | Exploit prerequisites | Applicability here | Fix |
|---|---|---|---|---|---|---|
| CVE-2026-55956 (GHSA-5v3h-fjv2-54fg) | tomcat-embed-core 10.1.55, compile | Apache Tomcat security-10 page | Moderate / Moderate | Container security constraints on the default servlet that name HTTP methods | No Tomcat security constraints; access control is Spring Security | 10.1.56 |
| CVE-2026-65905 (GHSA-9xv2-5v5q-p794) | same | same | Low / Critical | DIGEST authentication configured | Not configured | 10.1.59 |
| CVE-2026-65637 (GHSA-f525-44xv-f2qj) | same | same | Moderate / Critical | HTTP/2 over TLS with strict SNI validation | HTTP/2 and TLS not enabled | 10.1.59 |
| CVE-2026-65182 (GHSA-gcx9-497g-6cp6) | same | same | Important / Critical | Container-managed security constraints | None used | 10.1.59 |
| CVE-2026-68525 (GHSA-h3x4-894j-xpx5) | same | same | Low / Critical | FORM authentication | Not used | 10.1.59 |
| CVE-2026-53404 (GHSA-h792-v28v-ppgr) | same | same | Low / High | RewriteValve in use | No valves configured | 10.1.56 |
| CVE-2026-55276 (GHSA-mqg3-r7h5-24x4) | same | same | Low / Critical | Reads of the logged effective web.xml | No web.xml; information only | 10.1.56 |
| 37 further Tomcat entries (10 Important, 5 Moderate, 22 Low) fixed in 10.1.56 to 10.1.61, not in the database result | same | same | as listed by the vendor | Typically HTTP/2, AJP, WebSocket endpoints, JNDI or other realms, RewriteValve, FORM/DIGEST, Jasper, OCSP/CRL TLS | Source search finds none of these in use (no WebSocket endpoints, realms, valves, `server.ssl`, HTTP/2 or AJP settings) | 10.1.61 |
| CVE-2026-89425 (GHSA-7hhh-6rmp-j9qf) | jackson-core 2.21.4, compile | FasterXML GitHub advisory | n/a / High | Application calls `createParser(DataInput)` | Spring MVC parses `InputStream` | 2.21.7 |
| CVE-2026-89407 (GHSA-p6pp-m3f8-5c89) | jackson-core 2.21.4 | same | n/a / High | Very long string coerced to a floating-point value | Only authenticated Admin endpoints bind numbers (role gate runs before body parsing); login binds strings only; not tested | 2.21.7 |
| CVE-2026-59889 (GHSA-5gvw-p9qm-jgwh) | jackson-databind 2.21.4 | same | n/a / Moderate | `@JsonView` plus `@JsonUnwrapped` | Neither annotation used | 2.21.5 |
| GHSA-mhm7-754m-9p8w | same | same | n/a / Moderate | `@JsonView` plus external type ids | Not used | 2.21.5 |
| CVE-2026-54515 (GHSA-5jmj-h7xm-6q6v) | same | same | n/a / Moderate | Case-insensitive property matching plus `@JsonIgnoreProperties` | Not used | 2.21.5 |
| CVE-2026-91777 (GHSA-cxp5-3px4-pw24) | same | same | n/a / High | `@JsonIdentityInfo` collections or maps | No identity-enabled models | 2.21.7 |
| CVE-2026-83557 (GHSA-gx83-3vf8-gh7j) | same | same | n/a / Moderate | Polymorphic typing (`@JsonTypeInfo` or default typing) | Not used | 2.21.6 |
| CVE-2026-91776 (GHSA-wv8q-qhhj-9h54) | same | same | n/a / High | `@JsonTypeInfo(defaultImpl)` with attacker-chosen type ids | Not used | 2.21.7 |
| CVE-2026-68497 (GHSA-q4xh-88c3-wmh7) | same | same | n/a / High | Request field typed `Duration`/`XMLGregorianCalendar` (javax.xml) | No such fields | 2.21.6 |
| CVE-2026-77310 (GHSA-vvgp-rfg2-7rr6) | same | same | n/a / Moderate | Request field typed `InetAddress` | No such fields | 2.21.5 |
| CVE-2026-19032 (GHSA-wjgm-6hv5-3cvf) | same | same | n/a / Moderate | Request field typed `java.nio.file.Path` | No such fields | 2.21.6 |
| CVE-2026-54291 (GHSA-j92g-9f8w-j867) | postgresql 42.7.11, runtime | PostgreSQL JDBC advisory | n/a / High | `channelBinding=require` over TLS and an interceptor with an unusual certificate algorithm | Local plain connection without TLS or channel binding | 42.7.12 |
| CVE-2025-48924 (GHSA-j288-q9x7-2f5v) | commons-lang3 3.17.0, compile (transitive) | Apache Commons advisory | n/a / Moderate | Untrusted very long input to `ClassUtils.getClass` | Not called by this code | 3.18.0 |
| CVE-2026-49844 (GHSA-qv9r-c865-cp47) | log4j-api 2.24.3, compile (logging bridge) | Apache Logging advisory | n/a / Moderate | Log4j `MapMessage.asJson` with non-finite numbers | Application logs through SLF4J/Logback | 2.25.5 |
| CVE-2024-26308, CVE-2024-25710 (GHSA-4265-ccf5-phj5, GHSA-4g9r-vxhx-9pgx) | commons-compress 1.24.0, test | Apache Commons advisory | n/a / Moderate | Untrusted Pack200 or DUMP archives | Test scope (Testcontainers), not shipped | 1.26.0 |
| CVE-2026-47890 (GHSA-j9f9-w8pj-32f8) | spring-webmvc 6.2.19, compile | Spring security page (not retrievable here) | n/a / Critical | Server-Sent Events rendering view fragments | No SSE or view rendering (REST JSON only) | 7.0.9 (OSS); see below |
| CVE-2026-47884 (GHSA-pc63-qcmh-9cmg) | spring-webmvc 6.2.19 | same | n/a / Critical | `XsltView` with a `/**` view mapping and no explicit view name | No `XsltView` or view resolvers | 7.0.9 (OSS); 6.2.20 under enterprise support |
| CVE-2026-118764 (GHSA-g3hv-75wg-m249) | minimatch 10.2.6, npm dev | npm advisory | n/a / Moderate | Untrusted glob pattern input | Lint tooling with fixed patterns only | 11.0.1 |

"No such fields/annotations" means a search of `backend/src/main` found no use of the annotation or type in the models bound by
Jackson (request/response records contain strings, numbers, booleans, dates, enums and lists).

## Frontend update, 2026-12-21
`npm audit` reported two advisories in the frontend lockfile (development tooling only; `npm audit --omit=dev` was already clean):

| Package | Was | Now | Advisory | Notes |
|---|---|---|---|---|
| cross-spawn (critical) | 7.0.6 | 7.1.2 | GHSA-ghv9-86vm-4v8m, GHSA-m6qr-m48x-3xhh, GHSA-w3gc-668g-rf8f (Windows command and argument injection) | Pulled in by ESLint. Fixed from 7.1.1. |
| minimatch (low) | 11.0.9 | 11.0.19 | GHSA-3924-r96c-gp9w (proto key bypasses cache-key weighting in the shared matcher cache) | Under `@typescript-eslint/typescript-estree`. Fixed from 11.0.10. |

Applied with `npm audit fix --package-lock-only` (no `--force`); only `package-lock.json` changed. The one other lockfile change is `@isaacs/nonrecursive-glob-match` 1.1.0 to 1.1.9, which the new minimatch requires (`^1.1.8`). After `npm ci`, `npm audit` reports 0 vulnerabilities; lint, typecheck, the full test suite (28 files, 320 tests) and the production build pass. Reachability was not assessed: the tooling only runs on fixed local patterns and commands.

## Still open
- Nothing in the frontend lockfile. The earlier minimatch 10.x finding (CVE-2026-118764, GHSA-g3hv-75wg-m249) no longer applies: `typescript-eslint` 8.74.0 resolves `minimatch` 11.0.19. Backend: 0 advisories as of the Spring Boot 4.1.2 migration (point-in-time; not re-queried on 2026-12-21).

## Method and limits
OSV-Scanner's release binary was blocked by the machine's application-control policy and was not worked around. Instead the
resolved Maven list (`mvnw dependency:list`) and the npm lockfile were queried against the public OSV.dev API (names and
versions only) before the Spring Boot 3.5 patch update, after it, and after the Spring Boot 4.1.2 migration. The Tomcat security page was read directly; for other maintainers the database
records (which link the maintainer advisories) were used, and the Spring pages could not be retrieved. Applicability reflects a
source search and configuration read, not exploitation tests. Not covered: Maven plugin classpaths (Flyway, Surefire), reachability
analysis, OWASP Dependency-Check, anything published after this date.
