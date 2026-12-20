import { act, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, useLocation, useNavigate } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from './App';
import { setAccessToken } from './api';
import { AuthProvider } from './auth';
import type { Balance, LeaveRequestView, Me } from './types';

type Reply = { status: number; body: unknown };
type Handler = (init?: RequestInit) => Reply | Promise<Reply>;

function mockApi(routes: Record<string, Handler>) {
  const calls: string[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(String(input), 'http://localhost');
      const key = `${init?.method ?? 'GET'} ${url.pathname}`;
      calls.push(`${key}${url.search}`);
      const handler = key === 'GET /api/auth/mode' ? () => ({ status: 200, body: { mode: 'local' } }) : routes[key];
      if (!handler) return new Response(JSON.stringify({ title: 'Not found', detail: `no mock for ${key}` }), { status: 404 });
      const { status, body } = await handler(init);
      return new Response(status === 204 ? null : JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
    }),
  );
  return calls;
}

const admin: Me = { userId: 'u1', role: 'ADMIN', displayName: 'Synthetic Admin', employeeId: null, employeeNo: null };
const officer: Me = { userId: 'u2', role: 'PAYROLL_OFFICER', displayName: 'Synthetic Officer', employeeId: 'e1', employeeNo: 'EMP-0001' };
const employee: Me = { userId: 'u3', role: 'EMPLOYEE', displayName: 'Synthetic Employee', employeeId: 'e2', employeeNo: 'EMP-0002' };
const loginAs = (user: Me): Handler => () => ({
  status: 200,
  body: { accessToken: 'token-for-test', tokenType: 'Bearer', expiresInSeconds: 900, user },
});

const bal = (over: Partial<Balance> = {}): Balance => ({
  year: new Date().getFullYear(), allocated: true, entitlement: 10, used: 2, reserved: 3, available: 5, allocationVersion: 0, ...over,
});
const request = (over: Partial<LeaveRequestView> = {}): LeaveRequestView => ({
  id: 'r1', employeeId: 'e2', employeeNo: 'EMP-0002', employeeName: 'Synthetic Employee', requesterRole: 'EMPLOYEE',
  leaveType: 'ANNUAL', startDate: '2026-03-02', endDate: '2026-03-04', countedDays: 3, months: [], reason: null,
  status: 'PENDING', submittedAt: '2026-02-01T00:00:00Z', decidedByName: null, decidedAt: null, decisionReason: null,
  cancelledAt: null, version: 0, ...over,
});

async function signIn(user: ReturnType<typeof userEvent.setup>) {
  await user.type(await screen.findByLabelText('Email'), 'someone@example.invalid');
  await user.type(screen.getByLabelText('Password'), 'not-a-real-password');
  await user.click(screen.getByRole('button', { name: 'Sign in' }));
  if (pendingPath !== '/login') await open(pendingPath);
}

// Sign-in always lands on the role's home page (the session lives only in memory), so tests then navigate in-app.
let goTo: (path: string) => void = () => {};
let currentPath = '';
function Probe() {
  const navigate = useNavigate();
  goTo = (path) => navigate(path);
  currentPath = useLocation().pathname;
  return null;
}

function start(path: string) {
  render(
    <MemoryRouter initialEntries={['/login']}>
      <AuthProvider>
        <Probe />
        <App />
      </AuthProvider>
    </MemoryRouter>,
  );
  const user = userEvent.setup();
  pendingPath = path;
  return user;
}
let pendingPath = '/';

async function open(path: string) {
  await screen.findByRole('navigation', { name: 'Main' });
  await waitFor(() => expect(['/', '/login']).not.toContain(currentPath)); // role-home redirect finished
  await act(async () => {
    goTo(path);
  });
}

beforeEach(() => setAccessToken(null));
afterEach(() => vi.unstubAllGlobals());

describe('leave navigation by role', () => {
  it('gives Employees My leave and no approvals; the Admin gets management pages and no personal leave', async () => {
    mockApi({ 'POST /api/auth/login': loginAs(employee), 'GET /api/leave/my/balance': () => ({ status: 200, body: bal() }),
      'GET /api/leave/my/requests': () => ({ status: 200, body: [] }) });
    const user = start('/login');
    await signIn(user);
    const nav = await screen.findByRole('navigation', { name: 'Main' });
    expect(within(nav).getByRole('link', { name: 'My leave' })).toBeInTheDocument();
    expect(within(nav).queryByRole('link', { name: /Approvals/ })).not.toBeInTheDocument();
    expect(within(nav).queryByRole('link', { name: 'Holidays' })).not.toBeInTheDocument();
  });

  it('shows the Admin approvals, entitlements and holidays but not My leave', async () => {
    mockApi({ 'POST /api/auth/login': loginAs(admin), 'GET /api/employees': () => ({ status: 200, body: { items: [], page: 0, size: 20, totalElements: 0, totalPages: 0 } }),
      'GET /api/approvals': () => ({ status: 200, body: { items: [], pendingCount: 0 } }) });
    const user = start('/login');
    await signIn(user);
    const nav = await screen.findByRole('navigation', { name: 'Main' });
    for (const name of ['Approvals', 'Leave entitlements', 'Holidays']) {
      expect(within(nav).getByRole('link', { name })).toBeInTheDocument();
    }
    expect(within(nav).queryByRole('link', { name: 'My leave' })).not.toBeInTheDocument();
  });
});

describe('My leave', () => {
  it('shows the four balance figures, a live day count, and refreshes after submitting', async () => {
    let balance = bal();
    const requests: LeaveRequestView[] = [];
    mockApi({
      'POST /api/auth/login': loginAs(employee),
      'GET /api/leave/my/balance': () => ({ status: 200, body: balance }),
      'GET /api/leave/my/requests': () => ({ status: 200, body: requests }),
      'GET /api/leave/preview': () => ({ status: 200, body: { countedDays: 3, months: [], balance, availableAfter: 2 } }),
      'POST /api/leave/requests': () => {
        balance = bal({ reserved: 6, available: 2 });
        requests.push(request());
        return { status: 201, body: request() };
      },
    });
    const user = start('/leave');
    await signIn(user);
    const table = await screen.findByRole('table', { name: 'Annual leave balance' });
    expect(within(table).getAllByRole('columnheader').map((h) => h.textContent)).toEqual(
      ['Entitlement', 'Approved / used', 'Pending / reserved', 'Available']);
    expect(within(table).getAllByRole('cell').map((c) => c.textContent)).toEqual(['10', '2', '3', '5']);

    await user.type(screen.getByLabelText('Start date'), '2026-03-02');
    await user.type(screen.getByLabelText('End date'), '2026-03-04');
    expect(await screen.findByText(/working day\(s\) counted/)).toHaveTextContent('3 working day(s) counted');
    expect(screen.getByText(/after this request 2/)).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Submit request' }));
    expect(await screen.findByText(/now pending approval/)).toBeInTheDocument();
    await waitFor(() => expect(within(screen.getByRole('table', { name: 'Annual leave balance' })).getAllByRole('cell')
      .map((c) => c.textContent)).toEqual(['10', '2', '6', '2']));
    expect(await screen.findByRole('button', { name: 'Cancel request' })).toBeInTheDocument();
  });

  it('shows the server reason when a request is refused and keeps the form', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(employee),
      'GET /api/leave/my/balance': () => ({ status: 200, body: bal() }),
      'GET /api/leave/my/requests': () => ({ status: 200, body: [] }),
      'GET /api/leave/preview': () => ({ status: 200, body: { countedDays: 3, months: [], balance: bal(), availableAfter: 2 } }),
      'POST /api/leave/requests': () => ({ status: 409, body: { title: 'Conflict', detail: 'These dates overlap your pending or approved leave: 2026-03-02 to 2026-03-04.',
        errors: { startDate: 'Overlaps 2026-03-02 to 2026-03-04.' } } }),
    });
    const user = start('/leave');
    await signIn(user);
    await user.type(await screen.findByLabelText('Start date'), '2026-03-02');
    await user.type(screen.getByLabelText('End date'), '2026-03-04');
    await user.click(screen.getByRole('button', { name: 'Submit request' }));
    expect((await screen.findAllByText(/overlap/i)).length).toBeGreaterThan(0);
    expect(screen.getByLabelText('Start date')).toHaveValue('2026-03-02');
  });
});

describe('approvals inbox', () => {
  it('approves, then refreshes the list and the navigation count', async () => {
    let pending = [request()];
    mockApi({
      'POST /api/auth/login': loginAs(officer),
      'GET /api/employees': () => ({ status: 200, body: { items: [], page: 0, size: 20, totalElements: 0, totalPages: 0 } }),
      'GET /api/approvals': () => ({ status: 200, body: { items: pending, pendingCount: pending.length } }),
      'POST /api/approvals/r1/approve': () => {
        pending = [];
        return { status: 200, body: request({ status: 'APPROVED' }) };
      },
    });
    const user = start('/approvals');
    await signIn(user);
    const nav = await screen.findByRole('navigation', { name: 'Main' });
    expect(await within(nav).findByRole('link', { name: /Approvals/ })).toHaveTextContent('1');
    await user.click(await screen.findByRole('button', { name: /Approve Synthetic Employee/ }));
    expect(await screen.findByText(/was approved/)).toBeInTheDocument();
    expect(await screen.findByText('Nothing to show here.')).toBeInTheDocument();
    await waitFor(() => expect(within(nav).getByRole('link', { name: /Approvals/ })).not.toHaveTextContent('1'));
  });

  it('shows a saved note exactly as saved, even when it mentions an internal-looking reference such as D-81', async () => {
    const note = 'Checked against D-81 (D-84) before approval.';
    mockApi({
      'POST /api/auth/login': loginAs(officer),
      'GET /api/employees': () => ({ status: 200, body: { items: [], page: 0, size: 20, totalElements: 0, totalPages: 0 } }),
      'GET /api/approvals': () => ({ status: 200, body: { items: [request({ reason: note })], pendingCount: 1 } }),
      'GET /api/overtime/approvals': () => ({ status: 200, body: { items: [], pendingCount: 0 } }),
    });
    const user = start('/approvals');
    await signIn(user);
    expect(await screen.findByText(note)).toBeInTheDocument();
  });

  it('shows a stale-decision conflict and reloads the list instead of pretending it worked', async () => {
    const calls = mockApi({
      'POST /api/auth/login': loginAs(officer),
      'GET /api/employees': () => ({ status: 200, body: { items: [], page: 0, size: 20, totalElements: 0, totalPages: 0 } }),
      'GET /api/approvals': () => ({ status: 200, body: { items: [request()], pendingCount: 1 } }),
      'GET /api/overtime/approvals': () => ({ status: 200, body: { items: [], pendingCount: 0 } }),
      'POST /api/approvals/r1/reject': () => ({ status: 409, body: { title: 'Conflict', detail: 'This request has already been cancelled. Refresh the list.' } }),
    });
    const user = start('/approvals');
    await signIn(user);
    await user.type(await screen.findByLabelText(/Note for Synthetic Employee/), 'coverage');
    await user.click(await screen.findByRole('button', { name: /Reject Synthetic Employee/ }));
    expect(await screen.findByRole('alert')).toHaveTextContent('already been cancelled');
    await waitFor(() => expect(calls.filter((c) => c.startsWith('GET /api/approvals')).length).toBeGreaterThan(2));
  });

  it('says the note is required to reject and optional to approve, and blocks a blank rejection', async () => {
    const calls = mockApi({
      'POST /api/auth/login': loginAs(officer),
      'GET /api/employees': () => ({ status: 200, body: { items: [], page: 0, size: 20, totalElements: 0, totalPages: 0 } }),
      'GET /api/approvals': () => ({ status: 200, body: { items: [request()], pendingCount: 1 } }),
      'GET /api/overtime/approvals': () => ({ status: 200, body: { items: [], pendingCount: 0 } }),
    });
    const user = start('/approvals');
    await signIn(user);
    expect(await screen.findByText(/required to reject a request and optional to approve one/)).toBeInTheDocument();
    const reject = await screen.findByRole('button', { name: /Reject Synthetic Employee/ });
    await user.click(reject); // empty note
    expect(await screen.findByRole('alert')).toHaveTextContent('Enter a reason before rejecting');
    await user.type(screen.getByLabelText(/Note for Synthetic Employee/), '   ');
    await user.click(reject); // whitespace-only note
    expect(await screen.findByRole('alert')).toHaveTextContent('Enter a reason before rejecting');
    expect(calls.some((c) => c.startsWith('POST /api/approvals'))).toBe(false);
  });

  it('approves without a note', async () => {
    let body: unknown;
    mockApi({
      'POST /api/auth/login': loginAs(officer),
      'GET /api/employees': () => ({ status: 200, body: { items: [], page: 0, size: 20, totalElements: 0, totalPages: 0 } }),
      'GET /api/approvals': () => ({ status: 200, body: { items: [request()], pendingCount: 1 } }),
      'POST /api/approvals/r1/approve': (init) => {
        body = JSON.parse(String(init?.body));
        return { status: 200, body: request({ status: 'APPROVED' }) };
      },
    });
    const user = start('/approvals');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: /Approve Synthetic Employee/ }));
    expect(await screen.findByText(/was approved/)).toBeInTheDocument();
    expect(body).toEqual({ reason: '' });
  });

  it('rejects with a trimmed reason, then refreshes the list and the navigation count', async () => {
    let pending = [request()];
    let body: unknown;
    mockApi({
      'POST /api/auth/login': loginAs(officer),
      'GET /api/employees': () => ({ status: 200, body: { items: [], page: 0, size: 20, totalElements: 0, totalPages: 0 } }),
      'GET /api/approvals': () => ({ status: 200, body: { items: pending, pendingCount: pending.length } }),
      'POST /api/approvals/r1/reject': (init) => {
        body = JSON.parse(String(init?.body));
        pending = [];
        return { status: 200, body: request({ status: 'REJECTED', decisionReason: 'coverage gap' }) };
      },
    });
    const user = start('/approvals');
    await signIn(user);
    const nav = await screen.findByRole('navigation', { name: 'Main' });
    expect(await within(nav).findByRole('link', { name: /Approvals/ })).toHaveTextContent('1');
    await user.type(await screen.findByLabelText(/Note for Synthetic Employee/), '  coverage gap  ');
    await user.click(screen.getByRole('button', { name: /Reject Synthetic Employee/ }));
    expect(await screen.findByText(/was rejected/)).toBeInTheDocument();
    expect(body).toEqual({ reason: 'coverage gap' });
    expect(await screen.findByText('Nothing to show here.')).toBeInTheDocument();
    await waitFor(() => expect(within(nav).getByRole('link', { name: /Approvals/ })).not.toHaveTextContent('1'));
  });
});

describe('Admin entitlements and holidays', () => {
  it('requires a reason before an entitlement can be saved and shows the server minimum', async () => {
    const row = { employeeId: 'e2', employeeNo: 'EMP-0002', employeeName: 'Synthetic Employee', role: 'EMPLOYEE' as const,
      joinDate: '2025-02-03', lastWorkingDay: null, balance: bal() };
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/employees': () => ({ status: 200, body: { items: [], page: 0, size: 20, totalElements: 0, totalPages: 0 } }),
      'GET /api/approvals': () => ({ status: 200, body: { items: [], pendingCount: 0 } }),
      'GET /api/leave/allocations': () => ({ status: 200, body: [row] }),
      [`PUT /api/leave/allocations/e2/${new Date().getFullYear()}`]: () => ({ status: 409, body: { title: 'Conflict',
        detail: 'The entitlement cannot be below 5 days: 2 approved/used plus 3 pending/reserved.', errors: { entitlementDays: 'Minimum 5 days.' } } }),
    });
    const user = start('/allocations');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: /Change Synthetic Employee/ }));
    const save = screen.getByRole('button', { name: 'Save entitlement' });
    expect(save).toBeDisabled();
    await user.type(screen.getByLabelText('Reason (required)'), 'cut');
    expect(save).toBeEnabled();
    const days = screen.getByLabelText('Entitlement (whole days)');
    await user.clear(days);
    await user.type(days, '4');
    await user.click(save);
    expect((await screen.findAllByText(/cannot be below 5 days/)).length).toBeGreaterThan(0);
    expect(screen.getByText('Minimum 5 days.')).toBeInTheDocument();
  });

  it('explains a refused calendar change and keeps the holiday list', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/employees': () => ({ status: 200, body: { items: [], page: 0, size: 20, totalElements: 0, totalPages: 0 } }),
      'GET /api/approvals': () => ({ status: 200, body: { items: [], pendingCount: 0 } }),
      'GET /api/leave/holidays': () => ({ status: 200, body: [{ id: 'h1', date: '2026-04-01', name: 'Synthetic Day', version: 0 }] }),
      'DELETE /api/leave/holidays/h1': () => ({ status: 409, body: { title: 'Conflict',
        detail: 'The calendar cannot change for 2026-04-01: 1 pending or approved leave request(s) already cover it.' } }),
    });
    const user = start('/calendar');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'Remove Synthetic Day' }));
    await user.click(await screen.findByRole('button', { name: 'Remove holiday' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('calendar cannot change');
    expect(screen.getByText('Synthetic Day')).toBeInTheDocument();
  });
});
