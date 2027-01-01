// The browser checks. Everything is synthetic. Evidence recorded here is names, flags, statuses and paths only: never a cookie
// value, an authorization code, a state, a token or a subject.
import { chromium } from 'playwright-core';
import { readFileSync } from 'node:fs';
import https from 'node:https';
import { chromeTrustArg, trustOnly } from './tls-trust.mjs';

// Defaults are the two-port local smoke test (docs/hosted-smoke-test.md); the container rehearsal passes its own origins.
let APP = 'https://app.localhost:8443';
let IDP = 'https://127.0.0.1:9443';
// A session is two cookies: the start secret S (written only by the sign-in start) and a proof P with a per-sign-in name (set only by a
// successful callback). Neither authenticates without the other, nor without the sign-in marker: a script-written, non-secret cookie the app
// renews on each click of Sign in (frontend/src/attempt.ts). The server reads it and never sets it, so a changed marker is a refusal of what the
// BROWSER now sends, not a revocation: claims of server revocation replay the whole jar captured earlier, old marker included.
export const ATTEMPT_COOKIE = '__Host-hrp_attempt';
export const SESSION_COOKIE = '__Host-hrp_session';
export const PROOF_PREFIX = '__Host-hrp_p_';
export const PROOF_NAME = /^__Host-hrp_p_[A-Za-z0-9_-]+$/;
export const isSessionCookie = (name) => name === SESSION_COOKIE || name.startsWith(PROOF_PREFIX);
const LOGIN = '/api/auth/hosted/login';
const BINDER = '__Host-hrp_tx';
const ACCOUNT_TYPE = 'urn:hrpayroll:problem:account-changed';
const CSRF_TYPE = 'urn:hrpayroll:problem:csrf-refused';
const LIVE_TYPE = 'urn:hrpayroll:problem:session-live';
const LOOKUP = '/api/auth/hosted/provider-logout';
const PROVIDER_COOKIE = 'stub_provider_session';                          // HostedRehearsalStub.ProviderSessions.COOKIE
const SERVICE_BUTTON = 'Sign out of the sign-in service';
const UNCONFIRMED = 'Sign-out could not be confirmed. Your session may still be active.';
const RETRY_SIGN_OUT = 'Try sign-out again';
const LOOKUP_FAILED = 'Sign-out of the sign-in service could not be started. Please try again.';
const STILL_SIGNED_IN = 'You are still signed in to Payroll Insight here. To sign out, use Sign out in the account menu.';

/** Signs out through the account menu: Sign out lives inside it and is only in the page once the menu is open (wide screens). */
export async function signOut(page) {
  const out = page.getByRole('button', { name: 'Sign out', exact: true });   // not "Sign out of the sign-in service"
  if (!(await out.isVisible().catch(() => false))) await page.getByRole('button', { name: /account menu/i }).click();
  await out.click();
}

/**
 * A same-origin request from inside the page, bound the way the app binds its own: X-Expected-Account (and, for an unsafe method,
 * X-XSRF-TOKEN) taken from /api/auth/me just before. Signed out, neither is sent. `bind: false` omits the account, `csrf: false` the
 * token; a header the caller supplies is never overwritten. The token stays inside the page.
 */
export const pageFetch = (page, path, init = {}) => page.evaluate(async ([p, i]) => {
  const { bind = true, csrf = true, ...rest } = i;
  const headers = { ...(rest.headers ?? {}) };
  const me = await fetch('/api/auth/me', { credentials: 'same-origin' });
  if (me.ok) {
    const who = await me.json();
    if (bind) headers['X-Expected-Account'] ??= who.userId;
    if (csrf && !['GET', 'HEAD'].includes(rest.method ?? 'GET')) headers['X-XSRF-TOKEN'] ??= who.csrfToken;
  }
  const r = await fetch(p, { credentials: 'same-origin', ...rest, headers });
  let body = null;
  try { body = await r.json(); } catch { /* no body */ }
  return { status: r.status, body };
}, [path, init]);

export async function runChecks({ browserPath, control, app, idp, launchArgs = [], trustedCert, loginFetchSites }) {
  if (!trustedCert) throw new Error('runChecks needs trustedCert: the path of the generated test certificate (certificate validation is never switched off)');
  if (app) APP = app;
  if (idp) IDP = idp;
  const results = [];
  // Values the proxy and service logs must never contain. Held in memory for the caller's log check; never written to the report.
  const sensitive = new Set();
  const record = (name, ok, detail = '') => {
    results.push({ name, ok, detail });
    console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? '  -- ' + detail : ''}`);
  };
  const check = async (name, fn) => {
    try {
      const detail = await fn();
      record(name, true, typeof detail === 'string' ? detail : '');
    } catch (e) {
      record(name, false, String(e.message ?? e).split('\n')[0].slice(0, 300));
    }
  };
  const expect = (cond, message) => { if (!cond) throw new Error(message); };

  const browser = await chromium.launch({ executablePath: browserPath, headless: true, args: [...launchArgs, chromeTrustArg(trustedCert)] });
  const version = browser.version();
  const meta = { browser: `Chromium-based Chrome ${version} (headless, driven by playwright-core ${JSON.parse(readFileSync(new URL('./node_modules/playwright-core/package.json', import.meta.url), 'utf8')).version})`, tlsNote: 'self-signed certificate trusted by its public-key pin only (Chrome --ignore-certificate-errors-spki-list); every other certificate is validated normally' };

  /** A signed-out browser context that logs the shape of every request (names and paths only). */
  const newContext = async () => {
    const context = await browser.newContext();
    const page = await context.newPage();
    const seen = { api: [], callbacks: [], authorizes: [], logouts: [], bearer: 0 };
    page.on('request', (req) => {
      const u = new URL(req.url());
      if (u.origin === APP && u.pathname.startsWith('/api/')) {
        seen.api.push(req);
      }
      if (u.origin === APP && u.pathname === '/api/auth/hosted/callback') seen.callbacks.push(req);
      if (u.origin === IDP && u.pathname === '/authorize') seen.authorizes.push(req);
      if (u.origin === IDP && u.pathname === '/logout') seen.logouts.push(req);
    });
    return { context, page, seen };
  };
  const cookieNames = async (req) => ((await req.allHeaders()).cookie ?? '').split(';').map((c) => c.trim().split('=')[0]).filter(Boolean);
  const cookieNamed = async (context, name) => (await context.cookies(APP)).find((c) => c.name === name);
  const signInButton = (page) => page.getByRole('button', { name: /continue to sign in/i });
  const nav = (page) => page.getByRole('navigation', { name: 'Main' });
  const apiFetch = pageFetch;
  const sessionCookies = async (context) => (await context.cookies(APP)).filter((c) => isSessionCookie(c.name));
  /** The one start secret and the one proof a signed-in browser holds (a sign-in start expires the proofs presented to it). */
  const theSession = async (context) => {
    const all = await sessionCookies(context);
    const s = all.filter((c) => c.name === SESSION_COOKIE);
    const p = all.filter((c) => c.name.startsWith(PROOF_PREFIX));
    expect(s.length === 1 && p.length === 1, `session cookies in the jar: secret=${s.length} proof=${p.length}`);
    return { s: s[0], p: p[0] };
  };
  const cookiePair = (c) => `${c.name}=${c.value}`;
  const sameSession = (a, b) => a.s.value === b.s.value && a.p.name === b.p.name && a.p.value === b.p.value;
  const hasProofName = (names) => names.some((n) => n.startsWith(PROOF_PREFIX));
  /** Every cookie the browser holds for the app's host, whatever its name or path: nothing a session may be bound to is left out. */
  const appCookies = async (context) => (await context.cookies()).filter((c) => c.domain.replace(/^\./, '') === new URL(APP).hostname);
  const cookieHeader = (cookies) => cookies.map(cookiePair).join('; ');
  /** A real authenticated read and write with the browser's own cookies, bound to the account /me names. */
  const readAndWrite = async (page) => {
    const me = await apiFetch(page, '/api/auth/me');
    const list = await apiFetch(page, '/api/employees');
    const write = await apiFetch(page, '/api/auth/activity', { method: 'POST' });
    return { me: me.status, role: me.status === 200 ? me.body.role : null, list: list.status, write: write.status };
  };
  /** After every new sign-in: the session reads and makes a CSRF-protected write. Returns its cookie (memory only). */
  const verifySignedIn = async (context, page, role) => {
    const r = await readAndWrite(page);
    expect(r.me === 200 && r.role === role && r.list === 200 && r.write === 200, `new ${role} session: me=${r.me}/${r.role} list=${r.list} write=${r.write}`);
    const session = await theSession(context);
    sensitive.add(session.s.value).add(session.p.value);
    return session;
  };
  /** Cookies the browser still holds after the session ended must be refused for reads and writes. */
  const expectRefused = async (page) => {
    const r = await readAndWrite(page);
    expect(r.me === 401 && r.list === 401 && r.write === 401, `retained cookie: me=${r.me} list=${r.list} write=${r.write}`);
  };
  /** A request from Node, outside the browser: nothing it receives (Set-Cookie included) reaches any browser context. */
  const outside = (method, pathname, headers) => new Promise((resolve, reject) => {
    const u = new URL(APP);
    const req = https.request({ host: '127.0.0.1', port: u.port, method, path: pathname, headers: { ...headers, Host: u.host }, ...trustOnly(trustedCert, u.hostname) }, (res) => {
      let body = '';
      res.on('data', (d) => (body += d));
      res.on('end', () => resolve({ status: res.statusCode, location: res.headers.location ?? '', setCookies: res.headers['set-cookie'] ?? [], body }));
    });
    req.setTimeout(20000, () => req.destroy(new Error(`${method} ${pathname} timed out`)));
    req.on('error', reject);
    req.end();
  });
  const setCookiesOf = async (response) => (await response.headersArray()).filter((h) => h.name.toLowerCase() === 'set-cookie').map((h) => h.value);
  const deletes = (setCookie) => /max-age=0|expires=thu, 01[ -]jan[ -]1970/i.test(setCookie);
  /**
   * A callback the browser has made: a successful one set only a proof, a failed one set no cookie at all (so neither deletes a cookie
   * or touches the binder or the start secret), the browser still holds the binder, and sending the same callback again with it is
   * refused with no session, so the login was consumed.
   */
  const expectConsumed = async (context, request) => {
    const response = await request.response();
    const answered = await setCookiesOf(response);
    const failed = /\/signin\/(error|not-authorized)$/.test((await response.allHeaders()).location ?? '');
    expect(answered.length === (failed ? 0 : 1) && answered.every((c) => PROOF_NAME.test(c.split('=')[0]) && !deletes(c)), `callback (${failed ? 'failed' : 'succeeded'}) set: [${answered.map((c) => c.split('=')[0])}]`);
    const binder = (await cookieNamed(context, BINDER))?.value;
    expect(binder, 'the binder cookie is retained');
    sensitive.add(binder);
    const u = new URL(request.url());
    for (const v of u.searchParams.values()) sensitive.add(v);
    const sent = (await request.allHeaders()).cookie ?? '';                  // what this callback itself carried, not the jar as it is now
    expect(sent.includes(`${BINDER}=`), 'the callback carried the binder');
    const again = await outside('GET', `${u.pathname}${u.search}`, { cookie: sent });
    expect(again.status === 302 && again.location.endsWith('/signin/error') && again.setCookies.length === 0, `replay status=${again.status} cookies set=${again.setCookies.length}`);
  };
  /** Whatever cookies the browser holds for the app, together they do not authenticate. */
  const expectNoSession = async (context) => {
    const r = await outside('GET', '/api/auth/me', { cookie: cookieHeader(await appCookies(context)) });
    expect(r.status === 401, `the cookies in the jar authenticate: ${r.status}`);
  };
  /** A read, a list and a CSRF-protected write from outside with a captured jar, its account and its token. */
  const replay = async (jar) => {
    const answers = [];
    for (const [method, pathname] of [['GET', '/api/auth/me'], ['GET', '/api/employees'], ['POST', '/api/auth/activity']]) {
      answers.push(await outside(method, pathname, jar.headers));
    }
    return answers;
  };
  /**
   * The whole cookie jar, held in memory, taken BEFORE something ends the session, with the positive control: sent from outside it reads and
   * writes now. Only a capture that passed this can later show that the SERVER ended the session (see expectRevoked).
   */
  const liveJar = async (context) => {
    const cookies = await appCookies(context);
    for (const c of cookies) if (isSessionCookie(c.name) || c.name === BINDER) sensitive.add(c.value);
    const header = cookieHeader(cookies);
    const me = await outside('GET', '/api/auth/me', { cookie: header });
    expect(me.status === 200, `positive control: the captured jar gives me=${me.status}`);
    const who = JSON.parse(me.body);
    sensitive.add(who.csrfToken);
    const jar = { cookies, header, headers: { cookie: header, origin: APP, 'x-expected-account': who.userId, 'x-xsrf-token': who.csrfToken } };
    const statuses = (await replay(jar)).map((r) => r.status);
    expect(statuses.every((x) => x === 200), `positive control: captured jar me/list/write=${statuses.join('/')}`);
    return jar;
  };
  /** The server itself refuses the captured jar (reads and the write), and sets or deletes nothing. The browser's jar plays no part. */
  const expectRevoked = async (jar) => {
    const answers = await replay(jar);
    const statuses = answers.map((r) => r.status);
    expect(statuses.every((x) => x === 401), `the server still accepts the captured cookies: me/list/write=${statuses.join('/')}`);
    expect(answers.every((r) => r.setCookies.length === 0), 'a refused replay sets no cookie');
  };
  /** Puts the captured cookies back into a browser, as one that never dropped them would still have them. */
  const restoreJar = (context, jar) => context.addCookies(jar.cookies);
  /**
   * Starts a sign-in with the button and holds the callback the provider redirects to, before it leaves the browser: a pending sign-in.
   * drop() discards the browser's own request.
   */
  const holdSignIn = async (context, page, from = '/login') => {
    await page.goto(`${APP}${from}`);
    const button = page.getByRole('button', { name: /continue to sign in|sign in again/i });   // /signin/error offers the latter, signed in or not
    await button.waitFor({ timeout: 20000 });
    return holdCallback(context, page, () => button.click({ noWaitAfter: true }));
  };
  /** Runs `click`, which leads to the provider, and holds the callback it redirects back to. release() lets the browser's request go on. */
  const holdCallback = async (context, page, click) => {
    const cdp = await context.newCDPSession(page);
    let paused = null;
    cdp.on('Fetch.requestPaused', (e) => { paused ??= e; });
    await cdp.send('Fetch.enable', { patterns: [{ urlPattern: `${APP}/api/auth/hosted/callback*`, requestStage: 'Request' }] });
    await click();
    for (let i = 0; i < 200 && !paused; i += 1) await new Promise((r) => setTimeout(r, 100));
    expect(paused, 'the callback was held');
    const url = new URL(paused.request.url);
    for (const v of url.searchParams.values()) sensitive.add(v);
    return {
      path: `${url.pathname}${url.search}`,
      drop: () => cdp.send('Fetch.failRequest', { requestId: paused.requestId, errorReason: 'Aborted' }),
      release: () => cdp.send('Fetch.continueRequest', { requestId: paused.requestId }),
    };
  };
  /**
   * The Sec-Fetch-Site values the browser actually sent to the sign-in start, oldest first, as the proxy logged them
   * (loginFetchSites, smoke/nginx.conf.template); null where the caller's proxy logs none.
   */
  const fetchSiteCount = async () => (loginFetchSites ? (await loginFetchSites()).length : 0);
  const fetchSiteAfter = async (count, request) => {
    if (!loginFetchSites) return (await request.allHeaders())['sec-fetch-site'];
    for (let i = 0; i < 50; i += 1) {
      const all = await loginFetchSites();
      if (all.length > count) return all.at(-1);
      await new Promise((r) => setTimeout(r, 100));
    }
    throw new Error('the proxy logged no sign-in start');
  };

  try {
    // ---- the Admin: sign in from a protected route -------------------------------------------------------------------------
    await control('/control/provision-admin');
    await control('/control/as?role=admin');
    const admin = await newContext();
    const { page, context, seen } = admin;
    let setCookieOnLogin = [];
    page.on('response', async (res) => {
      const u = new URL(res.url());
      if (u.origin === APP && u.pathname === '/api/auth/hosted/login') {
        setCookieOnLogin = (await res.headersArray()).filter((h) => h.name.toLowerCase() === 'set-cookie').map((h) => h.value);
      }
    });

    await check('mode is reported by the backend and the SPA offers the hosted sign-in', async () => {
      await page.goto(`${APP}/employees`);                                   // a protected route, opened directly with no session
      await signInButton(page).waitFor({ timeout: 20000 });
      const mode = await apiFetch(page, '/api/auth/mode');
      expect(mode.status === 200 && mode.body?.mode === 'hosted', `mode=${JSON.stringify(mode)}`);
      expect(new URL(page.url()).origin === APP, 'stayed on the app origin (no automatic provider redirect)');
      expect(seen.authorizes.length === 0, 'no automatic sign-in was started');
      expect((await page.getByLabel('Password').count()) === 0, 'no password form');
      return `landed on ${new URL(page.url()).pathname}`;
    });

    await check('sign-in crosses to the provider site and back; callback carries the Lax binder', async () => {
      const navigation = page.waitForURL((u) => u.origin === APP && !u.pathname.startsWith('/api/') && u.pathname !== '/login', { timeout: 30000 });
      await signInButton(page).click();
      await navigation;
      await nav(page).waitFor({ timeout: 20000 });
      expect(seen.authorizes.length === 1, `authorize requests=${seen.authorizes.length}`);
      expect(new URL(seen.authorizes[0].url()).hostname === new URL(IDP).hostname && new URL(IDP).hostname !== new URL(APP).hostname, 'provider is a different site than the app');
      expect(seen.callbacks.length === 1, `callback requests=${seen.callbacks.length}`);
      const callbackUrl = new URL(seen.callbacks[0].url());
      for (const v of callbackUrl.searchParams.values()) sensitive.add(v);          // authorization code and state
      const names = await cookieNames(seen.callbacks[0]);
      expect(names.includes(BINDER), `callback cookies=${names.join(',')}`);
      expect(!hasProofName(names), 'no proof cookie yet on the callback');
      if (loginFetchSites) expect((await loginFetchSites()).at(-1) === 'same-origin', `the in-app sign-in sent Sec-Fetch-Site=${(await loginFetchSites()).at(-1)}`);
      await page.waitForLoadState('networkidle');
      await verifySignedIn(context, page, 'ADMIN');
      return `callback sent cookies: ${names.join(', ')}; landed on ${new URL(page.url()).pathname}`;
    });

    await check('binder cookie attributes at login start (__Host-, Secure, HttpOnly, Lax, Path=/, no Domain)', async () => {
      const raw = setCookieOnLogin.find((c) => c.startsWith(`${BINDER}=`));
      expect(raw, 'login response set the binder');
      const attrs = raw.split(';').slice(1).map((a) => a.trim().toLowerCase());
      expect(attrs.includes('secure') && attrs.includes('httponly') && attrs.includes('samesite=lax') && attrs.includes('path=/') && !attrs.some((a) => a.startsWith('domain')), `attrs=${attrs.join('; ')}`);
      expect(attrs.includes('max-age=600'), `attrs=${attrs.join('; ')}`);
      const issued = raw.split(';')[0].slice(BINDER.length + 1);
      expect((await cookieNamed(context, BINDER))?.value === issued, 'the binder is retained after the callback');
      await expectConsumed(context, seen.callbacks[0]);
      return `${attrs.join('; ')}; retained after the callback, which deleted nothing; replay of the consumed login refused with no session`;
    });

    await check('session cookie attributes in the browser jar (__Host-, Secure, HttpOnly, Strict, Path=/, host-only, ~8 h)', async () => {
      const session = await theSession(context);
      expect(session.s.name === SESSION_COOKIE && PROOF_NAME.test(session.p.name), 'start secret and per-sign-in proof names');
      const lifetimes = [];
      for (const [c, max] of [[session.s, 29400], [session.p, 28800]]) {
        const lifetime = c.expires - Date.now() / 1000;
        expect(c.secure && c.httpOnly && c.sameSite === 'Strict' && c.path === '/' && c.domain === new URL(APP).hostname, `flags=${JSON.stringify({ secure: c.secure, httpOnly: c.httpOnly, sameSite: c.sameSite, path: c.path, domain: c.domain })}`);
        expect(lifetime > max - 100 && lifetime <= max, `lifetime=${Math.round(lifetime)}s of ${max}`);
        sensitive.add(c.value);
        lifetimes.push(Math.round(lifetime));
      }
      const alone = [];
      const a = await cookieNamed(context, ATTEMPT_COOKIE);
      expect(a, 'the sign-in marker is in the jar');
      const marker = cookiePair(a);
      for (const cookie of [`${cookiePair(session.s)}; ${marker}`, `${cookiePair(session.p)}; ${marker}`, `${cookiePair(session.s)}; ${cookiePair(session.p)}`, cookieHeader(await appCookies(context))]) {
        alone.push((await outside('GET', '/api/auth/me', { cookie })).status);
      }
      expect(alone.join('/') === '401/401/401/200', `no proof/no secret/no marker/all=${alone.join('/')}`);
      expect(a.secure && !a.httpOnly && a.sameSite === 'Strict' && a.path === '/' && a.domain === new URL(APP).hostname && a.expires - Date.now() / 1000 > 29400, 'marker attributes and lifetime');
      expect(await cookieNamed(context, 'XSRF-TOKEN') === undefined, 'no XSRF-TOKEN cookie is set');
      const me = await apiFetch(page, '/api/auth/me');
      expect(typeof me.body?.csrfToken === 'string' && me.body.csrfToken.length > 10, '/me carries the CSRF token');
      sensitive.add(me.body.csrfToken);
      const stored = await page.evaluate((name) => [localStorage.length, sessionStorage.length,
        document.cookie.split('; ').some((c) => c.startsWith('__Host-hrp_') && !c.startsWith(`${name}=`)), document.cookie.includes('XSRF')], ATTEMPT_COOKIE);
      expect(stored[0] === 0 && stored[1] === 0 && stored[2] === false && stored[3] === false, `storage/readable=${stored}`);
      return `secret and proof: Secure HttpOnly SameSite=Strict Path=/ host-only; lifetimes ${lifetimes.join('s and ')}s; no two of secret, proof and marker authenticate; no XSRF-TOKEN cookie (token from /me); only the marker is script-readable; no browser storage`;
    });

    await check('first same-origin API call carries the Strict session cookie and nothing else for auth', async () => {
      const afterCallback = seen.api.slice(seen.api.indexOf(seen.callbacks[0]) + 1);
      const me = afterCallback.find((r) => new URL(r.url()).pathname === '/api/auth/me');
      expect(me, 'the SPA called /api/auth/me after the callback');
      const names = await cookieNames(me);
      const headers = await me.allHeaders();
      expect(names.includes(SESSION_COOKIE) && hasProofName(names), `cookies=${names.join(',')}`);
      expect(!('authorization' in headers), 'no Authorization header');
      const callback = await seen.callbacks[0].response();
      expect(callback.status() === 302, `callback status=${callback.status()}`);
      const res = await me.response();
      expect(res.status() === 200, `me status=${res.status()}`);
      expect((await res.json()).role === 'ADMIN', 'role is ADMIN');
      expect(seen.api.every((r) => !('authorization' in r.headers())), 'no API request used a bearer token');
      return 'GET /api/auth/me -> 200 ADMIN with the start secret and proof cookies, no Authorization header';
    });

    await check('SameSite=Strict is enforced: a top-level navigation started from the provider site does not carry the session cookie', async () => {
      // The stub's /authorize redirect chain is started by the app page, so Chrome may count it as same-site-initiated. A real provider
      // page starts the callback navigation from its own site, so probe exactly that: load a page on the provider site and navigate from it.
      const probe = await context.newPage();
      await probe.goto(`${IDP}/probe`);                                      // a 404 page served by the provider site's nginx
      expect(new URL(probe.url()).origin === IDP, 'probe page is on the provider site');
      const nav1 = probe.waitForRequest((r) => new URL(r.url()).origin === APP && new URL(r.url()).pathname === '/api/auth/me');
      await probe.evaluate((u) => { window.location.assign(u); }, `${APP}/api/auth/me`);
      const req = await nav1;
      const names = await cookieNames(req);
      expect(!names.some(isSessionCookie), `cross-site-initiated navigation sent: ${names.join(',')}`);

      // A sign-in start that is not same-origin changes nothing: no cookie set or deleted, no provider redirect, the session lives on.
      const jar = async () => (await context.cookies(APP)).map(cookiePair).sort().join('; ');
      const before = await jar();
      let authorizes = 0;
      probe.on('request', (r) => { if (r.url().startsWith(`${IDP}/authorize`)) authorizes += 1; });
      const refusedStart = async (expected, start) => {
        const count = await fetchSiteCount();
        const answered = probe.waitForResponse((r) => new URL(r.url()).origin === APP && new URL(r.url()).pathname === LOGIN);
        await start();
        const answer = await answered;
        await probe.waitForURL((u) => u.origin === APP && !u.pathname.startsWith('/api/'), { timeout: 20000 });
        const sent = await fetchSiteAfter(count, answer.request());
        expect(sent === expected, `the browser sent Sec-Fetch-Site=${sent}, expected ${expected}`);
        const set = await setCookiesOf(answer);
        const location = new URL((await answer.allHeaders()).location ?? '', APP);
        expect(answer.status() === 302 && location.origin === APP && location.pathname === '/login' && set.length === 0, `${expected} start: status=${answer.status()} to ${location.pathname} cookies set=${set.length}`);
      };
      // Each names the current marker. The browser withholds the Strict cookies cross-site, so the request from Node below, which sends
      // them, is what shows that Sec-Fetch-Site alone refuses a cross-site start.
      const startPath = `${LOGIN}?attempt=${(await cookieNamed(context, ATTEMPT_COOKIE)).value}`;
      await refusedStart('cross-site', async () => {
        await probe.goto(`${IDP}/probe`);
        await probe.evaluate((u) => { window.location.assign(u); }, `${APP}${startPath}`);
      });
      await refusedStart('none', () => probe.goto(`${APP}${startPath}`));    // typed or bookmarked: the Strict cookies ARE sent
      const bare = await outside('GET', startPath, { cookie: before });
      expect(bare.status === 302 && bare.setCookies.length === 0 && bare.location.endsWith('/login'), `start without the header: status=${bare.status} cookies set=${bare.setCookies.length}`);
      const crossed = await outside('GET', startPath, { cookie: before, 'sec-fetch-site': 'cross-site' });
      expect(crossed.status === 302 && crossed.setCookies.length === 0 && crossed.location.endsWith('/login'), `cross-site start with the whole jar: status=${crossed.status} cookies set=${crossed.setCookies.length}`);
      const wrongMarker = await outside('GET', `${LOGIN}?attempt=${'A'.repeat(43)}`, { cookie: before, 'sec-fetch-site': 'same-origin' });
      expect(wrongMarker.status === 302 && wrongMarker.setCookies.length === 0 && wrongMarker.location.endsWith('/login'), `start naming another marker: status=${wrongMarker.status} cookies set=${wrongMarker.setCookies.length}`);
      await probe.close();
      expect(authorizes === 0, `refused starts reached the provider ${authorizes} times`);
      expect(await jar() === before, 'the cookie jar is unchanged');
      const still = await outside('GET', '/api/auth/me', { cookie: before });
      expect(still.status === 200, `the session after the refused starts: ${still.status}`);
      return `cross-site-initiated GET to the app sent cookies: [${names.join(', ')}] (session cookies withheld); sign-in starts with Sec-Fetch-Site cross-site, none (as sent by the browser${loginFetchSites ? ', from the proxy log' : ''}) and missing: 302 to /login, no cookie, no provider visit, session still live`;
    });

    await check('session is restored after a reload', async () => {
      const calls = seen.api.length;
      await page.reload();
      await nav(page).waitFor({ timeout: 20000 });
      expect(await page.getByText(/Smoke Admin/).count() > 0, 'the user is shown');
      const me = seen.api.slice(calls).find((r) => new URL(r.url()).pathname === '/api/auth/me');
      expect(me && (await (await me.response()).status()) === 200, 'reload asked /api/auth/me and got 200');
      expect(seen.authorizes.length === 1, 'reload did not start another sign-in');
    });

    // ---- a normal write: with the CSRF header, and without ------------------------------------------------------------------
    await check('a normal write through the SPA sends X-XSRF-TOKEN and succeeds; the new employee has no password', async () => {
      await nav(page).getByRole('link', { name: 'Add employee' }).click();
      await page.getByLabel('Full name').fill('Smoke Officer');
      await page.getByLabel('Identity number').fill('000000111111');
      await page.getByLabel('Date of birth').fill('1994-06-15');
      await page.getByLabel('Login email').fill('officer@example.invalid');
      await page.getByLabel('Join date').fill('2025-04-01');
      await page.getByLabel('Role').selectOption('PAYROLL_OFFICER');
      await page.getByLabel('Monthly basic salary (MYR)').fill('3500.00');
      const write = page.waitForRequest((r) => new URL(r.url()).pathname === '/api/employees' && r.method() === 'POST');
      await page.getByRole('button', { name: /create|save/i }).click();
      const req = await write;
      const headers = await req.allHeaders();
      expect(typeof headers['x-xsrf-token'] === 'string' && headers['x-xsrf-token'].length > 10, 'X-XSRF-TOKEN present');
      const me = await apiFetch(page, '/api/auth/me');
      expect(headers['x-xsrf-token'] === me.body.csrfToken, 'header equals the token /me gives for this session');
      expect(headers['x-expected-account'] === me.body.userId, 'X-Expected-Account names the signed-in account');
      expect(!('authorization' in headers), 'no Authorization header');
      const res = await req.response();
      expect(res.status() === 201, `status=${res.status()}`);
      await page.getByRole('heading', { name: 'Employee created' }).waitFor({ timeout: 10000 });
      expect(await page.getByText(/has no password/i).count() === 1, 'passwordless panel shown');
      expect(await page.getByText(/Initial password/i).count() === 0 && await page.getByText(/I have recorded the password/i).count() === 0, 'no one-time-password panel');
      return 'POST /api/employees -> 201 with X-XSRF-TOKEN and X-Expected-Account matching /me; passwordless confirmation shown';
    });

    await check('a write without the CSRF header is rejected with the stable problem type and changes nothing', async () => {
      const before = await apiFetch(page, '/api/employees?page=0&size=50');
      const unbound = await apiFetch(page, '/api/employees', { method: 'POST', bind: false, headers: { 'Content-Type': 'application/json' }, body: '{}' });
      expect(unbound.status === 409 && unbound.body?.type === ACCOUNT_TYPE, `without X-Expected-Account: ${unbound.status}/${unbound.body?.type}`);
      const refused = await apiFetch(page, '/api/employees', { method: 'POST', csrf: false, headers: { 'Content-Type': 'application/json' }, body: '{}' });
      expect(refused.status === 403, `status=${refused.status}`);
      expect(refused.body?.type === CSRF_TYPE, `type=${refused.body?.type}`);
      const after = await apiFetch(page, '/api/employees?page=0&size=50');
      expect(before.body.totalElements === after.body.totalElements, 'employee count unchanged');
      expect((await apiFetch(page, '/api/auth/me')).status === 200, 'the session survived the refusal');
      return 'without the account header 409 account-changed; with it but no token 403 csrf-refused; session intact';
    });

    // ---- first-Officer provisioning sequence ----------------------------------------------------------------------------------
    await check('first Officer: the operator links the account the Admin created, and the Officer then signs in', async () => {
      const unlinked = await newContext();
      await control('/control/as?role=officer');
      await unlinked.page.goto(`${APP}/login`);                              // the start must be same-origin: through the button
      await signInButton(unlinked.page).click();
      await unlinked.page.waitForURL((u) => u.pathname === '/signin/error' || u.pathname === '/signin/not-authorized', { timeout: 30000 });
      expect(await unlinked.page.getByRole('heading', { name: /sign-in failed|not authorized/i }).count() === 1, 'refused before the link exists');
      await expectNoSession(unlinked.context);                                // the start secret is there, a proof is not
      expect((await sessionCookies(unlinked.context)).every((c) => c.name === SESSION_COOKIE), 'a failed sign-in set no proof');
      await unlinked.page.getByRole('button', { name: /sign in again/i }).waitFor({ timeout: 10000 });   // explicit retry only
      expect(unlinked.seen.authorizes.length === 1, 'no sign-in loop');
      await expectConsumed(unlinked.context, unlinked.seen.callbacks[0]);
      await unlinked.context.close();

      expect((await control('/control/link-officer')).trim() === 'CREATED', 'operator link');
      const officer = await newContext();
      await officer.page.goto(`${APP}/employees`);
      await signInButton(officer.page).click();
      await nav(officer.page).waitFor({ timeout: 30000 });
      const me = await apiFetch(officer.page, '/api/auth/me');
      expect(me.status === 200 && me.body.role === 'PAYROLL_OFFICER', `officer me=${me.status}/${me.body?.role}`);
      await verifySignedIn(officer.context, officer.page, 'PAYROLL_OFFICER');
      await officer.context.close();
      return 'refused before the link; PAYROLL_OFFICER after';
    });

    // ---- logout and the copied cookie -----------------------------------------------------------------------------------------
    let copied;                                                             // the jar before sign-out; memory only, never recorded
    await check('logout: CSRF-protected POST, then the provider logout, then back signed out', async () => {
      copied = { ...(await theSession(context)), live: await liveJar(context) };
      const logoutReq = page.waitForRequest((r) => new URL(r.url()).pathname === '/api/auth/logout');
      const providerLogout = page.waitForRequest((r) => r.url().startsWith(`${IDP}/logout`));
      await signOut(page);
      const req = await logoutReq;
      const headers = await req.allHeaders();
      expect(req.method() === 'POST' && typeof headers['x-xsrf-token'] === 'string' && headers['x-xsrf-token'].length > 10, 'POST with X-XSRF-TOKEN');
      const answer = await req.response();
      expect(answer.status() === 200, 'logout 200');
      const set = await setCookiesOf(answer);
      const names = set.map((c) => c.split('=')[0]);
      expect(names.includes(copied.p.name) && set.every((c) => PROOF_NAME.test(c.split('=')[0]) && deletes(c)), `the logout response expires proofs only: ${names}`);
      expect((await cookieNamed(context, SESSION_COOKIE))?.value === copied.s.value, 'sign-out never rewrites the start secret');
      await providerLogout;
      await signInButton(page).waitFor({ timeout: 20000 });
      expect(new URL(page.url()).origin === APP && new URL(page.url()).pathname === '/login', `ended at ${new URL(page.url()).pathname}`);
      await expectRefused(page);                                              // whatever the browser holds now
      await expectRevoked(copied.live);                                       // revoked at the server
      await restoreJar(context, copied.live);                                 // and with the old cookies still there
      await expectRefused(page);
      await expectConsumed(context, seen.callbacks[0]);
      return 'POST /api/auth/logout -> 200 expiring only the proof; provider logout followed; back at /login; old cookies refused (read 401, write 401); consumed login not replayable';
    });

    await check('a copied session cookie is rejected after logout (reads, writes and restore)', async () => {
      expect(copied, 'the cookie jar was captured, and worked, before logout');
      await expectRevoked(copied.live);                                       // first the server alone, with its own account and token
      const thief = await newContext();
      await restoreJar(thief.context, copied.live);
      await thief.page.goto(`${APP}/login`);
      await signInButton(thief.page).waitFor({ timeout: 20000 });
      const me = await apiFetch(thief.page, '/api/auth/me');
      const list = await apiFetch(thief.page, '/api/employees');
      const write = await apiFetch(thief.page, '/api/employees', { method: 'POST', headers: { 'Content-Type': 'application/json', 'X-XSRF-TOKEN': 'x'.repeat(40) }, body: '{}' });
      await thief.context.close();
      expect(me.status === 401 && list.status === 401, `me=${me.status} list=${list.status}`);
      expect(write.status === 401, `write=${write.status}`);
      return `copied cookie -> /api/auth/me ${me.status}, GET /api/employees ${list.status}, write ${write.status}; SPA showed the sign-in screen`;
    });

    // ---- a pending sign-in: its callback has not reached the server yet ----------------------------------------------------------
    /** Holds a sign-in, runs `end` on the browser, then sends the held callback from outside with every cookie held before `end`. */
    const pendingThen = async (end) => {
      await control('/control/as?role=admin');
      const s = await newContext();
      try {
        const held = await holdSignIn(s.context, s.page);
        const before = cookieHeader(await appCookies(s.context));              // memory only
        if (end) await end(s);
        const answer = await outside('GET', held.path, { cookie: before });
        await held.drop();
        return { answer, before };
      } finally {
        await s.context.close();
      }
    };
    const expectCancelled = ({ answer }) => expect(answer.status === 302 && answer.location.endsWith('/signin/error') && answer.setCookies.length === 0,
      `the server completed a cancelled sign-in: status=${answer.status} to ${answer.location.replace(/\?.*/, '')} cookies set=${answer.setCookies.length}`);

    await check('positive control: a held sign-in that nothing cancels is completed by the server from outside', async () => {
      const { answer, before } = await pendingThen();
      const proof = answer.setCookies.find((c) => c.startsWith(PROOF_PREFIX) && !deletes(c))?.split(';')[0];
      expect(answer.status === 302 && !answer.location.includes('/signin/') && proof, `status=${answer.status} cookies set=${answer.setCookies.length}`);
      sensitive.add(proof.slice(proof.indexOf('=') + 1));
      const me = await outside('GET', '/api/auth/me', { cookie: `${before}; ${proof}` });
      expect(me.status === 200, `the session it produced: ${me.status}`);
      return 'held callback + the captured cookies -> 302 with a proof; /api/auth/me 200';
    });

    await check('a newer sign-in start cancels a pending one: the server refuses its callback', async () => {
      expectCancelled(await pendingThen(async (s) => {
        const other = await s.context.newPage();
        await other.goto(`${APP}/login`);
        await signInButton(other).click();
        await nav(other).waitFor({ timeout: 30000 });
        await verifySignedIn(s.context, other, 'ADMIN');
      }));
      return 'older callback from outside with its own cookies -> /signin/error, no cookie';
    });

    await check('"Sign out of the sign-in service" cancels a pending sign-in: the server refuses its callback', async () => {
      expectCancelled(await pendingThen(async (s) => {
        const other = await s.context.newPage();
        await other.goto(`${APP}/login`);
        const button = other.getByRole('button', { name: SERVICE_BUTTON });
        await button.waitFor({ timeout: 20000 });
        const looked = other.waitForResponse((r) => new URL(r.url()).pathname === LOOKUP, { timeout: 20000 });
        await button.click();
        expect((await looked).status() === 200, 'provider sign-out lookup 200');
      }));
      return 'held callback from outside with its own cookies -> /signin/error, no cookie';
    });

    // ---- provider sessions, forced re-authentication and finishing a sign-out at the provider ----------------------------------
    const providerCookie = async (context) => (await context.cookies(IDP)).find((c) => c.name === PROVIDER_COOKIE);
    const providerState = async () => Object.fromEntries((await control('/control/idp-state')).trim().split(' ').map((kv) => { const [k, v] = kv.split('='); return [k, Number(v)]; }));
    const serviceButton = (page) => page.getByRole('button', { name: SERVICE_BUTTON });
    const alertWith = (page, text) => page.getByRole('alert').filter({ hasText: text });
    const lookups = (seen) => seen.api.filter((r) => new URL(r.url()).pathname === LOOKUP);
    /** Ends the browser's server session from outside (revocation): the browser keeps its cookies and is not told. */
    const revokeOutside = async (context) => {
      const session = await theSession(context);
      const live = await liveJar(context);
      const answer = await outside('POST', '/api/auth/logout', live.headers);
      // The answer never reaches the browser, so its expiry of the proof does not either: the browser keeps exactly what it had.
      expect(answer.setCookies.length === 1 && deletes(answer.setCookies[0]) && answer.setCookies[0].startsWith(`${session.p.name}=`), 'the logout response expires the presented proof only');
      await expectRevoked(live);
      return { status: answer.status, live };
    };
    /**
     * Stops every other API request (polls, activity reports, page data), so none can notice the ended session before Sign out does.
     * Released once the browser leaves for the provider's logout, so the app it comes back to loads normally.
     */
    const holdOtherRequests = (page) => {
      let holding = true;
      page.on('request', (r) => { if (r.url().startsWith(`${IDP}/logout`)) holding = false; });
      return page.route(`${APP}/api/**`, (route) => {
        const path = new URL(route.request().url()).pathname;
        return !holding || path === '/api/auth/logout' || path === LOOKUP ? route.fallback() : route.abort('connectionfailed');
      });
    };
    const startSignIn = async (page) => {
      await page.goto(`${APP}/login`);
      await signInButton(page).click();
    };
    const signedInContext = async (role = 'admin') => {
      await control(`/control/as?role=${role}`);
      const s = await newContext();
      await startSignIn(s.page);
      await nav(s.page).waitFor({ timeout: 30000 });
      await s.page.waitForLoadState('networkidle');
      s.session = await verifySignedIn(s.context, s.page, role === 'admin' ? 'ADMIN' : 'PAYROLL_OFFICER');
      return s;
    };
    /** A browser whose app cookies are gone while the provider still has its session. */
    const dropAppSession = async (s) => {
      const { context } = s;
      s.session = undefined;                                                  // the server session is not ended, only forgotten here
      await context.clearCookies({ name: /^__Host-hrp_(session$|p_)/ });
      expect(await providerCookie(context), 'the provider session is still there');
    };
    /** Marks the current document, so a later wait can tell that the browser really left it (the sign-out often starts on /login). */
    const markDocument = (page) => page.evaluate(() => { window.__beforeProvider = true; });
    /** After the browser was sent to the provider's logout: it got there once, with the configured values, and came back signed out. */
    const finishedAtProvider = async ({ context, page, seen, live }) => {
      await page.waitForFunction(() => !window.__beforeProvider && window.location.pathname === '/login', null, { timeout: 20000 });
      expect(new URL(page.url()).origin === APP, 'back on the app origin');
      await signInButton(page).waitFor({ timeout: 20000 });
      expect(seen.logouts.length === 1, `provider logout visits=${seen.logouts.length}`);
      const q = new URL(seen.logouts[0].url()).searchParams;
      expect(q.get('logout_uri') === `${APP}/login` && q.get('client_id') === new URL(seen.authorizes[0].url()).searchParams.get('client_id'), 'configured client id and logout destination');
      expect(await providerCookie(context) === undefined, 'provider session cookie cleared');
      // Whatever is left (the start secret, perhaps the ended session's proof) authenticates nothing. Where a session was ended (s.live, the
      // jar captured while it worked), the server refuses that jar, and still does with it put back into the browser.
      await expectNoSession(context);
      await expectRefused(page);
      if (live) {
        await expectRevoked(live);
        await restoreJar(context, live);
        await expectRefused(page);
        await expectRevoked(live);
      }
    };
    const useServiceButton = async (s) => {
      await serviceButton(s.page).waitFor({ timeout: 10000 });
      await markDocument(s.page);
      await serviceButton(s.page).click();
      await finishedAtProvider(s);
    };

    await check('a newer sign-in start revokes the live session on the server, even when the newer sign-in is never completed', async () => {
      const s = await signedInContext();
      const live = await liveJar(s.context);
      const other = await s.context.newPage();
      const held = await holdSignIn(s.context, other, '/signin/error');       // the start reached the server; its callback never does
      await held.drop();
      await expectRevoked(live);
      await s.context.close();
      return 'captured jar: 200 before; after a newer start alone, me/list/write 401';
    });

    await check('ordinary sign-in asks the provider for a fresh authentication (prompt=login, no step-up scope)', async () => {
      const s = await signedInContext();
      const q = new URL(s.seen.authorizes[0].url()).searchParams;
      expect(q.get('prompt') === 'login', `prompt=${q.get('prompt')}`);
      expect(q.get('scope') === 'openid', `scope=${q.get('scope')}`);
      expect(await providerCookie(s.context), 'the provider set its own session cookie');
      await s.context.close();
      return 'authorize: prompt=login, scope=openid';
    });

    await check('a browser with an existing provider session is authenticated again, not signed in silently', async () => {
      const s = await signedInContext('admin');
      const silentUrl = new URL(s.seen.authorizes[0].url());
      await dropAppSession(s);
      // Proof that the stub does keep a session: the same request without prompt=login is answered silently.
      const before = await providerState();
      silentUrl.searchParams.delete('prompt');
      const probe = await s.context.newPage();
      await probe.goto(silentUrl.href);                                     // its transaction is used up, so the app refuses the callback
      await probe.close();
      expect((await sessionCookies(s.context)).length === 0, 'the consumed login created no session');
      const probed = await providerState();
      expect(probed.silent === before.silent + 1 && probed.authenticated === before.authenticated, 'without prompt=login the stub signs in silently');
      await control('/control/idp-age');
      await control('/control/as?role=officer');                            // a silent sign-in would still be the Admin
      await startSignIn(s.page);
      await nav(s.page).waitFor({ timeout: 30000 });
      const me = await apiFetch(s.page, '/api/auth/me');
      expect(me.status === 200 && me.body.role === 'PAYROLL_OFFICER', `me=${me.status}/${me.body?.role}`);
      await verifySignedIn(s.context, s.page, 'PAYROLL_OFFICER');
      const after = await providerState();
      expect(after.authenticated === probed.authenticated + 1 && after.silent === probed.silent, `provider state=${JSON.stringify(after)}`);
      await s.context.close();
      return 'silent without prompt=login; the app sign-in authenticated again and got the newly chosen person';
    });

    const refusedSignIn = async (s) => {
      await startSignIn(s.page);
      await s.page.waitForURL((u) => u.origin === APP && u.pathname === '/signin/error', { timeout: 30000 });
      await serviceButton(s.page).waitFor({ timeout: 10000 });
      await expectNoSession(s.context);
      expect((await apiFetch(s.page, '/api/auth/me')).status === 401, 'no session');
      await expectConsumed(s.context, s.seen.callbacks.at(-1));
      expect(await providerCookie(s.context), 'the provider session is still there until the person ends it');
      expect(s.seen.logouts.length === 0 && lookups(s.seen).length === 0, 'nothing is signed out without a click');
    };

    await check('a stale auth_time (provider ignores prompt=login) is refused with no session; the error screen offers provider sign-out', async () => {
      const s = await signedInContext();
      await dropAppSession(s);
      await control('/control/idp-age');
      await control('/control/idp-ignore-prompt?on=true');
      try {
        await refusedSignIn(s);
        await useServiceButton(s);
      } finally {
        await control('/control/idp-ignore-prompt?on=false');
      }
      await s.context.close();
      return '/signin/error, no session cookie; the button reached the provider logout and cleared its cookie';
    });

    await check('a missing auth_time is refused with no session; the error screen offers provider sign-out', async () => {
      await control('/control/as?role=admin');
      const s = await newContext();
      await control('/control/idp-omit-auth-time?on=true');
      try {
        await refusedSignIn(s);
        await useServiceButton(s);
      } finally {
        await control('/control/idp-omit-auth-time?on=false');
      }
      await s.context.close();
      return '/signin/error, no session cookie; provider logout through the button';
    });

    for (const [name, end] of [
      ['expiry (idle limit passed)', async (context) => {
        const live = await liveJar(context);
        const answer = (await control('/control/expire-sessions')).trim();
        expect(/^expired=[1-9]/.test(answer), `answer=${answer}`);
        return live;
      }],
      ['revocation (signed out by another request)', async (context) => {
        const { status, live } = await revokeOutside(context);
        expect(status === 200, `revocation status=${status}`);
        return live;
      }],
    ]) {
      await check(`after ${name}, the sign-in screen's button reaches the provider logout and clears its session`, async () => {
        const s = await signedInContext();
        s.live = await end(s.context);
        await s.page.reload();
        await signInButton(s.page).waitFor({ timeout: 20000 });
        expect(lookups(s.seen).length === 0 && s.seen.logouts.length === 0, 'no lookup or provider visit without a click');
        expect(sameSession(await theSession(s.context), s.session), 'the refusal left the session cookies in place');
        await expectRevoked(s.live);
        expect(await providerCookie(s.context), 'the provider session outlived the app session');
        const injected = await apiFetch(s.page, `${LOOKUP}?logout_uri=https%3A%2F%2Fevil.example.invalid%2F&logoutUrl=https%3A%2F%2Fevil.example.invalid%2F`);
        expect(injected.status === 200 && String(injected.body?.logoutUrl).startsWith(`${IDP}/logout?`) && !String(injected.body?.logoutUrl).includes('evil.example'), 'a caller-supplied destination is ignored and the configured one returned');
        await useServiceButton(s);
        await s.context.close();
        return 'lookup 200; provider /logout; provider cookie cleared; back at /login';
      });
    }

    await check('Sign out that gets 401 continues to the provider logout', async () => {
      const s = await signedInContext();
      await holdOtherRequests(s.page);
      const revoked = await revokeOutside(s.context);
      expect(revoked.status === 200, `revoked elsewhere: ${revoked.status}`);
      s.live = revoked.live;
      const answered = s.page.waitForResponse((r) => new URL(r.url()).pathname === '/api/auth/logout', { timeout: 20000 });
      await markDocument(s.page);
      await signOut(s.page);
      expect((await answered).status() === 401, 'logout answered 401');
      await finishedAtProvider(s);
      expect(lookups(s.seen).length === 1, `lookups=${lookups(s.seen).length}`);
      await s.context.close();
      return 'POST logout 401 -> lookup -> provider /logout; provider cookie cleared';
    });

    await check('lost logout response, a failed retry and a failed lookup are each reported; the provider logout is still reachable', async () => {
      const s = await signedInContext();
      const { page, context } = s;
      await holdOtherRequests(page);
      const held = await theSession(context);                                 // memory only
      let attempt = 0;
      let lostStatus = null;
      // route.fetch() is deliberately not used: it applies Set-Cookie to the context. The first request reaches the server from Node.
      await page.route(`${APP}/api/auth/logout`, async (route) => {
        attempt += 1;
        if (attempt === 1) {
          const lost = await revokeOutside(context).catch((e) => ({ status: e.message }));
          lostStatus = lost.status;
          s.live = lost.live;
        }
        if (attempt <= 2) return route.abort('connectionreset');
        return route.fallback();
      });
      await signOut(page);
      await alertWith(page, UNCONFIRMED).waitFor({ timeout: 20000 });
      expect(lostStatus === 200, `server answered ${lostStatus}`);
      expect(sameSession(await theSession(context), held) && await providerCookie(context), 'session cookies untouched, as after a truly lost response');
      expect(!(await nav(page).isVisible()), 'no page of the application is shown');
      const again = page.getByRole('button', { name: RETRY_SIGN_OUT });
      const retry = page.waitForEvent('requestfailed', (r) => new URL(r.url()).pathname === '/api/auth/logout');
      await again.click();
      await retry;
      await alertWith(page, UNCONFIRMED).waitFor({ timeout: 20000 });
      expect(!(await nav(page).isVisible()) && s.seen.logouts.length === 0 && lookups(s.seen).length === 0, 'still unconfirmed; provider not visited');
      await page.route(`${APP}${LOOKUP}`, (route) => route.fulfill({ status: 500, contentType: 'application/problem+json', body: '{"title":"Error","status":500}' }));
      await again.click();                                                    // reaches the server: 401 signed-out, then the lookup fails
      await alertWith(page, LOOKUP_FAILED).waitFor({ timeout: 20000 });
      expect(s.seen.logouts.length === 0 && await providerCookie(context), 'provider not visited');
      await page.unroute(`${APP}${LOOKUP}`);
      await useServiceButton(s);
      await context.close();
      return 'lost response and failed retry: unconfirmed alert; 401 with failed lookup: lookup alert; button then reached the provider logout';
    });

    await check('email step-up through the "Verify it is you" button returns to the email page with a new session', async () => {
      const s = await signedInContext('officer');
      // The harness has no account provider, so only the change's status is mocked; the step-up itself is real.
      await s.page.route(`${APP}/api/account/email-change`, (route) => (route.request().method() === 'GET'
        ? route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ state: 'AWAITING_CODE', expiresAt: '2030-01-01T00:00:00Z', maskedNewEmail: 'n***@example.invalid', startedByAdmin: false, diverged: false, failureMessage: null, canStart: false, canConfirm: false, canCancel: true }) })
        : route.fallback()));
      await s.page.getByRole('button', { name: /account menu/i }).click();
      await s.page.getByRole('link', { name: 'Login email', exact: true }).click();
      const button = s.page.getByRole('button', { name: 'Verify it is you' });
      await button.waitFor({ timeout: 15000 });
      const callback = s.page.waitForResponse((r) => new URL(r.url()).pathname === '/api/auth/hosted/callback', { timeout: 30000 });
      await button.click();
      const answer = await callback;
      const landed = new URL((await answer.allHeaders()).location ?? '', APP).pathname;
      expect(answer.status() === 302 && landed === '/account/email', `step-up callback: status=${answer.status()} to ${landed}`);
      await s.page.waitForURL(`${APP}/account/email`, { timeout: 20000 });
      await nav(s.page).waitFor({ timeout: 20000 });
      const after = await verifySignedIn(s.context, s.page, 'PAYROLL_OFFICER');
      expect(after.p.name !== s.session.p.name, 'the step-up issued a new session');
      expect(new URL(s.seen.authorizes.at(-1).url()).searchParams.get('scope').includes('aws.cognito.signin.user.admin'), 'step-up scope');
      await s.context.close();
      return 'authorize with the step-up scope; callback 302 to /account/email; new proof; reads and writes';
    });

    /**
     * A newer click in another tab whose start request never reaches the server (aborted in the browser), then the held callback of the older
     * sign-in or step-up. The server cannot know of the click and accepts the callback; the browser's new marker is what refuses the result.
     * Restoring the older marker is the positive control: the session is there and works, so nothing was revoked.
     */
    const lateCallbackAfterLostClick = async (context, olderPage, held, from, role) => {
      const newer = await context.newPage();
      await newer.goto(`${APP}${from}`);
      const button = newer.getByRole('button', { name: /continue to sign in|sign in again/i });
      await button.waitFor({ timeout: 20000 });
      const olderMarker = await cookieNamed(context, ATTEMPT_COOKIE);         // memory only
      await newer.route((u) => u.origin === APP && u.pathname === LOGIN, (route) => route.abort('connectionfailed'));
      const lost = newer.waitForEvent('requestfailed', (r) => new URL(r.url()).pathname === LOGIN);
      await button.click({ noWaitAfter: true });
      await lost;
      const newerMarker = await cookieNamed(context, ATTEMPT_COOKIE);
      expect(olderMarker && newerMarker && newerMarker.value !== olderMarker.value, `${role}: the newer click replaced the marker`);

      const answered = olderPage.waitForResponse((r) => new URL(r.url()).pathname === '/api/auth/hosted/callback', { timeout: 30000 });
      await held.release();
      const set = await setCookiesOf(await answered);
      expect(set.filter((c) => PROOF_NAME.test(c.split('=')[0]) && !deletes(c)).length === 1, `${role}: the older callback was accepted by the server`);
      await signInButton(olderPage).waitFor({ timeout: 20000 });
      await expectRefused(olderPage);

      await context.addCookies([olderMarker]);                                // positive control: 200 with the older marker back
      await verifySignedIn(context, olderPage, role);
      await context.addCookies([newerMarker]);
      await expectRefused(olderPage);
    };

    await check('G1c: after a newer click that never reached the server, the browser refuses an older sign-in\'s late session (both roles)', async () => {
      for (const [who, role] of [['admin', 'ADMIN'], ['officer', 'PAYROLL_OFFICER']]) {
        await control(`/control/as?role=${who}`);
        const older = await newContext();
        const held = await holdSignIn(older.context, older.page);
        await lateCallbackAfterLostClick(older.context, older.page, held, '/login', role);
        await older.context.close();
      }
      return 'ADMIN and PAYROLL_OFFICER: proof set by the late callback; browser refused (401) with the newer marker; 200 with the older marker restored (no server revocation)';
    });

    await check('a step-up completing after a newer click that never reached the server is refused by the browser, not revoked', async () => {
      const s = await signedInContext('officer');
      await s.page.route(`${APP}/api/account/email-change`, (route) => (route.request().method() === 'GET'
        ? route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ state: 'AWAITING_CODE', expiresAt: '2030-01-01T00:00:00Z', maskedNewEmail: 'n***@example.invalid', startedByAdmin: false, diverged: false, failureMessage: null, canStart: false, canConfirm: false, canCancel: true }) })
        : route.fallback()));
      await s.page.getByRole('button', { name: /account menu/i }).click();
      await s.page.getByRole('link', { name: 'Login email', exact: true }).click();
      const button = s.page.getByRole('button', { name: 'Verify it is you' });
      await button.waitFor({ timeout: 15000 });
      const held = await holdCallback(s.context, s.page, () => button.click({ noWaitAfter: true }));
      await lateCallbackAfterLostClick(s.context, s.page, held, '/signin/error', 'PAYROLL_OFFICER');
      await s.context.close();
      return 'step-up callback accepted; browser refused (401) with the newer marker; the new session works with the older marker restored';
    });

    await check('cross-tab: signing in elsewhere makes the button answer 409, explain and restore the app without signing anything out', async () => {
      await control('/control/as?role=admin');
      const first = await newContext();
      await first.page.goto(`${APP}/login`);
      await serviceButton(first.page).waitFor({ timeout: 20000 });
      const other = await first.context.newPage();
      await startSignIn(other);
      await nav(other).waitFor({ timeout: 30000 });
      await verifySignedIn(first.context, other, 'ADMIN');
      const response = first.page.waitForResponse((r) => new URL(r.url()).pathname === LOOKUP);
      await serviceButton(first.page).click();
      const res = await response;
      const body = await res.json();
      expect(res.status() === 409 && body.type === LIVE_TYPE && !('logoutUrl' in body), `status=${res.status()} type=${body.type}`);
      await alertWith(first.page, STILL_SIGNED_IN).waitFor({ timeout: 20000 });
      await nav(first.page).waitFor({ timeout: 20000 });
      expect(first.seen.logouts.length === 0, 'provider logout not visited');
      expect((await apiFetch(other, '/api/auth/me')).status === 200 && await providerCookie(first.context), 'both sessions intact');
      await first.context.close();
      return '409 session-live with no URL; message shown; app restored; app and provider sessions intact';
    });
  } finally {
    await browser.close();
  }
  return { meta, results, sensitive: [...sensitive] };
}
