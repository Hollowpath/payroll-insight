import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, useLocation, useNavigate } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from './App';
import { setAccessToken } from './api';
import { AuthProvider } from './auth';
import type { Me } from './types';

type Handler = (init?: RequestInit) => { status: number; body: unknown } | Promise<{ status: number; body: unknown }>;

function mockApi(routes: Record<string, Handler>) {
  const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = new URL(String(input), 'http://localhost');
    const key = `${init?.method ?? 'GET'} ${url.pathname}`;
    const handler = key === 'GET /api/auth/mode' ? () => ({ status: 200, body: { mode: 'local' } }) : routes[key];
    if (!handler) return new Response(JSON.stringify({ title: 'Not found', detail: `no mock for ${key}` }), { status: 404 });
    const { status, body } = await handler(init);
    return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
  });
  vi.stubGlobal('fetch', fetchMock);
  return fetchMock;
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

// Test probe: lets a test navigate inside the running app (like following a link or the back button) and see where
// the router is, without reloading (which would drop the in-memory session, as in the real app).
let goTo: (path: string) => void = () => {};
let currentPath = '';
function Probe() {
  const navigate = useNavigate();
  const location = useLocation();
  goTo = (path) => navigate(path);
  currentPath = location.pathname;
  return null;
}

function renderApp(initialPath = '/') {
  render(
    <MemoryRouter initialEntries={[initialPath]}>
      <AuthProvider>
        <Probe />
        <App />
      </AuthProvider>
    </MemoryRouter>,
  );
  return userEvent.setup();
}

async function submitLogin(user: ReturnType<typeof userEvent.setup>, email = 'someone@example.invalid') {
  await user.type(await screen.findByLabelText('Email'), email);
  await user.type(screen.getByLabelText('Password'), 'not-a-real-password');
  await user.click(screen.getByRole('button', { name: 'Sign in' }));
}

async function signIn(email?: string) {
  const user = renderApp();
  await submitLogin(user, email);
  return user;
}

async function visit(path: string) {
  await screen.findByRole('navigation', { name: 'Main' }); // the shell renders as soon as the user is set...
  // ...but Landing's redirect from "/" to the role home is still pending at that moment. Navigating onward before it
  // lands lets the redirect overwrite the target (the observed flake). Wait for it to complete first.
  await waitFor(() => expect(['/', '/login']).not.toContain(currentPath));
  await act(async () => {
    goTo(path);
  });
}

beforeEach(() => setAccessToken(null));
afterEach(() => vi.unstubAllGlobals());

// The shell re-renders while the post-sign-in redirect lands and the first page loads; take the nav and Menu button only after that has settled.
async function settledNav() {
  await waitFor(() => expect(['/', '/login']).not.toContain(currentPath));
  await screen.findByRole('heading', { level: 1 });
  return screen.findByRole('navigation', { name: 'Main' });
}

describe('the account menu', () => {
  it('holds who is signed in, the profile link and Sign out; Escape closes it and returns focus to its button', async () => {
    mockApi({ 'POST /api/auth/login': loginAs(employee) });
    const user = await signIn();
    await settledNav();
    const button = screen.getByRole('button', { name: /account menu/ });
    expect(button).toHaveAttribute('aria-expanded', 'false');
    expect(screen.queryByRole('button', { name: 'Sign out' })).not.toBeInTheDocument();      // not in the header until opened
    await user.click(button);
    expect(button).toHaveAttribute('aria-expanded', 'true');
    const group = screen.getByRole('group', { name: 'Account' });
    expect(within(group).getByText(/Signed in as/)).toBeInTheDocument();
    expect(within(group).getByRole('link', { name: 'My profile' })).toHaveAttribute('href', '/profile');
    expect(within(group).getByRole('button', { name: 'Sign out' })).toBeInTheDocument();
    await user.keyboard('{Tab}');
    await user.keyboard('{Escape}');
    expect(button).toHaveAttribute('aria-expanded', 'false');
    expect(button).toHaveFocus();
  });

  it('closes when focus moves out of it, and offers no profile link to the Admin (who has no profile page)', async () => {
    mockApi({ 'POST /api/auth/login': loginAs(admin) });
    const user = await signIn();
    await settledNav();
    await user.click(screen.getByRole('button', { name: /account menu/ }));
    const group = screen.getByRole('group', { name: 'Account' });
    expect(within(group).queryByRole('link', { name: 'My profile' })).not.toBeInTheDocument();
    await user.click(document.body);
    expect(screen.queryByRole('group', { name: 'Account' })).not.toBeInTheDocument();
  });
});

describe('the Menu disclosure for narrow screens', () => {
  it('is a labelled button that controls the Main navigation, toggles aria-expanded, and closes on Escape with focus returned', async () => {
    mockApi({ 'POST /api/auth/login': loginAs(employee) });
    const user = await signIn();
    const nav = await settledNav();
    const menu = screen.getByRole('button', { name: 'Menu' });
    expect(menu).toHaveAttribute('aria-controls', nav.id);
    expect(menu).toHaveAttribute('aria-expanded', 'false');
    await user.click(menu);
    expect(menu).toHaveAttribute('aria-expanded', 'true');
    expect(within(nav).getByRole('link', { name: 'My leave' })).toBeInTheDocument();       // the same role-based links, nothing added or removed
    await user.keyboard('{Escape}');
    expect(menu).toHaveAttribute('aria-expanded', 'false');
    expect(menu).toHaveFocus();
    expect(screen.getByRole('button', { name: /account menu/ })).toBeInTheDocument();          // account actions stay reachable
  });

  it('closes when the link for the page already open is activated, by mouse or keyboard, and focus stays on the visible Menu button', async () => {
    mockApi({ 'POST /api/auth/login': loginAs(employee) });
    const user = await signIn();
    const nav = await settledNav();
    const menu = screen.getByRole('button', { name: 'Menu' });
    await user.click(menu);
    await user.click(within(nav).getByRole('link', { name: 'My leave' }));            // open a page first, so the next activation is the page already open
    const here = currentPath;
    await user.click(menu);
    await user.click(within(nav).getByRole('link', { name: 'My leave' }));
    expect(currentPath).toBe(here);
    expect(menu).toHaveAttribute('aria-expanded', 'false');
    expect(menu).toHaveFocus();
    await user.click(menu);
    within(nav).getByRole('link', { name: 'My leave' }).focus();
    await user.keyboard('{Enter}');
    expect(menu).toHaveAttribute('aria-expanded', 'false');
    expect(menu).toHaveFocus();
  });

  it('closes after a navigation link is followed', async () => {
    mockApi({ 'POST /api/auth/login': loginAs(employee) });
    const user = await signIn();
    const nav = await settledNav();
    const menu = screen.getByRole('button', { name: 'Menu' });
    await user.click(menu);
    await user.click(within(nav).getByRole('link', { name: 'Overtime' }));
    await waitFor(() => expect(menu).toHaveAttribute('aria-expanded', 'false'));
  });
});

describe('role-appropriate navigation', () => {
  it('shows the Admin the employee list with contacts and an Add employee action', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/employees': () => ({
        status: 200,
        body: { items: [{ id: 'e2', employeeNo: 'EMP-0002', fullName: 'Synthetic Employee', loginEmail: 'employee@example.invalid',
          role: 'EMPLOYEE', joinDate: '2025-02-03', lastWorkingDay: null, payrollSupport: 'SUPPORTED' }],
          page: 0, size: 20, totalElements: 1, totalPages: 1 },
      }),
    });
    await signIn();
    const nav = await screen.findByRole('navigation', { name: 'Main' });
    expect(within(nav).getByRole('link', { name: 'Employees' })).toBeInTheDocument();
    expect(within(nav).getByRole('link', { name: 'Add employee' })).toBeInTheDocument();
    expect(await screen.findByText('employee@example.invalid')).toBeInTheDocument();
    expect(screen.getByRole('columnheader', { name: 'Login email' })).toBeInTheDocument();
  });

  it('shows the Payroll Officer a masked, read-only view with no contacts and no edit controls', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(officer),
      'GET /api/employees': () => ({
        status: 200,
        body: { items: [{ id: 'e2', employeeNo: 'EMP-0002', fullName: 'Synthetic Employee', role: 'EMPLOYEE',
          joinDate: '2025-02-03', lastWorkingDay: null, payrollSupport: 'SUPPORTED' }],
          page: 0, size: 20, totalElements: 1, totalPages: 1 },
      }),
      'GET /api/employees/e2': () => ({
        status: 200,
        body: { projection: 'OFFICER', id: 'e2', employeeNo: 'EMP-0002', fullName: 'Synthetic Employee',
          maskedIdentityNumber: '********0002', role: 'EMPLOYEE', joinDate: '2025-02-03', lastWorkingDay: null,
          declarations: decl, payrollSupport: support,
          salaryHistory: [{ id: 's1', effectiveFrom: '2025-02-01', monthlyBasicSalary: 3800, reason: 'Initial salary' }] },
      }),
    });
    const user = await signIn();
    const nav = await screen.findByRole('navigation', { name: 'Main' });
    expect(within(nav).queryByRole('link', { name: 'Add employee' })).not.toBeInTheDocument();
    expect(within(nav).queryByRole('link', { name: 'My profile' })).not.toBeInTheDocument();      // the profile is reached from the account menu, not a second tab
    expect(screen.queryByRole('columnheader', { name: 'Login email' })).not.toBeInTheDocument();
    expect(screen.queryByRole('link', { name: 'Add employee' })).not.toBeInTheDocument();

    await user.click(await screen.findByRole('link', { name: 'Synthetic Employee' }));
    expect(await screen.findByText('********0002')).toBeInTheDocument();
    expect(screen.getByText(/Payroll view: masked identity number/)).toBeInTheDocument();
    expect(screen.queryByRole('link', { name: 'Edit employee' })).not.toBeInTheDocument();
    expect(screen.queryByText('Add a salary change')).not.toBeInTheDocument();
    expect(screen.queryByText(/Login email/)).not.toBeInTheDocument();
    expect(screen.queryByText(/Phone/)).not.toBeInTheDocument();
    expect(screen.queryByText(/Date of birth/)).not.toBeInTheDocument();
  });

  it('shows an Employee only their own profile and blocks admin screens', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(employee),
      'GET /api/me/profile': () => ({
        status: 200,
        body: { projection: 'SELF', id: 'e2', employeeNo: 'EMP-0002', fullName: 'Synthetic Employee',
          maskedIdentityNumber: '********0002', dateOfBirth: '1995-05-15', loginEmail: 'employee@example.invalid',
          phone: null, role: 'EMPLOYEE', joinDate: '2025-02-03', lastWorkingDay: null, declarations: decl },
      }),
    });
    await signIn();
    const nav = await screen.findByRole('navigation', { name: 'Main' });
    expect(within(nav).getAllByRole('link').map((l) => l.textContent)).toEqual(['My leave', 'Substitute days', 'Overtime', 'Payslips', 'Calculator']); // Step 14 added Substitute days, Step 15 Payslips, then the Calculator; the profile is in the account menu
    expect(await screen.findByRole('heading', { name: 'My profile' })).toBeInTheDocument();
    expect(await screen.findByText('********0002')).toBeInTheDocument();
    expect(screen.getByText(/profiles cannot be edited here/)).toBeInTheDocument();
  });

  it('refuses admin routes for an Employee without calling the employee API', async () => {
    const fetchMock = mockApi({ 'POST /api/auth/login': loginAs(employee) });
    // Sign in on the default route, then navigate by clicking nothing: render directly at an admin route.
    await signIn();
    await visit('/employees/new');
    expect(await screen.findByText('This page is not available for your role.')).toBeInTheDocument();
    const called = fetchMock.mock.calls.map((c) => String(c[0]));
    expect(called.some((u) => u.includes('/api/employees'))).toBe(false);
  });
});

describe('switching accounts after sign-out', () => {
  const marker = 'Marker Person Zed';
  const adminDetail = {
    projection: 'ADMIN', id: 'e7', employeeNo: 'EMP-0007', fullName: marker, identityNumber: '000000000007',
    dateOfBirth: '1990-01-01', citizenship: 'MALAYSIAN', loginEmail: 'marker@example.invalid', phone: null,
    role: 'EMPLOYEE', joinDate: '2025-03-03', lastWorkingDay: null, declarations: decl, payrollSupport: support,
    salaryHistory: [{ id: 's1', effectiveFrom: '2025-03-01', monthlyBasicSalary: 3800, reason: 'Initial salary' }],
    version: 1, createdAt: '2025-03-01T00:00:00Z', updatedAt: '2025-03-01T00:00:00Z',
  };
  const loginByEmail: Handler = (init) => {
    const email: string = JSON.parse(String(init?.body)).email;
    const user = email.startsWith('admin') ? admin : email.startsWith('officer') ? officer : employee;
    return { status: 200, body: { accessToken: 'token-for-test', tokenType: 'Bearer', expiresInSeconds: 900, user } };
  };
  const routes = {
    'POST /api/auth/login': loginByEmail,
    'GET /api/employees': () => ({
      status: 200,
      body: { items: [{ id: 'e2', employeeNo: 'EMP-0002', fullName: 'Listed Person', loginEmail: 'listed@example.invalid',
        role: 'EMPLOYEE', joinDate: '2025-02-03', lastWorkingDay: null, payrollSupport: 'SUPPORTED' }],
        page: 0, size: 20, totalElements: 1, totalPages: 1 },
    }),
    'GET /api/employees/e7': () => ({ status: 200, body: adminDetail }),
    'GET /api/employees/e7/audit': () => ({ status: 200, body: [] }),
    'GET /api/me/profile': () => ({
      status: 200,
      body: { projection: 'SELF', id: 'e2', employeeNo: 'EMP-0002', fullName: 'Own Profile Person',
        maskedIdentityNumber: '********0002', dateOfBirth: '1995-05-15', loginEmail: 'own@example.invalid', phone: null,
        role: 'EMPLOYEE', joinDate: '2025-02-03', lastWorkingDay: null, declarations: decl },
    }),
  };

  it.each([
    ['Payroll Officer', 'officer@example.invalid', '/employees', 'Employees'],
    ['Employee', 'employee.a@example.invalid', '/profile', 'My profile'],
  ])('sends a %s who signs in after an Admin on an employee page to their own home page', async (_label, email, path, heading) => {
    mockApi(routes);
    const user = renderApp();
    await submitLogin(user, 'admin@example.invalid');
    await visit('/employees/e7');
    expect(await screen.findByRole('heading', { name: marker })).toBeInTheDocument();

    await user.click(await screen.findByRole('button', { name: /account menu/ }));
    // Record every DOM state from sign-out until the next user's home page is showing.
    const snapshots: string[] = [];
    const observer = new MutationObserver(() => snapshots.push(document.body.textContent ?? ''));
    observer.observe(document.body, { subtree: true, childList: true, characterData: true });
    try {
      await user.click(screen.getByRole('button', { name: 'Sign out' }));
      expect(await screen.findByRole('heading', { name: 'Sign in' })).toBeInTheDocument();
      expect(currentPath).toBe('/login');
      expect(screen.queryByText(marker)).not.toBeInTheDocument();

      await submitLogin(user, email);
      expect(await screen.findByRole('heading', { name: heading })).toBeInTheDocument();
      expect(currentPath).toBe(path);
      expect(screen.queryByText(marker)).not.toBeInTheDocument();
      expect(screen.queryByText('Edit employee')).not.toBeInTheDocument();
    } finally {
      observer.disconnect();
    }
    expect(snapshots.length).toBeGreaterThan(0);
    snapshots.forEach((text) => expect(text).not.toContain(marker));
  });

  it('also starts the Admin at the Admin home after another user signed out on a different page', async () => {
    mockApi(routes);
    const user = renderApp();
    await submitLogin(user, 'employee.a@example.invalid');
    expect(await screen.findByRole('heading', { name: 'My profile' })).toBeInTheDocument();
    await user.click(await screen.findByRole('button', { name: /account menu/ }));
    await user.click(screen.getByRole('button', { name: 'Sign out' }));
    await screen.findByRole('heading', { name: 'Sign in' });
    await submitLogin(user, 'admin@example.invalid');
    expect(await screen.findByRole('heading', { name: 'Employees' })).toBeInTheDocument();
    expect(currentPath).toBe('/employees');
    expect(screen.queryByText('Own Profile Person')).not.toBeInTheDocument();
  });
});

describe('sign-in', () => {
  it('shows a generic error when sign-in fails', async () => {
    mockApi({ 'POST /api/auth/login': () => ({ status: 401, body: { title: 'Unauthorized', detail: 'Invalid email or password.' } }) });
    await signIn();
    expect(await screen.findByRole('alert')).toHaveTextContent('Invalid email or password.');
    expect(screen.queryByRole('navigation', { name: 'Main' })).not.toBeInTheDocument();
  });

  it('asks for both fields before calling the server', async () => {
    const fetchMock = mockApi({});
    render(<MemoryRouter initialEntries={['/login']}><AuthProvider><App /></AuthProvider></MemoryRouter>);
    const user = userEvent.setup();
    await user.click(await screen.findByRole('button', { name: 'Sign in' }));
    expect(screen.getByRole('alert')).toHaveTextContent('Enter your email and password.');
    expect(fetchMock.mock.calls.map((c) => String(c[0]))).toEqual(['/api/auth/mode']);   // only the mode lookup, nothing sent to sign in
  });
});

describe('list states', () => {
  it('shows loading, then the empty state', async () => {
    let release: ((v: { status: number; body: unknown }) => void) | undefined;
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/employees': () => new Promise((resolve) => { release = resolve; }),
    });
    await signIn();
    expect(await screen.findByRole('status')).toHaveTextContent('Loading employees…');
    // The loading text is on screen from the first render, before the effect that sends the request has necessarily
    // run. Answer only once the request is waiting, or the answer goes nowhere and the page loads for ever.
    await waitFor(() => expect(release).toBeDefined());
    expect(screen.getByRole('status')).toHaveTextContent('Loading employees…');
    release!({ status: 200, body: { items: [], page: 0, size: 20, totalElements: 0, totalPages: 0 } });
    expect(await screen.findByText('There are no employees yet.')).toBeInTheDocument();
  });

  it('shows an error with a retry that reloads', async () => {
    let calls = 0;
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/employees': () => {
        calls += 1;
        return calls === 1
          ? { status: 500, body: { title: 'Unexpected error', detail: 'Something went wrong.' } }
          : { status: 200, body: { items: [], page: 0, size: 20, totalElements: 0, totalPages: 0 } };
      },
    });
    const user = await signIn();
    expect(await screen.findByRole('alert')).toHaveTextContent('Something went wrong.');
    await user.click(screen.getByRole('button', { name: 'Try again' }));
    expect(await screen.findByText('There are no employees yet.')).toBeInTheDocument();
  });
});

describe('join-date correction', () => {
  const adminView = {
    projection: 'ADMIN', id: 'e2', employeeNo: 'EMP-0002', fullName: 'Synthetic Employee', identityNumber: '000000000002',
    dateOfBirth: '1995-05-15', citizenship: 'MALAYSIAN', loginEmail: 'employee@example.invalid', phone: null,
    role: 'EMPLOYEE', joinDate: '2025-03-03', lastWorkingDay: null, declarations: decl, payrollSupport: support,
    salaryHistory: [{ id: 's1', effectiveFrom: '2025-03-01', monthlyBasicSalary: 3800, reason: 'Initial salary' }],
    version: 4, createdAt: '2025-03-01T00:00:00Z', updatedAt: '2025-03-01T00:00:00Z',
  };

  it('asks for the starting salary only when the join date moves before the first salary month', async () => {
    let sent: Record<string, unknown> | null = null;
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/employees/e2': () => ({ status: 200, body: adminView }),
      'PUT /api/employees/e2': (init) => {
        sent = JSON.parse(String(init?.body));
        return { status: 200, body: { ...adminView, version: 5 } };
      },
      'GET /api/employees/e2/audit': () => ({ status: 200, body: [] }),
    });
    const user = await signIn();
    await visit('/employees/e2/edit');
    const joinDate = await screen.findByLabelText('Join date');

    // Same month: no extra field.
    fireEvent.change(joinDate, { target: { value: '2025-03-01' } });
    expect(screen.queryByLabelText(/Salary from the new join month/)).not.toBeInTheDocument();

    // Earlier month: the field appears and is required before anything is sent.
    fireEvent.change(joinDate, { target: { value: '2025-01-15' } });
    expect(await screen.findByLabelText(/Salary from the new join month/)).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Save changes' }));
    expect(await screen.findByText('Enter the salary that applies from the new join month.')).toBeInTheDocument();
    expect(sent).toBeNull();

    await user.type(screen.getByLabelText(/Salary from the new join month/), '3600.00');
    await user.click(screen.getByRole('button', { name: 'Save changes' }));
    await waitFor(() => expect(sent).not.toBeNull());
    expect(sent).toMatchObject({ joinDate: '2025-01-15', joinMonthSalary: '3600.00', version: 4 });
  });

  it('does not send a salary when the join date does not move into an earlier month', async () => {
    let sent: Record<string, unknown> | null = null;
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/employees/e2': () => ({ status: 200, body: adminView }),
      'PUT /api/employees/e2': (init) => {
        sent = JSON.parse(String(init?.body));
        return { status: 200, body: { ...adminView, version: 5 } };
      },
      'GET /api/employees/e2/audit': () => ({ status: 200, body: [] }),
    });
    const user = await signIn();
    await visit('/employees/e2/edit');
    fireEvent.change(await screen.findByLabelText('Join date'), { target: { value: '2025-05-12' } });
    await user.click(screen.getByRole('button', { name: 'Save changes' }));
    await waitFor(() => expect(sent).not.toBeNull());
    expect(sent).toMatchObject({ joinDate: '2025-05-12', joinMonthSalary: null });
  });
});

describe('employee form', () => {
  const listBody = { status: 200, body: { items: [], page: 0, size: 20, totalElements: 0, totalPages: 0 } };

  it('validates required fields in the browser before calling the server', async () => {
    const fetchMock = mockApi({ 'POST /api/auth/login': loginAs(admin), 'GET /api/employees': () => listBody });
    const user = await signIn();
    await visit('/employees/new');
    await user.click(await screen.findByRole('button', { name: 'Create employee' }));
    expect(await screen.findByText('Enter the full name.')).toBeInTheDocument();
    expect(screen.getByText('Must be 12 digits (hyphens allowed).')).toBeInTheDocument();
    expect(screen.getByText('Enter a valid email address.')).toBeInTheDocument();
    expect(screen.getByText('Enter a salary greater than zero.')).toBeInTheDocument();
    expect(fetchMock.mock.calls.some((c) => (c[1]?.method ?? 'GET') === 'POST' && String(c[0]).endsWith('/api/employees'))).toBe(false);
  });

  async function fillValid(user: ReturnType<typeof userEvent.setup>) {
    await user.type(await screen.findByLabelText('Full name'), 'New Synthetic Person');
    await user.type(screen.getByLabelText('Identity number'), '000000-00-9999');
    await user.type(screen.getByLabelText('Date of birth'), '1994-06-15');
    await user.type(screen.getByLabelText('Login email'), 'new.person@example.invalid');
    await user.type(screen.getByLabelText('Join date'), '2026-04-01');
    await user.type(screen.getByLabelText(/Monthly basic salary/), '3500.00');
  }

  it('shows server field errors next to the fields', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'POST /api/employees': () => ({
        status: 409,
        body: { title: 'Conflict', detail: 'A Payroll Officer already exists.', errors: { role: 'Only one Payroll Officer is allowed.' } },
      }),
    });
    const user = await signIn();
    await visit('/employees/new');
    await fillValid(user);
    await user.selectOptions(screen.getByLabelText('Role'), 'PAYROLL_OFFICER');
    await user.click(screen.getByRole('button', { name: 'Create employee' }));
    expect(await screen.findByText('Only one Payroll Officer is allowed.')).toBeInTheDocument();
    expect(screen.getByText('A Payroll Officer already exists.')).toBeInTheDocument();
  });

  it('shows the one-time password once and gates continuing on acknowledgement', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'POST /api/employees': () => ({
        status: 201,
        body: { initialPassword: 'GeneratedOnceOnly1234', employee: { id: 'e9', employeeNo: 'EMP-0009',
          fullName: 'New Synthetic Person', loginEmail: 'new.person@example.invalid' } },
      }),
    });
    const user = await signIn();
    await visit('/employees/new');
    await fillValid(user);
    await user.click(screen.getByRole('button', { name: 'Create employee' }));
    expect(await screen.findByTestId('initial-password')).toHaveTextContent('GeneratedOnceOnly1234');
    expect(screen.getByText(/not stored or emailed/)).toBeInTheDocument();
    const next = screen.getByRole('button', { name: 'Continue to employee' });
    expect(next).toBeDisabled();
    await user.click(screen.getByLabelText(/I have recorded the password/));
    await waitFor(() => expect(next).toBeEnabled());
  });

  it('hosted mode (no password issued): explains there is none and does not gate continuing', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'POST /api/employees': () => ({
        status: 201,
        body: { initialPassword: null, employee: { id: 'e9', employeeNo: 'EMP-0009',
          fullName: 'New Synthetic Person', loginEmail: 'new.person@example.invalid' } },
      }),
    });
    const user = await signIn();
    await visit('/employees/new');
    await fillValid(user);
    await user.click(screen.getByRole('button', { name: 'Create employee' }));
    expect(await screen.findByText(/has no password/)).toBeInTheDocument();
    expect(screen.queryByTestId('initial-password')).not.toBeInTheDocument();
    expect(screen.queryByText(/I have recorded the password/)).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Continue to employee' })).toBeEnabled();
  });
});

describe('demo business-date banner', () => {
  it('is shown on every page while a demonstration offset is active', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(employee),
      'GET /api/system/info': () => ({
        status: 200,
        body: { timeZone: 'Asia/Kuala_Lumpur', demoTimeActive: true, businessNow: '2026-01-15T02:00:00Z', businessDate: '2026-01-15' },
      }),
    });
    await signIn();
    expect(await screen.findByText(/Demo business date: 2026-01-15/)).toBeInTheDocument();
  });

  it('shows nothing for a hosted rehearsal clock, and never the local demo date, in the shared layout', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(employee),
      'GET /api/system/info': () => ({
        status: 200,
        body: { timeZone: 'Asia/Kuala_Lumpur', demoTimeActive: false, rehearsalActive: true, businessNow: '2026-01-30T11:00:00Z', businessDate: '2026-01-30', realNow: '2026-12-31T09:00:00Z', rehearsalExpiresAt: '2026-12-31T21:00:00Z' },
      }),
    });
    await signIn();
    await screen.findByRole('navigation', { name: 'Main' });
    expect(screen.queryByText(/Demo payroll date|Rehearsal|rehearsal|Demo business date/)).not.toBeInTheDocument();
    expect(document.querySelector('header details')).toBeNull();
  });

  it('is absent in real time, and a failed lookup never breaks the shell', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(employee),
      'GET /api/system/info': () => ({ status: 200, body: { timeZone: 'Asia/Kuala_Lumpur', demoTimeActive: false } }),
    });
    await signIn();
    await screen.findByRole('navigation', { name: 'Main' });
    expect(screen.queryByText(/Demo business date/)).not.toBeInTheDocument();
  });

  it('ignores a server error from the lookup', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(employee),
      'GET /api/system/info': () => ({ status: 500, body: { title: 'Unexpected error' } }),
    });
    await signIn();
    await screen.findByRole('navigation', { name: 'Main' });
    expect(screen.queryByText(/Demo business date/)).not.toBeInTheDocument();
  });
});
