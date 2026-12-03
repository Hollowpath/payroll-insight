import { act, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, useLocation, useNavigate } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from './App';
import { setAccessToken } from './api';
import { AuthProvider } from './auth';
import type { ClassificationView, Me } from './types';

type Reply = { status: number; body: unknown };
type Handler = (init?: RequestInit) => Reply | Promise<Reply>;

function mockApi(routes: Record<string, Handler>) {
  const calls: string[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(String(input), 'http://localhost');
      const key = `${init?.method ?? 'GET'} ${url.pathname}`;
      calls.push(key);
      const handler = key === 'GET /api/auth/mode' ? () => ({ status: 200, body: { mode: 'local' } }) : routes[key];
      if (!handler) return new Response(JSON.stringify({ title: 'Not found', detail: `no mock for ${key}` }), { status: 404 });
      const { status, body } = await handler(init);
      return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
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

const decl = { taxResidency: 'RESIDENT', maritalStatus: 'SINGLE', dependants: 'NONE' };
const support = { status: 'SUPPORTED', reasons: [] };
const adminView = {
  projection: 'ADMIN', id: 'e2', employeeNo: 'EMP-0002', fullName: 'Synthetic Employee', identityNumber: '000000000002',
  dateOfBirth: '1995-05-15', citizenship: 'MALAYSIAN', loginEmail: 'employee@example.invalid', phone: null,
  role: 'EMPLOYEE', joinDate: '2025-03-03', lastWorkingDay: null, declarations: decl, payrollSupport: support,
  salaryHistory: [{ id: 's1', effectiveFrom: '2025-03-01', monthlyBasicSalary: 3800, reason: 'Initial salary' }],
  version: 4, createdAt: '2025-03-01T00:00:00Z', updatedAt: '2025-03-01T00:00:00Z',
};
const officerView = {
  projection: 'OFFICER', id: 'e2', employeeNo: 'EMP-0002', fullName: 'Synthetic Employee', maskedIdentityNumber: '********0002',
  role: 'EMPLOYEE', joinDate: '2025-03-03', lastWorkingDay: null, declarations: decl, payrollSupport: support,
  salaryHistory: [{ id: 's1', effectiveFrom: '2025-03-01', monthlyBasicSalary: 3800, reason: 'Initial salary' }],
};

const notDeclared: ClassificationView = { employeeId: 'e2', status: 'NOT_DECLARED', classification: null, effectiveFrom: null, history: [] };
const declared: ClassificationView = {
  employeeId: 'e2', status: 'DECLARED', classification: 'STANDARD_NON_MANUAL', effectiveFrom: '2025-03-03',
  history: [
    { id: 'h2', effectiveFrom: '2026-06-01', classification: 'VEHICLE_OPERATOR', reason: 'Role changed', createdAt: '2026-05-01T00:00:00Z' },
    { id: 'h1', effectiveFrom: '2025-03-03', classification: 'STANDARD_NON_MANUAL', reason: 'Initial declaration', createdAt: '2025-03-01T00:00:00Z' },
  ],
};

let goTo: (path: string) => void = () => {};
let currentPath = '';
function Probe() {
  const navigate = useNavigate();
  goTo = (path) => navigate(path);
  currentPath = useLocation().pathname;
  return null;
}

async function signInAndOpen(path: string) {
  render(
    <MemoryRouter initialEntries={['/login']}>
      <AuthProvider>
        <Probe />
        <App />
      </AuthProvider>
    </MemoryRouter>,
  );
  const user = userEvent.setup();
  await user.type(await screen.findByLabelText('Email'), 'someone@example.invalid');
  await user.type(screen.getByLabelText('Password'), 'not-a-real-password');
  await user.click(screen.getByRole('button', { name: 'Sign in' }));
  await screen.findByRole('navigation', { name: 'Main' });
  await waitFor(() => expect(['/', '/login']).not.toContain(currentPath)); // the role-home redirect finished
  await act(async () => {
    goTo(path);
  });
  return user;
}

beforeEach(() => setAccessToken(null));
afterEach(() => vi.unstubAllGlobals());

describe('classification section on the employee detail page', () => {
  it('shows "Not declared" explicitly and blocks a blank reason or missing date before anything is sent', async () => {
    const calls = mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/employees/e2': () => ({ status: 200, body: adminView }),
      'GET /api/employees/e2/classification': () => ({ status: 200, body: notDeclared }),
      'GET /api/employees/e2/audit': () => ({ status: 200, body: [] }),
    });
    const user = await signInAndOpen('/employees/e2');
    const section = (await screen.findByRole('heading', { name: 'Occupational classification' })).closest('section')!;
    expect(await within(section).findByText('Not declared')).toBeInTheDocument();
    expect(within(section).getByText(/Overtime cannot be submitted until a classification is declared/)).toBeInTheDocument();

    await user.click(within(section).getByRole('button', { name: 'Declare classification' }));
    expect(await within(section).findByText('Choose the date the classification starts.')).toBeInTheDocument();
    expect(within(section).getByText('A reason is required.')).toBeInTheDocument();

    // A whitespace-only reason is still blank.
    await user.type(within(section).getByLabelText('Effective from'), '2026-01-01');
    await user.type(within(section).getByLabelText('Reason'), '   ');
    await user.click(within(section).getByRole('button', { name: 'Declare classification' }));
    expect(await within(section).findByText('A reason is required.')).toBeInTheDocument();
    expect(calls.some((c) => c.startsWith('POST /api/employees'))).toBe(false);
  });

  it('declares with a trimmed reason, sends the chosen classification and date, and refreshes the section', async () => {
    let current: ClassificationView = notDeclared;
    let sent: Record<string, unknown> | null = null;
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/employees/e2': () => ({ status: 200, body: adminView }),
      'GET /api/employees/e2/classification': () => ({ status: 200, body: current }),
      'POST /api/employees/e2/classification': (init) => {
        sent = JSON.parse(String(init?.body));
        current = declared;
        return { status: 201, body: declared };
      },
      'GET /api/employees/e2/audit': () => ({ status: 200, body: [] }),
    });
    const user = await signInAndOpen('/employees/e2');
    const section = (await screen.findByRole('heading', { name: 'Occupational classification' })).closest('section')!;
    await within(section).findByText('Not declared');

    await user.selectOptions(within(section).getByLabelText('Classification'), 'STANDARD_NON_MANUAL');
    await user.type(within(section).getByLabelText('Effective from'), '2025-03-03');
    await user.type(within(section).getByLabelText('Reason'), '  Initial declaration  ');
    await user.click(within(section).getByRole('button', { name: 'Declare classification' }));

    expect(sent).toEqual({ classification: 'STANDARD_NON_MANUAL', effectiveFrom: '2025-03-03', reason: 'Initial declaration' });
    // The section reloaded: the explicit "Not declared" is gone and the declaration and history appear.
    expect(await within(section).findByText('Standard non-manual', { selector: 'strong' })).toBeInTheDocument();
    expect(within(section).queryByText('Not declared')).not.toBeInTheDocument();
    const history = within(within(section).getByRole('table'));
    expect(history.getByText('Role changed')).toBeInTheDocument();
    expect(history.getByText('Vehicle operator')).toBeInTheDocument();
  });

  it('shows the server refusal when a change would make overtime unsupported and leaves the section unchanged', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/employees/e2': () => ({ status: 200, body: adminView }),
      'GET /api/employees/e2/classification': () => ({ status: 200, body: declared }),
      'POST /api/employees/e2/classification': () => ({
        status: 409,
        body: {
          title: 'Conflict', status: 409,
          detail: 'This change cannot be made: 1 pending or approved overtime entry would become unsupported. Nothing was changed.',
          errors: { effectiveFrom: '1 pending or approved overtime entry would become unsupported from this date.' },
        },
      }),
      'GET /api/employees/e2/audit': () => ({ status: 200, body: [] }),
    });
    const user = await signInAndOpen('/employees/e2');
    const section = (await screen.findByRole('heading', { name: 'Occupational classification' })).closest('section')!;
    await within(section).findByText('Standard non-manual', { selector: 'strong' });
    await user.selectOptions(within(section).getByLabelText('Classification'), 'MANUAL_LABOUR');
    await user.type(within(section).getByLabelText('Effective from'), '2026-02-01');
    await user.type(within(section).getByLabelText('Reason'), 'Role change');
    await user.click(within(section).getByRole('button', { name: 'Declare classification' }));

    expect((await within(section).findAllByRole('alert')).length).toBeGreaterThan(0);
    expect(within(section).getAllByText(/would become unsupported/).length).toBeGreaterThan(0);
    // Still the previously declared value; the refused attempt added nothing.
    expect(within(section).getByText('Standard non-manual', { selector: 'strong' })).toBeInTheDocument();
    expect(within(within(section).getByRole('table')).queryByText('Manual labour')).not.toBeInTheDocument();
  });

  it('shows the Payroll Officer the classification read-only, with no declaration form', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(officer),
      'GET /api/employees': () => ({ status: 200, body: { items: [], page: 0, size: 20, totalElements: 0, totalPages: 0 } }),
      'GET /api/employees/e2': () => ({ status: 200, body: officerView }),
      'GET /api/employees/e2/classification': () => ({ status: 200, body: declared }),
    });
    await signInAndOpen('/employees/e2');
    const section = (await screen.findByRole('heading', { name: 'Occupational classification' })).closest('section')!;
    expect(await within(section).findByText('Standard non-manual', { selector: 'strong' })).toBeInTheDocument();
    expect(within(section).getByText(/Read-only/)).toBeInTheDocument();
    expect(within(section).queryByRole('button', { name: 'Declare classification' })).not.toBeInTheDocument();
    expect(within(section).queryByLabelText('Effective from')).not.toBeInTheDocument();
  });

  it('shows "Not declared" to the Officer without a form', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(officer),
      'GET /api/employees': () => ({ status: 200, body: { items: [], page: 0, size: 20, totalElements: 0, totalPages: 0 } }),
      'GET /api/employees/e2': () => ({ status: 200, body: officerView }),
      'GET /api/employees/e2/classification': () => ({ status: 200, body: notDeclared }),
    });
    await signInAndOpen('/employees/e2');
    const section = (await screen.findByRole('heading', { name: 'Occupational classification' })).closest('section')!;
    expect(await within(section).findByText('Not declared')).toBeInTheDocument();
    expect(within(section).queryByRole('button', { name: 'Declare classification' })).not.toBeInTheDocument();
  });

  it('keeps the section out of reach of an employee: no page, no classification request', async () => {
    const calls = mockApi({
      'POST /api/auth/login': loginAs(employee),
      'GET /api/me/profile': () => ({
        status: 200,
        body: { projection: 'SELF', id: 'e2', employeeNo: 'EMP-0002', fullName: 'Synthetic Employee', maskedIdentityNumber: '********0002',
          role: 'EMPLOYEE', joinDate: '2025-03-03', lastWorkingDay: null, declarations: decl, payrollSupport: support, salaryHistory: [] },
      }),
    });
    await signInAndOpen('/employees/e2');
    // The route is role-guarded: the employee gets the "not available" message and the page never loads.
    expect(await screen.findByText('This page is not available for your role.')).toBeInTheDocument();
    expect(screen.queryByRole('heading', { name: 'Occupational classification' })).not.toBeInTheDocument();
    expect(calls.some((c) => /\/api\/employees\/[^/]+\/classification/.test(c))).toBe(false); // only the employee's own /me view is read
    expect(calls.some((c) => c.startsWith('GET /api/employees/'))).toBe(false);
  });
});
