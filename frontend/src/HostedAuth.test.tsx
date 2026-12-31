import { RESET_SIGN_IN_HELP } from './passwordResetText';
import { act, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from './App';
import { AuthProvider } from './auth';
import { csrfToken, isCsrfRefusal, pinAccount, request, setAccessToken, setHostedMode } from './http';
import { browser } from './navigation';
import { admin, count, mockApi, officer, only, type Call, type Handler } from './test-harness';

const hostedMode: Handler = () => ({ status: 200, body: { mode: 'hosted' } });
const meAs = (user: object): Handler => () => ({ status: 200, body: { ...user, csrfToken: 'csrf-one' } });
const unauthenticated: Handler = () => ({ status: 401, body: { title: 'Unauthorized', detail: 'Sign in required.' } });
const csrfRefusal: Handler = () => ({ status: 403, body: { type: 'urn:hrpayroll:problem:csrf-refused', title: 'Forbidden', detail: 'Any wording at all.' } });
const LOGOUT_URL = 'https://idp.example.invalid/logout?client_id=synthetic&logout_uri=https%3A%2F%2Fapp.example.invalid%2Fsignin';

let go: ReturnType<typeof vi.spyOn>;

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

const noAuthMaterial = (calls: Call[]) => calls.every((c) => !c.headers.has('Authorization'));
const storageEmpty = () => expect([localStorage.length, sessionStorage.length]).toEqual([0, 0]);

beforeEach(() => {
  go = vi.spyOn(browser, 'go').mockImplementation(() => {});
});
afterEach(() => {
  vi.unstubAllGlobals();
  go.mockRestore();
  setHostedMode(false);
  setAccessToken(null);
  localStorage.clear();
  sessionStorage.clear();
});

describe('mode discovery', () => {
  it('shows a retryable error, never the password form, when the mode cannot be read', async () => {
    let healthy = false;
    const calls = mockApi({
      'GET /api/auth/mode': () => (healthy ? { status: 200, body: { mode: 'local' } } : { status: 500, body: { title: 'Error', detail: 'boom' } }),
    });
    const user = open('/login');
    expect(await screen.findByRole('alert')).toHaveTextContent(/could not reach the sign-in service/i);
    expect(screen.queryByLabelText('Email')).not.toBeInTheDocument();
    expect(screen.queryByLabelText('Password')).not.toBeInTheDocument();
    healthy = true;
    await user.click(screen.getByRole('button', { name: 'Try again' }));
    expect(await screen.findByLabelText('Email')).toBeInTheDocument();
    expect(count(calls, 'GET /api/auth/mode')).toBe(2);
  });

  it('treats a network failure and an unrecognised mode the same way', async () => {
    mockApi({ 'GET /api/auth/mode': () => ({ status: 200, body: { mode: 'something-else' } }) });
    open('/login');
    expect(await screen.findByRole('button', { name: 'Try again' })).toBeInTheDocument();
    expect(screen.queryByLabelText('Email')).not.toBeInTheDocument();
    vi.unstubAllGlobals();
    vi.stubGlobal('fetch', vi.fn(async () => { throw new TypeError('offline'); }));
    await userEvent.setup().click(screen.getByRole('button', { name: 'Try again' }));
    expect(await screen.findByRole('button', { name: 'Try again' })).toBeInTheDocument();
    expect(screen.queryByLabelText('Email')).not.toBeInTheDocument();
  });

  it('keeps the local password flow working', async () => {
    const calls = mockApi({
      'POST /api/auth/login': () => ({ status: 200, body: { accessToken: 'token-for-test', tokenType: 'Bearer', expiresInSeconds: 900, user: officer } }),
    });
    const user = open('/login');
    await user.type(await screen.findByLabelText('Email'), 'someone@example.invalid');
    await user.type(screen.getByLabelText('Password'), 'not-a-real-password');
    await user.click(screen.getByRole('button', { name: 'Sign in' }));
    await screen.findByRole('navigation', { name: 'Main' });
    expect(count(calls, 'GET /api/auth/me')).toBe(0);                 // local mode never restores from a cookie
    await waitFor(() => expect(calls.find((c) => c.key.startsWith('GET /api/employees'))?.headers.get('Authorization')).toBe('Bearer token-for-test'));
    storageEmpty();
  });
});

/** The sign-in start, naming the marker the click wrote. */
function signInUrl() {
  return expect.stringMatching(/^\/api\/auth\/hosted\/login\?attempt=[A-Za-z0-9_-]{43}$/) as unknown as string;
}

describe('hosted sign-in and restore', () => {
  it('starts sign-in only when the user asks, by navigating to the backend login', async () => {
    const calls = mockApi({ 'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': unauthenticated });
    const user = open('/login');
    const button = await screen.findByRole('button', { name: /continue to sign in/i });
    expect(screen.queryByLabelText('Password')).not.toBeInTheDocument();
    expect(go).not.toHaveBeenCalled();                                // no automatic redirect
    await user.click(button);
    expect(go).toHaveBeenCalledExactlyOnceWith(signInUrl());
    expect(count(calls, 'POST /api/auth/login')).toBe(0);
  });

  it('keeps the sign-in card and button, with two short lines of help for a first sign-in and a forgotten password', async () => {
    mockApi({ 'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': unauthenticated });
    open('/login');
    expect(await screen.findByRole('heading', { name: 'Sign in' })).toBeInTheDocument();
    const page = screen.getByRole('main');
    expect(within(page).getAllByRole('button').map((b) => b.textContent)).toEqual(['Continue to sign in', 'Sign out of the sign-in service']);
    expect(page).toHaveTextContent('First time? Sign in with the temporary password from your invitation email.');
    expect(page).toHaveTextContent('Forgot your password? Choose that option on the next screen.');
    expect(page).toHaveTextContent(RESET_SIGN_IN_HELP);
    expect(page).not.toHaveTextContent(/use the link/i);                       // the invitation carries a temporary password, not a link
    expect(within(page).queryByLabelText('Email')).not.toBeInTheDocument();
    expect(within(page).queryByLabelText('Password')).not.toBeInTheDocument();
  });

  it('restores the signed-in user after a reload from the session cookie alone', async () => {
    const calls = mockApi({ 'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': meAs(officer) });
    open('/employees');                                               // a protected route opened directly
    expect(await screen.findByRole('navigation', { name: 'Main' })).toBeInTheDocument();
    expect(screen.getByText(/Synthetic Officer/)).toBeInTheDocument();
    await waitFor(() => expect(count(calls, 'GET /api/employees?page=0&size=20')).toBeGreaterThan(0));
    expect(noAuthMaterial(calls)).toBe(true);
    expect(go).not.toHaveBeenCalled();
    storageEmpty();
  });

  it('does not call a hosted session a local demo, and has no global demo or payroll footer', async () => {
    mockApi({ 'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': meAs(officer) });
    open('/employees');
    await screen.findByRole('navigation', { name: 'Main' });
    expect(screen.queryByText(/local demo/i)).not.toBeInTheDocument();
    expect(screen.queryByRole('contentinfo')).not.toBeInTheDocument();
  });

  it('says plainly that an operation was refused after the rehearsal ended', async () => {
    const calls = mockApi({
      'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': meAs(officer),
      'GET /api/payroll/runs': () => ({ status: 503, body: { title: 'Rehearsal ended', detail: 'The synthetic rehearsal window has ended. Business operations are refused; tear the environment down.' } }),
    });
    open('/payroll');
    expect(await screen.findByText(/no longer accepting changes or payroll actions/)).toBeInTheDocument();
    expect(screen.queryByText(/tear the environment down|synthetic rehearsal/i)).not.toBeInTheDocument();
    expect(calls.length).toBeGreaterThan(0);
  });

  it('sends a protected route opened without a session to the sign-in screen, without starting a sign-in', async () => {
    mockApi({ 'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': unauthenticated });
    open('/payroll');
    expect(await screen.findByRole('button', { name: /continue to sign in/i })).toBeInTheDocument();
    expect(screen.queryByRole('navigation', { name: 'Main' })).not.toBeInTheDocument();
    expect(go).not.toHaveBeenCalled();
  });

  it('shows a retry, not the sign-in screen, when the session lookup itself fails', async () => {
    let healthy = false;
    mockApi({
      'GET /api/auth/mode': hostedMode,
      'GET /api/auth/me': () => (healthy ? { status: 200, body: admin } : { status: 503, body: { title: 'Unavailable', detail: 'down' } }),
    });
    const user = open('/employees');
    expect(await screen.findByRole('button', { name: 'Try again' })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /continue to sign in/i })).not.toBeInTheDocument();
    healthy = true;
    await user.click(screen.getByRole('button', { name: 'Try again' }));
    expect(await screen.findByRole('navigation', { name: 'Main' })).toBeInTheDocument();
  });

  it('ends the session on a 401 mid-use and says so, without starting a sign-in', async () => {
    let expired = false;
    mockApi({
      'GET /api/auth/mode': hostedMode,
      'GET /api/auth/me': meAs(admin),
      'GET /api/employees': () => (expired ? { status: 401, body: { title: 'Unauthorized', detail: 'Expired.' } }
        : { status: 200, body: { items: [], page: 0, size: 20, totalElements: 0, totalPages: 0 } }),
    });
    const user = open('/employees');
    await screen.findByRole('navigation', { name: 'Main' });
    await screen.findByText('There are no employees yet.');       // the first list has loaded; only then does the session "expire"
    expired = true;
    await user.type(screen.getByLabelText('Search by name or employee number'), 'x');
    await user.click(screen.getByRole('button', { name: 'Search' }));
    expect(await screen.findByText('Your session has ended. Please sign in again.')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: /continue to sign in/i })).toBeInTheDocument();
    expect(go).not.toHaveBeenCalled();
  });
});

describe('CSRF header', () => {
  it('sends the pinned token on unsafe requests only, never one from a cookie, and never a bearer token', async () => {
    setHostedMode(true);
    setAccessToken('local-token-must-be-ignored');
    const calls = mockApi({
      'POST /api/x': () => ({ status: 204 }),
      'GET /api/x': () => ({ status: 200, body: {} }),
      'DELETE /api/x': () => ({ status: 204 }),
    });
    pinAccount({ userId: 'u1', csrfToken: 'csrf-one' });
    document.cookie = 'XSRF-TOKEN=from-a-cookie; path=/';
    await request('/x');
    await request('/x', { method: 'POST' });
    pinAccount({ userId: 'u1', csrfToken: 'csrf-two' });              // the next restore
    await request('/x', { method: 'DELETE' });
    expect(csrfToken()).toBe('csrf-two');
    document.cookie = 'XSRF-TOKEN=; path=/; max-age=0';
    expect(only(calls, 'GET /api/x')[0].headers.has('X-XSRF-TOKEN')).toBe(false);
    expect(only(calls, 'POST /api/x')[0].headers.get('X-XSRF-TOKEN')).toBe('csrf-one');
    expect(only(calls, 'DELETE /api/x')[0].headers.get('X-XSRF-TOKEN')).toBe('csrf-two');
    expect(noAuthMaterial(calls)).toBe(true);
  });

  it('does not send the header in local mode', async () => {
    const calls = mockApi({ 'POST /api/x': () => ({ status: 204 }) });
    setAccessToken('t');
    await request('/x', { method: 'POST' });
    expect(calls[0].headers.has('X-XSRF-TOKEN')).toBe(false);
    expect(calls[0].headers.get('Authorization')).toBe('Bearer t');
  });

  it('tells a CSRF refusal apart from a session that ended and from an ordinary 403', async () => {
    setHostedMode(true);
    mockApi({
      'POST /api/csrf': csrfRefusal,
      'POST /api/role': () => ({ status: 403, body: { title: 'Forbidden', detail: 'Access is denied.' } }),
      'POST /api/origin': () => ({ status: 403, body: { type: 'urn:hrpayroll:problem:origin-refused', title: 'Forbidden', detail: 'The request origin is not allowed.' } }),
      'POST /api/lookalike': () => ({ status: 403, body: { title: 'Forbidden', detail: 'The CSRF token is missing or invalid.' } }),   // right words, no type
      'POST /api/expired': unauthenticated,
    });
    const csrf = await request('/csrf', { method: 'POST' }).catch((e: unknown) => e);
    const role = await request('/role', { method: 'POST' }).catch((e: unknown) => e);
    const expired = await request('/expired', { method: 'POST' }).catch((e: unknown) => e);
    const origin = await request('/origin', { method: 'POST' }).catch((e: unknown) => e);
    const lookalike = await request('/lookalike', { method: 'POST' }).catch((e: unknown) => e);
    // Only the stable type counts: not the wording, and not another 403 type.
    expect([csrf, role, expired, origin, lookalike].map(isCsrfRefusal)).toEqual([true, false, false, false, false]);
  });

  it('keeps the user signed in after a CSRF refusal', async () => {
    mockApi({ 'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': meAs(admin), 'POST /api/auth/logout': csrfRefusal });
    const user = open('/employees');
    await user.click(await screen.findByRole('button', { name: /account menu/ }));
    await user.click(await screen.findByRole('button', { name: 'Sign out' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('Sign-out could not be confirmed. Please try again.');
    expect(screen.getByRole('navigation', { name: 'Main' })).toBeInTheDocument();
    expect(screen.queryByText('Your session has ended. Please sign in again.')).not.toBeInTheDocument();
  });
});

describe('hosted logout', () => {
  it('posts with the CSRF header, clears state, and only then follows the provider logout URL', async () => {
    let release: () => void = () => {};
    const gate = new Promise<void>((resolve) => { release = resolve; });
    const calls = mockApi({
      'GET /api/auth/mode': hostedMode,
      'GET /api/auth/me': meAs(admin),
      'POST /api/auth/logout': async () => { await gate; return { status: 200, body: { logoutUrl: LOGOUT_URL } }; },
    });
    const user = open('/employees');
    await user.click(await screen.findByRole('button', { name: /account menu/ }));
    await user.click(await screen.findByRole('button', { name: 'Sign out' }));
    await waitFor(() => expect(count(calls, 'POST /api/auth/logout')).toBe(1));
    expect(go).not.toHaveBeenCalled();                                // nothing happens before the server confirms
    expect(screen.getByRole('navigation', { name: 'Main' })).toBeInTheDocument();
    release();
    await waitFor(() => expect(go).toHaveBeenCalledExactlyOnceWith(LOGOUT_URL));
    expect(only(calls, 'POST /api/auth/logout')[0].headers.get('X-XSRF-TOKEN')).toBe('csrf-one');
    await waitFor(() => expect(screen.queryByRole('navigation', { name: 'Main' })).not.toBeInTheDocument());
    storageEmpty();
  });

  it('shows a retryable error on failure, stays signed in, and navigates nowhere', async () => {
    let healthy = false;
    mockApi({
      'GET /api/auth/mode': hostedMode,
      'GET /api/auth/me': meAs(admin),
      'POST /api/auth/logout': () => (healthy ? { status: 200, body: { logoutUrl: LOGOUT_URL } }
        : { status: 500, body: { title: 'Error', detail: 'Sign-out could not be completed.' } }),
    });
    const user = open('/employees');
    await user.click(await screen.findByRole('button', { name: /account menu/ }));
    await user.click(await screen.findByRole('button', { name: 'Sign out' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('Sign-out could not be confirmed. Please try again.');
    // In the sticky header, so it stays in view on a scrolled page and is not covered by the narrow-screen menu.
    expect(screen.getByRole('banner')).toContainElement(screen.getByRole('alert'));
    expect(screen.getByRole('navigation', { name: 'Main' })).toBeInTheDocument();
    expect(go).not.toHaveBeenCalled();
    healthy = true;                                                                               // the menu stays open after a failed sign-out
    await user.click(screen.getByRole('button', { name: 'Sign out' }));
    await waitFor(() => expect(go).toHaveBeenCalledExactlyOnceWith(LOGOUT_URL));
    expect(screen.queryByText(/could not be confirmed/i)).not.toBeInTheDocument();
  });

  it('does not say the person is still signed in when the response is lost, and a retry sends the CSRF token again', async () => {
    let lost = true;
    const calls = mockApi({
      'GET /api/auth/mode': hostedMode,
      'GET /api/auth/me': meAs(admin),
      'POST /api/auth/logout': () => {
        if (lost) throw new TypeError('Failed to fetch');                                          // sent, but no response came back
        return { status: 200, body: { logoutUrl: LOGOUT_URL } };
      },
    });
    const user = open('/employees');
    await user.click(await screen.findByRole('button', { name: /account menu/ }));
    await user.click(await screen.findByRole('button', { name: 'Sign out' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('Sign-out could not be confirmed. Please try again.');
    expect(screen.queryByText(/still signed in/i)).not.toBeInTheDocument();
    expect(go).not.toHaveBeenCalled();
    lost = false;
    await user.click(screen.getByRole('button', { name: 'Sign out' }));
    await waitFor(() => expect(go).toHaveBeenCalledExactlyOnceWith(LOGOUT_URL));
    expect(only(calls, 'POST /api/auth/logout').map((c) => c.headers.get('X-XSRF-TOKEN'))).toEqual(['csrf-one', 'csrf-one']);
    expect(screen.queryByText(/could not be confirmed/i)).not.toBeInTheDocument();
  });

  it('does not follow a logout URL that is not absolute https', async () => {
    for (const url of ['javascript:alert(1)', '/relative', 'http://idp.example.invalid/logout', 42]) {
      mockApi({ 'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': meAs(admin), 'POST /api/auth/logout': () => ({ status: 200, body: { logoutUrl: url } }) });
      const user = open('/employees');
      await user.click(await screen.findByRole('button', { name: /account menu/ }));
      await user.click(await screen.findByRole('button', { name: 'Sign out' }));
      await screen.findByRole('button', { name: /continue to sign in/i });
      expect(go).not.toHaveBeenCalled();
      document.body.innerHTML = '';
    }
  });
});

describe('hosted provider sign-out', () => {
  const PROVIDER = 'GET /api/auth/hosted/provider-logout';
  const SERVICE_BUTTON = 'Sign out of the sign-in service';
  const FAILED = 'Sign-out of the sign-in service could not be started. Please try again.';
  const LIVE = 'You are still signed in to Payroll Insight here. To sign out, use Sign out in the account menu.';
  const available: Handler = () => ({ status: 200, body: { logoutUrl: LOGOUT_URL } });
  const sessionLive: Handler = () => ({ status: 409, body: { type: 'urn:hrpayroll:problem:session-live', title: 'Conflict', detail: 'Any wording at all.' } });
  const signedOut = { 'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': unauthenticated };

  async function clickSignOut(user: ReturnType<typeof userEvent.setup>) {
    await user.click(await screen.findByRole('button', { name: /account menu/ }));
    await user.click(await screen.findByRole('button', { name: 'Sign out' }));
  }

  it('continues to the provider when an explicit Sign out finds the session already over', async () => {
    const calls = mockApi({
      'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': meAs(admin),
      'POST /api/auth/logout': unauthenticated, [PROVIDER]: available,
    });
    const user = open('/employees');
    await clickSignOut(user);
    await waitFor(() => expect(go).toHaveBeenCalledExactlyOnceWith(LOGOUT_URL));
    const lookup = only(calls, PROVIDER)[0];
    expect(lookup.headers.get('X-Background-Poll')).toBe('1');                  // never counts as activity
    expect(lookup.body).toBeNull();                                             // no destination is ever sent
    expect(screen.queryByRole('navigation', { name: 'Main' })).not.toBeInTheDocument();
    expect(noAuthMaterial(calls)).toBe(true);
    storageEmpty();
  });

  it('ends at the provider when the first response is lost and the retry answers 401', async () => {
    let lost = true;
    const calls = mockApi({
      'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': meAs(admin),
      'POST /api/auth/logout': () => {
        if (lost) throw new TypeError('Failed to fetch');
        return { status: 401, body: { title: 'Unauthorized', detail: 'Sign in required.' } };
      },
      [PROVIDER]: available,
    });
    const user = open('/employees');
    await clickSignOut(user);
    expect(await screen.findByRole('alert')).toHaveTextContent('Sign-out could not be confirmed. Please try again.');
    expect(count(calls, PROVIDER)).toBe(0);
    expect(go).not.toHaveBeenCalled();
    lost = false;
    await user.click(screen.getByRole('button', { name: 'Sign out' }));
    await waitFor(() => expect(go).toHaveBeenCalledExactlyOnceWith(LOGOUT_URL));
  });

  it('does not go to the provider when a background poll gets 401, until the person asks', async () => {
    const calls = mockApi({
      'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': meAs(admin),
      'GET /api/auth/session': unauthenticated, [PROVIDER]: available,
    });
    const user = open('/employees');
    expect(await screen.findByText('Your session has ended. Please sign in again.')).toBeInTheDocument();
    expect(count(calls, PROVIDER)).toBe(0);
    expect(go).not.toHaveBeenCalled();
    await user.click(screen.getByRole('button', { name: SERVICE_BUTTON }));
    await waitFor(() => expect(go).toHaveBeenCalledExactlyOnceWith(LOGOUT_URL));
  });

  it('does not go to the provider on a reload without a session, until the person asks', async () => {
    const calls = mockApi({ ...signedOut, [PROVIDER]: available });
    const user = open('/payroll');
    const button = await screen.findByRole('button', { name: SERVICE_BUTTON });
    expect(count(calls, PROVIDER)).toBe(0);
    expect(go).not.toHaveBeenCalled();
    await user.click(button);
    await waitFor(() => expect(go).toHaveBeenCalledExactlyOnceWith(LOGOUT_URL));
    expect(document.body.textContent).not.toMatch(/signed out/i);
  });

  it.each(['/signin/not-authorized', '/signin/error'])('%s offers it too', async (path) => {
    const calls = mockApi({ ...signedOut, [PROVIDER]: available });
    const user = open(path);
    const button = await screen.findByRole('button', { name: SERVICE_BUTTON });
    expect(count(calls, PROVIDER)).toBe(0);
    await user.click(button);
    await waitFor(() => expect(go).toHaveBeenCalledExactlyOnceWith(LOGOUT_URL));
  });

  it('sends one lookup for repeated clicks, and keeps the button focusable while it is pending', async () => {
    let release: () => void = () => {};
    const gate = new Promise<void>((resolve) => { release = resolve; });
    const calls = mockApi({ ...signedOut, [PROVIDER]: async () => { await gate; return { status: 200, body: { logoutUrl: LOGOUT_URL } }; } });
    const user = open('/login');
    const button = await screen.findByRole('button', { name: SERVICE_BUTTON });
    await user.click(button);
    await user.click(button);
    expect(button).toHaveAttribute('aria-disabled', 'true');
    expect(button).not.toBeDisabled();
    expect(button).toHaveFocus();
    expect(count(calls, PROVIDER)).toBe(1);
    release();
    await waitFor(() => expect(go).toHaveBeenCalledExactlyOnceWith(LOGOUT_URL));
    await waitFor(() => expect(button).toHaveAttribute('aria-disabled', 'false'));
  });

  it.each<[string, Handler]>([
    ['a network failure', () => { throw new TypeError('Failed to fetch'); }],
    ['a server failure', () => ({ status: 500, body: { title: 'Error', detail: 'boom' } })],
    ['a missing URL', () => ({ status: 200, body: {} })],
    ['another kind of 409', () => ({ status: 409, body: { title: 'Conflict', detail: 'boom' } })],
  ])('says so after %s and can be retried', async (_name, failure) => {
    let healthy = false;
    const calls = mockApi({ ...signedOut, [PROVIDER]: (init) => (healthy ? available(init) : failure(init)) });
    const user = open('/login');
    await user.click(await screen.findByRole('button', { name: SERVICE_BUTTON }));
    expect(await screen.findByRole('alert')).toHaveTextContent(FAILED);
    expect(go).not.toHaveBeenCalled();
    healthy = true;
    await user.click(screen.getByRole('button', { name: SERVICE_BUTTON }));
    await waitFor(() => expect(go).toHaveBeenCalledExactlyOnceWith(LOGOUT_URL));
    expect(screen.queryByText(FAILED)).not.toBeInTheDocument();
    expect(count(calls, PROVIDER)).toBe(2);
  });

  it('shows the same failure when the lookup after an explicit Sign out fails', async () => {
    mockApi({
      'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': meAs(admin), 'POST /api/auth/logout': unauthenticated,
      [PROVIDER]: () => ({ status: 500, body: { title: 'Error', detail: 'boom' } }),
    });
    const user = open('/employees');
    await clickSignOut(user);
    expect(await screen.findByRole('alert')).toHaveTextContent(FAILED);
    expect(screen.getByRole('button', { name: SERVICE_BUTTON })).toBeInTheDocument();
    expect(go).not.toHaveBeenCalled();
  });

  it('does not follow a looked-up URL that is not absolute https', async () => {
    for (const url of ['javascript:alert(1)', '/relative', 'http://idp.example.invalid/logout', 42]) {
      mockApi({ ...signedOut, [PROVIDER]: () => ({ status: 200, body: { logoutUrl: url } }) });
      const user = open('/login');
      await user.click(await screen.findByRole('button', { name: SERVICE_BUTTON }));
      expect(await screen.findByRole('alert')).toHaveTextContent(FAILED);
      expect(go).not.toHaveBeenCalled();
      document.body.innerHTML = '';
    }
  });

  it.each(['/login', '/signin/error', '/signin/not-authorized'])('on 409 from %s restores the signed-in shell and explains, without leaving', async (path) => {
    let elsewhere = false;                                                      // another tab signs in after this screen loaded
    mockApi({
      'GET /api/auth/mode': hostedMode,
      'GET /api/auth/me': (init) => (elsewhere ? meAs(officer)(init) : unauthenticated(init)),
      [PROVIDER]: sessionLive,
    });
    const user = open(path);
    const button = await screen.findByRole('button', { name: SERVICE_BUTTON });
    elsewhere = true;
    await user.click(button);
    expect(await screen.findByRole('navigation', { name: 'Main' })).toBeInTheDocument();
    expect(screen.getByRole('alert')).toHaveTextContent(LIVE);
    expect(go).not.toHaveBeenCalled();
  });

  // The person's latest action wins: an answer that arrives after they chose something else changes nothing.
  const SIGN_IN = signInUrl();

  function gate() {
    let release: () => void = () => {};
    const opened = new Promise<void>((resolve) => { release = resolve; });
    return { opened, release };
  }

  /** Holds a mocked answer until the test releases it. */
  const delayed = (opened: Promise<void>, answer: Handler): Handler => async (init) => {
    await opened;
    return answer(init);
  };

  /** Opens the gate and lets everything that follows from the answer run. */
  async function deliver(release: () => void) {
    await act(async () => {
      release();
      await new Promise((resolve) => setTimeout(resolve, 0));
    });
  }

  const lateOutcomes: [string, Handler][] = [
    ['a logout URL', available],
    ['a live session (409)', sessionLive],
    ['a server failure', () => ({ status: 500, body: { title: 'Error', detail: 'boom' } })],
    ['a network failure', () => { throw new TypeError('Failed to fetch'); }],
  ];

  describe.each([
    ['/login', 'Continue to sign in'],
    ['/signin/error', 'Sign in again'],
    ['/signin/not-authorized', 'Sign in again'],
  ])('on %s, after %s', (path, signInButton) => {
    it.each(lateOutcomes)('a late answer with %s changes nothing', async (_name, outcome) => {
      const held = gate();
      let elsewhere = false;
      const calls = mockApi({
        'GET /api/auth/mode': hostedMode,
        'GET /api/auth/me': (init) => (elsewhere ? meAs(officer)(init) : unauthenticated(init)),
        [PROVIDER]: delayed(held.opened, outcome),
      });
      const user = open(path);
      const service = await screen.findByRole('button', { name: SERVICE_BUTTON });
      await user.click(service);
      await user.click(screen.getByRole('button', { name: signInButton }));
      expect(service).toHaveAttribute('aria-disabled', 'false');          // usable if the page is restored by Back
      elsewhere = true;
      await deliver(held.release);
      expect(go).toHaveBeenCalledExactlyOnceWith(SIGN_IN);
      expect(screen.queryByText(FAILED)).not.toBeInTheDocument();
      expect(screen.queryByText(LIVE)).not.toBeInTheDocument();
      expect(screen.queryByRole('navigation', { name: 'Main' })).not.toBeInTheDocument();
      expect(count(calls, 'GET /api/auth/mode')).toBe(1);                 // no session restore was started
      expect(service).toHaveAttribute('aria-disabled', 'false');
    });
  });

  it('goes to the provider when that is chosen after Continue', async () => {
    mockApi({ ...signedOut, [PROVIDER]: available });
    const user = open('/login');
    await user.click(await screen.findByRole('button', { name: 'Continue to sign in' }));
    await user.click(screen.getByRole('button', { name: SERVICE_BUTTON }));
    await waitFor(() => expect(go.mock.calls).toEqual([[SIGN_IN], [LOGOUT_URL]]));
  });

  it.each(lateOutcomes)('a stale lookup settling with %s does not unlock or change a newer one', async (_name, outcome) => {
    const first = gate();
    const second = gate();
    const newer = `${LOGOUT_URL}&lookup=2`;
    let lookups = 0;
    const calls = mockApi({
      ...signedOut,
      [PROVIDER]: (init) => (++lookups === 1
        ? delayed(first.opened, outcome)(init)
        : delayed(second.opened, () => ({ status: 200, body: { logoutUrl: newer } }))(init)),
    });
    const user = open('/login');
    const service = await screen.findByRole('button', { name: SERVICE_BUTTON });
    await user.click(service);
    await user.click(screen.getByRole('button', { name: 'Continue to sign in' }));
    await user.click(service);
    expect(count(calls, PROVIDER)).toBe(2);
    await deliver(first.release);
    expect(go).toHaveBeenCalledExactlyOnceWith(SIGN_IN);
    expect(screen.queryByText(FAILED)).not.toBeInTheDocument();
    expect(screen.queryByText(LIVE)).not.toBeInTheDocument();
    expect(count(calls, 'GET /api/auth/mode')).toBe(1);
    expect(service).toHaveAttribute('aria-disabled', 'true');             // the newer lookup is still the pending one
    await user.click(service);
    expect(count(calls, PROVIDER)).toBe(2);
    await deliver(second.release);
    expect(go.mock.calls).toEqual([[SIGN_IN], [newer]]);
    expect(service).toHaveAttribute('aria-disabled', 'false');
  });

  it('does not follow the lookup started by a 401 Sign out once the person chooses Continue', async () => {
    const held = gate();
    mockApi({
      'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': meAs(admin),
      'POST /api/auth/logout': unauthenticated, [PROVIDER]: delayed(held.opened, available),
    });
    const user = open('/employees');
    await clickSignOut(user);
    await user.click(await screen.findByRole('button', { name: 'Continue to sign in' }));
    await deliver(held.release);
    expect(go).toHaveBeenCalledExactlyOnceWith(SIGN_IN);
  });

  // The sign-in screen can appear while Sign out is still unanswered, because a background poll found the session over.
  it.each<[string, Handler]>([
    ['401', unauthenticated],
    ['a logout URL', available],
  ])('a Sign out answered late with %s does not override Continue', async (_name, outcome) => {
    const poll = gate();
    const logout = gate();
    const calls = mockApi({
      'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': meAs(admin),
      'GET /api/auth/session': delayed(poll.opened, unauthenticated),
      'POST /api/auth/logout': delayed(logout.opened, outcome),
      [PROVIDER]: available,
    });
    const user = open('/employees');
    await clickSignOut(user);
    await deliver(poll.release);
    await user.click(screen.getByRole('button', { name: 'Continue to sign in' }));
    await deliver(logout.release);
    expect(go).toHaveBeenCalledExactlyOnceWith(SIGN_IN);
    expect(count(calls, PROVIDER)).toBe(0);
  });

  // Sign out is still unanswered when another tab's session is restored here: the old request must not touch the new session.
  describe('when another tab signs in while Sign out is unanswered', () => {
    const timing: Handler = () => {
      const at = (ms: number) => new Date(Date.now() + ms).toISOString();
      return { status: 200, body: { serverTime: at(0), idleExpiresAt: at(3_600_000), absoluteExpiresAt: at(7_200_000) } };
    };
    const ENDED_DURING_RESTORE = 'Your session ended before it could be restored here. Please sign in again.';
    const oldOutcomes: [string, Handler][] = [
      ['200', () => ({ status: 200, body: { logoutUrl: `${LOGOUT_URL}&old=1` } })],
      ['401', unauthenticated],
      ['500', () => ({ status: 500, body: { title: 'Error', detail: 'boom' } })],
      ['a network failure', () => { throw new TypeError('Failed to fetch'); }],
    ];

    /** Signs out, lets a background poll bring up the sign-in screen, then restores the other tab's session through a 409. */
    async function restoreOverPendingSignOut(outcome: Handler, { honoursAbort = false } = {}) {
      const poll = gate();
      const old = gate();
      const newer = gate();
      let elsewhere = false;
      let polls = 0;
      let logouts = 0;
      let meCalls = 0;
      const signals: (AbortSignal | null | undefined)[] = [];
      const calls = mockApi({
        'GET /api/auth/mode': hostedMode,
        'GET /api/auth/me': (init) => (++meCalls === 1 || elsewhere ? meAs(admin)(init) : unauthenticated(init)),
        'GET /api/auth/session': (init) => (++polls === 1 ? delayed(poll.opened, unauthenticated)(init) : timing(init)),
        'POST /api/auth/logout': (init) => {
          signals.push(init?.signal);
          if (++logouts > 1) return delayed(newer.opened, available)(init);
          if (!honoursAbort) return delayed(old.opened, outcome)(init);
          return new Promise((_resolve, reject) => {
            init?.signal?.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError')));
          });
        },
        [PROVIDER]: sessionLive,
      });
      const user = open('/employees');
      await clickSignOut(user);
      await deliver(poll.release);
      elsewhere = true;
      await user.click(screen.getByRole('button', { name: SERVICE_BUTTON }));
      // The restore redirects from the sign-in screen to the home page, and a change of page closes the account menu.
      await screen.findByRole('heading', { level: 1, name: 'Employees' });
      await user.click(await screen.findByRole('button', { name: /account menu/ }));
      return { user, calls, signals, old, newer };
    }

    function expectUntouched(calls: Call[]) {
      expect(screen.getByRole('navigation', { name: 'Main' })).toBeInTheDocument();
      expect(screen.getAllByRole('alert').map((a) => a.textContent)).toEqual([LIVE]);
      expect(screen.queryByText('Your session has ended. Please sign in again.')).not.toBeInTheDocument();
      expect(go).not.toHaveBeenCalled();
      expect(count(calls, PROVIDER)).toBe(1);
    }

    it('lets the restored session sign out immediately, and aborts the old request', async () => {
      const { user, calls, signals, newer } = await restoreOverPendingSignOut(available);
      expect(signals[0]?.aborted).toBe(true);
      const button = screen.getByRole('button', { name: 'Sign out' });
      expect(button).toHaveAttribute('aria-disabled', 'false');
      await user.click(button);
      expect(count(calls, 'POST /api/auth/logout')).toBe(2);
      expect(signals[1]?.aborted).toBe(false);
      await deliver(newer.release);
      expect(go).toHaveBeenCalledExactlyOnceWith(LOGOUT_URL);
    });

    it('says nothing about the old request when the browser does abort it', async () => {
      const { calls, signals } = await restoreOverPendingSignOut(available, { honoursAbort: true });
      expect(signals[0]?.aborted).toBe(true);
      expectUntouched(calls);
    });

    // The mocked fetch ignores the abort, as when the answer has already won the race.
    it.each(oldOutcomes)('a late %s from the old request changes nothing', async (_name, outcome) => {
      const { calls, old } = await restoreOverPendingSignOut(outcome);
      await deliver(old.release);
      expectUntouched(calls);
      expect(screen.getByRole('button', { name: 'Sign out' })).toHaveAttribute('aria-disabled', 'false');
    });

    it.each(oldOutcomes)('a late %s from the old request does not unlock a newer Sign out', async (_name, outcome) => {
      const { user, calls, old, newer } = await restoreOverPendingSignOut(outcome);
      const button = screen.getByRole('button', { name: 'Sign out' });
      await user.click(button);
      await deliver(old.release);
      expect(screen.getByRole('navigation', { name: 'Main' })).toBeInTheDocument();
      expect(screen.queryByRole('alert')).not.toBeInTheDocument();
      expect(go).not.toHaveBeenCalled();
      expect(count(calls, PROVIDER)).toBe(1);
      expect(button).toHaveAttribute('aria-disabled', 'true');
      await user.click(button);
      expect(count(calls, 'POST /api/auth/logout')).toBe(2);
      await deliver(newer.release);
      expect(go).toHaveBeenCalledExactlyOnceWith(LOGOUT_URL);
    });

    it.each(['/login', '/signin/error', '/signin/not-authorized'])('on %s, says so when the session is over before it can be restored', async (path) => {
      let over = true;
      const calls = mockApi({
        'GET /api/auth/mode': hostedMode,
        'GET /api/auth/me': unauthenticated,
        [PROVIDER]: (init) => (over ? sessionLive(init) : available(init)),
      });
      const user = open(path);
      await user.click(await screen.findByRole('button', { name: SERVICE_BUTTON }));
      expect(await screen.findByText(ENDED_DURING_RESTORE)).toBeInTheDocument();
      expect(count(calls, 'GET /api/auth/me')).toBe(2);
      expect(screen.queryByText(LIVE)).not.toBeInTheDocument();
      over = false;
      await user.click(screen.getByRole('button', { name: SERVICE_BUTTON }));
      await waitFor(() => expect(go).toHaveBeenCalledExactlyOnceWith(LOGOUT_URL));
    });

    it('keeps no still-signed-in alert for a later session after a restore found none, even through a retry', async () => {
      let answer: Handler = unauthenticated;
      let lookups = 0;
      mockApi({
        'GET /api/auth/mode': hostedMode,
        'GET /api/auth/me': (init) => answer(init),
        [PROVIDER]: (init) => (++lookups === 1 ? sessionLive(init) : available(init)),
      });
      const user = open('/login');
      const service = await screen.findByRole('button', { name: SERVICE_BUTTON });
      answer = () => ({ status: 503, body: { title: 'Unavailable', detail: 'down' } });
      await user.click(service);
      const retry = await screen.findByRole('button', { name: 'Try again' });
      answer = unauthenticated;
      await user.click(retry);
      expect(await screen.findByText(ENDED_DURING_RESTORE)).toBeInTheDocument();
      expect(screen.queryByText(LIVE)).not.toBeInTheDocument();
      await user.click(screen.getByRole('button', { name: 'Continue to sign in' }));
      expect(go).toHaveBeenCalledExactlyOnceWith(SIGN_IN);
    });
  });

  it('has no such button in local mode', async () => {
    for (const path of ['/login', '/signin/error', '/signin/not-authorized']) {
      const calls = mockApi({});
      open(path);
      if (path === '/login') await screen.findByLabelText('Email');
      else await screen.findByRole('link', { name: 'Back to sign in' });
      await waitFor(() => expect(count(calls, 'GET /api/auth/mode')).toBe(1));
      expect(screen.queryByRole('button', { name: SERVICE_BUTTON })).not.toBeInTheDocument();
      document.body.innerHTML = '';
    }
  });
});

describe('sign-in outcome screens', () => {
  it.each([
    ['/signin/not-authorized', /not authorized/i],
    ['/signin/error', /sign-in failed/i],
  ])('%s is generic and never starts a sign-in by itself', async (path, heading) => {
    const calls = mockApi({ 'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': unauthenticated });
    const user = open(path);
    expect(await screen.findByRole('heading', { name: heading })).toBeInTheDocument();
    const button = await screen.findByRole('button', { name: 'Sign in again' });
    expect(document.body.textContent).not.toMatch(/sub-|subject|@/i);   // nothing about the account
    expect(go).not.toHaveBeenCalled();
    expect(count(calls, 'GET /api/auth/mode')).toBe(1);               // no polling, no loop
    await user.click(button);
    expect(go).toHaveBeenCalledExactlyOnceWith(signInUrl());
  });

  it('offers a way back to the local form in local mode instead of a hosted sign-in', async () => {
    mockApi({});
    open('/signin/not-authorized');
    expect(await screen.findByRole('link', { name: 'Back to sign in' })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Sign in again' })).not.toBeInTheDocument();
  });
});
