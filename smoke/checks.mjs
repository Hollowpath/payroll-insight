// The browser checks. Everything is synthetic. Evidence recorded here is names, flags, statuses and paths only: never a cookie
// value, an authorization code, a state, a token or a subject.
import { chromium } from 'playwright-core';
import { readFileSync } from 'node:fs';
import { chromeTrustArg } from './tls-trust.mjs';

// Defaults are the two-port local smoke test (docs/hosted-smoke-test.md); the container rehearsal passes its own origins.
let APP = 'https://app.localhost:8443';
let IDP = 'https://127.0.0.1:9443';
const SESSION = '__Host-hrp_session';
const BINDER = '__Host-hrp_tx';
const XSRF = 'XSRF-TOKEN';
const CSRF_TYPE = 'urn:hrpayroll:problem:csrf-refused';

/** Signs out through the account menu: Sign out lives inside it and is only in the page once the menu is open (wide screens). */
export async function signOut(page) {
  const out = page.getByRole('button', { name: 'Sign out' });
  if (!(await out.isVisible().catch(() => false))) await page.getByRole('button', { name: /account menu/i }).click();
  await out.click();
}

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
    const seen = { api: [], callbacks: [], authorizes: [], bearer: 0 };
    page.on('request', (req) => {
      const u = new URL(req.url());
      if (u.origin === APP && u.pathname.startsWith('/api/')) {
        seen.api.push(req);
      }
      if (u.origin === APP && u.pathname === '/api/auth/hosted/callback') seen.callbacks.push(req);
      if (u.origin === IDP && u.pathname === '/authorize') seen.authorizes.push(req);
    });
    return { context, page, seen };
  };
  const cookieNames = async (req) => ((await req.allHeaders()).cookie ?? '').split(';').map((c) => c.trim().split('=')[0]).filter(Boolean);
  const cookieNamed = async (context, name) => (await context.cookies(APP)).find((c) => c.name === name);
  const signInButton = (page) => page.getByRole('button', { name: /continue to sign in/i });
  const nav = (page) => page.getByRole('navigation', { name: 'Main' });
  const apiFetch = (page, path, init = {}) => page.evaluate(async ([p, i]) => {
    const r = await fetch(p, { credentials: 'same-origin', ...i });
    let body = null;
    try { body = await r.json(); } catch { /* no body */ }
    return { status: r.status, body };
  }, [path, init]);
  const xsrfOf = async (context) => (await cookieNamed(context, XSRF))?.value ?? '';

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
      expect(!names.includes(SESSION), 'no session cookie yet on the callback');
      return `callback sent cookies: ${names.join(', ')}; landed on ${new URL(page.url()).pathname}`;
    });

    await check('binder cookie attributes at login start (__Host-, Secure, HttpOnly, Lax, Path=/, no Domain)', async () => {
      const raw = setCookieOnLogin.find((c) => c.startsWith(`${BINDER}=`));
      expect(raw, 'login response set the binder');
      const attrs = raw.split(';').slice(1).map((a) => a.trim().toLowerCase());
      expect(attrs.includes('secure') && attrs.includes('httponly') && attrs.includes('samesite=lax') && attrs.includes('path=/') && !attrs.some((a) => a.startsWith('domain')), `attrs=${attrs.join('; ')}`);
      expect((await cookieNamed(context, BINDER)) === undefined, 'binder is cleared after the callback');
      return attrs.join('; ');
    });

    await check('session cookie attributes in the browser jar (__Host-, Secure, HttpOnly, Strict, Path=/, host-only, ~8 h)', async () => {
      const c = await cookieNamed(context, SESSION);
      expect(c, 'session cookie present');
      const lifetime = c.expires - Date.now() / 1000;
      expect(c.secure && c.httpOnly && c.sameSite === 'Strict' && c.path === '/' && c.domain === new URL(APP).hostname, `flags=${JSON.stringify({ secure: c.secure, httpOnly: c.httpOnly, sameSite: c.sameSite, path: c.path, domain: c.domain })}`);
      expect(lifetime > 28700 && lifetime <= 28800, `lifetime=${Math.round(lifetime)}s`);
      const x = await cookieNamed(context, XSRF);
      sensitive.add(c.value);
      if (x) sensitive.add(x.value);
      expect(x && x.secure && !x.httpOnly && x.sameSite === 'Strict', 'XSRF-TOKEN is Secure, readable by the SPA, Strict');
      const stored = await page.evaluate(() => [localStorage.length, sessionStorage.length, document.cookie.includes('__Host-hrp_session')]);
      expect(stored[0] === 0 && stored[1] === 0 && stored[2] === false, `storage/readable=${stored}`);
      return `Secure HttpOnly SameSite=Strict Path=/ host-only; lifetime ${Math.round(lifetime)}s; XSRF-TOKEN Secure, not HttpOnly; no browser storage`;
    });

    await check('first same-origin API call carries the Strict session cookie and nothing else for auth', async () => {
      const afterCallback = seen.api.slice(seen.api.indexOf(seen.callbacks[0]) + 1);
      const me = afterCallback.find((r) => new URL(r.url()).pathname === '/api/auth/me');
      expect(me, 'the SPA called /api/auth/me after the callback');
      const names = await cookieNames(me);
      const headers = await me.allHeaders();
      expect(names.includes(SESSION), `cookies=${names.join(',')}`);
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
      expect(!names.includes(SESSION), `cross-site-initiated navigation sent: ${names.join(',')}`);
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
      expect(headers['x-xsrf-token'] === (await xsrfOf(context)), 'header equals the current XSRF-TOKEN cookie');
      expect(!('authorization' in headers), 'no Authorization header');
      const res = await req.response();
      expect(res.status() === 201, `status=${res.status()}`);
      await page.getByRole('heading', { name: 'Employee created' }).waitFor({ timeout: 10000 });
      expect(await page.getByText(/has no password/i).count() === 1, 'passwordless panel shown');
      expect(await page.getByText(/Initial password/i).count() === 0 && await page.getByText(/I have recorded the password/i).count() === 0, 'no one-time-password panel');
      return 'POST /api/employees -> 201 with X-XSRF-TOKEN equal to the cookie; passwordless confirmation shown';
    });

    await check('a write without the CSRF header is rejected with the stable problem type and changes nothing', async () => {
      const before = await apiFetch(page, '/api/employees?page=0&size=50');
      const refused = await apiFetch(page, '/api/employees', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: '{}' });
      expect(refused.status === 403, `status=${refused.status}`);
      expect(refused.body?.type === CSRF_TYPE, `type=${refused.body?.type}`);
      const after = await apiFetch(page, '/api/employees?page=0&size=50');
      expect(before.body.totalElements === after.body.totalElements, 'employee count unchanged');
      expect((await apiFetch(page, '/api/auth/me')).status === 200, 'the session survived the refusal');
      return '403 urn:hrpayroll:problem:csrf-refused; session intact';
    });

    // ---- first-Officer provisioning sequence ----------------------------------------------------------------------------------
    await check('first Officer: the operator links the account the Admin created, and the Officer then signs in', async () => {
      const unlinked = await newContext();
      await control('/control/as?role=officer');
      await unlinked.page.goto(`${APP}/api/auth/hosted/login`);
      await unlinked.page.waitForURL((u) => u.pathname === '/signin/error' || u.pathname === '/signin/not-authorized', { timeout: 30000 });
      expect(await unlinked.page.getByRole('heading', { name: /sign-in failed|not authorized/i }).count() === 1, 'refused before the link exists');
      expect(await cookieNamed(unlinked.context, SESSION) === undefined, 'no session before the link');
      await unlinked.page.getByRole('button', { name: /sign in again/i }).waitFor({ timeout: 10000 });   // explicit retry only
      expect(unlinked.seen.authorizes.length === 1, 'no sign-in loop');
      await unlinked.context.close();

      expect((await control('/control/link-officer')).trim() === 'CREATED', 'operator link');
      const officer = await newContext();
      await officer.page.goto(`${APP}/employees`);
      await signInButton(officer.page).click();
      await nav(officer.page).waitFor({ timeout: 30000 });
      const me = await apiFetch(officer.page, '/api/auth/me');
      expect(me.status === 200 && me.body.role === 'PAYROLL_OFFICER', `officer me=${me.status}/${me.body?.role}`);
      await officer.context.close();
      return 'refused before the link; PAYROLL_OFFICER after';
    });

    // ---- logout and the copied cookie -----------------------------------------------------------------------------------------
    const copied = (await cookieNamed(context, SESSION))?.value;            // held in memory only, never recorded
    await check('logout: CSRF-protected POST, then the provider logout, then back signed out', async () => {
      const logoutReq = page.waitForRequest((r) => new URL(r.url()).pathname === '/api/auth/logout');
      const providerLogout = page.waitForRequest((r) => r.url().startsWith(`${IDP}/logout`));
      await signOut(page);
      const req = await logoutReq;
      const headers = await req.allHeaders();
      expect(req.method() === 'POST' && typeof headers['x-xsrf-token'] === 'string' && headers['x-xsrf-token'].length > 10, 'POST with X-XSRF-TOKEN');
      expect((await (await req.response()).status()) === 200, 'logout 200');
      await providerLogout;
      await signInButton(page).waitFor({ timeout: 20000 });
      expect(new URL(page.url()).origin === APP && new URL(page.url()).pathname === '/login', `ended at ${new URL(page.url()).pathname}`);
      expect(await cookieNamed(context, SESSION) === undefined, 'session cookie cleared in the browser');
      return 'POST /api/auth/logout -> 200; provider logout followed; back at /login; cookie cleared';
    });

    await check('a copied session cookie is rejected after logout (reads, writes and restore)', async () => {
      expect(copied, 'a cookie value was captured before logout');
      const thief = await newContext();
      await thief.context.addCookies([{ name: SESSION, value: copied, domain: new URL(APP).hostname, path: '/', secure: true, httpOnly: true, sameSite: 'Strict' }]);
      await thief.page.goto(`${APP}/login`);
      await signInButton(thief.page).waitFor({ timeout: 20000 });
      const me = await apiFetch(thief.page, '/api/auth/me');
      const list = await apiFetch(thief.page, '/api/employees');
      const write = await apiFetch(thief.page, '/api/employees', { method: 'POST', headers: { 'Content-Type': 'application/json', 'X-XSRF-TOKEN': 'x'.repeat(40) }, body: '{}' });
      await thief.context.close();
      expect(me.status === 401 && list.status === 401, `me=${me.status} list=${list.status}`);
      expect([401, 403].includes(write.status), `write=${write.status}`);
      return `copied cookie -> /api/auth/me ${me.status}, GET /api/employees ${list.status}, write ${write.status}; SPA showed the sign-in screen`;
    });
  } finally {
    await browser.close();
  }
  return { meta, results, sensitive: [...sensitive] };
}
