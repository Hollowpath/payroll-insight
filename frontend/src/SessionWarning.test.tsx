import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from './App';
import { AuthProvider, sessionTiming } from './auth';
import { api } from './api';
import { BACKGROUND_HEADER, setAccessToken, setHostedMode } from './http';
import { admin, mockApi, type Handler } from './test-harness';

const defaults = { ...sessionTiming };
const hostedMode: Handler = () => ({ status: 200, body: { mode: 'hosted' } });

beforeEach(() => {
  document.cookie = 'XSRF-TOKEN=csrf-one; path=/';
  Object.assign(sessionTiming, { pollMs: 25, warnMs: 5 * 60_000, reportMs: 40 });
});
afterEach(() => {
  vi.unstubAllGlobals();
  setHostedMode(false);
  setAccessToken(null);
  document.cookie = 'XSRF-TOKEN=; path=/; max-age=0';
  Object.assign(sessionTiming, defaults);
});

/** The server's answer for a session whose idle end and absolute end are the given minutes from now. */
const timing = (idleMin: number, absMin: number, skewMs = 0): Handler => () => ({
  status: 200,
  body: {
    idleExpiresAt: new Date(Date.now() + skewMs + idleMin * 60_000).toISOString(),
    absoluteExpiresAt: new Date(Date.now() + skewMs + absMin * 60_000).toISOString(),
    serverTime: new Date(Date.now() + skewMs).toISOString(),
    idleTimeoutSeconds: 1800,
  },
});

function open() {
  render(
    <MemoryRouter initialEntries={['/employees']}>
      <AuthProvider>
        <App />
      </AuthProvider>
    </MemoryRouter>,
  );
  return userEvent.setup();
}

const base = { 'GET /api/auth/mode': hostedMode, 'GET /api/auth/me': () => ({ status: 200, body: admin }) };

describe('the warnings before a session ends', () => {
  it('says nothing while both limits are far away, and reads them only with the background marker', async () => {
    const calls = mockApi({ ...base, 'GET /api/auth/session': timing(25, 400) });
    open();
    await screen.findByRole('navigation', { name: 'Main' });
    await waitFor(() => expect(calls.filter((c) => c.key === 'GET /api/auth/session').length).toBeGreaterThan(1));
    expect(screen.queryByText(/Stay signed in/)).not.toBeInTheDocument();
    expect(calls.filter((c) => c.key === 'GET /api/auth/session').every((c) => c.headers.get(BACKGROUND_HEADER) === '1')).toBe(true);
    expect(calls.some((c) => c.key === 'POST /api/auth/activity')).toBe(false);          // polling alone is never activity
  });

  it('warns before the inactivity end, and Stay signed in records activity and clears the warning', async () => {
    let stayed = false;
    const calls = mockApi({
      ...base,
      'GET /api/auth/session': (i) => (stayed ? timing(30, 400)(i) : timing(4, 400)(i)),
      'POST /api/auth/activity': (i) => {
        stayed = true;
        return timing(30, 400)(i);
      },
    });
    const user = open();
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent(/inactive/i);
    expect(alert).toHaveTextContent(/unless you stay signed in/i);
    await user.click(screen.getByRole('button', { name: 'Stay signed in' }));
    await waitFor(() => expect(screen.queryByText(/Stay signed in/)).not.toBeInTheDocument());
    const post = calls.find((c) => c.key === 'POST /api/auth/activity')!;
    expect(post.headers.get(BACKGROUND_HEADER)).toBeNull();                              // an explicit action: real activity
    expect(post.headers.get('X-XSRF-TOKEN')).toBe('csrf-one');
  });

  it('warns before the absolute limit with the time it ends, and offers nothing that pretends to extend it', async () => {
    mockApi({ ...base, 'GET /api/auth/session': timing(25, 3) });                          // idle is later, the absolute limit is first
    open();
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent(/maximum length/i);
    expect(alert).toHaveTextContent(/whatever you do/i);
    expect(alert).toHaveTextContent(/sign in again/i);
    expect(screen.queryByRole('button', { name: 'Stay signed in' })).not.toBeInTheDocument();
  });

  it('shows the absolute warning when both limits are near, because staying active cannot help', async () => {
    mockApi({ ...base, 'GET /api/auth/session': timing(2, 4) });
    open();
    expect(await screen.findByRole('alert')).toHaveTextContent(/maximum length/i);
    expect(screen.queryByRole('button', { name: 'Stay signed in' })).not.toBeInTheDocument();
  });

  it('measures against the server clock, not the browser clock', async () => {
    mockApi({ ...base, 'GET /api/auth/session': timing(20, 400, -3 * 3_600_000) });         // the browser is three hours ahead of the server
    open();
    await screen.findByRole('navigation', { name: 'Main' });
    await waitFor(() => expect(screen.queryByText(/inactive/i)).not.toBeInTheDocument());
  });

  it("reports the person's own keyboard use, so a long form with no requests is not idle", async () => {
    const calls = mockApi({ ...base, 'GET /api/auth/session': timing(25, 400), 'POST /api/auth/activity': timing(30, 400) });
    const user = open();
    await screen.findByRole('navigation', { name: 'Main' });
    await user.keyboard('abc');
    await waitFor(() => expect(calls.some((c) => c.key === 'POST /api/auth/activity')).toBe(true));
  });

  it('does not run any of this in local mode', async () => {
    const calls = mockApi({ 'GET /api/auth/mode': () => ({ status: 200, body: { mode: 'local' } }) });
    open();
    await new Promise((r) => setTimeout(r, 120));
    expect(calls.some((c) => c.key.includes('/api/auth/session') || c.key.includes('/api/auth/activity'))).toBe(false);
  });

  it('marks the payslip and explanation status polls as background, and the ordinary reads as activity', async () => {
    const calls = mockApi({
      'GET /api/me/payslips': () => ({ status: 200, body: { payslips: [] } }),
      'GET /api/me/payslips/r1/explanation': () => ({ status: 200, body: {} }),
    });
    await api.myPayslips();
    await api.myPayslips(true);
    await api.myPayslipExplanation('r1');
    await api.myPayslipExplanation('r1', true);
    expect(calls.map((c) => c.headers.get(BACKGROUND_HEADER))).toEqual([null, '1', null, '1']);
  });
});
