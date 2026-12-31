// The browser checks. Everything is synthetic. Evidence recorded here is names, flags, statuses and paths only: never a cookie
// value, an authorization code, a state, a token or a subject.
import { chromium } from 'playwright-core';
import { readFileSync } from 'node:fs';
import https from 'node:https';
import { chromeTrustArg, trustOnly } from './tls-trust.mjs';

// Defaults are the two-port local smoke test (docs/hosted-smoke-test.md); the container rehearsal passes its own origins.
let APP = 'https://app.localhost:8443';
let IDP = 'https://127.0.0.1:9443';
// One session cookie per sign-in, each with its own random suffix; markers share the prefix and authenticate nothing.
export const SESSION_PREFIX = '__Host-hrp_session_';
const SESSION_NAME = /^__Host-hrp_session_[A-Za-z0-9_-]{16}$/;
const BINDER = '__Host-hrp_tx';
const ACCOUNT_TYPE = 'urn:hrpayroll:problem:account-changed';
const CSRF_TYPE = 'urn:hrpayroll:problem:csrf-refused';
const LIVE_TYPE = 'urn:hrpayroll:problem:session-live';
const LOOKUP = '/api/auth/hosted/provider-logout';
const PROVIDER_COOKIE = 'stub_provider_session';                          // HostedRehearsalStub.ProviderSessions.COOKIE
const SERVICE_BUTTON = 'Sign out of the sign-in service';
const UNCONFIRMED = 'Sign-out could not be confirmed. Please try again.';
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

export async function runChecks({ browserPath, control, app, idp, launchArgs = [], trustedCert }) {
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
  const sessionCookies = async (context) => (await context.cookies(APP)).filter((c) => c.name.startsWith(SESSION_PREFIX));
  /** The one session cookie a signed-in browser holds once the app has asked /me (which removes strictly older ones). */
  const theSessionCookie = async (context) => {
    const all = await sessionCookies(context);
    expect(all.length === 1, `session cookies in the jar=${all.length}`);
    return all[0];
  };
  const cookiePair = (c) => `${c.name}=${c.value}`;
  const hasSessionName = (names) => names.some((n) => n.startsWith(SESSION_PREFIX));
  /** Puts a cookie the browser held before back into its jar, as a browser that never dropped it would still have it. */
  const restoreCookie = (context, c) => context.addCookies([{ name: c.name, value: c.value, domain: new URL(APP).hostname, path: '/', secure: true, httpOnly: true, sameSite: 'Strict', expires: c.expires }]);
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
    const session = await theSessionCookie(context);
    sensitive.add(session.value);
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
   * A callback the browser has made: its answer deletes no cookie and does not touch the binder, the browser still holds the binder,
   * and sending the same callback again with it is refused with no session, so the login was consumed.
   */
  const expectConsumed = async (context, request) => {
    const answered = await setCookiesOf(await request.response());
    expect(!answered.some((c) => c.startsWith(`${BINDER}=`) || deletes(c)), 'the callback response deletes no cookie and does not touch the binder');
    const binder = (await cookieNamed(context, BINDER))?.value;
    expect(binder, 'the binder cookie is retained');
    sensitive.add(binder);
    const u = new URL(request.url());
    for (const v of u.searchParams.values()) sensitive.add(v);
    const again = await outside('GET', `${u.pathname}${u.search}`, { cookie: `${BINDER}=${binder}` });
    expect(again.status === 302 && again.location.endsWith('/signin/error') && again.setCookies.length === 0, `replay status=${again.status} cookies set=${again.setCookies.length}`);
  };
  /** Whatever session-prefixed cookies the browser holds, none of them authenticates (a marker never does). */
  const expectNoSession = async (context) => {
    for (const c of await sessionCookies(context)) {
      const r = await outside('GET', '/api/auth/me', { cookie: cookiePair(c) });
      expect(r.status === 401, `a cookie in the jar authenticates: ${r.status}`);
    }
  };
  /** An ended session's cookie alone, from outside: no restore, no read, no write. */
  const expectDead = async (c) => {
    const statuses = [];
    for (const [method, pathname] of [['GET', '/api/auth/me'], ['GET', '/api/employees'], ['POST', '/api/auth/activity']]) {
      statuses.push((await outside(method, pathname, { cookie: cookiePair(c), origin: APP })).status);
    }
    expect(statuses.every((x) => x === 401), `ended session cookie: me/list/write=${statuses.join('/')}`);
  };
  /** An ended session's cookie, sent again: refused, and (being the only one, so the newest) not deleted. */
  const expectStaleRefusal = async (c) => {
    const r = await outside('GET', '/api/auth/me', { cookie: cookiePair(c) });
    expect(r.status === 401 && r.setCookies.length === 0, `stale cookie: status=${r.status} cookies set=${r.setCookies.length}`);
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
      expect(!hasSessionName(names), 'no session cookie yet on the callback');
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
      const c = await theSessionCookie(context);
      expect(SESSION_NAME.test(c.name), 'per-sign-in cookie name');
      const lifetime = c.expires - Date.now() / 1000;
      expect(c.secure && c.httpOnly && c.sameSite === 'Strict' && c.path === '/' && c.domain === new URL(APP).hostname, `flags=${JSON.stringify({ secure: c.secure, httpOnly: c.httpOnly, sameSite: c.sameSite, path: c.path, domain: c.domain })}`);
      expect(lifetime > 28700 && lifetime <= 28800, `lifetime=${Math.round(lifetime)}s`);
      sensitive.add(c.value);
      expect(await cookieNamed(context, 'XSRF-TOKEN') === undefined, 'no XSRF-TOKEN cookie is set');
      const me = await apiFetch(page, '/api/auth/me');
      expect(typeof me.body?.csrfToken === 'string' && me.body.csrfToken.length > 10, '/me carries the CSRF token');
      sensitive.add(me.body.csrfToken);
      const stored = await page.evaluate(() => [localStorage.length, sessionStorage.length, document.cookie.includes('__Host-hrp_session'), document.cookie.includes('XSRF')]);
      expect(stored[0] === 0 && stored[1] === 0 && stored[2] === false && stored[3] === false, `storage/readable=${stored}`);
      return `Secure HttpOnly SameSite=Strict Path=/ host-only; lifetime ${Math.round(lifetime)}s; no XSRF-TOKEN cookie (token from /me); nothing script-readable; no browser storage`;
    });

    await check('first same-origin API call carries the Strict session cookie and nothing else for auth', async () => {
      const afterCallback = seen.api.slice(seen.api.indexOf(seen.callbacks[0]) + 1);
      const me = afterCallback.find((r) => new URL(r.url()).pathname === '/api/auth/me');
      expect(me, 'the SPA called /api/auth/me after the callback');
      const names = await cookieNames(me);
      const headers = await me.allHeaders();
      expect(hasSessionName(names), `cookies=${names.join(',')}`);
      expect(!('authorization' in headers), 'no Authorization header');
      const callback = await seen.callbacks[0].response();
      expect(callback.status() === 302, `callback status=${callback.status()}`);
      const res = await me.response();
      expect(res.status() === 200, `me status=${res.status()}`);
      expect((await res.json()).role === 'ADMIN', 'role is ADMIN');
      expect(seen.api.every((r) => !('authorization' in r.headers())), 'no API request used a bearer token');
      return 'GET /api/auth/me -> 200 ADMIN with the session cookie, no Authorization header';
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
      await probe.close();
      expect(!hasSessionName(names), `cross-site-initiated navigation sent: ${names.join(',')}`);
      return `cross-site-initiated GET to the app sent cookies: [${names.join(', ')}] (session cookie withheld)`;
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
      await unlinked.page.goto(`${APP}/api/auth/hosted/login`);
      await unlinked.page.waitForURL((u) => u.pathname === '/signin/error' || u.pathname === '/signin/not-authorized', { timeout: 30000 });
      expect(await unlinked.page.getByRole('heading', { name: /sign-in failed|not authorized/i }).count() === 1, 'refused before the link exists');
      await expectNoSession(unlinked.context);                                // the failed sign-in may leave a marker, never a session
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
    const copied = (await sessionCookies(context)).at(0);                   // held in memory only, never recorded
    await check('logout: CSRF-protected POST, then the provider logout, then back signed out', async () => {
      const logoutReq = page.waitForRequest((r) => new URL(r.url()).pathname === '/api/auth/logout');
      const providerLogout = page.waitForRequest((r) => r.url().startsWith(`${IDP}/logout`));
      await signOut(page);
      const req = await logoutReq;
      const headers = await req.allHeaders();
      expect(req.method() === 'POST' && typeof headers['x-xsrf-token'] === 'string' && headers['x-xsrf-token'].length > 10, 'POST with X-XSRF-TOKEN');
      const answer = await req.response();
      expect(answer.status() === 200, 'logout 200');
      const set = await setCookiesOf(answer);
      expect(set.length === 1 && !deletes(set[0]) && set[0].startsWith(SESSION_PREFIX) && !set[0].startsWith(`${copied?.name}=`), `the logout response sets one marker and deletes nothing: ${set.map((c) => c.split('=')[0])}`);
      await providerLogout;
      await signInButton(page).waitFor({ timeout: 20000 });
      expect(new URL(page.url()).origin === APP && new URL(page.url()).pathname === '/login', `ended at ${new URL(page.url()).pathname}`);
      expect(copied, 'a session cookie was held before logout');
      await expectRefused(page);                                              // whatever the browser holds now
      await expectDead(copied);                                               // revoked at the server
      await restoreCookie(context, copied);                                   // and with the old session cookie still there
      await expectRefused(page);
      await expectConsumed(context, seen.callbacks[0]);
      return 'POST /api/auth/logout -> 200 setting only a marker (no deletion); provider logout followed; back at /login; old cookie refused (read 401, write 401); consumed login not replayable';
    });

    await check('a copied session cookie is rejected after logout (reads, writes and restore)', async () => {
      expect(copied, 'a cookie value was captured before logout');
      const thief = await newContext();
      await restoreCookie(thief.context, copied);
      await thief.page.goto(`${APP}/login`);
      await signInButton(thief.page).waitFor({ timeout: 20000 });
      const me = await apiFetch(thief.page, '/api/auth/me');
      const list = await apiFetch(thief.page, '/api/employees');
      const write = await apiFetch(thief.page, '/api/employees', { method: 'POST', headers: { 'Content-Type': 'application/json', 'X-XSRF-TOKEN': 'x'.repeat(40) }, body: '{}' });
      await thief.context.close();
      expect(me.status === 401 && list.status === 401, `me=${me.status} list=${list.status}`);
      expect(write.status === 401, `write=${write.status}`);
      await expectStaleRefusal(copied);
      return `copied cookie -> /api/auth/me ${me.status}, GET /api/employees ${list.status}, write ${write.status}; SPA showed the sign-in screen`;
    });

    // ---- provider sessions, forced re-authentication and finishing a sign-out at the provider ----------------------------------
    const providerCookie = async (context) => (await context.cookies(IDP)).find((c) => c.name === PROVIDER_COOKIE);
    const providerState = async () => Object.fromEntries((await control('/control/idp-state')).trim().split(' ').map((kv) => { const [k, v] = kv.split('='); return [k, Number(v)]; }));
    const serviceButton = (page) => page.getByRole('button', { name: SERVICE_BUTTON });
    const alertWith = (page, text) => page.getByRole('alert').filter({ hasText: text });
    const lookups = (seen) => seen.api.filter((r) => new URL(r.url()).pathname === LOOKUP);
    /** Ends the browser's server session from outside (revocation): the browser keeps its cookies and is not told. */
    const revokeOutside = async (context) => {
      const jar = await context.cookies(APP);
      const session = await theSessionCookie(context);
      sensitive.add(session.value);
      const header = jar.map(cookiePair).join('; ');
      const me = await outside('GET', '/api/auth/me', { cookie: header });
      expect(me.status === 200, `the session to revoke is live: ${me.status}`);
      const who = JSON.parse(me.body);
      sensitive.add(who.csrfToken);
      const answer = await outside('POST', '/api/auth/logout', { cookie: header, 'x-xsrf-token': who.csrfToken, 'x-expected-account': who.userId, origin: APP });
      // The answer never reaches the browser, so its marker does not either: the browser keeps exactly what it had.
      expect(answer.setCookies.length === 1 && !deletes(answer.setCookies[0]) && answer.setCookies[0].startsWith(SESSION_PREFIX), 'the logout response sets one marker and deletes nothing');
      return answer.status;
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
      s.session = undefined;
      await context.clearCookies({ name: /^__Host-hrp_session_/ });
      expect(await providerCookie(context), 'the provider session is still there');
    };
    /** Marks the current document, so a later wait can tell that the browser really left it (the sign-out often starts on /login). */
    const markDocument = (page) => page.evaluate(() => { window.__beforeProvider = true; });
    /** After the browser was sent to the provider's logout: it got there once, with the configured values, and came back signed out. */
    const finishedAtProvider = async ({ context, page, seen, session }) => {
      await page.waitForFunction(() => !window.__beforeProvider && window.location.pathname === '/login', null, { timeout: 20000 });
      expect(new URL(page.url()).origin === APP, 'back on the app origin');
      await signInButton(page).waitFor({ timeout: 20000 });
      expect(seen.logouts.length === 1, `provider logout visits=${seen.logouts.length}`);
      const q = new URL(seen.logouts[0].url()).searchParams;
      expect(q.get('logout_uri') === `${APP}/login` && q.get('client_id') === new URL(seen.authorizes[0].url()).searchParams.get('client_id'), 'configured client id and logout destination');
      expect(await providerCookie(context) === undefined, 'provider session cookie cleared');
      // Whatever is left (a marker, perhaps the ended session's cookie) authenticates nothing, and neither does the old cookie put back.
      await expectNoSession(context);
      await expectRefused(page);
      if (session) {
        await expectDead(session);
        await restoreCookie(context, session);
        await expectRefused(page);
      }
    };
    const useServiceButton = async (s) => {
      await serviceButton(s.page).waitFor({ timeout: 10000 });
      await markDocument(s.page);
      await serviceButton(s.page).click();
      await finishedAtProvider(s);
    };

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
      ['expiry (idle limit passed)', async () => {
        const answer = (await control('/control/expire-sessions')).trim();
        expect(/^expired=[1-9]/.test(answer), `answer=${answer}`);
      }],
      ['revocation (signed out by another request)', async (context) => {
        const status = await revokeOutside(context);
        expect(status === 200, `revocation status=${status}`);
      }],
    ]) {
      await check(`after ${name}, the sign-in screen's button reaches the provider logout and clears its session`, async () => {
        const s = await signedInContext();
        await end(s.context);
        await s.page.reload();
        await signInButton(s.page).waitFor({ timeout: 20000 });
        expect(lookups(s.seen).length === 0 && s.seen.logouts.length === 0, 'no lookup or provider visit without a click');
        expect((await theSessionCookie(s.context)).value === s.session.value, 'the refusal left the session cookie in place');
        await expectStaleRefusal(s.session);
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
      expect(await revokeOutside(s.context) === 200, 'revoked elsewhere');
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
      const held = (await theSessionCookie(context)).value;                   // memory only
      let attempt = 0;
      let lostStatus = null;
      // route.fetch() is deliberately not used: it applies Set-Cookie to the context. The first request reaches the server from Node.
      await page.route(`${APP}/api/auth/logout`, async (route) => {
        attempt += 1;
        if (attempt === 1) lostStatus = await revokeOutside(context).catch((e) => e.message);
        if (attempt <= 2) return route.abort('connectionreset');
        return route.fallback();
      });
      await signOut(page);
      await alertWith(page, UNCONFIRMED).waitFor({ timeout: 20000 });
      expect(lostStatus === 200, `server answered ${lostStatus}`);
      expect((await theSessionCookie(context)).value === held && await providerCookie(context), 'browser cookies untouched, as after a truly lost response');
      const retry = page.waitForEvent('requestfailed', (r) => new URL(r.url()).pathname === '/api/auth/logout');
      await signOut(page);
      await retry;
      await alertWith(page, UNCONFIRMED).waitFor({ timeout: 20000 });
      expect(await nav(page).isVisible() && s.seen.logouts.length === 0 && lookups(s.seen).length === 0, 'still on the app; provider not visited');
      await page.route(`${APP}${LOOKUP}`, (route) => route.fulfill({ status: 500, contentType: 'application/problem+json', body: '{"title":"Error","status":500}' }));
      await signOut(page);                                                    // reaches the server: 401, then the lookup fails
      await alertWith(page, LOOKUP_FAILED).waitFor({ timeout: 20000 });
      expect(s.seen.logouts.length === 0 && await providerCookie(context), 'provider not visited');
      await page.unroute(`${APP}${LOOKUP}`);
      await useServiceButton(s);
      await context.close();
      return 'lost response and failed retry: unconfirmed alert; 401 with failed lookup: lookup alert; button then reached the provider logout';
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
