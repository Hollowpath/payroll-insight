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
  vi.useRealTimers();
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

/**
 * Stops the clock the throttle reads (Date only; timeouts and intervals keep running), so how long a test really takes cannot move it
 * into another reporting window. Returns a function that sets the clock to the given milliseconds after the freeze.
 */
function freezeClock() {
  vi.useFakeTimers({ toFake: ['Date'] });
  const start = Date.now();
  return (ms: number) => vi.setSystemTime(start + ms);
}

const reports = (calls: ReturnType<typeof mockApi>) => calls.filter((c) => c.key === 'POST /api/auth/activity').length;
const polls = (calls: ReturnType<typeof mockApi>) => calls.filter((c) => c.key === 'GET /api/auth/session').length;
const pause = (ms: number) => new Promise((r) => setTimeout(r, ms));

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

  it('warns on the first read rather than one poll later, keeps the announced text still, and sits in the sticky header', async () => {
    Object.assign(sessionTiming, { pollMs: 600_000 });                  // far longer than the test: only the immediate read can show the warning
    mockApi({ ...base, 'GET /api/auth/session': timing(2, 400) });
    open();
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent(/inactive/i);
    expect(alert.closest('header')).not.toBeNull();                      // the header is sticky, so the warning stays in view while the page scrolls
    expect(alert).not.toHaveTextContent(/ left/);                     // the ticking countdown is not part of the live region ...
    expect(screen.getByText(/^\d+:\d\d left$/)).toHaveAttribute('aria-hidden', 'true');   // ... it is shown beside it, hidden from assistive technology
  });

  it('warns before the inactivity end, and Stay signed in records activity and clears the warning', async () => {
    freezeClock();                                                        // the click is not reported as pointer use: only the button can post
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

  it('shows the earliest end when both are near (inactivity in two minutes, the absolute limit in four), keeps Stay signed in and names both', async () => {
    freezeClock();
    let stayed = false;
    mockApi({
      ...base,
      'GET /api/auth/session': (i) => (stayed ? timing(30, 4)(i) : timing(2, 4)(i)),
      'POST /api/auth/activity': (i) => { stayed = true; return timing(30, 4)(i); },
    });
    const user = open();
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent(/inactive/i);
    expect(alert).toHaveTextContent(/unless you stay signed in/i);
    expect(alert).toHaveTextContent(/maximum length/i);
    expect(alert).toHaveTextContent(/whatever you do/i);
    expect(screen.getByRole('button', { name: 'Stay signed in' })).toBeInTheDocument();
    // Having stayed, only the absolute limit is left, and it is explained as the one that cannot be extended.
    await user.click(screen.getByRole('button', { name: 'Stay signed in' }));
    await waitFor(() => expect(screen.queryByRole('button', { name: 'Stay signed in' })).not.toBeInTheDocument());
    expect(screen.getByRole('alert')).toHaveTextContent(/maximum length/i);
  });

  it('shows the absolute warning first when it is the earlier end', async () => {
    mockApi({ ...base, 'GET /api/auth/session': timing(4, 2) });
    open();
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent(/maximum length/i);
    expect(screen.queryByRole('button', { name: 'Stay signed in' })).not.toBeInTheDocument();
  });

  it('measures against the server clock, not the browser clock', async () => {
    mockApi({ ...base, 'GET /api/auth/session': timing(20, 400, -3 * 3_600_000) });         // the browser is three hours ahead of the server
    open();
    await screen.findByRole('navigation', { name: 'Main' });
    await waitFor(() => expect(screen.queryByText(/inactive/i)).not.toBeInTheDocument());
  });

  it("reports the person's own keyboard use, so a long form with no requests is not idle", async () => {
    const at = freezeClock();
    const calls = mockApi({ ...base, 'GET /api/auth/session': timing(25, 400), 'POST /api/auth/activity': timing(30, 400) });
    const user = open();
    await screen.findByRole('navigation', { name: 'Main' });
    await waitFor(() => expect(polls(calls)).toBeGreaterThan(0));      // the watch has started, and with it the first window
    at(40);                                                            // past the first throttle window
    await user.keyboard('a');
    await waitFor(() => expect(reports(calls)).toBe(1));
    await pause(60);                                                   // real time beyond reportMs, and the first report has been answered
    at(79);                                                            // one millisecond short of the next window
    await user.keyboard('bc');
    await pause(60);
    expect(reports(calls)).toBe(1);                                    // one report for the burst
    at(80);                                                            // the window has passed
    await user.keyboard('d');
    await waitFor(() => expect(reports(calls)).toBe(2));
  });

  it('never replays old keyboard activity later: input inside the throttle window is dropped, not queued', async () => {
    Object.assign(sessionTiming, { reportMs: 200 });
    const at = freezeClock();
    const calls = mockApi({ ...base, 'GET /api/auth/session': timing(25, 400), 'POST /api/auth/activity': timing(30, 400) });
    const user = open();
    await screen.findByRole('navigation', { name: 'Main' });
    await waitFor(() => expect(polls(calls)).toBeGreaterThan(0));
    await user.keyboard('abc');                                        // inside the first window: dropped
    at(450);
    await pause(450);                                                  // the window passes with several polls and no input
    expect(reports(calls)).toBe(0);
    await user.keyboard('d');                                          // fresh input is reported
    await waitFor(() => expect(reports(calls)).toBe(1));
  });

  it('ignores a slower, older timing answer that arrives after a newer one, and starts no poll while one is pending', async () => {
    let polls = 0;
    let releaseFirst: (v: ReturnType<ReturnType<typeof timing>>) => void = () => {};
    const calls = mockApi({
      ...base,
      'GET /api/auth/session': () => {
        polls += 1;
        return new Promise((r) => { if (polls === 1) releaseFirst = r; });         // the first poll is slow; any later one never answers
      },
      'POST /api/auth/activity': timing(30, 400),
    });
    const user = open();
    await screen.findByRole('navigation', { name: 'Main' });
    await new Promise((r) => setTimeout(r, 120));                                    // several intervals pass with the first still pending
    expect(calls.filter((c) => c.key === 'GET /api/auth/session').length).toBe(1);
    await user.keyboard('a');                                                        // fresh input: a newer answer arrives first (30 minutes left)
    await waitFor(() => expect(calls.some((c) => c.key === 'POST /api/auth/activity')).toBe(true));
    releaseFirst(timing(1, 400)(undefined));                                         // the older answer, which says one minute, arrives late
    await new Promise((r) => setTimeout(r, 100));
    expect(screen.queryByRole('alert')).not.toBeInTheDocument();                     // and is ignored
  });

  it('an answer for a session that has since ended is not applied to the next one', async () => {
    let release: (v: ReturnType<ReturnType<typeof timing>>) => void = () => {};
    mockApi({
      ...base,
      'GET /api/auth/session': () => new Promise((r) => { release = r; }),
      'POST /api/auth/logout': () => ({ status: 200, body: {} }),
    });
    const user = open();
    await screen.findByRole('navigation', { name: 'Main' });
    await waitFor(() => expect(release).not.toBe(undefined));
    await user.click(await screen.findByRole('button', { name: /account menu/ }));
    await user.click(await screen.findByRole('button', { name: 'Sign out' }));
    release(timing(1, 400)(undefined));
    await new Promise((r) => setTimeout(r, 60));
    expect(screen.queryByText(/inactive/i)).not.toBeInTheDocument();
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
