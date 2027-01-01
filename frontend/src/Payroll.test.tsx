import { act, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, useLocation, useNavigate } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from './App';
import { setAccessToken } from './api';
import { AuthProvider } from './auth';
import type { Me, PayrollCheck, PayrollEmployeeLine, PayrollReadiness, PayrollRunSummary } from './types';

type Reply = { status: number; body?: unknown; text?: string; headers?: Record<string, string> };
type Handler = (init?: RequestInit) => Reply | Promise<Reply>;
interface Call { key: string; headers: Headers; body: string | null }

function mockApi(routes: Record<string, Handler>) {
  const calls: Call[] = [];
  const all: Record<string, Handler> = {
    'GET /api/employees': () => ({ status: 200, body: { items: [], page: 0, size: 20, totalElements: 0, totalPages: 0 } }),
    'GET /api/auth/mode': () => ({ status: 200, body: { mode: 'local' } }),
    'GET /api/approvals': () => ({ status: 200, body: { items: [], pendingCount: 0 } }),
    ...routes,
  };
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(String(input), 'http://localhost');
      const key = `${init?.method ?? 'GET'} ${url.pathname}`;
      calls.push({ key: `${key}${url.search}`, headers: new Headers(init?.headers), body: typeof init?.body === 'string' ? init.body : null });
      const handler = all[key];
      if (!handler) return new Response(JSON.stringify({ title: 'Not found', detail: `no mock for ${key}` }), { status: 404 });
      const reply = await handler(init);
      if (reply.text !== undefined) return new Response(reply.text, { status: reply.status, headers: reply.headers });
      return new Response(reply.status === 204 ? null : JSON.stringify(reply.body), { status: reply.status, headers: { 'Content-Type': 'application/json' } });
    }),
  );
  return calls;
}
const count = (calls: Call[], key: string) => calls.filter((c) => c.key === key).length;

const admin: Me = { userId: 'u1', role: 'ADMIN', displayName: 'Synthetic Admin', employeeId: null, employeeNo: null };
const officer: Me = { userId: 'u2', role: 'PAYROLL_OFFICER', displayName: 'Synthetic Officer', employeeId: 'e1', employeeNo: 'EMP-0001' };
const employee: Me = { userId: 'u3', role: 'EMPLOYEE', displayName: 'Synthetic Employee', employeeId: 'e2', employeeNo: 'EMP-0002' };
const loginAs = (user: Me): Handler => () => ({
  status: 200,
  body: { accessToken: 'token-for-test', tokenType: 'Bearer', expiresInSeconds: 900, user },
});

const run = (over: Partial<PayrollRunSummary> = {}): PayrollRunSummary => ({
  id: 'run-1', wageMonth: '2026-01', status: 'DRAFT', intendedPaymentDate: '2026-01-30', displayedRevisionNo: 1,
  includedEmployees: 2, blockedEmployees: 0,
  totals: { gross: 8000, totalDeductions: 1035.3, netPay: 6964.7, employerTotal: 1194.1 },
  submittedAt: null, approvedAt: null, paidAt: null, actualPaymentDate: null, registerOverdue: false,
  hasActiveRegisterRecord: false, blockedReason: null, csvAvailable: false, ...over,
});
const line = (over: Partial<PayrollEmployeeLine> = {}): PayrollEmployeeLine => ({
  employeeId: 'e1', employeeNo: 'EMP-0001', fullName: 'Synthetic Officer', status: 'INCLUDED', blockedReasonCode: null,
  gross: 4000, totalDeductions: 517.65, netPay: 3482.35, employerTotal: 597.05, ...over,
});
const check = (code: string, ok: boolean, message: string, employees: string[] = []): PayrollCheck => ({ code, ok, message, employees });
const readiness = (over: Partial<PayrollReadiness> = {}, checks?: PayrollCheck[]): PayrollReadiness => ({
  month: '2026-01', ready: false, runStatus: 'DRAFT', submissionOpensAt: '2026-01-30T10:00:00Z', windowClosesAt: '2026-02-01T16:00:00Z',
  registerDeadline: '2026-02-14',
  checks: checks ?? [
    check('RUN', true, 'The run has a calculated current revision.'),
    check('EMPLOYEE_CALCULATED', false, '1 employee is not calculated: unsupported tax profile.', ['e2']),
    check('DECLARATION_MONTH_END_INPUTS', false, 'The Payroll Officer has not declared the month-end inputs for the current revision (D-85).'),
    check('DECLARATION_UNSUPPORTED_WAGE_ITEMS', false, 'The Admin has not declared the unsupported wage items for the current revision (D-71).'),
  ],
  ...over,
});

async function signIn(user: ReturnType<typeof userEvent.setup>) {
  await user.type(await screen.findByLabelText('Email'), 'someone@example.invalid');
  await user.type(screen.getByLabelText('Password'), 'not-a-real-password');
  await user.click(screen.getByRole('button', { name: 'Sign in' }));
  await open(pendingPath);
}

let goTo: (path: string) => void = () => {};
let currentPath = '';
function Probe() {
  const navigate = useNavigate();
  goTo = (path) => navigate(path);
  currentPath = useLocation().pathname;
  return null;
}
let pendingPath = '/';

function start(path: string) {
  render(
    <MemoryRouter initialEntries={['/login']}>
      <AuthProvider>
        <Probe />
        <App />
      </AuthProvider>
    </MemoryRouter>,
  );
  pendingPath = path;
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

const twoLines = [line(), line({ employeeId: 'e2', employeeNo: 'EMP-0002', fullName: 'Synthetic Employee', status: 'BLOCKED', blockedReasonCode: 'PCB', gross: null, totalDeductions: null, netPay: null, employerTotal: null })];

describe('payroll navigation and access by role', () => {
  it('gives the Admin and the Officer a Payroll link and the Employee none', async () => {
    for (const [who, expected] of [[admin, true], [officer, true], [employee, false]] as const) {
      mockApi({ 'POST /api/auth/login': loginAs(who), 'GET /api/leave/my/balance': () => ({ status: 200, body: {} }), 'GET /api/leave/my/requests': () => ({ status: 200, body: [] }) });
      const user = start('/login');
      await signIn(user);
      const nav = await screen.findByRole('navigation', { name: 'Main' });
      expect(!!within(nav).queryByRole('link', { name: 'Payroll' })).toBe(expected);
      vi.unstubAllGlobals();
      document.body.innerHTML = '';
      setAccessToken(null);
    }
  });

  it('shows an Employee who opens the payroll pages a neutral message and loads nothing', async () => {
    const calls = mockApi({ 'POST /api/auth/login': loginAs(employee), 'GET /api/leave/my/balance': () => ({ status: 200, body: {} }), 'GET /api/leave/my/requests': () => ({ status: 200, body: [] }) });
    const user = start('/payroll');
    await signIn(user);
    expect(await screen.findByText('This page is not available for your role.')).toBeInTheDocument();
    await act(async () => goTo('/payroll/2026-01'));
    expect(await screen.findByText('This page is not available for your role.')).toBeInTheDocument();
    expect(calls.some((c) => c.key.includes('/api/payroll'))).toBe(false);
  });
});

describe('payroll run list', () => {
  it('lists each run with status, counts and totals, and offers the CSV only where it exists', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/payroll/runs': () => ({ status: 200, body: { runs: [
        run({ wageMonth: '2026-02', id: 'r2', status: 'DRAFT', blockedEmployees: 1, displayedRevisionNo: null, totals: null }),
        run({ status: 'PAID', csvAvailable: true, actualPaymentDate: '2026-01-30' }),
      ] } }),
    });
    const user = start('/payroll');
    await signIn(user);
    const rows = await screen.findAllByRole('row');
    const feb = rows.find((r) => within(r).queryByRole('link', { name: '2026-02' }))!;
    const jan = rows.find((r) => within(r).queryByRole('link', { name: '2026-01' }))!;
    expect(within(feb).getByText('Draft')).toBeInTheDocument();
    expect(within(feb).getByText('1 blocked')).toBeInTheDocument();
    expect(within(feb).queryByRole('button')).not.toBeInTheDocument();
    expect(within(jan).getByText('Paid')).toBeInTheDocument();
    expect(within(jan).getByText(/6,964\.70/)).toBeInTheDocument();
    expect(within(jan).getByRole('button', { name: 'Download summary CSV for 2026-01' })).toBeInTheDocument();
    // The Admin does not prepare runs.
    expect(screen.queryByRole('heading', { name: 'Prepare a run' })).not.toBeInTheDocument();
  });

  it('shows the empty state, and an error with a working retry', async () => {
    let fail = true;
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/payroll/runs': () => (fail ? { status: 500, body: { title: 'Error', detail: 'The server could not list runs.' } } : { status: 200, body: { runs: [] } }),
    });
    const user = start('/payroll');
    await signIn(user);
    expect(await screen.findByRole('alert')).toHaveTextContent('The server could not list runs.');
    fail = false;
    await user.click(screen.getByRole('button', { name: 'Try again' }));
    expect(await screen.findByText('No payroll run has been prepared yet.')).toBeInTheDocument();
  });

  it('lets the Officer prepare a month, validating first and showing a server refusal', async () => {
    let refuse = true;
    const calls = mockApi({
      'POST /api/auth/login': loginAs(officer),
      'GET /api/payroll/runs': () => ({ status: 200, body: { runs: [run()] } }),
      'POST /api/payroll/runs/2026-02': () => (refuse
        ? { status: 409, body: { title: 'Conflict', detail: 'Every earlier month must be Paid first.' } }
        : { status: 201, body: { run: { id: 'r2', wageMonth: '2026-02', status: 'DRAFT', intendedPaymentDate: '2026-02-27', currentRevisionNo: null, version: 0 }, revisionNo: null, payloadChecksum: null } }),
      'GET /api/payroll/runs/2026-02/readiness': () => ({ status: 200, body: readiness({ month: '2026-02' }, [check('RUN', false, 'No run.')]) }),
      'GET /api/payroll/runs/2026-02': () => ({ status: 404, body: { title: 'Not found', detail: 'There is no payroll run for 2026-02.' } }),
    });
    const user = start('/payroll');
    await signIn(user);
    await screen.findByRole('heading', { name: 'Prepare a run' });
    // January already has a run, so February is the first choice.
    expect(within(screen.getByLabelText('Wage month')).queryByRole('option', { name: '2026-01' })).not.toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Prepare run' }));
    expect(await screen.findByText('Enter the intended payment date.')).toBeInTheDocument();
    expect(count(calls, 'POST /api/payroll/runs/2026-02')).toBe(0);
    await user.type(screen.getByLabelText('Intended payment date'), '2026-02-27');
    await user.click(screen.getByRole('button', { name: 'Prepare run' }));
    expect(await screen.findByText('Every earlier month must be Paid first.')).toBeInTheDocument();
    refuse = false;
    await user.click(screen.getByRole('button', { name: 'Prepare run' }));
    await screen.findByRole('heading', { name: 'Payroll 2026-02' });
    const post = calls.filter((c) => c.key === 'POST /api/payroll/runs/2026-02');
    expect(post).toHaveLength(2);
    expect(JSON.parse(post[1].body!)).toEqual({ intendedPaymentDate: '2026-02-27' });
    expect(post[1].headers.get('Idempotency-Key')).toMatch(/^[0-9a-f-]{36}$/);
    expect(post[0].headers.get('Idempotency-Key')).not.toBe(post[1].headers.get('Idempotency-Key'));
    expect(await screen.findByText(/No run has been prepared for this month/)).toBeInTheDocument();
  });
});

describe('run readiness and blocking reasons', () => {
  const base = (who: Me, over: Record<string, Handler> = {}) => mockApi({
    'POST /api/auth/login': loginAs(who),
    'GET /api/payroll/runs/2026-01/readiness': () => ({ status: 200, body: readiness() }),
    'GET /api/payroll/runs/2026-01': () => ({ status: 200, body: { run: run({ includedEmployees: 1, blockedEmployees: 1 }), employees: twoLines } }),
    ...over,
  });

  it('lists every check with its reason, names the employees a blocking check is about, and counts the blockers', async () => {
    base(admin);
    const user = start('/payroll/2026-01');
    await signIn(user);
    expect(await screen.findByText('Not ready: 3 checks blocking.')).toBeInTheDocument();
    const readinessSection = screen.getByRole('heading', { name: 'Readiness' }).closest('section')!;
    expect(within(readinessSection).getByText('1 employee is not calculated: unsupported tax profile.')).toBeInTheDocument();
    expect(within(readinessSection).getByText('Affects: Synthetic Employee (EMP-0002)')).toBeInTheDocument();
    expect(within(readinessSection).getAllByText('Blocking')).toHaveLength(3);
    expect(within(readinessSection).getAllByText('Met')).toHaveLength(1);
    expect(within(readinessSection).getByText(/Submission opens/)).toHaveTextContent('wage register due 2026-02-14');
    // The employee table gives the blocked employee a reason code and no amount.
    const table = screen.getByRole('heading', { name: 'Employees in this run' }).closest('section')!;
    const blockedRow = within(table).getByText('Synthetic Employee').closest('tr')!;
    expect(within(blockedRow).getByText('Blocked')).toBeInTheDocument();
    expect(within(blockedRow).getByText('PCB')).toBeInTheDocument();
    expect(within(blockedRow).getAllByText('—')).toHaveLength(2);
  });

  it('points each blocking check to where it is resolved, and says whether that is above or below', async () => {
    base(admin);
    const user = start('/payroll/2026-01');
    await signIn(user);
    const section = (await screen.findByRole('heading', { name: 'Readiness' })).closest('section')!;
    const declarations = within(section).getAllByRole('link', { name: 'Go to Declarations, below' });
    expect(declarations).toHaveLength(1);                                           // the other is the Officer's: an Admin is told to ask
    declarations.forEach((a) => expect(a).toHaveAttribute('href', '#decl-h'));
    expect(document.getElementById('decl-h')).not.toBeNull();                       // the target exists, and is below the readiness list
    expect(section.compareDocumentPosition(document.getElementById('decl-h')!) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    expect(within(section).queryByRole('link', { name: /to recalculate/ })).not.toBeInTheDocument();   // that check is met, so no hint
  });

  it('gives the Officer a plain note, not a link, for a check only an Admin can resolve', async () => {
    base(officer, { 'GET /api/payroll/runs/2026-01/readiness': () => ({ status: 200, body: readiness({}, [check('CALENDAR', false, 'The 2026 holiday calendar is not complete.')]) }) });
    const user = start('/payroll/2026-01');
    await signIn(user);
    const section = (await screen.findByRole('heading', { name: 'Readiness' })).closest('section')!;
    expect(within(section).getByText('Next:').parentElement).toHaveTextContent('Next: ask an Admin to open the holiday calendar. Your account cannot do this.');
    expect(within(section).queryByRole('link', { name: 'Open the holiday calendar' })).not.toBeInTheDocument();
  });

  it('finds an employee by name or number without changing the run totals, and says when nothing matches', async () => {
    base(admin);
    const user = start('/payroll/2026-01');
    await signIn(user);
    const table = (await screen.findByRole('heading', { name: 'Employees in this run' })).closest('section')!;
    expect(within(table).getAllByRole('row')).toHaveLength(3);                       // header and both employees
    const totalBefore = screen.getByText('Net pay (included)').nextElementSibling!.textContent;
    await user.type(within(table).getByLabelText('Find an employee by name or number'), 'emp-0002');
    expect(within(table).getAllByRole('row')).toHaveLength(2);
    expect(within(table).getByText('Synthetic Employee')).toBeInTheDocument();
    expect(within(table).getByRole('status')).toHaveTextContent('Showing 1 of 2 employees. Run totals and the CSV still cover the whole run.');
    expect(screen.getByText('Net pay (included)').nextElementSibling!.textContent).toBe(totalBefore);
    await user.clear(within(table).getByLabelText('Find an employee by name or number'));
    await user.type(within(table).getByLabelText('Find an employee by name or number'), 'nobody');
    expect(within(table).getByText('No employee in this run matches that name or number.')).toBeInTheDocument();
    expect(within(table).queryByRole('table')).not.toBeInTheDocument();
  });

  it('says so when every check is met', async () => {
    base(admin, { 'GET /api/payroll/runs/2026-01/readiness': () => ({ status: 200, body: readiness({ ready: true }, [check('RUN', true, 'ok')]) }) });
    const user = start('/payroll/2026-01');
    await signIn(user);
    expect(await screen.findByText('Ready: every check is met.')).toBeInTheDocument();
  });

  it('does not call a Paid month "not ready": readiness is explained as a submission gate and the checks stay listed for reference', async () => {
    base(admin, {
      'GET /api/payroll/runs/2026-01/readiness': () => ({ status: 200, body: { ...readiness(), runStatus: 'PAID' } }),
      'GET /api/payroll/runs/2026-01': () => ({ status: 200, body: { run: run({ status: 'PAID', csvAvailable: true, actualPaymentDate: '2026-01-30', includedEmployees: 1, blockedEmployees: 1 }), employees: twoLines } }),
    });
    const user = start('/payroll/2026-01');
    await signIn(user);
    const section = (await screen.findByRole('heading', { name: 'Readiness (for reference)' })).closest('section')!;
    expect(within(section).getByRole('status')).toHaveTextContent(/This month is Paid, so readiness no longer decides anything here/);
    expect(screen.queryByText(/Not ready:/)).not.toBeInTheDocument();
    expect(screen.queryByText('Ready: every check is met.')).not.toBeInTheDocument();
    // Nothing is hidden: every check and its reason is still listed, exactly as evaluated.
    expect(within(section).getAllByText('Blocking')).toHaveLength(3);
    expect(within(section).getByText('1 employee is not calculated: unsupported tax profile.')).toBeInTheDocument();
  });

  it('shows a readiness failure with a retry, and rejects a malformed month without calling the server', async () => {
    let fail = true;
    const calls = base(admin, { 'GET /api/payroll/runs/2026-01/readiness': () => (fail ? { status: 500, body: { title: 'Error', detail: 'Readiness is unavailable.' } } : { status: 200, body: readiness() }) });
    const user = start('/payroll/2026-01');
    await signIn(user);
    expect(await screen.findByText('Readiness is unavailable.')).toBeInTheDocument();
    fail = false;
    await user.click(screen.getAllByRole('button', { name: 'Try again' })[0]);
    expect(await screen.findByText('Not ready: 3 checks blocking.')).toBeInTheDocument();
    await act(async () => goTo('/payroll/2026-13'));
    expect(await screen.findByText('Use a month in the form YYYY-MM.')).toBeInTheDocument();
    expect(calls.some((c) => c.key.includes('2026-13'))).toBe(false);
  });
});

describe('declarations: role visibility and flow', () => {
  const routes = (who: Me, over: Record<string, Handler> = {}) => ({
    'POST /api/auth/login': loginAs(who),
    'GET /api/payroll/runs/2026-01/readiness': () => ({ status: 200, body: readiness() }),
    'GET /api/payroll/runs/2026-01': () => ({ status: 200, body: { run: run(), employees: [line()] } }),
    ...over,
  });

  it('gives the Officer the month-end control and the Admin the wage-item control, never both, and none of the Admin lifecycle buttons on a Draft', async () => {
    for (const [who, mine, theirs, ownerNote] of [
      [officer, 'Declare month-end inputs', 'Declare no unsupported wage items', 'Only the Admin makes this declaration.'],
      [admin, 'Declare no unsupported wage items', 'Declare month-end inputs', 'Only the Payroll Officer makes this declaration.'],
    ] as const) {
      mockApi(routes(who));
      const user = start('/payroll/2026-01');
      await signIn(user);
      expect(await screen.findByRole('button', { name: mine })).toBeDisabled();           // needs the confirmation first
      expect(screen.queryByRole('button', { name: theirs })).not.toBeInTheDocument();
      expect(screen.getByText(ownerNote)).toBeInTheDocument();
      for (const name of [/approve/i, /send back/i, /reopen/i, /record payment/i]) {
        expect(screen.queryByRole('button', { name })).not.toBeInTheDocument();
      }
      // Calculating belongs to the Officer alone.
      expect(!!screen.queryByRole('button', { name: /calculate/i })).toBe(who === officer);
      vi.unstubAllGlobals();
      document.body.innerHTML = '';
      setAccessToken(null);
    }
  });

  it('declares after a confirmation, sends no request before it, and reloads the readiness', async () => {
    let declared = false;
    const calls = mockApi(routes(officer, {
      'GET /api/payroll/runs/2026-01/readiness': () => ({ status: 200, body: readiness({}, [
        check('RUN', true, 'ok'),
        check('DECLARATION_MONTH_END_INPUTS', declared, declared ? 'The Payroll Officer declared the month-end inputs for the current revision.' : 'The Payroll Officer has not declared the month-end inputs for the current revision (D-85).'),
        check('DECLARATION_UNSUPPORTED_WAGE_ITEMS', false, 'The Admin has not declared the unsupported wage items for the current revision (D-71).'),
      ]) }),
      'POST /api/payroll/runs/2026-01/declarations/month-end-inputs': () => {
        declared = true;
        return { status: 201, body: { kind: 'MONTH_END_INPUTS', role: 'PAYROLL_OFFICER', revisionId: 'v1', declaredAt: '2026-01-30T10:05:00Z' } };
      },
    }));
    const user = start('/payroll/2026-01');
    await signIn(user);
    const button = await screen.findByRole('button', { name: 'Declare month-end inputs' });
    expect(count(calls, 'POST /api/payroll/runs/2026-01/declarations/month-end-inputs')).toBe(0);
    await user.click(screen.getByRole('checkbox', { name: /I declare the month-end inputs for the current revision \(revision 1\)/ }));
    await user.click(button);
    await waitFor(() => expect(screen.queryByRole('button', { name: 'Declare month-end inputs' })).not.toBeInTheDocument());
    expect(screen.getByText('Declared')).toBeInTheDocument();
    expect(screen.getByText(/Recalculating makes a new revision/)).toBeInTheDocument();
    expect(count(calls, 'POST /api/payroll/runs/2026-01/declarations/month-end-inputs')).toBe(1);
    expect(count(calls, 'GET /api/payroll/runs/2026-01/readiness')).toBe(2);
  });

  it('shows the server refusal for a declaration and lets the user try again', async () => {
    let refuse = true;
    mockApi(routes(admin, {
      'POST /api/payroll/runs/2026-01/declarations/unsupported-wage-items': () => (refuse
        ? { status: 409, body: { title: 'Conflict', detail: 'The run changed; reload and try again.' } }
        : { status: 201, body: { kind: 'UNSUPPORTED_WAGE_ITEMS', role: 'ADMIN', revisionId: 'v1', declaredAt: '2026-01-30T10:05:00Z' } }),
    }));
    const user = start('/payroll/2026-01');
    await signIn(user);
    await user.click(await screen.findByRole('checkbox', { name: /no unsupported wage item applies/ }));
    await user.click(screen.getByRole('button', { name: 'Declare no unsupported wage items' }));
    expect(await screen.findByText('The run changed; reload and try again.')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Declare no unsupported wage items' })).toBeEnabled();
    refuse = false;
    await user.click(screen.getByRole('button', { name: 'Declare no unsupported wage items' }));
    await waitFor(() => expect(screen.queryByText('The run changed; reload and try again.')).not.toBeInTheDocument());
  });

  it('offers no declaration control unless the run is a Draft with a calculated revision', async () => {
    mockApi(routes(officer, {
      'GET /api/payroll/runs/2026-01/readiness': () => ({ status: 200, body: readiness({ runStatus: 'SUBMITTED' }, [check('RUN', true, 'ok'), check('DECLARATION_MONTH_END_INPUTS', false, 'not declared')]) }),
    }));
    let user = start('/payroll/2026-01');
    await signIn(user);
    expect(await screen.findByText('It can be declared while the run is a Draft with a calculated revision.')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Declare month-end inputs' })).not.toBeInTheDocument();
    vi.unstubAllGlobals();
    document.body.innerHTML = '';
    setAccessToken(null);
    mockApi(routes(officer, {
      'GET /api/payroll/runs/2026-01/readiness': () => ({ status: 200, body: readiness({}, [check('RUN', false, 'The run has no calculated revision.')]) }),
      'GET /api/payroll/runs/2026-01': () => ({ status: 200, body: { run: run({ displayedRevisionNo: null }), employees: [] } }),
    }));
    user = start('/payroll/2026-01');
    await signIn(user);
    expect(await screen.findByText('It can be declared while the run is a Draft with a calculated revision.')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Declare month-end inputs' })).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Calculate' })).toBeInTheDocument();
  });

  it('lets the Officer calculate with an Idempotency-Key and reloads, showing a refusal when there is one', async () => {
    let refuse = true;
    const calls = mockApi(routes(officer, {
      'POST /api/payroll/runs/2026-01/calculate': () => (refuse
        ? { status: 409, body: { title: 'Conflict', detail: 'Only a Draft run can be calculated.' } }
        : { status: 201, body: { run: { id: 'run-1', wageMonth: '2026-01', status: 'DRAFT', intendedPaymentDate: '2026-01-30', currentRevisionNo: 2, version: 3 }, revisionNo: 2, payloadChecksum: 'abc' } }),
    }));
    const user = start('/payroll/2026-01');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'Recalculate' }));
    expect(await screen.findByText('Only a Draft run can be calculated.')).toBeInTheDocument();
    refuse = false;
    await user.click(screen.getByRole('button', { name: 'Recalculate' }));
    await waitFor(() => expect(screen.queryByText('Only a Draft run can be calculated.')).not.toBeInTheDocument());
    const posts = calls.filter((c) => c.key === 'POST /api/payroll/runs/2026-01/calculate');
    expect(posts).toHaveLength(2);
    expect(posts[0].headers.get('Idempotency-Key')).toMatch(/^[0-9a-f-]{36}$/);
  });
});

describe('summary CSV download (Blob path)', () => {
  const approved = () => run({ status: 'APPROVED', csvAvailable: true });

  it('requests the file with the bearer token, saves the returned Blob under the server name and releases the URL', async () => {
    const create = vi.fn((b: Blob) => { void b; return 'blob:fake'; });
    const revoke = vi.fn();
    Object.assign(URL, { createObjectURL: create, revokeObjectURL: revoke });
    const names: string[] = [];
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) { names.push(this.download); });
    const calls = mockApi({
      'POST /api/auth/login': loginAs(officer),
      'GET /api/payroll/runs': () => ({ status: 200, body: { runs: [approved()] } }),
      'GET /api/payroll/runs/2026-01/summary.csv': () => ({ status: 200, text: 'wage_month,employee_no\r\n2026-01,EMP-0001\r\n', headers: { 'Content-Type': 'text/csv;charset=UTF-8', 'Content-Disposition': 'attachment; filename="payroll-2026-01.csv"' } }),
    });
    const user = start('/payroll');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'Download summary CSV for 2026-01' }));
    await waitFor(() => expect(names).toEqual(['payroll-2026-01.csv']));
    const blob = create.mock.calls[0][0];
    expect(await blob.text()).toBe('wage_month,employee_no\r\n2026-01,EMP-0001\r\n');
    expect(revoke).toHaveBeenCalledWith('blob:fake');
    const call = calls.find((c) => c.key === 'GET /api/payroll/runs/2026-01/summary.csv')!;
    expect(call.headers.get('Authorization')).toBe('Bearer token-for-test');
    expect(call.headers.get('Accept')).toBe('*/*');
    click.mockRestore();
  });

  it('shows the server refusal and saves nothing when the download fails', async () => {
    const create = vi.fn(() => 'blob:fake');
    Object.assign(URL, { createObjectURL: create, revokeObjectURL: vi.fn() });
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/payroll/runs': () => ({ status: 200, body: { runs: [approved()] } }),
      'GET /api/payroll/runs/2026-01/summary.csv': () => ({ status: 409, body: { title: 'Conflict', detail: 'The run has no active wage-register record.' } }),
    });
    const user = start('/payroll');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'Download summary CSV for 2026-01' }));
    expect(await screen.findByText('The run has no active wage-register record.')).toBeInTheDocument();
    expect(create).not.toHaveBeenCalled();
    expect(screen.getByRole('button', { name: 'Download summary CSV for 2026-01' })).toBeEnabled();
  });

  it('shows a network failure on the run page download too', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/payroll/runs/2026-01/readiness': () => ({ status: 200, body: readiness({ runStatus: 'APPROVED', ready: true }, [check('RUN', true, 'ok')]) }),
      'GET /api/payroll/runs/2026-01': () => ({ status: 200, body: { run: approved(), employees: [line()] } }),
    });
    const user = start('/payroll/2026-01');
    await signIn(user);
    type FetchFn = (input: RequestInfo | URL, init?: RequestInit) => Promise<Response>;
    const fetchMock = globalThis.fetch as unknown as { mockImplementation: (f: FetchFn) => void; getMockImplementation: () => FetchFn };
    const original = fetchMock.getMockImplementation();
    fetchMock.mockImplementation(async (input, init) => {
      if (String(input).endsWith('summary.csv')) throw new TypeError('offline');
      return original(input, init);
    });
    await user.click(await screen.findByRole('button', { name: 'Download summary CSV for 2026-01' }));
    expect(await screen.findByText('The server could not be reached. Check your connection and try again.')).toBeInTheDocument();
  });
});
