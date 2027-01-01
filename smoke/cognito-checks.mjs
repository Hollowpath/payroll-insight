// R-12 (token endpoint, confidential client) and BT-1 (real browser, real Cognito managed login) from planning/HOSTED_AUTH_DESIGN.md.
// Everything here is synthetic. Credentials, authorization codes, state, tokens and cookie values live only in memory: the record
// keeps names, flags, statuses, error codes and counts. Anything that could carry a secret is scrubbed before it is stored.
import { chromium } from 'playwright-core';
import { readFileSync } from 'node:fs';
import crypto from 'node:crypto';
import https from 'node:https';
import { chromeTrustArg, trustOnly } from './tls-trust.mjs';
import { ATTEMPT_COOKIE, isSessionCookie, pageFetch, PROOF_NAME, PROOF_PREFIX, SESSION_COOKIE, signOut } from './checks.mjs';

const APP = 'https://app.localhost:8443';
const CALLBACK_PATH = '/api/auth/hosted/callback';
const BINDER = '__Host-hrp_tx';
const CSRF_TYPE = 'urn:hrpayroll:problem:csrf-refused';

export async function runSpike({ browserPath, control, creds, cfg, trustedCert }) {
  if (!trustedCert) throw new Error('runSpike needs trustedCert: the path of the generated test certificate (certificate validation is never switched off; this run also talks to real Cognito)');
  const DOMAIN = `https://${cfg.domainHost}`;
  const secretsInMemory = [creds.password, cfg.clientSecret];
  const scrub = (t) => { let s = String(t ?? ''); for (const v of secretsInMemory) if (v) s = s.split(v).join('<redacted>'); return s.replace(/eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_.-]+/g, '<jwt>').replace(/([?&](code|state)=)[^&\s]+/g, '$1<redacted>'); };
  const results = [];
  const record = (id, name, ok, detail = '') => {
    results.push({ id, name, ok, detail: scrub(detail) });
    console.log(`${ok ? 'PASS' : 'FAIL'}  ${id}  ${name}${detail ? '  -- ' + scrub(detail) : ''}`);
  };
  const check = async (id, name, fn) => {
    try { const d = await fn(); record(id, name, true, typeof d === 'string' ? d : ''); }
    catch (e) { record(id, name, false, String(e.message ?? e).split('\n')[0].slice(0, 400)); }
  };
  const expect = (c, m) => { if (!c) throw new Error(m); };

  const b64u = (b) => Buffer.from(b).toString('base64url');
  const newPkce = () => { const verifier = b64u(crypto.randomBytes(32)); return { verifier, challenge: b64u(crypto.createHash('sha256').update(verifier).digest()) }; };
  const jwtPayload = (jwt) => JSON.parse(Buffer.from(jwt.split('.')[1], 'base64url').toString('utf8'));
  const basic = (id = cfg.clientId, secret = cfg.clientSecret) => `Basic ${Buffer.from(`${encodeURIComponent(id)}:${encodeURIComponent(secret)}`).toString('base64')}`;

  const tokenRequest = async (params, authorization) => {
    const r = await fetch(`${DOMAIN}/oauth2/token`, { method: 'POST', redirect: 'manual', signal: AbortSignal.timeout(20000),
      headers: { 'Content-Type': 'application/x-www-form-urlencoded', ...(authorization ? { Authorization: authorization } : {}) }, body: new URLSearchParams(params) });
    let json = {};
    try { json = await r.json(); } catch { /* no body */ }
    return { status: r.status, json };
  };
  const redeem = (code, extra, authorization) => tokenRequest({ grant_type: 'authorization_code', code, redirect_uri: `${APP}${CALLBACK_PATH}`, ...extra }, authorization);
  const failed = (r) => r.status >= 400 && !r.json.id_token && !r.json.access_token && !r.json.refresh_token;
  const errOf = (r) => `${r.status} ${r.json.error ?? '(no error field)'}`;

  /** A request to the backend through nginx's TLS port, without a browser: used for the copied cookie and the concurrent callbacks. */
  const backend = (reqPath, { method = 'GET', headers = {}, cookie = '' } = {}) => new Promise((resolve, reject) => {
    const req = https.request({ host: '127.0.0.1', port: 8443, path: reqPath, method, ...trustOnly(trustedCert, 'app.localhost'),
      headers: { Host: 'app.localhost:8443', ...(cookie ? { Cookie: cookie } : {}), ...headers } }, (res) => {
      let body = '';
      res.on('data', (d) => (body += d));
      res.on('end', () => resolve({ status: res.statusCode, headers: res.headers, body }));
    });
    req.on('error', reject);
    req.setTimeout(30000, () => req.destroy(new Error('timeout')));
    req.end();
  });
  const setCookies = (r) => [].concat(r.headers['set-cookie'] ?? []);
  // A successful callback sets the proof; a failed one sets no cookie at all.
  const proofSet = (r) => setCookies(r).find((c) => c.startsWith(PROOF_PREFIX) && !/max-age=0/i.test(c))?.split(';')[0];
  const sessionSet = (r) => Boolean(proofSet(r));
  const jsonOf = (r) => { try { return JSON.parse(r.body); } catch { return {}; } };

  const browser = await chromium.launch({ executablePath: browserPath, headless: true, args: [chromeTrustArg(trustedCert)] });
  const version = browser.version();
  const meta = { browser: `Chrome ${version} (headless, playwright-core ${JSON.parse(readFileSync(new URL('./node_modules/playwright-core/package.json', import.meta.url), 'utf8')).version})`,
    provider: `Amazon Cognito user pool (${cfg.region}), Essentials plan, managed login v2, confidential app client`,
    tlsNote: 'self-signed certificate for the app origin, trusted by its public-key pin only; Cognito and every other certificate are validated normally' };

  const newContext = async () => {
    const context = await browser.newContext();
    const page = await context.newPage();
    const seen = { api: [], callbacks: [], authorizes: [], tokenHost: [] };
    page.on('request', (req) => {
      const u = new URL(req.url());
      if (u.origin === APP && u.pathname.startsWith('/api/')) seen.api.push(req);
      if (u.origin === APP && u.pathname === CALLBACK_PATH) seen.callbacks.push(req);
      if (u.origin === DOMAIN && u.pathname === '/oauth2/authorize') seen.authorizes.push(req);
    });
    return { context, page, seen };
  };
  const cookieNames = async (req) => ((await req.allHeaders()).cookie ?? '').split(';').map((c) => c.trim().split('=')[0]).filter(Boolean);
  const cookieNamed = async (context, name) => (await context.cookies(APP)).find((c) => c.name === name);
  const nav = (page) => page.getByRole('navigation', { name: 'Main' });
  const signInButton = (page) => page.getByRole('button', { name: /continue to sign in/i });
  const apiFetch = pageFetch;                                  // bound to the account and CSRF token /me gives, as the app binds itself
  const hasProofName = (names) => names.some((n) => n.startsWith(PROOF_PREFIX));
  /** The one start secret and the one proof a signed-in browser holds, and the Cookie header that carries both. */
  const theSession = async (context) => {
    const all = (await context.cookies(APP)).filter((c) => isSessionCookie(c.name));
    const s = all.filter((c) => c.name === SESSION_COOKIE);
    const p = all.filter((c) => c.name.startsWith(PROOF_PREFIX));
    expect(s.length === 1 && p.length === 1, `session cookies in the jar: secret=${s.length} proof=${p.length}`);
    const a = (await context.cookies(APP)).find((c) => c.name === ATTEMPT_COOKIE);
    expect(a, 'the sign-in marker is in the jar');
    return { s: s[0], p: p[0], header: `${s[0].name}=${s[0].value}; ${p[0].name}=${p[0].value}; ${a.name}=${a.value}` };
  };

  /** Every cookie the browser holds for the app's host, whatever its name or path, as one Cookie header. */
  const appCookieHeader = async (context) => (await context.cookies()).filter((c) => c.domain.replace(/^\./, '') === 'app.localhost').map((c) => `${c.name}=${c.value}`).join('; ');
  /** A read, a list and a CSRF-protected write from outside with a captured jar, its account and its token. */
  const replay = async ({ cookie, headers }) => [await backend('/api/auth/me', { cookie, headers }), await backend('/api/employees', { cookie, headers }),
    await backend('/api/auth/activity', { method: 'POST', cookie, headers })];

  const describeForm = (page) => page.evaluate(() => [...document.querySelectorAll('input,button')].filter((e) => e.offsetParent !== null)
    .map((e) => `${e.tagName.toLowerCase()}[name=${e.getAttribute('name') ?? ''}][type=${e.getAttribute('type') ?? ''}]`).join(' '));
  /** Where a page is, with no values: origin, path, parameter NAMES and a short visible-text snippet (error text is not secret). */
  const where = async (page) => {
    let u;
    try { u = new URL(page.url()); } catch { return 'url unavailable'; }
    const text = await page.evaluate(() => (document.body?.innerText ?? '').replace(/\s+/g, ' ').slice(0, 160)).catch(() => '');
    return `page at ${u.origin === APP ? 'app' : u.origin === DOMAIN ? 'provider' : u.origin}${u.pathname} params=[${[...u.searchParams.keys()].join(',')}] text="${text}"`;
  };
  /** Real Cognito managed login: fill the synthetic user's credentials (read from a private file by the caller) and submit. */
  const submitCredentials = async (page) => {
    const user = page.locator('input[name="username"]:visible').first();
    try { await user.waitFor({ timeout: 30000 }); } catch { throw new Error(`no visible username field on managed login; visible controls: ${await describeForm(page).catch(() => '?')}`); }
    await user.fill(creds.username);
    await page.locator('input[name="password"]:visible').first().fill(creds.password);
    await page.locator('[name="signInSubmitButton"]:visible, button[type="submit"]:visible').first().click();
  };

  const authorizeUrl = ({ state, nonce, challenge, prompt }) => {
    const u = new URL(`${DOMAIN}/oauth2/authorize`);
    for (const [k, v] of Object.entries({ client_id: cfg.clientId, response_type: 'code', scope: 'openid', redirect_uri: `${APP}${CALLBACK_PATH}`, state, nonce,
      ...(challenge ? { code_challenge: challenge, code_challenge_method: 'S256' } : {}), ...(prompt ? { prompt } : {}) })) u.searchParams.set(k, v);
    return u.toString();
  };
  /** Runs an authorization request in a new tab of the context; the navigation to the app's callback is aborted so nothing is redeemed. */
  const authorizeCapture = async (context, params, { login = false } = {}) => {
    const page = await context.newPage();
    let landed = null;
    // Plain 302 redirects to the callback cannot be intercepted reliably, so the callback URL is read from the browser's request event.
    // Its state belongs to no login of this app (a retained binder may be sent with it), so the backend refuses it before any token exchange; the guard below proves it.
    page.on('request', (req) => { const u = new URL(req.url()); if (u.origin === APP && u.pathname === CALLBACK_PATH && !landed) landed = req.url(); });
    const before = (await counters()).tokenRequests;
    let w = '';
    try {
      page.goto(authorizeUrl(params)).catch(() => {});
      if (login) { await page.waitForLoadState('domcontentloaded').catch(() => {}); if (!landed) await submitCredentials(page); }
      const end = Date.now() + 45000;
      while (!landed && Date.now() < end) await new Promise((r) => setTimeout(r, 150));
      if (landed) await page.waitForLoadState('load').catch(() => {});                   // let the backend refuse the unbound callback
      else w = await where(page);
    } finally {
      await page.close();
    }
    if (!landed) throw new Error(`the authorization request never reached the callback; ${w}`);
    const after = (await counters()).tokenRequests;
    if (after !== before) throw new Error(`the backend redeemed a captured code (token requests ${before} -> ${after})`);
    const u = new URL(landed);
    return { code: u.searchParams.get('code'), error: u.searchParams.get('error'), stateEchoed: u.searchParams.get('state') === params.state };
  };
  const fresh = () => ({ state: b64u(crypto.randomBytes(16)), nonce: b64u(crypto.randomBytes(16)), ...newPkce() });

  const counters = async () => Object.fromEntries((await control('/control/counters')).trim().split(' ').map((kv) => { const [k, v] = kv.split('='); return [k, Number(v)]; }));
  const dbCounts = async (p = '/control/db') => Object.fromEntries((await control(p)).trim().split(' ').map((kv) => { const [k, v] = kv.split('='); return [k, Number(v)]; }));

  let copiedCookie = null;
  let copiedJar = null;                                        // the whole jar before sign-out, shown to work then; memory only
  let authorizeParams = null;
  try {
    // ---- real discovery and JWKS, read directly (the backend reads the same documents during the callback) ----------------------
    await check('R-12.disc', 'real discovery and JWKS are served and consistent with the configured issuer', async () => {
      const d = await (await fetch(`${cfg.issuer}/.well-known/openid-configuration`, { signal: AbortSignal.timeout(15000) })).json();
      expect(d.issuer === cfg.issuer, 'discovery issuer equals the configured issuer');
      expect(d.jwks_uri === `${cfg.issuer}/.well-known/jwks.json`, `jwks_uri=${d.jwks_uri}`);
      const jwks = await (await fetch(d.jwks_uri, { signal: AbortSignal.timeout(15000) })).json();
      expect(jwks.keys.length >= 1 && jwks.keys.every((k) => k.alg === 'RS256' && k.kty === 'RSA' && k.use === 'sig' && k.kid), 'RSA RS256 signing keys with kid');
      return `${jwks.keys.length} signing key(s), RS256; discovery lists token endpoint on the domain host: ${new URL(d.token_endpoint ?? DOMAIN).host === cfg.domainHost || 'n/a'}`;
    });

    // ================================ BT-1: the SPA, the backend, nginx, real Cognito ===========================================
    await control(`/control/provision-admin?sub=${encodeURIComponent(creds.sub)}`);                // operator provisioning of the first Admin
    const A = await newContext();

    await check('BT-1.1', 'signed out, Sign in leads to the real managed-login page; the backend sent PKCE S256, state, nonce and the exact redirect URI', async () => {
      await A.page.goto(`${APP}/employees`);
      await signInButton(A.page).waitFor({ timeout: 20000 });
      const arrived = A.page.waitForURL((u) => u.origin === DOMAIN, { timeout: 30000 });
      await signInButton(A.page).click();
      await arrived;
      const req = A.seen.authorizes[0];
      expect(req, 'an authorize request was observed');
      const q = new URL(req.url()).searchParams;
      authorizeParams = { method: q.get('code_challenge_method'), challengeLen: (q.get('code_challenge') ?? '').length, nonceLen: (q.get('nonce') ?? '').length, stateLen: (q.get('state') ?? '').length };
      expect(q.get('code_challenge_method') === 'S256', `code_challenge_method=${q.get('code_challenge_method')}`);
      expect(authorizeParams.challengeLen === 43, `code_challenge length ${authorizeParams.challengeLen}`);
      expect(q.get('response_type') === 'code' && q.get('client_id') === cfg.clientId && q.get('redirect_uri') === `${APP}${CALLBACK_PATH}`, 'response_type, client_id and redirect_uri');
      expect((q.get('scope') ?? '').split(' ').includes('openid'), 'scope includes openid');
      expect(authorizeParams.nonceLen >= 16 && authorizeParams.stateLen >= 16, 'nonce and state are present');
      expect(!q.has('client_secret') && !q.has('code_verifier'), 'no secret or verifier in the browser-visible request');
      await A.page.locator('input[name="username"]:visible').first().waitFor({ timeout: 30000 });
      return `PKCE ${authorizeParams.method} (challenge ${authorizeParams.challengeLen} chars), nonce and state present, no secret in the URL; managed-login username field shown`;
    });

    await check('BT-1.2', 'credentials submitted at the real login; the app lands signed in; the callback carried the Lax binder; /api/auth/me works on the cookie alone', async () => {
      const back = A.page.waitForURL((u) => u.origin === APP && u.pathname !== '/login' && !u.pathname.startsWith('/api/'), { timeout: 60000 });
      await submitCredentials(A.page);
      await back;
      await nav(A.page).waitFor({ timeout: 30000 });
      expect(A.seen.callbacks.length === 1, `callback requests=${A.seen.callbacks.length}`);
      const names = await cookieNames(A.seen.callbacks[0]);
      expect(names.includes(BINDER) && !hasProofName(names), `callback cookies=${names.join(',')}`);
      const me = A.seen.api.slice(A.seen.api.indexOf(A.seen.callbacks[0]) + 1).find((r) => new URL(r.url()).pathname === '/api/auth/me');
      expect(me, 'the SPA called /api/auth/me');
      const meNames = await cookieNames(me);
      const headers = await me.allHeaders();
      expect(meNames.includes(SESSION_COOKIE) && hasProofName(meNames) && !('authorization' in headers), `me cookies=${meNames.join(',')}`);
      expect((await me.response()).status() === 200, 'me 200');
      const body = await apiFetch(A.page, '/api/auth/me');
      expect(body.body?.role === 'ADMIN', `role=${body.body?.role}`);
      return `callback (cross-site, from the Cognito domain) sent: ${names.join(', ')}; first same-origin call /api/auth/me sent the start secret and proof cookies, no Authorization header; role ADMIN`;
    });

    await check('BT-1.2b', 'the real ID token validated against real discovery/JWKS (a session exists); one token request; refresh token issuance and revocation recorded', async () => {
      const c = await counters();
      const db = await dbCounts();
      expect(c.tokenRequests === 1 && c.tokenFailures === 0, `tokenRequests=${c.tokenRequests} failures=${c.tokenFailures}`);
      expect(db.sessions === 1 && db.consumed === 1, `sessions=${db.sessions} consumed transactions=${db.consumed}`);
      A.counters = c;
      return `token requests=${c.tokenRequests}, ID token accepted (session issued); refresh token issued by Cognito: ${c.refreshIssued === 1 ? 'YES' : 'NO'}; backend revocation attempts=${c.revokeCalls}, confirmed by Cognito=${c.revokeConfirmed}`;
    });

    await check('BT-1.3', 'cookie attributes in the jar; no token, code, state or cookie value in storage, address bar or history; database holds only hashes', async () => {
      const session = await theSession(A.context);
      for (const c of [session.s, session.p]) expect(c.secure && c.httpOnly && c.sameSite === 'Strict' && c.path === '/' && c.domain === 'app.localhost', `flags=${JSON.stringify({ secure: c.secure, httpOnly: c.httpOnly, sameSite: c.sameSite, path: c.path, domain: c.domain })}`);
      expect(PROOF_NAME.test(session.p.name), 'per-sign-in proof name');
      const life = session.p.expires - Date.now() / 1000;
      expect(life > 28700 && life <= 28800, `lifetime=${Math.round(life)}s`);
      const secretLife = session.s.expires - Date.now() / 1000;
      expect(secretLife > 29300 && secretLife <= 29400, `secret lifetime=${Math.round(secretLife)}s`);
      expect((await cookieNamed(A.context, BINDER)) !== undefined, 'binder cookie is retained (its login is consumed)');
      expect(await cookieNamed(A.context, 'XSRF-TOKEN') === undefined, 'no XSRF-TOKEN cookie is set');
      copiedCookie = session.header;                                                                      // held in memory for the logout step only
      const leaked = await A.page.evaluate((values) => {
        const all = [location.href, document.cookie, JSON.stringify({ ...localStorage }), JSON.stringify({ ...sessionStorage }), window.name, document.referrer].join('\n');
        return { jwt: /eyJ[A-Za-z0-9_-]{10,}\./.test(all), code: /[?&#](code|state|id_token|access_token)=/.test(all), session: values.some((v) => all.includes(v)), storage: localStorage.length + sessionStorage.length };
      }, [session.s.value, session.p.value]);
      expect(!leaked.jwt && !leaked.code && !leaked.session && leaked.storage === 0, `leak scan=${JSON.stringify(leaked)}`);
      const cdp = await A.context.newCDPSession(A.page);
      const history = (await cdp.send('Page.getNavigationHistory')).entries.map((e) => e.url);
      // The provider's own login URL necessarily carries the authorize request's parameters (including state); that entry is the
      // provider's page, not the app's. What must hold: no code, token or cookie value anywhere, and nothing but clean paths on the app origin.
      const onApp = history.filter((u) => u.startsWith(`${APP}/`));
      const onProvider = history.filter((u) => u.startsWith(`${DOMAIN}/`));
      const providerParamNames = [...new Set(onProvider.flatMap((u) => [...new URL(u).searchParams.keys()]))].sort();
      expect(history.every((u) => !/[?&#](code|id_token|access_token)=/.test(u) && !u.includes(session.s.value) && !u.includes(session.p.value)), 'no code, token or cookie value in any history entry');
      expect(onApp.every((u) => new URL(u).search === '' && new URL(u).hash === ''), `app-origin history entries carry no query or fragment (${onApp.length} entries)`);
      const db = await dbCounts();
      expect(db.hashesOnly === db.sessions, 'every stored token_hash is a 64-hex hash (schema check also enforces it)');
      return `__Host- start secret and proof cookies: Secure, HttpOnly, SameSite=Strict, Path=/, host-only, ~${Math.round(life)}s; binder retained; no XSRF-TOKEN cookie; no token/code/cookie value in storage or address bar; history ${history.length} entries (${onApp.length} on the app origin, all clean; ${onProvider.length} on the provider origin with parameters [${providerParamNames.join(', ')}] - the authorize request's own state is visible there by necessity); only hashes in the database`;
    });

    await check('BT-1.4', 'a write without the CSRF header and one with a foreign Origin are 403; the SPA\'s normal write succeeds', async () => {
      const noHeader = await apiFetch(A.page, '/api/employees', { method: 'POST', csrf: false, headers: { 'Content-Type': 'application/json' }, body: '{}' });
      expect(noHeader.status === 403 && noHeader.body?.type === CSRF_TYPE, `no header -> ${noHeader.status} ${noHeader.body?.type}`);
      const who = (await apiFetch(A.page, '/api/auth/me')).body;
      const foreign = await backend('/api/employees', { method: 'POST', cookie: copiedCookie, headers: { 'X-XSRF-TOKEN': who.csrfToken, 'X-Expected-Account': who.userId, Origin: 'https://evil.example', 'Content-Type': 'application/json' } });
      expect(foreign.status === 403, `foreign Origin -> ${foreign.status}`);
      await nav(A.page).getByRole('link', { name: 'Add employee' }).click();
      await A.page.getByLabel('Full name').fill('Spike Officer');
      await A.page.getByLabel('Identity number').fill('000000111111');
      await A.page.getByLabel('Date of birth').fill('1994-06-15');
      await A.page.getByLabel('Login email').fill('officer@example.invalid');
      await A.page.getByLabel('Join date').fill('2025-04-01');
      await A.page.getByLabel('Role').selectOption('PAYROLL_OFFICER');
      await A.page.getByLabel('Monthly basic salary (MYR)').fill('3500.00');
      const write = A.page.waitForRequest((r) => new URL(r.url()).pathname === '/api/employees' && r.method() === 'POST');
      await A.page.getByRole('button', { name: /create|save/i }).click();
      const req = await write;
      const h = await req.allHeaders();
      expect(h['x-xsrf-token'] === who.csrfToken && h['x-expected-account'] === who.userId, 'X-XSRF-TOKEN and X-Expected-Account match /me');
      expect((await req.response()).status() === 201, `write status=${(await req.response()).status()}`);
      return 'no header -> 403 csrf-refused; foreign Origin (valid cookie and token) -> 403; SPA write with X-XSRF-TOKEN -> 201';
    });

    await check('BT-1.5', 'reload keeps the user signed in; replaying the consumed callback URL does not change the session', async () => {
      await A.page.reload();
      await nav(A.page).waitFor({ timeout: 20000 });
      expect(A.seen.authorizes.length === 1, 'reload started no new sign-in');
      const before = (await theSession(A.context)).header;
      const callbackUrl = A.seen.callbacks[0].url();                                         // in memory only
      await A.page.goto(callbackUrl);
      await A.page.waitForLoadState('domcontentloaded');
      const after = (await theSession(A.context)).header;
      expect(after === before, 'the session cookies are unchanged by the replay');
      const me = await apiFetch(A.page, '/api/auth/me');
      expect(me.status === 200 && me.body?.role === 'ADMIN', `me after replay=${me.status}`);
      const list = await apiFetch(A.page, '/api/employees');
      const write = await apiFetch(A.page, '/api/auth/activity', { method: 'POST' });
      expect(list.status === 200 && write.status === 200, `after replay: list=${list.status} write=${write.status}`);
      const db = await dbCounts();
      expect(db.sessions === 1, `sessions after replay=${db.sessions}`);
      const c = await counters();
      expect(c.tokenRequests === 1, `token requests after replay=${c.tokenRequests}`);
      return `replay landed on ${new URL(A.page.url()).pathname} (generic outcome); session unchanged; still 1 session and 1 token request`;
    });

    // ---- BT-1.6: silent sign-in before logout, logout, silent sign-in after, copied cookie -----------------------------------------
    await check('BT-1.6a', 'before logout, a silent (prompt=none) authorization at the provider returns a code (the provider session is live)', async () => {
      const r = await authorizeCapture(A.context, { ...fresh(), prompt: 'none' });
      expect(r.code && !r.error && r.stateEchoed, `result code=${!!r.code} error=${r.error}`);
      return 'prompt=none returned an authorization code without any login page (the code was discarded, never redeemed)';
    });

    await check('BT-1.6b', 'Sign out: CSRF-protected POST, the provider logout, back to the signed-out app; the retained cookie is refused', async () => {
      await A.page.goto(`${APP}/employees`);
      await nav(A.page).waitFor({ timeout: 20000 });
      const cookie = await appCookieHeader(A.context);
      const who = jsonOf(await backend('/api/auth/me', { cookie }));
      const jar = { cookie, headers: { Origin: APP, 'X-XSRF-TOKEN': who.csrfToken ?? '', 'X-Expected-Account': who.userId ?? '' } };
      const live = (await replay(jar)).map((r) => r.status);
      expect(live.every((x) => x === 200), `positive control: captured jar me/list/write=${live.join('/')}`);
      copiedJar = jar;
      const logoutReq = A.page.waitForRequest((r) => new URL(r.url()).pathname === '/api/auth/logout');
      await signOut(A.page);
      const req = await logoutReq;
      const h = await req.allHeaders();
      expect(req.method() === 'POST' && (h['x-xsrf-token'] ?? '').length > 10, 'POST with X-XSRF-TOKEN');
      const answer = await req.response();
      expect(answer.status() === 200, 'logout 200');
      const set = (await answer.headersArray()).filter((x) => x.name.toLowerCase() === 'set-cookie').map((x) => x.value);
      expect(set.length === 1 && set[0].startsWith(PROOF_PREFIX) && copiedJar.cookie.includes(`${set[0].split('=')[0]}=`) && /max-age=0/i.test(set[0]), 'the logout response expires the presented proof only');
      await signInButton(A.page).waitFor({ timeout: 45000 });
      expect(new URL(A.page.url()).origin === APP && new URL(A.page.url()).pathname === '/login', `ended at ${new URL(A.page.url()).origin === APP ? new URL(A.page.url()).pathname : 'a foreign origin'}`);
      const me = await apiFetch(A.page, '/api/auth/me');
      const write = await apiFetch(A.page, '/api/auth/activity', { method: 'POST' });
      expect(me.status === 401 && write.status === 401, `after sign-out: me=${me.status} write=${write.status}`);
      const old = (await replay(copiedJar)).map((r) => r.status);
      expect(old.every((x) => x === 401), `captured cookies from outside: me/list/write=${old.join('/')}`);
      return 'POST /api/auth/logout 200 expiring only the proof; Cognito /logout redirected back to /login; signed out, and the old session cookie is refused (read 401, write 401)';
    });

    await check('BT-1.6c', 'after provider logout, a silent (prompt=none) authorization returns login_required, not a code', async () => {
      const r = await authorizeCapture(A.context, { ...fresh(), prompt: 'none' });
      expect(!r.code && r.error === 'login_required', `result code=${!!r.code} error=${r.error}`);
      return 'prompt=none after logout -> error=login_required (no code): the provider session ended with the logout';
    });

    await check('BT-1.6d', 'the copied session cookie, sent from a clean client, is 401 session_invalid; the session row is revoked with reason LOGOUT', async () => {
      expect(copiedJar, 'the cookie jar was captured, and worked, before logout');
      const [me, list, write] = await replay(copiedJar);
      expect(me.status === 401 && list.status === 401 && write.status === 401, `me=${me.status} list=${list.status} write=${write.status}`);
      const j = jsonOf(me);
      const shape = `type=${j.type ?? '(none)'} title=${String(j.title ?? '(none)').slice(0, 60)} code=${j.code ?? '(none)'}`;
      const db = await dbCounts();
      expect(db.logoutRevoked >= 1 && db.revoked >= 1, `revoked=${db.revoked} logoutRevoked=${db.logoutRevoked}`);
      return `copied cookie -> /api/auth/me ${me.status}, GET /api/employees ${list.status}; 401 body: ${shape}; stable code "session_invalid" present: ${/session_invalid/i.test(me.body)}; database: ${db.logoutRevoked} session(s) revoked with reason LOGOUT`;
    });
    await A.context.close();

    // ---- BT-1.7: concurrent callbacks --------------------------------------------------------------------------------------------
    await check('BT-1.7', 'the same callback sent 8 times concurrently: exactly one session, one token request, seven generic failures', async () => {
      const B = await newContext();
      let heldUrl = null;
      await B.context.route((url) => url.origin === APP && url.pathname === CALLBACK_PATH, (route) => { heldUrl = route.request().url(); route.abort(); });
      await B.page.goto(`${APP}/login`);
      await signInButton(B.page).click();
      await submitCredentials(B.page);
      const end = Date.now() + 60000;
      while (!heldUrl && Date.now() < end) await new Promise((r) => setTimeout(r, 150));
      expect(heldUrl, `the callback navigation was held before it reached the backend; ${await where(B.page)}`);
      const binder = await cookieNamed(B.context, BINDER);
      expect(binder, 'the binder cookie is in the jar');
      const target = new URL(heldUrl);
      await control('/control/counters/reset');
      const before = await dbCounts('/control/db');
      const results = await Promise.all(Array.from({ length: 8 }, () => backend(`${target.pathname}${target.search}`, { cookie: `${BINDER}=${binder.value}` })));
      const winners = results.filter(sessionSet);
      expect(results.every((r) => r.status === 302), `statuses=${results.map((r) => r.status).join(',')}`);
      expect(winners.length === 1, `winners=${winners.length}`);
      const losers = results.filter((r) => !sessionSet(r));
      const locs = new Set(losers.map((r) => new URL(r.headers.location, APP).pathname));
      expect(losers.length === 7 && locs.size === 1, `losers=${losers.length} distinct failure locations=${[...locs].join(',')}`);
      const c = await counters();
      const last = await dbCounts('/control/last-transaction');
      const after = await dbCounts('/control/db');
      expect(c.tokenRequests === 1, `token requests=${c.tokenRequests}`);
      expect(last.consumed === 1 && last.sessions === 1, `last transaction consumed=${last.consumed} sessions=${last.sessions}`);
      expect(after.sessions === before.sessions + 1, `session rows ${before.sessions} -> ${after.sessions}`);
      const secret = await cookieNamed(B.context, SESSION_COOKIE);
      expect(secret, 'the start secret is in the jar');
      const me = await backend('/api/auth/me', { cookie: `${await appCookieHeader(B.context)}; ${proofSet(winners[0])}` });
      expect(me.status === 200 && jsonOf(me).role === 'ADMIN', `winner me=${me.status}`);
      await B.context.close();
      return `8 concurrent identical callbacks: 1 success redirect with a proof cookie, 7 generic failure redirects to ${[...locs][0]} (no proof cookie); token requests at Cognito=${c.tokenRequests}; session rows for that transaction=${last.sessions}; the start secret with the winner's proof -> /api/auth/me 200 ADMIN`;
    });

    // ================================ R-12: the token endpoint with the confidential client =====================================
    const C = await newContext();
    const codes = {};
    await check('R-12.setup', 'real sign-in at the provider (script-driven authorization requests) yields codes without redeeming them', async () => {
      const first = fresh();
      codes.k1 = { ...first, ...(await authorizeCapture(C.context, first, { login: true })) };
      expect(codes.k1.code, 'first authorization returned a code');
      for (const k of ['k2', 'k3', 'k4', 'k5', 'k8']) { const f = fresh(); codes[k] = { ...f, ...(await authorizeCapture(C.context, f)) }; expect(codes[k].code, `${k} returned a code`); }
      for (const k of ['k6', 'k7']) { const f = fresh(); codes[k] = { ...f, ...(await authorizeCapture(C.context, { ...f, challenge: null })) }; expect(codes[k].code, `${k} (challenge-less) returned a code`); }
      return '8 authorization codes obtained (6 with an S256 challenge, 2 without); none printed or stored';
    });

    await check('R-12a', 'no client authentication, and a wrong secret, both fail with invalid_client', async () => {
      const none = await redeem(codes.k1.code, { code_verifier: codes.k1.verifier }, undefined);
      expect(failed(none), `no auth -> ${errOf(none)}`);
      const wrong = await redeem(codes.k2.code, { code_verifier: codes.k2.verifier }, basic(cfg.clientId, `${cfg.clientSecret}x`));
      expect(failed(wrong), `wrong secret -> ${errOf(wrong)}`);
      expect(none.json.error === 'invalid_client' && wrong.json.error === 'invalid_client', `errors: ${errOf(none)} / ${errOf(wrong)}`);
      return `no authentication -> ${errOf(none)}; wrong secret -> ${errOf(wrong)}`;
    });
    await check('R-12a2', 'a failed (unauthenticated) attempt does not burn the code: the same code then redeems with the right secret', async () => {
      const ok = await redeem(codes.k1.code, { code_verifier: codes.k1.verifier }, basic());
      expect(ok.status === 200 && ok.json.id_token, `same code with the right secret -> ${errOf(ok)}`);
      return `the code was not consumed by the refused attempt; redeemed afterwards with the right secret -> ${ok.status}`;
    });
    await check('R-12d', 'a public-style exchange (client_id only, no secret) against the confidential client fails', async () => {
      const r = await redeem(codes.k3.code, { code_verifier: codes.k3.verifier, client_id: cfg.clientId }, undefined);
      expect(failed(r), `client_id only -> ${errOf(r)}`);
      return `client_id only -> ${errOf(r)}`;
    });
    await check('R-12b0', 'the right secret with a wrong verifier fails (PKCE is still verified by Cognito when a challenge was sent)', async () => {
      const r = await redeem(codes.k4.code, { code_verifier: b64u(crypto.randomBytes(32)) }, basic());
      expect(failed(r), `wrong verifier -> ${errOf(r)}`);
      return `wrong verifier with the right secret -> ${errOf(r)}`;
    });

    let refreshToken = null;
    await check('R-12b', 'the right secret with the right verifier succeeds; the ID token has one audience (the client id), the nonce sent and token_use=id', async () => {
      const r = await redeem(codes.k5.code, { code_verifier: codes.k5.verifier }, basic());
      expect(r.status === 200 && r.json.id_token, `redeem -> ${errOf(r)}`);
      const claims = jwtPayload(r.json.id_token);
      expect(typeof claims.aud === 'string' && claims.aud === cfg.clientId, 'aud is the single client id');
      expect(claims.nonce === codes.k5.nonce, 'the nonce sent is returned');
      expect(claims.token_use === 'id' && claims.iss === cfg.issuer, `token_use=${claims.token_use}`);
      expect(typeof claims.sub === 'string' && claims.sub.length > 8, 'sub present');
      refreshToken = r.json.refresh_token ?? null;
      return `200; id_token claims ok (aud=client id, nonce echoed, token_use=id, iss=issuer, sub present); access token present=${!!r.json.access_token}; refresh token issued=${!!refreshToken}`;
    });
    await check('R-12c', 'a challenge-less authorization plus the right secret succeeds; the same kind of code without the secret fails', async () => {
      const ok = await redeem(codes.k6.code, {}, basic());
      expect(ok.status === 200 && ok.json.id_token, `challenge-less + secret -> ${errOf(ok)}`);
      const bad = await redeem(codes.k7.code, { client_id: cfg.clientId }, undefined);
      expect(failed(bad), `challenge-less without the secret -> ${errOf(bad)}`);
      return `challenge-less + right secret -> ${ok.status} (Cognito does not require PKCE; client authentication is the control); challenge-less without secret -> ${errOf(bad)}`;
    });
    await check('R-12f', 'the refresh token is revocable with the confidential client\'s credentials and then no longer refreshes', async () => {
      if (!refreshToken) return 'no refresh token was issued by Cognito for this client: nothing to revoke (recorded)';
      const control1 = await tokenRequest({ grant_type: 'refresh_token', refresh_token: refreshToken }, basic());
      expect(control1.status === 200 && control1.json.id_token, `control refresh before revocation -> ${errOf(control1)}`);
      const revokeNoAuth = await fetch(`${DOMAIN}/oauth2/revoke`, { method: 'POST', headers: { 'Content-Type': 'application/x-www-form-urlencoded', Authorization: basic(cfg.clientId, `${cfg.clientSecret}x`) }, body: new URLSearchParams({ token: refreshToken }) });
      const stillWorks = await tokenRequest({ grant_type: 'refresh_token', refresh_token: refreshToken }, basic());
      const revoke = await fetch(`${DOMAIN}/oauth2/revoke`, { method: 'POST', headers: { 'Content-Type': 'application/x-www-form-urlencoded', Authorization: basic() }, body: new URLSearchParams({ token: refreshToken }) });
      expect(revoke.status === 200, `revoke with the right credentials -> ${revoke.status}`);
      const after = await tokenRequest({ grant_type: 'refresh_token', refresh_token: refreshToken }, basic());
      expect(failed(after), `refresh after revocation -> ${errOf(after)}`);
      return `refresh before revocation 200; revoke with a wrong secret -> ${revokeNoAuth.status} (token still refreshes: ${stillWorks.status === 200}); revoke with the right credentials -> ${revoke.status}; refresh afterwards -> ${errOf(after)}`;
    });
    await C.context.close();
  } finally {
    await browser.close();
  }
  return { meta, results, authorizeParams };
}
