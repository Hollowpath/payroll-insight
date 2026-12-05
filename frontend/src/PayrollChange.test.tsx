import { act, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { setAccessToken } from './api';
import { admin, employee, loginAs, mockApi, officer, open, signIn, start } from './test-harness';
import type { PayrollAmountChange, PayrollCompanyChange, PayrollEmployeeChange, PayrollRunSummary } from './types';

beforeEach(() => setAccessToken(null));
afterEach(() => vi.unstubAllGlobals());

const A = '3f2c1a9e-1111-4222-8333-444455556666';
const B = '3f2c1a9e-2222-4222-8333-444455556666';
const C = '3f2c1a9e-3333-4222-8333-444455556666';
const D = '3f2c1a9e-4444-4222-8333-444455556666';
const amt = (previous: string | null, selected: string | null, change: string | null): PayrollAmountChange => ({ previous, selected, change });

const emp = (over: Partial<PayrollEmployeeChange> & Pick<PayrollEmployeeChange, 'employeeId' | 'employeeNo' | 'fullName'>): PayrollEmployeeChange => ({
  presence: 'BOTH', outcome: 'COMPARED', comparisonStatus: 'INCLUDED', selectedStatus: 'INCLUDED', comparisonBlockedReason: null, selectedBlockedReason: null,
  gross: amt('4000.00', '4000.00', '0.00'), totalDeductions: amt('500.00', '500.00', '0.00'), netPay: amt('3500.00', '3500.00', '0.00'), changed: false, ...over,
});

const change = (over: Partial<PayrollCompanyChange> = {}): PayrollCompanyChange => ({
  selected: { wageMonth: '2026-02', status: 'DRAFT', revisionNo: 2, paid: false, hasSavedRevision: true },
  comparison: { wageMonth: '2026-01', status: 'PAID', revisionNo: 1, paid: true, hasSavedRevision: true },
  direction: 'Changes are the selected month minus the comparison month.',
  source: 'These figures come from the saved revision each run page displays, not from current employee data.',
  sample: 'Sample explanation — no AI model called.', comparable: true,
  warnings: ['2026-02 is DRAFT, not Paid: its figures may change.'], missing: [],
  explanation: 'Saved company net pay is RM 10600.00 in 2026-02 (revision 2) and RM 10500.00 in 2026-01 (revision 1): a change of +100.00. '
    + 'The saved results do not record why an amount changed, so no cause is given.',
  gross: amt('12000.00', '12100.00', '+100.00'), totalDeductions: amt('1500.00', '1500.00', '0.00'), netPay: amt('10500.00', '10600.00', '+100.00'),
  employees: [
    emp({ employeeId: A, employeeNo: 'EMP-0001', fullName: 'Synthetic Alpha', netPay: amt('3500.00', '3600.00', '+100.00'), gross: amt('4000.00', '4100.00', '+100.00'), changed: true }),
    emp({ employeeId: B, employeeNo: 'EMP-0002', fullName: 'Synthetic Bravo' }),
    emp({ employeeId: C, employeeNo: 'EMP-0003', fullName: 'Synthetic Charlie', presence: 'ADDED', outcome: 'ADDED', comparisonStatus: null,
      gross: amt(null, '4000.00', null), totalDeductions: amt(null, '500.00', null), netPay: amt(null, '3500.00', null), changed: true }),
    emp({ employeeId: D, employeeNo: 'EMP-0004', fullName: 'Synthetic Delta', outcome: 'BLOCKED', selectedStatus: 'BLOCKED', selectedBlockedReason: 'NO_JURISDICTION',
      gross: amt('4000.00', null, null), totalDeductions: amt('500.00', null, null), netPay: amt('3500.00', null, null), changed: true }),
  ], ...over,
});

const summary = (month: string, over: Partial<PayrollRunSummary> = {}): PayrollRunSummary => ({
  id: `run-${month}`, wageMonth: month, status: 'PAID', intendedPaymentDate: `${month}-27`, displayedRevisionNo: 1, includedEmployees: 3, blockedEmployees: 0,
  totals: { gross: 12000, totalDeductions: 1500, netPay: 10500, employerTotal: 0 }, submittedAt: null, approvedAt: null, paidAt: null, actualPaymentDate: null,
  registerOverdue: false, hasActiveRegisterRecord: false, blockedReason: null, csvAvailable: false, ...over,
});

const PATH = '/api/payroll/runs/2026-02/change-from/2026-01';
const routes = (who: typeof admin, body: PayrollCompanyChange | (() => unknown) = change()) => ({
  'POST /api/auth/login': loginAs(who),
  [`GET ${PATH}`]: () => (typeof body === 'function' ? (body() as never) : { status: 200, body }),
});
const changeCalls = (calls: { key: string }[]) => calls.filter((c) => c.key.includes('/change-from/')).map((c) => c.key);

describe('choosing the second month on the run page', () => {
  const runPage = (who: typeof admin) => ({
    'POST /api/auth/login': loginAs(who),
    'GET /api/payroll/runs/2026-02/readiness': () => ({ status: 200, body: { month: '2026-02', ready: false, runStatus: 'DRAFT', submissionOpensAt: null, windowClosesAt: null, registerDeadline: null, checks: [] } }),
    'GET /api/payroll/runs/2026-02': () => ({ status: 200, body: { run: summary('2026-02', { status: 'DRAFT', displayedRevisionNo: 2 }), employees: [] } }),
    'GET /api/payroll/runs/2026-02/revisions': () => ({ status: 404, body: { title: 'Not found', detail: 'none' } }),
    'GET /api/payroll/runs': () => ({ status: 200, body: { runs: [summary('2026-01'), summary('2026-02', { status: 'DRAFT', displayedRevisionNo: 2 }), summary('2026-03', { status: 'DRAFT', displayedRevisionNo: null })] } }),
  });

  it.each([['Admin', admin], ['Payroll Officer', officer]])('offers the %s only other months with a saved revision, chosen explicitly', async (_n, who) => {
    mockApi(runPage(who));
    const user = start('/payroll/2026-02');
    await signIn(user);
    const chooser = await screen.findByLabelText('Compare with');
    expect(screen.getByRole('button', { name: 'Show what changed' })).toBeDisabled();       // nothing is pre-selected
    const options = within(chooser).getAllByRole('option').map((o) => o.textContent);
    expect(options).toEqual(['Choose a month', '2026-01 (Paid, revision 1)']);              // not itself, not 2026-03 (no saved revision)
    await user.selectOptions(chooser, '2026-01');
    expect(screen.getByRole('link', { name: 'Show what changed' })).toHaveAttribute('href', '/payroll/2026-02/changes/2026-01');
  });
});

describe('the comparison page', () => {
  it('shows both months with status and revision, the draft warning, exact totals and changes, and the sample label (Admin)', async () => {
    const calls = mockApi(routes(admin));
    const user = start('/payroll');
    await signIn(user);
    await open('/payroll/2026-02/changes/2026-01');
    expect(await screen.findByRole('heading', { name: "What changed in this month's company payroll?" })).toBeInTheDocument();
    expect(screen.getByRole('note')).toHaveTextContent('Sample explanation — no AI model called.');
    const runs = screen.getByRole('table', { name: 'The two runs' });
    expect(within(within(runs).getByRole('row', { name: /Selected month/ })).getByText('2026-02')).toBeInTheDocument();
    expect(within(runs).getByRole('row', { name: /Selected month/ })).toHaveTextContent('Draft');
    expect(within(runs).getByRole('row', { name: /Selected month/ })).toHaveTextContent('2');
    expect(within(runs).getByRole('row', { name: /Comparison month/ })).toHaveTextContent('2026-01');
    expect(within(runs).getByRole('row', { name: /Comparison month/ })).toHaveTextContent('Paid');
    expect(screen.getByRole('alert')).toHaveTextContent('2026-02 is DRAFT, not Paid: its figures may change.');
    expect(screen.getByText('Changes are the selected month minus the comparison month.')).toBeInTheDocument();
    expect(screen.getByText(/come from the saved revision each run page displays/)).toBeInTheDocument();
    const totals = screen.getByRole('table', { name: /Company totals/ });
    expect(within(totals).getByRole('row', { name: /Net pay/ })).toHaveTextContent('RM 10500.00');
    expect(within(totals).getByRole('row', { name: /Net pay/ })).toHaveTextContent('RM 10600.00');
    expect(within(totals).getByRole('row', { name: /Net pay/ })).toHaveTextContent('+100.00');
    expect(within(totals).getByRole('row', { name: /Total deductions/ })).toHaveTextContent('0.00');
    expect(screen.getByText(/so no cause is given/)).toBeInTheDocument();
    expect(changeCalls(calls)).toEqual([`GET ${PATH}`]);
  });

  it('works for the Payroll Officer, and the Employee never reaches it or calls the endpoint', async () => {
    mockApi(routes(officer));
    const user = start('/payroll');
    await signIn(user);
    await open('/payroll/2026-02/changes/2026-01');
    expect(await screen.findByRole('table', { name: /Company totals/ })).toBeInTheDocument();
    vi.unstubAllGlobals();
    document.body.innerHTML = '';
    setAccessToken(null);
    const calls = mockApi(routes(employee));
    const u2 = start('/payroll/2026-02/changes/2026-01');
    await signIn(u2);
    expect(await screen.findByText('This page is not available for your role.')).toBeInTheDocument();
    expect(changeCalls(calls)).toEqual([]);
  });

  it('keeps offsetting changes visible, distinguishes added and blocked employees, and never turns an unavailable amount into a number', async () => {
    const flat = change({
      netPay: amt('10500.00', '10500.00', '0.00'), gross: amt('12000.00', '12000.00', '0.00'),
      employees: [
        emp({ employeeId: A, employeeNo: 'EMP-0001', fullName: 'Synthetic Alpha', netPay: amt('3500.00', '3600.00', '+100.00'), changed: true }),
        emp({ employeeId: B, employeeNo: 'EMP-0002', fullName: 'Synthetic Bravo', netPay: amt('3500.00', '3400.00', '-100.00'), changed: true }),
        ...change().employees.slice(2),
      ],
    });
    mockApi(routes(admin, flat));
    const user = start('/payroll');
    await signIn(user);
    await open('/payroll/2026-02/changes/2026-01');
    const totals = await screen.findByRole('table', { name: /Company totals/ });
    expect(within(totals).getByRole('row', { name: /Net pay/ })).toHaveTextContent('0.00');
    const table = screen.getByRole('table', { name: /Employees matched by employee ID/ });
    expect(within(table).getByRole('row', { name: /Synthetic Alpha/ })).toHaveTextContent('+100.00');
    expect(within(table).getByRole('row', { name: /Synthetic Bravo/ })).toHaveTextContent('-100.00');
    const added = within(table).getByRole('row', { name: /Synthetic Charlie/ });
    expect(added).toHaveTextContent('Added (only in the selected month)');
    expect(added).toHaveTextContent('RM 3500.00');
    expect(added).toHaveTextContent('Unavailable');                                         // no earlier amount and no change
    expect(within(added).queryByText('+3500.00')).not.toBeInTheDocument();
    const blocked = within(table).getByRole('row', { name: /Synthetic Delta/ });
    expect(blocked).toHaveTextContent('Blocked result');
    expect(blocked).toHaveTextContent('Blocked in 2026-02 (NO_JURISDICTION): no amount');
    expect(blocked).toHaveTextContent('RM 3500.00');
    expect(blocked.textContent).not.toContain('-3500.00');
    expect(blocked.textContent).not.toContain('RM 0.00');
  });

  it('shows gross pay, total deductions and net pay for each employee, so a gross and a deductions rise that cancel out is visible', async () => {
    const offset = change({
      employees: [emp({
        employeeId: A, employeeNo: 'EMP-0001', fullName: 'Synthetic Alpha', changed: true,
        gross: amt('4000.00', '4100.00', '+100.00'), totalDeductions: amt('500.00', '600.00', '+100.00'), netPay: amt('3500.00', '3500.00', '0.00'),
      }), ...change().employees.slice(2)],
    });
    mockApi(routes(admin, offset));
    const user = start('/payroll');
    await signIn(user);
    await open('/payroll/2026-02/changes/2026-01');
    const table = await screen.findByRole('table', { name: /Employees matched by employee ID/ });
    const alphaRow = within(table).getByRole('row', { name: /Synthetic Alpha/ });
    const row = within(alphaRow);
    const [, , comparisonCell, selectedCell, changeCell] = Array.from(alphaRow.querySelectorAll('th, td'));
    // Comparison, selected and change cells each carry three labelled lines, with the API's strings.
    expect(comparisonCell.textContent).toBe('Gross: RM 4000.00Deductions: RM 500.00Net pay: RM 3500.00');
    expect(selectedCell.textContent).toBe('Gross: RM 4100.00Deductions: RM 600.00Net pay: RM 3500.00');
    expect(changeCell.textContent).toBe('Gross: +100.00Deductions: +100.00Net pay: 0.00');
    expect(row.getByText('Gross: +100.00')).toBeInTheDocument();
    expect(row.getByText('Deductions: +100.00')).toBeInTheDocument();
    expect(row.getByText('Net pay: 0.00')).toBeInTheDocument();
    expect(row.getAllByText('Net pay: RM 3500.00')).toHaveLength(2);                          // flat on both sides
    expect(row.getByRole('link', { name: 'Breakdown for Synthetic Alpha in 2026-02' })).toBeInTheDocument();
    expect(row.getByRole('link', { name: 'Breakdown for Synthetic Alpha in 2026-01' })).toBeInTheDocument();
    // A blocked employee's unavailable figures stay Unavailable on their own lines, never a number.
    const blocked = Array.from(within(table).getByRole('row', { name: /Synthetic Delta/ }).querySelectorAll('th, td'));
    expect(blocked[2].textContent).toBe('Gross: RM 4000.00Deductions: RM 500.00Net pay: RM 3500.00');
    expect(blocked[3].textContent).toBe('Gross: UnavailableDeductions: UnavailableNet pay: Unavailable');
    expect(blocked[4].textContent).toBe('Gross: UnavailableDeductions: UnavailableNet pay: Unavailable');
  });

  it('links only to existing records: both run pages, and an employee breakdown only for months that employee is in', async () => {
    mockApi(routes(admin));
    const user = start('/payroll');
    await signIn(user);
    await open('/payroll/2026-02/changes/2026-01');
    const table = await screen.findByRole('table', { name: /Employees matched by employee ID/ });
    const href = (name: string) => screen.getByRole('link', { name }).getAttribute('href');
    expect(href('2026-02')).toBe('/payroll/2026-02');
    expect(href('2026-01')).toBe('/payroll/2026-01');
    const alpha = within(within(table).getByRole('row', { name: /Synthetic Alpha/ }));
    expect(alpha.getByRole('link', { name: 'Breakdown for Synthetic Alpha in 2026-02' })).toHaveAttribute('href', `/payroll/2026-02/employees/${A}`);
    expect(alpha.getByRole('link', { name: 'Breakdown for Synthetic Alpha in 2026-01' })).toHaveAttribute('href', `/payroll/2026-01/employees/${A}`);
    const charlie = within(within(table).getByRole('row', { name: /Synthetic Charlie/ }));
    expect(charlie.getByRole('link', { name: 'Breakdown for Synthetic Charlie in 2026-02' })).toBeInTheDocument();
    expect(charlie.queryByRole('link', { name: 'Breakdown for Synthetic Charlie in 2026-01' })).not.toBeInTheDocument();   // not in that run
  });

  it('explains a missing saved revision and shows no figures, estimate or employee rows', async () => {
    const missing = change({
      selected: { wageMonth: '2026-02', status: 'DRAFT', revisionNo: null, paid: false, hasSavedRevision: false },
      comparable: false, missing: ['2026-02 has a run (DRAFT) but no saved revision yet, so there are no saved figures for it. Nothing is estimated; compare again once it has been calculated.'],
      explanation: 'No comparison is shown because a saved revision is missing.', gross: null, totalDeductions: null, netPay: null, employees: [],
    });
    mockApi(routes(admin, missing));
    const user = start('/payroll');
    await signIn(user);
    await open('/payroll/2026-02/changes/2026-01');
    expect(await screen.findByText(/has a run \(DRAFT\) but no saved revision yet/)).toBeInTheDocument();
    expect(screen.getByText('No comparison is shown because a saved revision is missing.')).toBeInTheDocument();
    expect(screen.getByRole('row', { name: /Selected month/ })).toHaveTextContent('None saved');
    expect(screen.queryByRole('table', { name: /Company totals/ })).not.toBeInTheDocument();
    expect(screen.queryByRole('table', { name: /Employees matched/ })).not.toBeInTheDocument();
    expect(document.body.textContent).not.toContain('RM ');
  });

  it('shows the server message for a month with no run and makes no call for a malformed or identical pair', async () => {
    const calls = mockApi({
      ...routes(admin, () => ({ status: 404, body: { title: 'Not found', detail: 'There is no payroll run for 2026-01.' } })),
    });
    const user = start('/payroll');
    await signIn(user);
    await open('/payroll/2026-02/changes/2026-01');
    expect(await screen.findByText('There is no payroll run for 2026-01.')).toBeInTheDocument();
    expect(screen.queryByText(/Sample explanation/)).not.toBeInTheDocument();
    expect(document.body.textContent).not.toContain('RM ');
    for (const bad of ['2026-02/changes/2026-02', '2026-13/changes/2026-01', '2026-02/changes/not-a-month']) {
      await open(`/payroll/${bad}`);
      expect(await screen.findByText('Choose two different months in the form YYYY-MM.')).toBeInTheDocument();
    }
    expect(changeCalls(calls)).toHaveLength(1);
  });

  it('starts a different pair with fresh state: nothing from the previous pair while the new request is pending', async () => {
    let release: (r: { status: number; body: unknown }) => void = () => {};
    const pending = new Promise<{ status: number; body: unknown }>((resolve) => { release = resolve; });
    const calls = mockApi({ ...routes(admin), 'GET /api/payroll/runs/2026-03/change-from/2026-01': () => pending });
    const user = start('/payroll');
    await signIn(user);
    await open('/payroll/2026-02/changes/2026-01');
    expect(await screen.findByRole('table', { name: /Company totals/ })).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'Breakdown for Synthetic Alpha in 2026-02' })).toBeInTheDocument();

    await open('/payroll/2026-03/changes/2026-01');
    await waitFor(() => expect(calls.some((c) => c.key === 'GET /api/payroll/runs/2026-03/change-from/2026-01')).toBe(true));
    expect(screen.queryByRole('table', { name: /Company totals/ })).not.toBeInTheDocument();
    expect(screen.queryByRole('table', { name: /Employees matched/ })).not.toBeInTheDocument();
    expect(screen.queryByText(/Sample explanation/)).not.toBeInTheDocument();
    expect(screen.queryByRole('link', { name: /Breakdown for/ })).not.toBeInTheDocument();
    expect(document.body.textContent).not.toContain('RM ');
    expect(document.body.textContent).not.toContain('2026-02 is DRAFT');

    await act(async () => { release({ status: 404, body: { title: 'Not found', detail: 'There is no payroll run for 2026-03.' } }); });
    expect(await screen.findByText('There is no payroll run for 2026-03.')).toBeInTheDocument();
    expect(screen.queryByRole('link', { name: /Breakdown for/ })).not.toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'All payroll runs' })).toHaveAttribute('href', '/payroll');
  });
});
