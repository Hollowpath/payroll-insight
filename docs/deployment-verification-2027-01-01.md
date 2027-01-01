# Deployment verification, 1 January 2027

A recorded outcome of one temporary AWS rehearsal with synthetic data, revision `ffbe9fa`. It is evidence, not an instruction. No account or resource identifier, address or credential is recorded.

## What ran
- Infrastructure in Singapore, Amazon Bedrock configured for London, the rehearsal business clock, both AI features on. HTTPS with the local demo CA, allowed from one address.
- The owner ran every AWS command and did their own manual tests of the modules first. Those results are owner-reported and not listed here.
- An AI assistant (Claude Code) then reviewed the application in a browser, signed in by the owner as Administrator, Payroll Officer and Employee. It was read-only apart from two agreed Review questions and one unsaved calculator change. This is an AI-assisted review, not an independent audit.

## Observed
- **AI Payroll Review**, English and Malay: answers labelled as AI-assisted planning. The headline named the largest contributor but not the cause.
- **Explain my pay**: labelled AI-assisted (the model chose which points to show first). The first screen gave net pay and the change, not that basic pay was unchanged or that overtime caused it.
- **Usability findings** included misaligned notification actions, overtime times in UTC beside notification times in Malaysia time, year screens opening on 2027 during a 2026 payroll, mixed money formats, raw codes and audit JSON, and a disabled compare button with no reason.
- Screenshots of the deployed revision are kept privately by the owner and are not published here.

## Teardown
- The owner ran `90-teardown.sh` and `95-verify-gone.sh`: nothing remained for the run by ID or name (owner-reported; the output was not seen by the reviewer).
- The tag sweep still listed the terminated instance, both volumes and the Cognito user pool. **Whether these are only stale index entries is not yet confirmed**; the owner will repeat the verification after 24 hours.

## Not verified
The 24-hour recheck, billing (the launch estimate was about USD 0.31 before credits, plus Bedrock usage), phone widths, the dark theme, keyboard use, Cognito's own pages, backup restore, and the Bedrock job records and daily budget.

## Since this run
Fixes for many of these findings were made on a local branch. They have **not** been deployed. Current local captures are in [screenshots/README.md](screenshots/README.md).
