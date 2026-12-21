# Security policy

This is a personal demonstration project with synthetic data only. It is not a supported production service, nothing is
deployed or hosted, and there is no service-level or support commitment. Responsible reports are still welcome.

## Supported version
Only the current `main` branch is considered.

## Reporting a vulnerability
1. If the repository's **Security** tab shows **Report a vulnerability**, use it. That channel is private to the maintainer.
   (Whether it is enabled is a repository setting that the owner controls.)
2. If that option is not available, open a minimal public issue that only asks for a private contact channel. Do not include
   vulnerability details, proof-of-concept code, credentials or personal data in the issue.

Please do not describe a vulnerability in a public issue, pull request or discussion before it has been addressed. A useful
report names the affected component, how to reproduce the problem and its likely impact. Do not access, modify or retain data
that is not yours, and do not run denial-of-service or automated high-volume tests.

## Out of scope
- The synthetic seed accounts (`@example.invalid`) and the localhost-only development setup described in [docs/getting-started.md](docs/getting-started.md). Passwords
  are generated per machine and are not in the repository.
- Known limitations listed in [docs/engineering-readiness.md](docs/engineering-readiness.md), including the absence of login
  throttling and MFA, the hosted (Cognito) mode never having run as a standing deployment, and the dependency advisories assessed there.

## What to expect
Best-effort responses with no guaranteed timeline. Valid reports are fixed on `main` where practical.
