# Hosted sign-in browser smoke test

> **Document type: current local test procedure with one recorded run.** Map: [hosted-and-aws-guide.md](hosted-and-aws-guide.md).

A disposable, local, test-only check that the hosted sign-in works in a real browser across two sites. It is **not** part of the normal
test suites, it never touches AWS or a real identity provider, and it uses synthetic data only.

## What runs

| Piece | Where |
| --- | --- |
| PostgreSQL | disposable Testcontainers instance, accessed as the restricted `hrpayroll_app` role |
| Integrated hosted backend + provider stub | `HostedSmokeHarness` (test source only, gated by `-Dsmoke.harness=true`), backend on `127.0.0.1:18081` |
| Built SPA + reverse proxy | nginx container, local HTTPS, throwaway self-signed certificate |
| App site | `https://app.localhost:8443` (SPA and `/api/` on one origin) |
| Provider site | `https://127.0.0.1:9443` (an IP address, so certainly cross-site from the app); nginx forwards only `/authorize` and `/logout` |
| Browser | system Chrome driven by `playwright-core` (`smoke/`) |

The production startup guard is untouched: the harness supplies hosted wiring only inside a test `@TestConfiguration`, and the hosted
beans are not stereotype-annotated, so no production profile can enable them.

## Run it

Prerequisites: Docker, Chrome, Node, `openssl`, a JDK (the Maven wrapper is used). Set `SMOKE_BROWSER` if Chrome is not in its default
location.

```
cd smoke
npm install        # first time only
node run.mjs
```

The runner builds the SPA, starts the harness, writes certificates, logs and `report.json` under `.local/smoke/` (git-ignored), starts
nginx, runs the checks and tears everything down. Exit code 0 means every check passed. The report holds names, flags, statuses and
paths only; it contains no cookie values, codes, states, tokens or subjects.

## Checks

1. The backend reports hosted mode; opening a protected route unauthenticated shows the SPA's sign-in screen, no password form and no automatic provider redirect.
2. Sign-in crosses to the provider site and back; the callback carries the Lax `__Host-hrp_tx` binder and no session cookie.
3. Binder attributes: `__Host-`, Secure, HttpOnly, SameSite=Lax, Path=/, no Domain, 10-minute lifetime; the callback does not delete it, and its consumed login cannot be replayed.
4. Session cookie attributes in the browser: `__Host-hrp_session` and the proof `__Host-hrp_p_<sign-in>`, Secure, HttpOnly, SameSite=Strict, Path=/, host-only, 8 hours (the absolute limit; the server also ends the session after 30 minutes without activity); no `XSRF-TOKEN` cookie; neither the secret nor the proof alone authenticates; a session works only with the attempt marker `__Host-hrp_attempt` of its sign-in; checks that claim revocation replay the whole captured cookie jar from outside the browser; nothing in local or session storage.
5. The first same-origin API call (`/api/auth/me`) carries the Strict session cookie and no Authorization header.
6. SameSite=Strict is enforced: a top-level navigation started from a page on the provider site carries no session cookie.
7. Reload restores the session without starting another sign-in.
8. A normal write through the SPA sends the `X-XSRF-TOKEN` from `/api/auth/me` and its own account in `X-Expected-Account`, and succeeds; the created employee has no password.
9. A write without the header is rejected with `urn:hrpayroll:problem:csrf-refused`, changes nothing and leaves the session intact.
10. First Officer sequence (below): refused before the link, then signs in as `PAYROLL_OFFICER`.
11. Logout is a CSRF-protected POST, follows the provider logout and returns to the signed-out sign-in screen. The response does not delete the cookies; the server has revoked the session.
12. The whole cookie jar captured before logout, replayed from outside and in a fresh browser, gets 401 on reads, writes and session restore.
13. Positive control: a held sign-in that nothing cancels is completed by the server from outside the browser.
14. A newer sign-in start cancels a pending one; the server refuses its callback.
15. "Sign out of the sign-in service" cancels a pending sign-in the same way.
16. A newer sign-in start revokes the live session on the server, even when the newer sign-in is never completed.
17. Ordinary sign-in sends `prompt=login` and no step-up scope.
18. A browser that already has a provider session is authenticated again.
19. A stale `auth_time` is refused with no session, and the error screen offers provider sign-out.
20. A missing `auth_time` is refused the same way.
21. After the application session expires, the sign-in screen's button reaches the provider logout.
22. The same after revocation.
23. Sign out that gets 401 continues to the provider logout.
24. A lost logout response, a failed retry and a failed lookup are reported, and provider logout stays reachable.
25. Email step-up through the **Verify it is you** button returns to the email page with a new session.
26. After a newer **Sign in** click that never reached the server, the browser refuses an older sign-in's late session (both roles). This is browser-side refusal, not revocation.
27. The same for a step-up that completes late.
28. After signing in from another tab, the button answers 409, explains and restores the application.

All 28 passed locally on 2026-12-31 (disposable PostgreSQL, the provider stub, headless Chrome 159; no AWS). With server revocation deliberately
disabled in a throwaway copy, checks 11, 12, 16, 22, 23 and 24 failed; with cancellation of pending sign-ins disabled, checks 14 and 15 failed. Those
two runs predate the marker (26 checks then). The recorded runs below are older and cover checks 1 to 12.

**Also changed since the 2026-12-31 run:** Sign out now counts as done only on a 200 or a `signed-out` 401, an unconfirmed one shows a warning with a manual
retry, and the provider logout follows only a confirmed one (see [hosted-runbook.md](hosted-runbook.md#sign-out-that-cannot-be-confirmed)). That run does not
cover this behaviour, and the descriptions of checks 23 and 24 above are from before it.

Behaviour changed after those runs: the backend no longer deletes cookies on sign-out, stale-session rejection or callback responses (see [hosted-runbook.md](hosted-runbook.md#cookies-after-a-session-or-sign-in-ends)). Where an earlier run expected a cleared cookie (checks 3 and 11), its result describes the behaviour of that time.

## First-Officer provisioning sequence

1. **Operator** provisions the first Admin from outside the application (operator-only, with evidence and attestation; the application cannot create an Admin).
2. **Admin** signs in with their organization account and creates the Officer through the normal employee form. In hosted mode the account is created without a password.
3. A provider account is created for the intended, different person. Until linked, that person's sign-in is refused (check 10) and there is no automatic retry loop.
4. **Operator** links the provider subject to the Officer account, again with evidence and attestation. Officer links are operator-only.
5. The Officer signs in. The Admin may then link Employee accounts through the Admin API (Employee links only).

## Recorded run

2026-12-03, Chrome 158.0.8127.89 (headless, `playwright-core` 1.65.2), Windows 11, nginx 1.31 unprivileged container: 12 of 12 checks ran and
passed.

## Re-run after the TLS change (2026-12-21)

The recorded run above predates two changes: the harness's TLS handling (see Limits) and the application's session and menu changes. Run locally on 2026-12-21 (Docker, the disposable PostgreSQL, the provider stub and Chrome 159; no AWS, no credentials), the first attempt with the new TLS handling stopped, and so did the unmodified code, for two reasons that were out of date in the harness and not caused by TLS:

- **Cookie lifetime.** Check 4 expected the session cookie to last about 15 minutes. The application's cookie now carries `Max-Age=28800` (8 hours; the server decides the real end, [hosted-runbook.md](hosted-runbook.md#session-lifetime)). Check 4 and the Cognito spike's equivalent now expect 8 hours (more than 28700 s and at most 28800 s).
- **Sign out.** Sign out now lives inside the account menu and is not in the page until the menu is open. The harnesses open the menu first (`signOut` in `checks.mjs`).

After both corrections the local run passes **12 of 12** (same checks as the recorded run, Chrome 159.0.8154.112, `playwright-core` 1.65.2). The failure had hidden the checks after logout, so those ran in this run for the first time since the application changed.

Still not re-run after the TLS change: `hosted-rehearsal.mjs`, `hosted-rehearsal-clock.mjs` (both need the full Compose stack) and the Cognito spike (needs real Cognito, which was out of scope). The spike's lifetime and sign-out corrections are therefore untested; its TLS handling is covered by `tls-trust.test.mjs` and a syntax check only.

## Limits

- **TLS trust (changed 2026-12-21).** Earlier versions of every harness switched certificate validation off (`rejectUnauthorized: false`, `ignoreHTTPSErrors: true`), including the recorded run above. Each harness now trusts only the throwaway certificate it generates (`smoke/tls-trust.mjs`): Node requests use it as their only CA and verify the host name; Chrome gets `--ignore-certificate-errors-spki-list` for that certificate's public key, so any other certificate is refused. Chrome's pin does not check the host name for that one key; the host name is checked on the Node side. `smoke/tls-trust.test.mjs` guards this (`node --test smoke/tls-trust.test.mjs`, also run in CI). `trustOnly` also sets `rejectUnauthorized: true` explicitly, so a caller's `NODE_TLS_REJECT_UNAUTHORIZED=0` cannot weaken those requests (tested). The recorded run predates the change; see "Re-run after the TLS change" below.
- `return_path` is not passed, so a protected route is not restored after sign-in; the app lands on the default page.
- In the stub, the `/authorize` redirect chain is started by the app page, so Chrome counts the callback as same-site-initiated and also sends the Strict session cookie there. Check 6 therefore probes a navigation started from the provider site, which is how a real provider page behaves.
- Headless Chrome only; no Firefox or Safari.
- Live Cognito and AWS are not touched by this harness. They were exercised separately (`docs/hosted-cognito-spike.md`, the demo runbook and `docs/deployment-verification-2026-12-20.md`), each with the owner's authorization.
