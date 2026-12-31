# Hosted sign-in Cognito spike (R-12 and BT-1)

> **Document type: recorded outcome and procedure for one test-only spike** (2026-12-03: 20 of 20 checks passed after earlier harness-only failures, below). It is historical evidence for the confidential-client flow; it is not the demo's launch procedure. Map: [hosted-and-aws-guide.md](hosted-and-aws-guide.md).
>
> **Status as of 2026-12-21.** Later live work (the demo launches, the Cognito-only account harness and the 2026-12-20 rehearsal) used Cognito through the hosted demo scripts, not this harness. The account-management behaviours it did not cover are in `docs/hosted-account-lifecycle-contract.md`.

A disposable, test-only run of the confidential-client flow against a **real** Amazon Cognito pool, in real Chrome, through the local
HTTPS harness of [hosted-smoke-test.md](hosted-smoke-test.md). It creates AWS resources, so it needs the owner's explicit approval
each time (a `$0` spend ceiling and same-session teardown were approved for the run recorded below). It is not part of any normal
suite, and the production hosted startup guard is untouched: the harness is test source gated by `-Dspike.harness=true`.

## Run it

Prerequisites as for the smoke test, plus the AWS CLI configured for the intended account. From `smoke/`:

```
node cognito-spike.mjs
```

The script confirms the account and region (read-only), snapshots the pre-existing pools, creates the resources (each recorded by ID in
`.local/spike/manifest.json` the moment it exists), starts `HostedCognitoSpikeHarness` (real Cognito, disposable PostgreSQL), nginx and
Chrome, runs the checks, then **always** tears down and verifies removal, including after a failure or interrupt; a leftover manifest from
an aborted run is torn down first. The client secret and the synthetic user's password exist only in memory and in private files
(`.local/spike/private/`, git-ignored, deleted at teardown); nothing is printed or passed on a command line, and the retained report holds
names, flags, statuses, error codes and counts only.

Resources per run: one Essentials user pool (MFA off, admin-create-only, no email or phone attribute, invitations suppressed), one
confidential app client (authorization code, scope `openid`, 5-minute ID and access tokens, 60-minute refresh token, revocation on), one
prefix domain with managed login v2 and its branding, one synthetic user. No resource server, Lambda, SMS, Plus or add-on.

## Recorded run (2026-12-03)

The owner's AWS account (number removed from this published page), region `ap-southeast-1`, Chrome 158.0.8127.89 (headless, `playwright-core` 1.65.2), Windows 11. The final run
executed **20 of 20 checks, all passed**. Earlier runs the same day failed only on test-harness problems (below) and were each torn down.

| Check | Result |
| --- | --- |
| Real discovery and JWKS | Served and consistent with the issuer: 2 RS256 keys with `kid`; `jwks_uri` under the issuer |
| BT-1.1 Backend authorize request | Sent `code_challenge_method=S256` (43-char challenge), `response_type=code`, `scope` with `openid`, state and nonce, the exact redirect URI; no secret or verifier in the URL; real managed-login page shown |
| BT-1.2 Sign-in and first API call | Callback (started from the Cognito domain, cross-site) carried the Lax `__Host-hrp_tx` binder and no session cookie; first same-origin call `/api/auth/me` carried the Strict session cookie and no Authorization header; role ADMIN |
| BT-1.2b Token request and ID token | Exactly one token request; the real ID token passed validation against real discovery and JWKS (a session was issued). **Cognito issued a refresh token; the backend revoked it and Cognito confirmed (1 attempt, 1 confirmed)** |
| BT-1.3 Cookies and leakage | `__Host-hrp_session`: Secure, HttpOnly, SameSite=Strict, Path=/, host-only, about 900 s (this was the spike-time lifetime; since then the cookie lasts the 8-hour absolute limit and the server ends the session 30 minutes after the last activity); binder cleared; `XSRF-TOKEN` Secure and readable; nothing in storage or the address bar; no code, token or cookie value in any history entry; app-origin entries have no query or fragment; stored hashes are 64-hex only |
| BT-1.4 CSRF | No header: 403 `csrf-refused`; foreign Origin with a valid cookie and token: 403; the SPA's normal write: 201 |
| BT-1.5 Reload and replay | Reload stayed signed in with no new sign-in; replaying the consumed callback URL gave the generic failure page, the session cookie was unchanged, still 1 session and 1 token request |
| BT-1.6 Logout | `prompt=none` before logout returned a code (provider session live); Sign out was a CSRF-protected POST, followed the Cognito `/logout`, returned to `/login` with the cookie cleared; `prompt=none` after logout returned `error=login_required`; the copied cookie from a clean client got 401 on `/api/auth/me` and on `GET /api/employees`; the session row was revoked with reason `LOGOUT` |
| BT-1.7 Concurrent callbacks | The held callback was sent 8 times concurrently: 1 success redirect with a session cookie, 7 generic failure redirects without one; **1 token request** reached Cognito; 1 session row; the winner's cookie authenticated `/api/auth/me` |
| R-12a | No client authentication: `400 invalid_client`. Wrong secret: `400 invalid_client` |
| R-12a2 (observation) | A refused unauthenticated attempt did not consume the code; it then redeemed with the right secret |
| R-12d | `client_id` only (public-style): `400 invalid_client` |
| R-12 wrong verifier | Right secret, wrong verifier: `400 invalid_request` (Cognito verifies PKCE when a challenge was sent) |
| R-12b / R-12e | Right secret and verifier: 200. ID token: single `aud` equal to the client id, the nonce sent, `token_use=id`, `iss` equal to the issuer, `sub` present; access and refresh tokens issued |
| R-12c | A challenge-less authorization plus the right secret: 200 (Cognito does not require PKCE); the same kind of code without the secret: `400 invalid_client`. Client authentication is the enforced control |
| R-12f | Refresh worked before revocation; revoking with a wrong secret: 401 (token still refreshed); revoking with the right credentials: 200; refresh afterwards: `400 invalid_grant` |

> **Later change:** the backend no longer deletes cookies on sign-out, stale-session rejection or callback responses, so "binder cleared" (BT-1.3) and "cookie cleared" (BT-1.6) record the behaviour at the time of the spike. See [hosted-runbook.md](hosted-runbook.md#cookies-after-a-session-or-sign-in-ends).

**Not run:** R-12(g) secret rotation with two secrets (optional); Cognito key-rotation timing; the 15-minute session expiry and the
unlinked and revoked-link cases (covered by the backend integration tests); a second sign-in while a session exists (covered locally by
the smoke test).

### Divergences from the design text (no functional defect found)

- **401 body:** the design names a stable `session_invalid` code. The implementation's 401 is the generic problem body (`title`
  "Unauthorized", no `type` or `code`). The SPA treats any 401 while signed in as an ended session, so nothing depends on the code.
- **State in history:** BT-1 step 3 says the history holds no state. The provider's own login URL necessarily carries the authorize
  request's `state` (and the PKCE challenge, nonce and client id). The app-origin entries are clean and no code or token appears anywhere.
- **Harness note:** Playwright could not intercept plain 302 redirects to the callback, so the silent-authorization and code-capture
  requests read the callback URL from the browser's request event. Those callbacks had no binder cookie, so the backend refused them
  before any token exchange, and the harness asserts that the token-request counter did not move.

## Billing status

**Unverified in billing, for this spike and the first one.** Cost Explorer's API bills per request, so it was not called under a `$0`
ceiling. The free Free Tier API returned no Cognito usage rows (not evidence of a `$0` charge); the account plan is `PAID` with credits
that were not relied on. The `$0` path rests on the pricing page read on 2026-12-03: Essentials and Lite share a permanent free tier of
10,000 monthly active users per account for direct sign-in users, above it $0.015 per MAU on Essentials; the page lists no separate
charge for managed login, and the extras that bill (SMS, SES email, Plus, advanced security, the machine-to-machine add-on, Multi-Region)
were not used. The page gives no Singapore-specific rates and does not mention the prefix domain or confidential clients. Usage: four pools
created across the day's runs, one synthetic user each, so at most four MAU against 10,000. **The owner should confirm a `$0` Cognito
line in the billing console after the usual reporting delay.**

## Cleanup evidence (all four runs)

Each run created a pool, a confidential client, a prefix domain, a managed-login branding and one user, and removed them in the same
session in reverse order (domain, branding, client, user, pool). Four pools were created across the runs (identifiers deliberately not recorded here; they were tracked by ID in the run logs and have all been deleted). After the final run, verified by ID: each pool and client returns
`ResourceNotFoundException`, the domain description is empty and its endpoint no longer serves a login page, `list-user-pools` in
`ap-southeast-1` returns only the pre-existing `ClaimFlow` (still Lite, 3 users, same last-modified time), no `hrpspike` pool exists in
`us-east-1` or `ap-southeast-2`, the private files are deleted, and no harness container remains. A final independent listing confirmed
the same. The retained evidence (`.local/spike/report.json`, the manifest and the harness log) was scanned for JWTs, codes, state and
secret words and held none.

## Limits

Certificate errors were ignored for the self-signed local app origin when the spike ran (original wording; see the update below); headless Chrome only; `return_path` is not passed, so a protected
route is not restored after sign-in; one synthetic user and the Singapore region only.

> **Update 2026-12-21:** the harness no longer ignores certificate errors. It trusts only its own generated certificate (by public-key pin in Chrome, as the only CA for Node requests), and every other certificate, including Cognito's, is validated normally. The recorded live spike ran with the earlier behaviour. The same day the spike's session-cookie lifetime expectation (15 minutes) was changed to the application's current 8 hours, and its sign-out step now opens the account menu first. The changed harness has not been run against real Cognito, so neither correction is tested there.
