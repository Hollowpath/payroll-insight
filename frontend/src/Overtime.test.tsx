import { act, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, useLocation, useNavigate } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from './App';
import { setAccessToken } from './api';
import { AuthProvider } from './auth';
import type { ApprovalsView, ClassificationView, LeaveRequestView, Me, OvertimeApprovalView, OvertimeEntryView } from './types';

type Reply = { status: number; body: unknown };
type Handler = (init: RequestInit | undefined, url: URL) => Reply | Promise<Reply>;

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
      const { status, body } = await handler(init, url);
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
const ok = (body: unknown): Reply => ({ status: 200, body });
const bodyOf = (init?: RequestInit) => JSON.parse(String(init?.body ?? '{}'));

const entry = (over: Partial<OvertimeEntryView> = {}): OvertimeEntryView => ({
  id: 'o1', workDate: '2026-08-03', minutes: 90, reason: 'Month-end close', status: 'PENDING',
  submittedAt: '2026-08-04T01:02:03Z', decidedAt: null, decisionReason: null, invalidatedAt: null, invalidationReason: null,
  ...over,
});
const approvalItem = (over: Partial<OvertimeApprovalView> = {}): OvertimeApprovalView => ({
  id: 'a1', employeeId: 'e2', employeeNo: 'EMP-0002', employeeName: 'Synthetic Employee', requesterRole: 'EMPLOYEE',
  workDate: '2026-08-03', minutes: 120, reason: 'Release support', status: 'PENDING', submittedAt: '2026-08-04T01:02:03Z',
  decidedByName: null, decidedAt: null, decisionReason: null, version: 0, invalidatedAt: null, invalidatedByName: null,
  invalidationReason: null, ...over,
});
const leaveItem = (over: Partial<LeaveRequestView> = {}): LeaveRequestView => ({
  id: 'l1', employeeId: 'e2', employeeNo: 'EMP-0002', employeeName: 'Synthetic Employee', requesterRole: 'EMPLOYEE',
  leaveType: 'ANNUAL', startDate: '2026-03-02', endDate: '2026-03-04', countedDays: 3, months: [], reason: null,
  status: 'PENDING', submittedAt: '2026-02-01T00:00:00Z', decidedByName: null, decidedAt: null, decisionReason: null,
  cancelledAt: null, version: 0, ...over,
});

const profile = {
  projection: 'SELF', id: 'e2', employeeNo: 'EMP-0002', fullName: 'Synthetic Employee', maskedIdentityNumber: '********0002',
  dateOfBirth: '1995-05-15', loginEmail: 'employee@example.invalid', phone: null, role: 'EMPLOYEE', joinDate: '2025-03-03',
  lastWorkingDay: null, declarations: { taxResidency: 'RESIDENT', maritalStatus: 'SINGLE', dependants: 'NONE' },
};
const notDeclared: ClassificationView = { employeeId: 'e2', status: 'NOT_DECLARED', classification: null, effectiveFrom: null, history: [] };
const declared: ClassificationView = {
  employeeId: 'e2', status: 'DECLARED', classification: 'VEHICLE_OPERATOR', effectiveFrom: '2025-03-03', history: [],
};

async function signIn(user: ReturnType<typeof userEvent.setup>) {
  await user.type(await screen.findByLabelText('Email'), 'someone@example.invalid');
  await user.type(screen.getByLabelText('Password'), 'not-a-real-password');
  await user.click(screen.getByRole('button', { name: 'Sign in' }));
}

let goTo: (path: string) => void = () => {};
let currentPath = '';
function Probe() {
  const navigate = useNavigate();
  goTo = (path) => navigate(path);
  currentPath = useLocation().pathname;
  return null;
}

function start() {
  render(
    <MemoryRouter initialEntries={['/login']}>
      <AuthProvider>
        <Probe />
        <App />
      </AuthProvider>
    </MemoryRouter>,
  );
  return userEvent.setup();
}

async function open(path: string) {
  await screen.findByRole('navigation', { name: 'Main' });
  await waitFor(() => expect(['/', '/login']).not.toContain(currentPath));
  await act(async () => {
    goTo(path);
  });
}

beforeEach(() => setAccessToken(null));
afterEach(() => vi.unstubAllGlobals());

const PAY_LIKE = /\b(pay|paid|salary|salaries|wage|wages|rate|rates|amount|ringgit|MYR|RM)\b|RM\s?\d/i;

// ---- Employee / Officer page ------------------------------------------------------------------------------------

describe('overtime navigation and routes', () => {
  it('gives Employees and the Payroll Officer an Overtime link and the Admin none', async () => {
    for (const [who, expected] of [[employee, true], [officer, true], [admin, false]] as const) {
      mockApi({
        'POST /api/auth/login': loginAs(who),
        'GET /api/me/profile': () => ok(profile),
        'GET /api/me/classification': () => ok(notDeclared),
        'GET /api/employees': () => ok({ items: [], page: 0, size: 20, totalElements: 0, totalPages: 0 }),
        'GET /api/approvals': () => ok({ items: [], pendingCount: 0, overtimePendingCount: 0 }),
      });
      const user = start();
      await signIn(user);
      const nav = await screen.findByRole('navigation', { name: 'Main' });
      if (expected) expect(within(nav).getByRole('link', { name: 'Overtime' })).toBeInTheDocument();
      else expect(within(nav).queryByRole('link', { name: 'Overtime' })).not.toBeInTheDocument();
      document.body.innerHTML = '';
      vi.unstubAllGlobals();
      setAccessToken(null);
    }
  });

  it('shows the Admin a neutral message, and sends no overtime request, on the overtime route', async () => {
    const calls = mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/employees': () => ok({ items: [], page: 0, size: 20, totalElements: 0, totalPages: 0 }),
      'GET /api/approvals': () => ok({ items: [], pendingCount: 0, overtimePendingCount: 0 }),
    });
    const user = start();
    await signIn(user);
    await open('/overtime');
    expect(await screen.findByText('This page is not available for your role.')).toBeInTheDocument();
    expect(calls.some((c) => c.includes('/overtime/'))).toBe(false);
  });
});

describe('overtime submission', () => {
  function setup(opts: { post?: Handler } = {}) {
    const entries: OvertimeEntryView[] = [];
    const posts: unknown[] = [];
    const calls = mockApi({
      'POST /api/auth/login': loginAs(employee),
      'GET /api/me/profile': () => ok(profile),
      'GET /api/me/classification': () => ok(notDeclared),
      'GET /api/overtime/my/requests': () => ok(entries),
      'POST /api/overtime/requests':
        opts.post ??
        ((init) => {
          posts.push(bodyOf(init));
          const e = entry({ id: `n${entries.length}`, ...(bodyOf(init) as object) });
          entries.push(e);
          return { status: 201, body: e };
        }),
    });
    return { calls, entries, posts };
  }
  const postCount = (calls: string[]) => calls.filter((c) => c.startsWith('POST /api/overtime/requests')).length;

  async function fill(user: ReturnType<typeof userEvent.setup>, date: string, minutes: string, reason: string) {
    if (date) await user.type(screen.getByLabelText('Work date'), date);
    if (minutes) await user.type(screen.getByLabelText('Minutes'), minutes);
    if (reason) {
      await user.click(screen.getByLabelText('Reason'));
      await user.paste(reason);
    }
  }

  it('submits trimmed values, then refreshes the list with date, minutes/hours, reason, status and timestamps', async () => {
    const { calls, posts } = setup();
    const user = start();
    await signIn(user);
    await open('/overtime');
    expect(await screen.findByText('No overtime entries yet.')).toBeInTheDocument();

    await fill(user, '2026-08-03', '90', '   Month-end close   ');
    await user.click(screen.getByRole('button', { name: 'Submit overtime' }));

    expect(await screen.findByText('Overtime submitted, now pending approval.')).toBeInTheDocument();
    expect(posts).toEqual([{ workDate: '2026-08-03', minutes: 90, reason: 'Month-end close' }]);
    const table = await screen.findByRole('table', { name: 'My overtime' });
    const row = within(table).getAllByRole('row')[1];
    expect(within(row).getByText('2026-08-03')).toBeInTheDocument();
    expect(within(row).getByText('90 min (1.5 h)')).toBeInTheDocument();
    expect(within(row).getByText('Month-end close')).toBeInTheDocument();
    expect(within(row).getByText('Pending')).toBeInTheDocument();
    expect(row.textContent).toContain('2026-08-04 01:02:03 UTC');
    expect(calls.filter((c) => c === 'GET /api/overtime/my/requests')).toHaveLength(2); // initial load + refresh
    expect(screen.getByLabelText('Work date')).toHaveValue(''); // form cleared
  });

  it('accepts every boundary value: 1 and 240 minutes and a 500-character reason', async () => {
    const { posts } = setup();
    const user = start();
    await signIn(user);
    await open('/overtime');
    await screen.findByText('No overtime entries yet.');
    for (const [date, minutes, reason] of [['2026-08-03', '1', 'a'], ['2026-08-04', '240', 'b'.repeat(500)]]) {
      await fill(user, date, minutes, reason);
      await user.click(screen.getByRole('button', { name: 'Submit overtime' }));
      await waitFor(() => expect(screen.getByLabelText('Work date')).toHaveValue(''));
    }
    expect(posts).toHaveLength(2);
    expect(posts[1]).toMatchObject({ minutes: 240, reason: 'b'.repeat(500) });
  });

  it.each([
    ['a missing date', '', '60', 'ok', 'Choose the work date.'],
    ['empty minutes', '2026-08-03', '', 'ok', 'Enter whole minutes from 1 to 240.'],
    ['zero minutes', '2026-08-03', '0', 'ok', 'Enter whole minutes from 1 to 240.'],
    ['241 minutes', '2026-08-03', '241', 'ok', 'Enter whole minutes from 1 to 240.'],
    ['fractional minutes', '2026-08-03', '1.5', 'ok', 'Enter whole minutes from 1 to 240.'],
    ['negative minutes', '2026-08-03', '-5', 'ok', 'Enter whole minutes from 1 to 240.'],
    ['non-numeric minutes', '2026-08-03', 'abc', 'ok', 'Enter whole minutes from 1 to 240.'],
    ['exponent minutes', '2026-08-03', '1e2', 'ok', 'Enter whole minutes from 1 to 240.'],
    ['a missing reason', '2026-08-03', '60', '', 'Enter a reason.'],
    ['a whitespace-only reason', '2026-08-03', '60', '    ', 'Enter a reason.'],
    ['a 501-character reason', '2026-08-03', '60', 'c'.repeat(501), 'The reason can be at most 500 characters.'],
  ])('blocks %s without sending a request', async (_name, date, minutes, reason, message) => {
    const { calls } = setup();
    const user = start();
    await signIn(user);
    await open('/overtime');
    await screen.findByText('No overtime entries yet.');
    await fill(user, date, minutes, reason);
    await user.click(screen.getByRole('button', { name: 'Submit overtime' }));
    expect(await screen.findByText(message)).toBeInTheDocument();
    expect(postCount(calls)).toBe(0);
  });

  it('counts a reason of 500 characters plus padding as valid (the limit applies after trimming)', async () => {
    const { posts } = setup();
    const user = start();
    await signIn(user);
    await open('/overtime');
    await screen.findByText('No overtime entries yet.');
    await fill(user, '2026-08-03', '60', `  ${'d'.repeat(500)}  `);
    await user.click(screen.getByRole('button', { name: 'Submit overtime' }));
    await waitFor(() => expect(posts).toHaveLength(1));
    expect((posts[0] as { reason: string }).reason).toHaveLength(500);
  });

  it('shows server field errors from a 400 next to the fields', async () => {
    setup({
      post: () => ({
        status: 400,
        body: { title: 'Validation failed', detail: 'Check the highlighted fields.', errors: { workDate: 'Work date is not allowed.', minutes: 'Too many minutes.' } },
      }),
    });
    const user = start();
    await signIn(user);
    await open('/overtime');
    await screen.findByText('No overtime entries yet.');
    await fill(user, '2026-08-03', '60', 'ok');
    await user.click(screen.getByRole('button', { name: 'Submit overtime' }));
    expect(await screen.findByText('Work date is not allowed.')).toBeInTheDocument();
    expect(screen.getByText('Too many minutes.')).toBeInTheDocument();
    expect(screen.getByText('Check the highlighted fields.')).toBeInTheDocument();
  });

  it('shows a 409 state conflict clearly and keeps what was typed', async () => {
    setup({ post: () => ({ status: 409, body: { title: 'Conflict', detail: 'That date already has an overtime entry.' } }) });
    const user = start();
    await signIn(user);
    await open('/overtime');
    await screen.findByText('No overtime entries yet.');
    await fill(user, '2026-08-03', '60', 'ok');
    await user.click(screen.getByRole('button', { name: 'Submit overtime' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('That date already has an overtime entry.');
    expect(screen.getByLabelText('Minutes')).toHaveValue('60');
  });

  it('lists decision notes and decided timestamps, and never shows pay-like fields or labels', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(officer),
      'GET /api/me/profile': () => ok(profile),
      'GET /api/me/classification': () => ok(notDeclared),
      'GET /api/overtime/my/requests': () =>
        ok([
          entry({ id: 'x1', status: 'REJECTED', decisionReason: 'Not worked that day', decidedAt: '2026-08-05T09:00:00Z' }),
          entry({ id: 'x2', status: 'APPROVED', workDate: '2026-08-04', minutes: 240, decidedAt: '2026-08-05T09:30:00Z', decisionReason: null }),
        ]),
    });
    const user = start();
    await signIn(user);
    await open('/overtime');
    const table = await screen.findByRole('table', { name: 'My overtime' });
    expect(within(table).getByText('Not worked that day')).toBeInTheDocument();
    expect(within(table).getByText('Rejected')).toBeInTheDocument();
    expect(within(table).getByText('240 min (4 h)')).toBeInTheDocument();
    expect(table.textContent).toContain('2026-08-05 09:00:00 UTC');
    expect(screen.getByRole('main').textContent).not.toMatch(PAY_LIKE);
    expect(screen.getByRole('main').textContent).not.toMatch(/\d\.\d\d\b/); // no currency-style figures
  });
});

describe('administratively invalidated overtime', () => {
  it('shows Invalidated by Admin with its reason, distinct from Rejected, and no pay-like text', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(employee),
      'GET /api/me/profile': () => ok(profile),
      'GET /api/me/classification': () => ok(notDeclared),
      'GET /api/overtime/my/requests': () =>
        ok([
          entry({ id: 'i1', status: 'INVALIDATED', invalidatedAt: '2026-08-06T09:00:00Z',
            invalidationReason: 'The date became a company holiday (Synthetic Special Day).' }),
          entry({ id: 'i2', status: 'REJECTED', workDate: '2026-08-04', decisionReason: 'Not worked', decidedAt: '2026-08-05T09:00:00Z' }),
        ]),
    });
    const user = start();
    await signIn(user);
    await open('/overtime');
    const table = await screen.findByRole('table', { name: 'My overtime' });
    expect(within(table).getByText('Invalidated by Admin')).toBeInTheDocument();
    expect(within(table).getByText('Rejected')).toBeInTheDocument();
    expect(within(table).getByText(/became a company holiday/)).toBeInTheDocument();
    expect(screen.getByRole('main').textContent).not.toMatch(PAY_LIKE);
  });
});

// ---- Approvals ---------------------------------------------------------------------------------------------------

describe('overtime approvals', () => {
  /** Stateful inbox: decisions mutate the entries so refreshed lists and counts reflect them. */
  function setup(user: Me = officer, opts: { decide?: Handler; leave?: LeaveRequestView[]; overtime?: OvertimeApprovalView[] } = {}) {
    const leave = opts.leave ?? [leaveItem()];
    const overtime = opts.overtime ?? [approvalItem({ id: 'a1' }), approvalItem({ id: 'a2', employeeName: 'Second Employee', employeeNo: 'EMP-0003', workDate: '2026-08-04' })];
    const decisions: { path: string; body: { reason: string } }[] = [];
    const pendingLeave = () => leave.filter((r) => r.status === 'PENDING').length;
    const pendingOt = () => overtime.filter((r) => r.status === 'PENDING').length;
    const decide = (status: 'APPROVED' | 'REJECTED'): Handler => (init, url) => {
      decisions.push({ path: url.pathname, body: bodyOf(init) });
      if (opts.decide) return opts.decide(init, url);
      const id = url.pathname.split('/').at(-2);
      const item = overtime.find((r) => r.id === id)!;
      Object.assign(item, { status, decidedByName: user.displayName, decidedAt: '2026-08-05T10:00:00Z', decisionReason: bodyOf(init).reason || null });
      return ok(item);
    };
    const calls = mockApi({
      'POST /api/auth/login': loginAs(user),
      'GET /api/employees': () => ok({ items: [], page: 0, size: 20, totalElements: 0, totalPages: 0 }),
      'GET /api/approvals': (_i, url): Reply => {
        const all = url.searchParams.get('status') === 'ALL';
        return ok({ items: all ? leave : leave.filter((r) => r.status === 'PENDING'), pendingCount: pendingLeave(), overtimePendingCount: pendingOt() } satisfies ApprovalsView);
      },
      'GET /api/overtime/approvals': (_i, url) => {
        const all = url.searchParams.get('status') === 'ALL';
        return ok({ items: all ? overtime : overtime.filter((r) => r.status === 'PENDING'), pendingCount: pendingOt() });
      },
      'POST /api/overtime/approvals/a1/approve': decide('APPROVED'),
      'POST /api/overtime/approvals/a1/reject': decide('REJECTED'),
      'POST /api/overtime/approvals/a2/approve': decide('APPROVED'),
      'POST /api/overtime/approvals/a2/reject': decide('REJECTED'),
    });
    return { calls, decisions, overtime };
  }

  const openInbox = async (who: Me = officer) => {
    const ctx = setup(who);
    const user = start();
    await signIn(user);
    await open('/approvals');
    await screen.findByRole('table', { name: 'Overtime approvals' });
    return { user, ...ctx };
  };
  const otTable = () => screen.getByRole('table', { name: 'Overtime approvals' });
  const badge = (text: string) => within(screen.getByRole('navigation', { name: 'Main' })).getByLabelText(text);

  it('shows Approvals to the Officer and Admin, with leave and overtime in separate sections and no pay-like text', async () => {
    for (const who of [officer, admin]) {
      setup(who);
      const user = start();
      await signIn(user);
      await open('/approvals');
      expect(await screen.findByRole('heading', { name: 'Leave requests (1 pending)' })).toBeInTheDocument();
      expect(screen.getByRole('heading', { name: 'Overtime (2 pending)' })).toBeInTheDocument();
      expect(within(screen.getByRole('table', { name: 'Leave approvals' })).getAllByRole('row')).toHaveLength(2);
      expect(within(await screen.findByRole('table', { name: 'Overtime approvals' })).getAllByRole('row')).toHaveLength(3);
      expect(screen.getByRole('main').textContent).not.toMatch(PAY_LIKE);
      document.body.innerHTML = '';
      vi.unstubAllGlobals();
      setAccessToken(null);
    }
  });

  it('combines leave and overtime pending counts in the navigation badge while keeping the section counts apart', async () => {
    await openInbox();
    expect(badge('3 pending')).toBeInTheDocument();
    expect(screen.getByRole('heading', { name: 'Leave requests (1 pending)' })).toBeInTheDocument();
    expect(screen.getByRole('heading', { name: 'Overtime (2 pending)' })).toBeInTheDocument();
  });

  it('approves without a note, sending an empty reason', async () => {
    const { user, decisions } = await openInbox();
    await user.click(screen.getByRole('button', { name: 'Approve overtime Synthetic Employee 2026-08-03' }));
    expect(await screen.findByText("Synthetic Employee's overtime on 2026-08-03 was approved.")).toBeInTheDocument();
    expect(decisions).toEqual([{ path: '/api/overtime/approvals/a1/approve', body: { reason: '' } }]);
  });

  it('trims an approval note', async () => {
    const { user, decisions } = await openInbox();
    await user.type(screen.getByLabelText(/Overtime note for Synthetic Employee/), '   Looks fine   ');
    await user.click(screen.getByRole('button', { name: 'Approve overtime Synthetic Employee 2026-08-03' }));
    await screen.findByText("Synthetic Employee's overtime on 2026-08-03 was approved.");
    expect(decisions[0].body).toEqual({ reason: 'Looks fine' });
  });

  it('blocks a blank or whitespace-only rejection without sending a request', async () => {
    const { user, decisions, calls } = await openInbox();
    const reject = screen.getByRole('button', { name: 'Reject overtime Synthetic Employee 2026-08-03' });
    await user.click(reject);
    expect(await screen.findByText("Enter a reason before rejecting Synthetic Employee's overtime.")).toBeInTheDocument();
    await user.type(screen.getByLabelText(/Overtime note for Synthetic Employee/), '     ');
    await user.click(reject);
    expect(decisions).toHaveLength(0);
    expect(calls.some((c) => c.startsWith('POST /api/overtime/approvals'))).toBe(false);
  });

  it('limits a rejection reason to 500 characters', async () => {
    const { user } = await openInbox();
    expect(screen.getByLabelText(/Overtime note for Synthetic Employee/)).toHaveAttribute('maxlength', '500');
    await user.click(screen.getByLabelText(/Overtime note for Synthetic Employee/));
    await user.paste('e'.repeat(520));
    expect((screen.getByLabelText(/Overtime note for Synthetic Employee/) as HTMLInputElement).value).toHaveLength(500);
  });

  it('trims a rejection reason, then refreshes the overtime list, the leave list and the combined badge', async () => {
    const { user, decisions, calls } = await openInbox();
    const leaveLoads = () => calls.filter((c) => c === 'GET /api/overtime/approvals?status=PENDING').length;
    const before = { ot: leaveLoads(), leave: calls.filter((c) => c === 'GET /api/approvals?status=PENDING').length };
    await user.type(screen.getByLabelText(/Overtime note for Synthetic Employee/), '  Not worked  ');
    await user.click(screen.getByRole('button', { name: 'Reject overtime Synthetic Employee 2026-08-03' }));
    expect(await screen.findByText("Synthetic Employee's overtime on 2026-08-03 was rejected.")).toBeInTheDocument();
    expect(decisions).toEqual([{ path: '/api/overtime/approvals/a1/reject', body: { reason: 'Not worked' } }]);

    await waitFor(() => expect(screen.getByRole('heading', { name: 'Overtime (1 pending)' })).toBeInTheDocument());
    expect(within(otTable()).queryByText('Release support', { selector: 'td' })).toBeInTheDocument(); // the second entry remains
    expect(within(otTable()).getAllByRole('row')).toHaveLength(2);
    await waitFor(() => expect(badge('2 pending')).toBeInTheDocument()); // 1 leave + 1 overtime
    expect(leaveLoads()).toBeGreaterThan(before.ot);
    expect(calls.filter((c) => c === 'GET /api/approvals?status=PENDING').length).toBeGreaterThan(before.leave);
    expect(screen.getByRole('heading', { name: 'Leave requests (1 pending)' })).toBeInTheDocument();
  });

  it('separates Pending from All / history and shows the decision, decider and time in history', async () => {
    const { user, calls } = await openInbox();
    await user.click(screen.getByRole('button', { name: 'Approve overtime Synthetic Employee 2026-08-03' }));
    await screen.findByText("Synthetic Employee's overtime on 2026-08-03 was approved.");
    await waitFor(() => expect(within(otTable()).getAllByRole('row')).toHaveLength(2)); // Pending hides the decided entry

    await user.click(screen.getByRole('button', { name: 'All / history' }));
    await waitFor(() => expect(within(otTable()).getAllByRole('row')).toHaveLength(3));
    expect(calls).toContain('GET /api/overtime/approvals?status=ALL');
    expect(within(otTable()).getByText('Approved')).toBeInTheDocument();
    expect(within(otTable()).getByText(/Synthetic Officer/)).toBeInTheDocument();
    expect(otTable().textContent).toContain('2026-08-05 10:00:00 UTC');

    await user.click(screen.getByRole('button', { name: 'Pending' }));
    await waitFor(() => expect(within(otTable()).getAllByRole('row')).toHaveLength(2));
    expect(calls).toContain('GET /api/overtime/approvals?status=PENDING');
  });

  it('shows a stale 409 conflict, refreshes to the real state, and leaves the leave section alone', async () => {
    const ctx = setup(officer, {
      decide: () => ({ status: 409, body: { title: 'Conflict', detail: 'This entry has already been decided.' } }),
    });
    const user = start();
    await signIn(user);
    await open('/approvals');
    await screen.findByRole('table', { name: 'Overtime approvals' });
    // Someone else decides the entry first.
    Object.assign(ctx.overtime[0], { status: 'APPROVED', decidedByName: 'Other', decidedAt: '2026-08-05T10:00:00Z' });
    await user.click(screen.getByRole('button', { name: 'Approve overtime Synthetic Employee 2026-08-03' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('This entry has already been decided.');
    await waitFor(() => expect(screen.getByRole('heading', { name: 'Overtime (1 pending)' })).toBeInTheDocument());
    expect(within(otTable()).getAllByRole('row')).toHaveLength(2);
    expect(screen.getByRole('heading', { name: 'Leave requests (1 pending)' })).toBeInTheDocument();
  });

  it('shows a server error from a decision without hiding the list', async () => {
    const ctx = setup(officer, { decide: () => ({ status: 500, body: { title: 'Server error', detail: 'The server could not decide this.' } }) });
    const user = start();
    await signIn(user);
    await open('/approvals');
    await screen.findByRole('table', { name: 'Overtime approvals' });
    await user.click(screen.getByRole('button', { name: 'Approve overtime Synthetic Employee 2026-08-03' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('The server could not decide this.');
    expect(ctx.overtime[0].status).toBe('PENDING');
    expect(otTable()).toBeInTheDocument();
  });
});

// ---- Own classification ------------------------------------------------------------------------------------------

describe('employee own classification', () => {
  const profileRoutes = (classification: ClassificationView) => {
    const calls = mockApi({
      'POST /api/auth/login': loginAs(employee),
      'GET /api/me/profile': () => ok(profile),
      'GET /api/me/classification': () => ok(classification),
    });
    return calls;
  };

  it('shows the current classification on the profile', async () => {
    const calls = profileRoutes(declared);
    const user = start();
    await signIn(user);
    const section = (await screen.findByRole('heading', { name: 'Occupational classification' })).closest('section')!;
    expect(await within(section).findByText('Vehicle operator')).toBeInTheDocument();
    expect(section.textContent).toContain('2025-03-03');
    expect(calls).toContain('GET /api/me/classification');
  });

  it('says Not declared when none is in force, and never requests another employee’s classification', async () => {
    const calls = profileRoutes(notDeclared);
    const user = start();
    await signIn(user);
    const section = (await screen.findByRole('heading', { name: 'Occupational classification' })).closest('section')!;
    expect(await within(section).findByText('Not declared')).toBeInTheDocument();
    expect(calls.some((c) => /\/api\/employees\/[^/]+\/classification/.test(c))).toBe(false);
    expect(within(section).queryByRole('button')).not.toBeInTheDocument(); // read-only
  });
});
