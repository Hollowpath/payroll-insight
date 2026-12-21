import { act, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { useLoad } from './components';
import { setAccessToken } from './http';
import { admin, count, loginAs, mockApi, only, signIn, start, type Handler } from './test-harness';

const decl = { taxResidency: 'RESIDENT', maritalStatus: 'SINGLE', dependants: 'NONE' };
const employeeView = {
  projection: 'ADMIN', id: 'e2', employeeNo: 'EMP-0002', fullName: 'Synthetic Employee', identityNumber: '000000000002',
  dateOfBirth: '1995-05-15', citizenship: 'MALAYSIAN', loginEmail: 'employee@example.invalid', phone: null,
  role: 'EMPLOYEE', joinDate: '2025-03-03', lastWorkingDay: null, declarations: decl, payrollSupport: { status: 'SUPPORTED', reasons: [] },
  salaryHistory: [{ id: 's1', effectiveFrom: '2025-03-01', monthlyBasicSalary: 3800, reason: 'Initial salary' }],
  version: 4, createdAt: '2025-03-01T00:00:00Z', updatedAt: '2025-03-01T00:00:00Z',
};
const none = { employeeId: 'e2', status: 'NOT_DECLARED', current: null, history: [] };
const acts = { employeeId: 'e2', acts: [{ act: 'ACT_4', status: 'NOT_DECLARED', current: null, history: [] }] };
const entry = (id: string, action: string) => ({ id, occurredAt: '2026-12-01T01:00:00Z', actor: 'Synthetic Admin', action, summary: {} });

/** An audit endpoint that grows by one entry per mutation, so a refetch is visible as a new row. */
function arrange(extra: Record<string, Handler> = {}) {
  const log = [entry('a0', 'EMPLOYEE_CREATED')];
  const calls = mockApi({
    'POST /api/auth/login': loginAs(admin),
    'GET /api/employees/e2': () => ({ status: 200, body: employeeView }),
    'GET /api/employees/e2/audit': () => ({ status: 200, body: [...log].reverse() }),
    'GET /api/employees/e2/classification': () => ({ status: 200, body: { employeeId: 'e2', status: 'NOT_DECLARED', classification: null, effectiveFrom: null, history: [] } }),
    'GET /api/employees/e2/jurisdiction': () => ({ status: 200, body: none }),
    'GET /api/employees/e2/tax-declaration': () => ({ status: 200, body: none }),
    'GET /api/employees/e2/contribution-history': () => ({ status: 200, body: acts }),
    'POST /api/employees/e2/jurisdiction': () => { log.push(entry('a1', 'EMPLOYEE_JURISDICTION_DECLARED')); return { status: 201, body: none }; },
    'POST /api/employees/e2/classification': () => { log.push(entry('a2', 'EMPLOYEE_CLASSIFICATION_DECLARED')); return { status: 201, body: { employeeId: 'e2', status: 'DECLARED', classification: 'STANDARD_NON_MANUAL', effectiveFrom: '2026-01-01', history: [] } }; },
    'POST /api/employees/e2/salary-versions': () => { log.push(entry('a3', 'SALARY_VERSION_ADDED')); return { status: 200, body: { ...employeeView, version: 5 } }; },
    ...extra,
  });
  return calls;
}

const auditSection = async () => within((await screen.findByRole('heading', { name: 'Audit history' })).closest('section')!);

afterEach(() => {
  vi.unstubAllGlobals();
  setAccessToken(null);
});

describe('employee audit history refresh', () => {
  it('refreshes after a work-jurisdiction declaration, keeping the earlier rows on screen meanwhile', async () => {
    const calls = arrange();
    const user = start('/employees/e2');
    await signIn(user);
    const audit = await auditSection();
    expect(await audit.findByText('EMPLOYEE_CREATED')).toBeInTheDocument();
    const before = count(calls, 'GET /api/employees/e2/audit');

    await user.selectOptions(await screen.findByLabelText('Work jurisdiction', { selector: '#jur-value' }), 'SELANGOR');
    await user.type(screen.getByLabelText('Effective from', { selector: '#jur-from' }), '2026-01-01');
    await user.type(screen.getByLabelText('Reason', { selector: '#jur-reason' }), 'Moved');
    await user.click(screen.getByRole('button', { name: 'Declare work jurisdiction' }));

    expect(await audit.findByText('EMPLOYEE_JURISDICTION_DECLARED')).toBeInTheDocument();
    expect(count(calls, 'GET /api/employees/e2/audit')).toBe(before + 1);
    expect(audit.getByText('EMPLOYEE_CREATED')).toBeInTheDocument();     // the older entry is still there, never replaced by a "Loading" state
  });

  it('keeps the existing audit rows visible, with no loading state, while the refresh request is still pending', async () => {
    let hold = false;
    let release: () => void = () => {};
    const log = [entry('a0', 'EMPLOYEE_CREATED')];
    const calls = arrange({
      'GET /api/employees/e2/audit': async () => {
        if (hold) await new Promise<void>((r) => { release = r; });
        return { status: 200, body: [...log].reverse() };
      },
      'POST /api/employees/e2/classification': () => { log.push(entry('a2', 'EMPLOYEE_CLASSIFICATION_DECLARED')); return { status: 201, body: { employeeId: 'e2', status: 'NOT_DECLARED', classification: null, effectiveFrom: null, history: [] } }; },
    });
    const user = start('/employees/e2');
    await signIn(user);
    const audit = await auditSection();
    await audit.findByText('EMPLOYEE_CREATED');
    const before = count(calls, 'GET /api/employees/e2/audit');
    hold = true;
    await user.type(await screen.findByLabelText('Effective from', { selector: '#cls-from' }), '2026-01-01');
    await user.type(screen.getByLabelText('Reason', { selector: '#cls-reason' }), 'Initial');
    await user.click(screen.getByRole('button', { name: 'Declare classification' }));
    await waitFor(() => expect(count(calls, 'GET /api/employees/e2/audit')).toBe(before + 1));
    // The new request is in flight and unanswered: the earlier entry is still on screen and nothing says "Loading".
    expect(audit.getByText('EMPLOYEE_CREATED')).toBeInTheDocument();
    expect(audit.queryByText(/Loading audit history/)).not.toBeInTheDocument();
    act(() => release());
    expect(await audit.findByText('EMPLOYEE_CLASSIFICATION_DECLARED')).toBeInTheDocument();
    expect(audit.getByText('EMPLOYEE_CREATED')).toBeInTheDocument();
  });

  it('refreshes after a classification declaration', async () => {
    const calls = arrange();
    const user = start('/employees/e2');
    await signIn(user);
    const audit = await auditSection();
    await audit.findByText('EMPLOYEE_CREATED');
    const before = count(calls, 'GET /api/employees/e2/audit');
    await user.type(await screen.findByLabelText('Effective from', { selector: '#cls-from' }), '2026-01-01');
    await user.type(screen.getByLabelText('Reason', { selector: '#cls-reason' }), 'Initial');
    await user.click(screen.getByRole('button', { name: 'Declare classification' }));
    expect(await audit.findByText('EMPLOYEE_CLASSIFICATION_DECLARED')).toBeInTheDocument();
    expect(count(calls, 'GET /api/employees/e2/audit')).toBe(before + 1);
  });

  it('still refreshes after a salary change (an existing mutation)', async () => {
    const calls = arrange();
    const user = start('/employees/e2');
    await signIn(user);
    const audit = await auditSection();
    await audit.findByText('EMPLOYEE_CREATED');
    const before = count(calls, 'GET /api/employees/e2/audit');
    await user.type(await screen.findByLabelText('Effective month'), '2026-06');
    await user.type(screen.getByLabelText('Monthly basic salary (MYR)'), '4200');
    await user.type(screen.getByLabelText('Reason', { selector: '#sal-reason' }), 'Review');
    await user.click(screen.getByRole('button', { name: 'Add salary' }));
    expect(await audit.findByText('SALARY_VERSION_ADDED')).toBeInTheDocument();
    expect(count(calls, 'GET /api/employees/e2/audit')).toBe(before + 1);
  });

  it('does not refetch when a declaration is refused', async () => {
    const calls = arrange({
      'POST /api/employees/e2/jurisdiction': () => ({ status: 409, body: { title: 'Conflict', detail: 'Refused.' } }),
    });
    const user = start('/employees/e2');
    await signIn(user);
    const audit = await auditSection();
    await audit.findByText('EMPLOYEE_CREATED');
    const before = count(calls, 'GET /api/employees/e2/audit');
    await user.selectOptions(await screen.findByLabelText('Work jurisdiction', { selector: '#jur-value' }), 'SELANGOR');
    await user.type(screen.getByLabelText('Effective from', { selector: '#jur-from' }), '2026-01-01');
    await user.type(screen.getByLabelText('Reason', { selector: '#jur-reason' }), 'Moved');
    await user.click(screen.getByRole('button', { name: 'Declare work jurisdiction' }));
    await waitFor(() => expect(only(calls, 'POST /api/employees/e2/jurisdiction')).toHaveLength(1));
    await screen.findByText('Refused.');
    expect(count(calls, 'GET /api/employees/e2/audit')).toBe(before);
  });
});

describe('useLoad refreshes', () => {
  function Probe({ loader, deps }: { loader: () => Promise<string>; deps: unknown[] }) {
    const { data, loading, refreshing, reload } = useLoad(loader, deps);
    return (
      <div>
        <p data-testid="state">{loading ? 'loading' : refreshing ? 'refreshing' : 'idle'}</p>
        <p data-testid="data">{data ?? 'none'}</p>
        <button onClick={reload}>reload</button>
      </div>
    );
  }

  it('keeps the data on screen while refreshing, and a slower older response never replaces a newer one', async () => {
    const resolvers: Array<(v: string) => void> = [];
    const loader = () => new Promise<string>((resolve) => { resolvers.push(resolve); });
    const user = userEvent.setup();
    render(<Probe loader={loader} deps={['x']} />);
    await act(async () => resolvers[0]('first'));
    expect(screen.getByTestId('data')).toHaveTextContent('first');

    await user.click(screen.getByText('reload'));            // refresh #1 (will be slow)
    await user.click(screen.getByText('reload'));            // refresh #2 (supersedes #1)
    expect(screen.getByTestId('state')).toHaveTextContent('refreshing');
    expect(screen.getByTestId('data')).toHaveTextContent('first');     // content never unmounted or blanked
    await act(async () => resolvers[2]('newer'));
    await act(async () => resolvers[1]('older-arrives-late'));
    expect(screen.getByTestId('data')).toHaveTextContent('newer');
    expect(screen.getByTestId('state')).toHaveTextContent('idle');
  });

  it('shows the loading state again for a retry after a failure (there is nothing stale to keep), and for new inputs', async () => {
    const fns: Array<{ ok: (v: string) => void; fail: () => void }> = [];
    const loader = () => new Promise<string>((ok, fail) => { fns.push({ ok, fail: () => fail(new Error('down')) }); });
    const user = userEvent.setup();
    const { rerender } = render(<Probe loader={loader} deps={['a']} />);
    await act(async () => fns[0].fail());
    expect(screen.getByTestId('state')).toHaveTextContent('idle');
    await user.click(screen.getByText('reload'));            // a retry: no blank page between the error and the data
    expect(screen.getByTestId('state')).toHaveTextContent('loading');
    await act(async () => fns[1].ok('a-data'));
    expect(screen.getByTestId('data')).toHaveTextContent('a-data');
    rerender(<Probe loader={loader} deps={['b']} />);        // other inputs: the old data is never shown as the new one's
    expect(screen.getByTestId('data')).toHaveTextContent('none');
    expect(screen.getByTestId('state')).toHaveTextContent('loading');
    await act(async () => fns[2].ok('b-data'));
    expect(screen.getByTestId('data')).toHaveTextContent('b-data');
  });
});
