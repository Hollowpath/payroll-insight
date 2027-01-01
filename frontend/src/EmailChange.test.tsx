import { render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from './App';
import { AuthProvider } from './auth';
import { setAccessToken, setHostedMode } from './http';
import { browser } from './navigation';
import { count, employee, mockApi, only, type Handler } from './test-harness';
import type { EmailChange } from './types';

const change = (over: Partial<EmailChange> = {}): EmailChange => ({
  state: 'NONE', expiresAt: null, maskedNewEmail: null, startedByAdmin: false, diverged: false, failureMessage: null,
  canStart: true, canConfirm: false, canCancel: false, ...over,
});
const awaiting = change({ state: 'AWAITING_CODE', maskedNewEmail: 'n***@e***', expiresAt: '2026-12-20T01:00:00Z', canStart: false, canCancel: true });

const base = (current: Handler, extra: Record<string, Handler> = {}) => mockApi({
  'GET /api/auth/mode': () => ({ status: 200, body: { mode: 'hosted' } }),
  'GET /api/auth/me': () => ({ status: 200, body: { ...employee, csrfToken: 'csrf-one' } }),
  'GET /api/account/email-change': current,
  ...extra,
});

function open() {
  render(<MemoryRouter initialEntries={['/account/email']}><AuthProvider><App /></AuthProvider></MemoryRouter>);
  return userEvent.setup();
}

let go: ReturnType<typeof vi.spyOn>;
beforeEach(() => {
  go = vi.spyOn(browser, 'go').mockImplementation(() => {});
});
afterEach(() => {
  go.mockRestore();
  setHostedMode(false);
  setAccessToken(null);
});

const page = async () => within(await screen.findByRole('region', { name: 'Login email' }));

describe('Login email page (hosted)', () => {
  it('starts a change, shows only the masked new address, and never the address typed', async () => {
    let state = change();
    const calls = base(() => ({ status: 200, body: state }), {
      'POST /api/account/email-change': () => { state = awaiting; return { status: 200, body: state }; },
    });
    const user = open();
    const p = await page();
    await user.click(await p.findByRole('button', { name: 'Send verification code' }));
    expect(await p.findByText('Enter the new email address.')).toBeInTheDocument();
    await user.type(p.getByLabelText('New login email'), 'brand.new@example.invalid');
    await user.click(p.getByRole('button', { name: 'Send verification code' }));
    expect(await p.findByText('n***@e***')).toBeInTheDocument();
    expect(JSON.parse(only(calls, 'POST /api/account/email-change')[0].body ?? '{}')).toEqual({ newEmail: 'brand.new@example.invalid' });
    expect(screen.queryByText(/brand\.new/)).not.toBeInTheDocument();
    expect(p.getByText(/current login email keeps working/i)).toBeInTheDocument();
  });

  it('starts no re-verification in a browser that cannot protect it', async () => {
    base(() => ({ status: 200, body: awaiting }));
    const go = vi.spyOn(browser, 'go').mockImplementation(() => {});
    const user = open();
    const p = await page();
    const verify = await p.findByRole('button', { name: 'Verify it is you' });
    Reflect.deleteProperty(navigator, 'locks');
    await user.click(verify);
    expect(p.getByRole('alert')).toHaveTextContent(/cannot protect a new sign-in/);
    expect(go).not.toHaveBeenCalled();
  });

  it('says so when the browser refuses the lock for a re-verification', async () => {
    base(() => ({ status: 200, body: awaiting }));
    const go = vi.spyOn(browser, 'go').mockImplementation(() => {});
    const user = open();
    const p = await page();
    const verify = await p.findByRole('button', { name: 'Verify it is you' });
    vi.spyOn(navigator.locks, 'request').mockRejectedValue(new DOMException('refused', 'SecurityError'));
    await user.click(verify);
    expect(await p.findByRole('alert')).toHaveTextContent(/cannot protect a new sign-in/);
    expect(go).not.toHaveBeenCalled();
    vi.restoreAllMocks();
  });

  it('needs a fresh sign-in before the code can be entered, and sends the step-up request', async () => {
    base(() => ({ status: 200, body: awaiting }));
    const user = open();
    const p = await page();
    expect(await p.findByText(/confirm it is you by signing in again/i)).toBeInTheDocument();
    expect(p.queryByLabelText('Verification code')).not.toBeInTheDocument();
    await user.click(p.getByRole('button', { name: 'Verify it is you' }));
    expect(go).toHaveBeenCalledWith(`/api/account/email-change/step-up?account=${employee.userId}`);
  });

  it('confirms the code once the step-up is held, validating it first', async () => {
    let state = { ...awaiting, canConfirm: true };
    const calls = base(() => ({ status: 200, body: state }), {
      'POST /api/account/email-change/confirm': () => { state = change({ state: 'COMMITTED' }); return { status: 200, body: state }; },
    });
    const user = open();
    const p = await page();
    await user.click(await p.findByRole('button', { name: 'Confirm new login email' }));
    expect(await p.findByText('Enter the numeric code from the email.')).toBeInTheDocument();
    expect(count(calls, 'POST /api/account/email-change/confirm')).toBe(0);
    await user.type(p.getByLabelText('Verification code'), '123456');
    await user.click(p.getByRole('button', { name: 'Confirm new login email' }));
    expect(await p.findByRole('status')).toHaveTextContent('changed and verified');
    expect(JSON.parse(only(calls, 'POST /api/account/email-change/confirm')[0].body ?? '{}')).toEqual({ code: '123456' });
  });

  it('shows a wrong-code refusal from the server, and offers re-check and cancel', async () => {
    base(() => ({ status: 200, body: { ...awaiting, canConfirm: true } }), {
      'POST /api/account/email-change/confirm': () => ({ status: 400, body: { title: 'Login email change', status: 400, detail: 'The code is not correct or has expired.' } }),
      'POST /api/account/email-change/cancel': () => ({ status: 200, body: change({ state: 'CANCELLED' }) }),
    });
    const user = open();
    const p = await page();
    await user.type(await p.findByLabelText('Verification code'), '000000');
    await user.click(p.getByRole('button', { name: 'Confirm new login email' }));
    expect(await p.findByRole('alert')).toHaveTextContent(/not correct or has expired/);
    expect(p.getByLabelText('Verification code')).toHaveValue('000000');   // a wrong code is kept so it can be corrected
    expect(p.getByRole('button', { name: 'Re-check status' })).toBeEnabled();
    await user.click(p.getByRole('button', { name: 'Cancel change' }));
    expect(await p.findByRole("button", { name: "Send verification code" })).toBeInTheDocument();
  });

  it('reports a diverged provider address without offering to adopt it', async () => {
    base(() => ({ status: 200, body: change({ diverged: true }) }));
    open();
    const p = await page();
    expect(await p.findByRole('alert')).toHaveTextContent(/different login email than this application/);
    expect(p.queryByRole('button', { name: /adopt|accept/i })).not.toBeInTheDocument();
  });
});
