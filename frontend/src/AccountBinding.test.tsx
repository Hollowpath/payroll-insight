import { act, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from './App';
import { AuthProvider } from './auth';
import {
  csrfToken, pinAccount, request, requestBlob, setAccessToken, setAccountChangedHandler, setHostedMode, setUnauthorizedHandler,
} from './http';
import { browser } from './navigation';
import { admin, count, mockApi, officer, only, type Handler, type Reply } from './test-harness';

const hostedMode: Handler = () => ({ status: 200, body: { mode: 'hosted' } });
const meAs = (user: object, token = 'token-one'): Handler => () => ({ status: 200, body: { ...user, csrfToken: token } });
const unauthenticated: Handler = () => ({ status: 401, body: { title: 'Unauthorized', detail: 'Sign in required.' } });
const csrfRefusal: Handler = () => ({ status: 403, body: { type: 'urn:hrpayroll:problem:csrf-refused', title: 'Forbidden', detail: 'No.' } });
const accountChanged: Handler = () => ({ status: 409, body: { type: 'urn:hrpayroll:problem:account-changed', title: 'Conflict', detail: 'No.' } });
const ok: Handler = () => ({ status: 200, body: {} });
const LOGOUT_URL = 'https://idp.example.invalid/logout';
const BLOCKED = /a different account is signed in/i;
const STEP_UP = '/api/account/email-change/step-up';

let go: ReturnType<typeof vi.spyOn>;

beforeEach(() => {
  go = vi.spyOn(browser, 'go').mockImplementation(() => {});
  document.cookie = 'XSRF-TOKEN=from-a-cookie; path=/';          // never read any more
});
afterEach(() => {
  vi.unstubAllGlobals();
  go.mockRestore();
  setHostedMode(false);
  setAccessToken(null);
  setUnauthorizedHandler(null);
  setAccountChangedHandler(null);
  document.cookie = 'XSRF-TOKEN=; path=/; max-age=0';
  localStorage.clear();
  sessionStorage.clear();
});

function open(path: string) {
  render(
    <MemoryRouter initialEntries={[path]}>
      <AuthProvider>
        <App />
      </AuthProvider>
    </MemoryRouter>,
  );
  return userEvent.setup();
}

/** Hosted mode with the officer's account pinned, as after a restore; no screens. */
function pinned(account: { userId: string; csrfToken?: string } = { userId: 'u2', csrfToken: 'token-one' }) {
  setHostedMode(true);
  pinAccount(account);
  const changed = vi.fn();
  const ended = vi.fn();
  setAccountChangedHandler(changed);
  setUnauthorizedHandler(ended);
  return { changed, ended };
}

function gate() {
  let release: () => void = () => {};
  const opened = new Promise<void>((resolve) => { release = resolve; });
  return { opened, release };
}
const delayed = (opened: Promise<void>, answer: Handler): Handler => async (init) => {
  await opened;
  return answer(init);
};
const settle = () => act(async () => { await new Promise((resolve) => setTimeout(resolve, 0)); });
const inOrder = (...replies: Handler[]): Handler => {
  let n = 0;
  return (init) => replies[Math.min(n++, replies.length - 1)](init);
};

async function signOut(user: ReturnType<typeof userEvent.setup>) {
  await user.click(await screen.findByRole('button', { name: /account menu/ }));
  await user.click(await screen.findByRole('button', { name: 'Sign out' }));
}

describe('the pinned account travels with every authenticated request', () => {
  it('adds the account to reads, writes, downloads, activity and logout, and the in-memory token to unsafe ones', async () => {
    pinned();
    const calls = mockApi({
      'GET /api/x': ok, 'POST /api/x': ok, 'DELETE /api/x': ok,
      'GET /api/file': () => ({ status: 200, text: 'a,b' }),
      'GET /api/auth/session': ok, 'POST /api/auth/activity': ok, 'POST /api/auth/logout': ok,
    });
    await request('/x?a=1');
    await request('/x', { method: 'POST', body: '{}' });
    await request('/x', { method: 'DELETE' });
    await requestBlob('/file');
    await request('/auth/session');
    await request('/auth/activity', { method: 'POST' });
    await request('/auth/logout', { method: 'POST' });
    expect(calls.map((c) => c.headers.get('X-Expected-Account'))).toEqual(Array(7).fill('u2'));
    expect(calls.map((c) => c.headers.get('X-XSRF-TOKEN'))).toEqual([null, 'token-one', 'token-one', null, null, 'token-one', 'token-one']);
    expect(csrfToken()).toBe('token-one');
    expect(calls.some((c) => c.headers.has('Authorization'))).toBe(false);
  });

  it('leaves the exempt paths without it', async () => {
    pinned();
    const calls = mockApi({ 'GET /api/auth/me': ok, 'GET /api/auth/mode': ok, 'GET /api/auth/hosted/provider-logout': ok });
    await request('/auth/me');
    await request('/auth/mode');
    await request('/auth/hosted/provider-logout');
    expect(calls.map((c) => c.headers.has('X-Expected-Account'))).toEqual([false, false, false]);
  });

  it('is pinned from the restore, never read from a cookie, and written to no storage', async () => {
    const calls = mockApi({
      'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': meAs(admin),
      'GET /api/auth/session': () => ({ status: 200, body: { serverTime: new Date().toISOString(), idleExpiresAt: new Date(Date.now() + 3_600_000).toISOString(), absoluteExpiresAt: new Date(Date.now() + 7_200_000).toISOString() } }),
      'POST /api/auth/logout': () => ({ status: 200, body: { logoutUrl: LOGOUT_URL } }),
    });
    const user = open('/employees');
    await screen.findByText('There are no employees yet.');
    expect(only(calls, 'GET /api/employees?page=0&size=20')[0].headers.get('X-Expected-Account')).toBe('u1');
    expect(only(calls, 'GET /api/auth/session')[0].headers.get('X-Expected-Account')).toBe('u1');
    expect(only(calls, 'GET /api/auth/me')[0].headers.has('X-Expected-Account')).toBe(false);
    await signOut(user);
    await waitFor(() => expect(go).toHaveBeenCalledExactlyOnceWith(LOGOUT_URL));
    const logout = only(calls, 'POST /api/auth/logout')[0];
    expect([logout.headers.get('X-Expected-Account'), logout.headers.get('X-XSRF-TOKEN')]).toEqual(['u1', 'token-one']);
    expect([localStorage.length, sessionStorage.length]).toEqual([0, 0]);
  });

  it('names the account in the step-up URL', async () => {
    mockApi({
      'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': meAs(officer),
      'GET /api/account/email-change': () => ({ status: 200, body: { state: 'AWAITING_CODE', maskedNewEmail: 'n***@example.invalid', expiresAt: null, failureMessage: null, canStart: false, canCancel: true, canConfirm: false, diverged: false } }),
    });
    const user = open('/account/email');
    await user.click(await screen.findByRole('button', { name: 'Verify it is you' }));
    expect(go).toHaveBeenCalledExactlyOnceWith(`${STEP_UP}?account=u2`);
  });

  it('adds nothing in local mode and does not re-check on focus', async () => {
    const calls = mockApi({ 'POST /api/auth/login': () => ({ status: 200, body: { accessToken: 't', tokenType: 'Bearer', expiresInSeconds: 900, user: admin } }) });
    const user = open('/login');
    await user.type(await screen.findByLabelText('Email'), 'someone@example.invalid');
    await user.type(screen.getByLabelText('Password'), 'not-a-real-password');
    await user.click(screen.getByRole('button', { name: 'Sign in' }));
    await screen.findByText('There are no employees yet.');
    act(() => { window.dispatchEvent(new Event('focus')); window.dispatchEvent(new Event('pageshow')); });
    await settle();
    expect(calls.some((c) => c.headers.has('X-Expected-Account') || c.headers.has('X-XSRF-TOKEN'))).toBe(false);
    expect(count(calls, 'GET /api/auth/me')).toBe(0);
  });
});

describe('409 account-changed', () => {
  it('unmounts the app and offers only a full reload: no retry, sign-out, activity or polling', async () => {
    const reload = vi.spyOn(browser, 'reload').mockImplementation(() => {});
    const calls = mockApi({ 'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': meAs(admin), 'GET /api/employees': accountChanged });
    const user = open('/employees');
    expect(await screen.findByRole('heading', { name: BLOCKED })).toBeInTheDocument();
    expect(screen.queryByRole('navigation')).not.toBeInTheDocument();
    expect(screen.queryByText(/Synthetic Admin/)).not.toBeInTheDocument();
    expect(screen.getAllByRole('button').map((b) => b.textContent)).toEqual(['Reload the page']);
    const before = calls.length;
    act(() => {
      window.dispatchEvent(new Event('focus'));
      window.dispatchEvent(new Event('pageshow'));
      window.dispatchEvent(new KeyboardEvent('keydown'));
    });
    await expect(request('/x', { method: 'POST' })).rejects.toMatchObject({ status: 409 });
    await settle();
    expect(calls.length).toBe(before);
    expect(count(calls, 'POST /api/auth/logout')).toBe(0);
    expect(count(calls, 'GET /api/employees?page=0&size=20')).toBe(1);
    await user.click(screen.getByRole('button', { name: 'Reload the page' }));
    expect(reload).toHaveBeenCalledOnce();
    expect(go).not.toHaveBeenCalled();
    reload.mockRestore();
  });

  it('blocks on a refused sign-out without going to the provider', async () => {
    const calls = mockApi({ 'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': meAs(admin), 'POST /api/auth/logout': accountChanged });
    const user = open('/employees');
    await signOut(user);
    expect(await screen.findByRole('heading', { name: BLOCKED })).toBeInTheDocument();
    expect(count(calls, 'POST /api/auth/logout')).toBe(1);
    expect(go).not.toHaveBeenCalled();
  });

  it('is told apart from any other 409, and never retried', async () => {
    const { changed, ended } = pinned();
    const calls = mockApi({ 'POST /api/x': accountChanged, 'POST /api/y': () => ({ status: 409, body: { title: 'Conflict', detail: 'Stale version.' } }) });
    await expect(request('/y', { method: 'POST' })).rejects.toMatchObject({ status: 409, message: 'Stale version.' });
    expect(changed).not.toHaveBeenCalled();
    await expect(request('/x', { method: 'POST' })).rejects.toMatchObject({ status: 409 });
    expect(changed).toHaveBeenCalledOnce();
    expect(ended).not.toHaveBeenCalled();
    expect(count(calls, 'POST /api/x')).toBe(1);
  });
});

describe('403 csrf-refused', () => {
  const write = () => request('/x', { method: 'POST', body: '{"n":1}', headers: { 'Idempotency-Key': 'k1' } });

  it('refetches /me and, for the same account, retries once with the new token and the same request', async () => {
    const { changed } = pinned();
    const calls = mockApi({ 'GET /api/auth/me': meAs(officer, 'token-two'), 'POST /api/x': inOrder(csrfRefusal, ok) });
    await expect(write()).resolves.toEqual({});
    const writes = only(calls, 'POST /api/x');
    expect(writes.map((c) => c.headers.get('X-XSRF-TOKEN'))).toEqual(['token-one', 'token-two']);
    expect(writes.map((c) => c.headers.get('X-Expected-Account'))).toEqual(['u2', 'u2']);
    expect(writes.map((c) => c.headers.get('Idempotency-Key'))).toEqual(['k1', 'k1']);
    expect(writes.map((c) => c.body)).toEqual(['{"n":1}', '{"n":1}']);
    expect(csrfToken()).toBe('token-two');
    expect(changed).not.toHaveBeenCalled();
  });

  it('gives up after one retry', async () => {
    pinned();
    const calls = mockApi({ 'GET /api/auth/me': meAs(officer, 'token-two'), 'POST /api/x': csrfRefusal });
    await expect(write()).rejects.toMatchObject({ status: 403 });
    expect(count(calls, 'POST /api/x')).toBe(2);
    expect(count(calls, 'GET /api/auth/me')).toBe(1);
  });

  it('never retries under a different account: it blocks', async () => {
    const { changed } = pinned();
    const calls = mockApi({ 'GET /api/auth/me': meAs(admin, 'token-two'), 'POST /api/x': inOrder(csrfRefusal, ok) });
    await expect(write()).rejects.toMatchObject({ status: 409 });
    expect(count(calls, 'POST /api/x')).toBe(1);
    expect(changed).toHaveBeenCalledOnce();
    expect(csrfToken()).not.toBe('token-two');
  });

  it('ends the session, without a retry, when there is none any more', async () => {
    const { changed, ended } = pinned();
    const calls = mockApi({ 'GET /api/auth/me': unauthenticated, 'POST /api/x': inOrder(csrfRefusal, ok) });
    await expect(write()).rejects.toMatchObject({ status: 401 });
    expect(count(calls, 'POST /api/x')).toBe(1);
    expect(ended).toHaveBeenCalledOnce();
    expect(changed).not.toHaveBeenCalled();
  });

  it('keeps the refusal, without a retry or a block, when /me cannot be read', async () => {
    const { changed } = pinned();
    const calls = mockApi({ 'GET /api/auth/me': () => ({ status: 503, body: {} }), 'POST /api/x': inOrder(csrfRefusal, ok) });
    await expect(write()).rejects.toMatchObject({ status: 403 });
    expect(count(calls, 'POST /api/x')).toBe(1);
    expect(changed).not.toHaveBeenCalled();
  });

  it('does not retry when the account was pinned again while /me was being read', async () => {
    pinned();
    const held = gate();
    const calls = mockApi({ 'GET /api/auth/me': delayed(held.opened, meAs(officer)), 'POST /api/x': inOrder(csrfRefusal, ok) });
    const result = write().catch((e: unknown) => e);
    await waitFor(() => expect(count(calls, 'GET /api/auth/me')).toBe(1));
    pinAccount({ userId: 'u1', csrfToken: 'other' });
    held.release();
    await expect(result).resolves.toMatchObject({ status: 0 });
    expect(count(calls, 'POST /api/x')).toBe(1);
  });
});

describe('replies to requests started under a previous identity', () => {
  it.each<[string, Reply]>([
    ['data', { status: 200, body: { secret: 'old' } }],
    ['a 401', { status: 401, body: {} }],
    ['a 409 account-changed', { status: 409, body: { type: 'urn:hrpayroll:problem:account-changed' } }],
    ['a csrf refusal', { status: 403, body: { type: 'urn:hrpayroll:problem:csrf-refused' } }],
  ])('discards %s without touching the newer one', async (_name, reply) => {
    const { changed, ended } = pinned();
    const held = gate();
    const calls = mockApi({ 'POST /api/x': delayed(held.opened, () => reply) });
    const result = request('/x', { method: 'POST' }).catch((e: unknown) => e);
    pinAccount({ userId: 'u1', csrfToken: 'other' });
    held.release();
    await expect(result).resolves.toMatchObject({ status: 0 });
    expect(changed).not.toHaveBeenCalled();
    expect(ended).not.toHaveBeenCalled();
    expect(calls.length).toBe(1);
  });

  it('discards a late download', async () => {
    pinned();
    const held = gate();
    mockApi({ 'GET /api/file': delayed(held.opened, () => ({ status: 200, text: 'old' })) });
    const result = requestBlob('/file').catch((e: unknown) => e);
    pinAccount({ userId: 'u1', csrfToken: 'other' });
    held.release();
    await expect(result).resolves.toMatchObject({ status: 0 });
  });
});

describe('re-check on return to the page', () => {
  const returns: [string, () => void][] = [
    ['focus', () => window.dispatchEvent(new Event('focus'))],
    ['visibilitychange', () => document.dispatchEvent(new Event('visibilitychange'))],
    ['pageshow', () => window.dispatchEvent(new Event('pageshow'))],
  ];

  it.each(returns)('on %s, blocks when another account is signed in', async (_name, fire) => {
    let now: Handler = meAs(admin);
    const calls = mockApi({ 'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': (init) => now(init) });
    open('/employees');
    await screen.findByText('There are no employees yet.');
    now = meAs(officer, 'token-two');
    act(() => { fire(); });
    expect(await screen.findByRole('heading', { name: BLOCKED })).toBeInTheDocument();
    expect(screen.queryByRole('navigation')).not.toBeInTheDocument();
    expect(only(calls, 'GET /api/auth/me')[1].headers.get('X-Background-Poll')).toBe('1');
  });

  it('changes nothing for the same account, and does not pin again', async () => {
    let now: Handler = meAs(admin);
    const calls = mockApi({ 'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': (init) => now(init) });
    open('/employees');
    await screen.findByText('There are no employees yet.');
    now = meAs({ ...admin, displayName: 'Renamed' }, 'token-two');
    act(() => { window.dispatchEvent(new Event('focus')); });
    await waitFor(() => expect(count(calls, 'GET /api/auth/me')).toBe(2));
    await settle();
    expect(screen.getByRole('navigation', { name: 'Main' })).toBeInTheDocument();
    expect(screen.queryByText(/Renamed/)).not.toBeInTheDocument();
    expect(csrfToken()).toBe('token-one');
  });

  it('ends the session on 401, and checks nothing once signed out', async () => {
    let now: Handler = meAs(admin);
    const calls = mockApi({ 'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': (init) => now(init) });
    open('/employees');
    await screen.findByText('There are no employees yet.');
    now = unauthenticated;
    act(() => { window.dispatchEvent(new Event('focus')); });
    expect(await screen.findByText('Your session has ended. Please sign in again.')).toBeInTheDocument();
    act(() => { window.dispatchEvent(new Event('focus')); });
    await settle();
    expect(count(calls, 'GET /api/auth/me')).toBe(2);
    expect(csrfToken()).toBeNull();
  });

  it('still follows the provider logout when a re-check finds the session over before Sign out is answered', async () => {
    let now: Handler = meAs(admin);
    const held = gate();
    mockApi({
      'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': (init) => now(init),
      'POST /api/auth/logout': delayed(held.opened, () => ({ status: 200, body: { logoutUrl: LOGOUT_URL } })),
    });
    const user = open('/employees');
    await signOut(user);
    now = unauthenticated;
    act(() => { window.dispatchEvent(new Event('focus')); });
    await screen.findByRole('button', { name: /continue to sign in/i });
    held.release();
    await waitFor(() => expect(go).toHaveBeenCalledExactlyOnceWith(LOGOUT_URL));
  });
});
