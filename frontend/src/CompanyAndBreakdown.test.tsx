import { screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { setAccessToken } from './api';
import { admin, count, employee, loginAs, mockApi, officer, only, open, signIn, start } from './test-harness';
import type { ForfeiturePolicy, GlossaryStatus, PayrollEmployeeBreakdown, PayrollSettings } from './types';

beforeEach(() => setAccessToken(null));
afterEach(() => vi.unstubAllGlobals());

const EID = '3f2c1a9e-1111-4222-8333-444455556666';
const breakdown = (over: Partial<PayrollEmployeeBreakdown> = {}): PayrollEmployeeBreakdown => ({
  runId: 'run-1', wageMonth: '2026-01', runStatus: 'PAID', revisionNo: 2, employeeId: EID, employeeNo: 'EMP-0002',
  fullName: 'Snapshot Name', identitySuffix: '2222', currentIdentityNumber: '000000222222',
  result: { status: 'INCLUDED', pcb: { k2: '323.63', annualTax: '600.0042', pcb: '50.00' }, statutory: { epf: { ruleId: 'EPF_THIRD_SCHEDULE_PART_A_2025_10', amount: '440.00' } } },
  components: [
    { code: 'EPF', side: 'EMPLOYEE', amount: 440, facts: { row: 12, ruleId: 'EPF_RULE' } },
    { code: 'EPF', side: 'EMPLOYER', amount: 520, facts: {} },
  ], ...over,
});

describe('management employee breakdown route', () => {
  it('shows the snapshot identity and, separately, the current identity number in full to the Admin', async () => {
    mockApi({ 'POST /api/auth/login': loginAs(admin), [`GET /api/payroll/runs/2026-01/employees/${EID}`]: () => ({ status: 200, body: breakdown() }) });
    const user = start(`/payroll/2026-01/employees/${EID}`);
    await signIn(user);
    const snap = (await screen.findByRole('heading', { name: /As calculated \(revision 2\)/ })).closest('section')!;
    expect(within(snap).getByText('Snapshot Name')).toBeInTheDocument();
    expect(within(snap).getByText('********2222')).toBeInTheDocument();
    expect(within(snap).getByText(/do not change when the employee/)).toBeInTheDocument();
    const current = screen.getByRole('heading', { name: 'Current profile' }).closest('section')!;
    expect(within(current).getByText('000000222222')).toBeInTheDocument();
    expect(within(current).getByText(/Shown in full to the Admin/)).toBeInTheDocument();
    expect(within(current).getByText(/not from the calculation/)).toBeInTheDocument();
  });

  it('shows the Officer only the masked current identity number, with the rule identifiers and intermediates available', async () => {
    mockApi({ 'POST /api/auth/login': loginAs(officer), [`GET /api/payroll/runs/2026-01/employees/${EID}`]: () => ({ status: 200, body: breakdown({ currentIdentityNumber: '********9999' }) }) });
    const user = start(`/payroll/2026-01/employees/${EID}`);
    await signIn(user);
    const current = (await screen.findByRole('heading', { name: 'Current profile' })).closest('section')!;
    expect(within(current).getByText('********9999')).toBeInTheDocument();
    expect(within(current).getByText(/masked for the Payroll Officer/)).toBeInTheDocument();
    expect(document.body.textContent).not.toContain('000000222222');
    // Components and the stored calculation (with rule ids and PCB intermediates) are one click away.
    const comps = screen.getByRole('heading', { name: 'Components' }).closest('section')!;
    expect(within(comps).getAllByText('EPF')).toHaveLength(2);
    expect(within(comps).getByText('Employer')).toBeInTheDocument();
    await user.click(within(comps).getAllByText('Facts')[0]);
    expect(within(comps).getByText('EPF_RULE')).toBeInTheDocument();
    const stored = screen.getByRole('heading', { name: 'Stored calculation' }).closest('section')!;
    await user.click(within(stored).getByText('Show the stored calculation'));
    expect(within(stored).getByText('EPF_THIRD_SCHEDULE_PART_A_2025_10')).toBeInTheDocument();
    expect(within(stored).getByText('600.0042')).toBeInTheDocument();
  });

  it('shows the neutral message for an unknown employee or run, and does not call the server for a malformed id', async () => {
    const calls = mockApi({ 'POST /api/auth/login': loginAs(admin), [`GET /api/payroll/runs/2026-01/employees/${EID}`]: () => ({ status: 404, body: { title: 'Not found', detail: 'This employee is not in this run.' } }) });
    const user = start(`/payroll/2026-01/employees/${EID}`);
    await signIn(user);
    expect(await screen.findByText('This employee is not in this run.')).toBeInTheDocument();
    await open('/payroll/2026-01/employees/not-an-id');
    expect(await screen.findByText('This employee breakdown is not available.')).toBeInTheDocument();
    expect(calls.some((c) => c.key.includes('not-an-id'))).toBe(false);
  });

  it('keeps the route away from an Employee', async () => {
    const calls = mockApi({ 'POST /api/auth/login': loginAs(employee) });
    const user = start(`/payroll/2026-01/employees/${EID}`);
    await signIn(user);
    expect(await screen.findByText('This page is not available for your role.')).toBeInTheDocument();
    expect(calls.some((c) => c.key.includes('/api/payroll'))).toBe(false);
  });

  it('is reached from the run page through the employee name', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/payroll/runs/2026-01/readiness': () => ({ status: 200, body: { month: '2026-01', ready: true, runStatus: 'PAID', submissionOpensAt: null, windowClosesAt: null, registerDeadline: null, checks: [] } }),
      'GET /api/payroll/runs/2026-01': () => ({ status: 200, body: { run: { id: 'run-1', wageMonth: '2026-01', status: 'PAID', intendedPaymentDate: '2026-01-30', displayedRevisionNo: 2, includedEmployees: 1, blockedEmployees: 0, totals: null, submittedAt: null, approvedAt: null, paidAt: null, actualPaymentDate: '2026-01-30', registerOverdue: false, hasActiveRegisterRecord: true, blockedReason: null, csvAvailable: true }, employees: [{ employeeId: EID, employeeNo: 'EMP-0002', fullName: 'Snapshot Name', status: 'INCLUDED', blockedReasonCode: null, gross: 4000, totalDeductions: 517.65, netPay: 3482.35, employerTotal: 597.05 }] } }),
      'GET /api/payroll/runs/2026-01/revisions': () => ({ status: 404, body: { title: 'Not found', detail: 'none' } }),
      [`GET /api/payroll/runs/2026-01/employees/${EID}`]: () => ({ status: 200, body: breakdown() }),
    });
    const user = start('/payroll/2026-01');
    await signIn(user);
    await user.click(await screen.findByRole('link', { name: 'Breakdown for Snapshot Name' }));
    expect(await screen.findByRole('heading', { name: /As calculated/ })).toBeInTheDocument();
  });
});

const settings = (over: Partial<PayrollSettings> = {}): PayrollSettings => ({
  status: 'CONFIGURED', employerName: 'Example Sdn Bhd (synthetic)', workJurisdiction: 'SELANGOR', payrollYear: 2026, version: 3, updatedAt: '2026-01-01T00:00:00Z', ...over,
});
const policy = (over: Partial<ForfeiturePolicy> = {}): ForfeiturePolicy => ({ policyYear: 2026, status: 'DOES_NOT_APPLY', applies: false, declaredAt: '2026-01-01T00:00:00Z', ...over });
const glossary = (over: Partial<GlossaryStatus> = {}): GlossaryStatus => ({ released: false, verified: false, versionId: null, reviewedAt: null, ...over });
const company = (extra: Record<string, () => { status: number; body?: unknown }> = {}) => ({
  'POST /api/auth/login': loginAs(admin),
  'GET /api/payroll/settings': () => ({ status: 200, body: settings() }),
  'GET /api/payroll/forfeiture-policy': () => ({ status: 200, body: policy() }),
  'GET /api/payroll/glossary-status': () => ({ status: 200, body: glossary() }),
  ...extra,
});

describe('company payroll route', () => {
  it('is Admin only: the Officer gets the neutral message and nothing is requested', async () => {
    const calls = mockApi({ 'POST /api/auth/login': loginAs(officer) });
    const user = start('/company/payroll');
    await signIn(user);
    expect(await screen.findByText('This page is not available for your role.')).toBeInTheDocument();
    expect(calls.some((c) => c.key.includes('/api/payroll'))).toBe(false);
  });

  it('shows the settings, the declared policy and that no glossary has been released', async () => {
    mockApi(company());
    const user = start('/company/payroll');
    await signIn(user);
    expect(await screen.findByLabelText('Employer name')).toHaveValue('Example Sdn Bhd (synthetic)');
    expect((screen.getByLabelText('Work jurisdiction') as HTMLSelectElement).value).toBe('SELANGOR');
    expect(await screen.findByText('Does not apply')).toBeInTheDocument();
    expect(await screen.findByText(/No reviewed glossary has been released/)).toBeInTheDocument();
    expect(screen.getByText(/cannot be created or changed from this screen/)).toBeInTheDocument();
  });

  it('shows a released and verified glossary, and one that does not verify', async () => {
    mockApi(company({ 'GET /api/payroll/glossary-status': () => ({ status: 200, body: glossary({ released: true, verified: true, versionId: 'PSG-1' }) }) }));
    let user = start('/company/payroll');
    await signIn(user);
    expect(await screen.findByText(/Release PSG-1 is in force and verified: the glossary prerequisite is satisfied/)).toBeInTheDocument();
    expect(screen.getByText(/does not by itself mean payslip PDFs are being generated/)).toBeInTheDocument();
    expect(screen.getByText(/document worker to be running/)).toBeInTheDocument();
    expect(screen.getByText(/bundled Noto Sans fonts lack/)).toBeInTheDocument();
    expect(screen.queryByText(/approved Unicode fonts/)).not.toBeInTheDocument();
    expect(screen.queryByText(/PDFs can be generated/)).not.toBeInTheDocument();
    vi.unstubAllGlobals();
    document.body.innerHTML = '';
    setAccessToken(null);
    mockApi(company({ 'GET /api/payroll/glossary-status': () => ({ status: 200, body: glossary({ released: true, verified: false, versionId: 'PSG-2' }) }) }));
    user = start('/company/payroll');
    await signIn(user);
    expect(await screen.findByText(/Release PSG-2 does not verify/)).toBeInTheDocument();
  });

  it('saves the settings with the current version, validating first, and shows a server refusal', async () => {
    let refuse = true;
    const calls = mockApi(company({ 'PUT /api/payroll/settings': () => (refuse
      ? { status: 409, body: { title: 'Conflict', detail: 'The settings were changed by someone else. Reload and try again.' } }
      : { status: 200, body: settings({ employerName: 'New Name (synthetic)', version: 4 }) }) }));
    const user = start('/company/payroll');
    await signIn(user);
    const name = await screen.findByLabelText('Employer name');
    await user.clear(name);
    await user.click(screen.getByRole('button', { name: 'Save settings' }));
    expect(await screen.findByText('Enter the employer name.')).toBeInTheDocument();
    expect(count(calls, 'PUT /api/payroll/settings')).toBe(0);
    await user.type(screen.getByLabelText('Employer name'), 'New Name (synthetic)');
    await user.click(screen.getByRole('button', { name: 'Save settings' }));
    expect(await screen.findByText('The settings were changed by someone else. Reload and try again.')).toBeInTheDocument();
    refuse = false;
    await user.clear(screen.getByLabelText('Employer name'));
    await user.type(screen.getByLabelText('Employer name'), 'New Name (synthetic)');
    await user.click(screen.getByRole('button', { name: 'Save settings' }));
    await waitFor(() => expect(count(calls, 'PUT /api/payroll/settings')).toBe(2));
    const bodies = only(calls, 'PUT /api/payroll/settings').map((c) => JSON.parse(c.body!));
    expect(bodies[1]).toEqual({ employerName: 'New Name (synthetic)', workJurisdiction: 'SELANGOR', version: 3 });
  });

  it('shows the not-configured state and creates the settings without a version', async () => {
    const calls = mockApi(company({
      'GET /api/payroll/settings': () => ({ status: 200, body: settings({ status: 'NOT_CONFIGURED', employerName: null, workJurisdiction: null, version: null, updatedAt: null }) }),
      'PUT /api/payroll/settings': () => ({ status: 200, body: settings() }),
    }));
    const user = start('/company/payroll');
    await signIn(user);
    expect(await screen.findByText(/Not configured yet/)).toBeInTheDocument();
    await user.type(screen.getByLabelText('Employer name'), 'Example Sdn Bhd (synthetic)');
    await user.selectOptions(screen.getByLabelText('Work jurisdiction'), 'SELANGOR');
    await user.click(screen.getByRole('button', { name: 'Save settings' }));
    await waitFor(() => expect(count(calls, 'PUT /api/payroll/settings')).toBe(1));
    expect(JSON.parse(only(calls, 'PUT /api/payroll/settings')[0].body!)).toEqual({ employerName: 'Example Sdn Bhd (synthetic)', workJurisdiction: 'SELANGOR', version: null });
  });

  it('declares the forfeiture policy once, only after a choice and a confirmation, and shows the refusal of a second declaration', async () => {
    let declared = false;
    const calls = mockApi(company({
      'GET /api/payroll/forfeiture-policy': () => ({ status: 200, body: declared ? policy() : policy({ status: 'NOT_DECLARED', applies: null, declaredAt: null }) }),
      'POST /api/payroll/forfeiture-policy': () => { declared = true; return { status: 201, body: policy() }; },
    }));
    const user = start('/company/payroll');
    await signIn(user);
    expect(await screen.findByText(/made once and cannot be changed afterwards/)).toBeInTheDocument();
    const button = screen.getByRole('button', { name: 'Declare policy' });
    expect(button).toBeDisabled();
    await user.click(screen.getByRole('radio', { name: /No, it does not apply/ }));
    expect(button).toBeDisabled();
    await user.click(screen.getByRole('checkbox', { name: /I confirm this declaration/ }));
    await user.click(button);
    expect(await screen.findByText('Does not apply')).toBeInTheDocument();
    expect(JSON.parse(only(calls, 'POST /api/payroll/forfeiture-policy')[0].body!)).toEqual({ applies: false });
    expect(screen.queryByRole('button', { name: 'Declare policy' })).not.toBeInTheDocument();
  });

  it('shows a policy that applies as outside the supported profile', async () => {
    mockApi(company({ 'GET /api/payroll/forfeiture-policy': () => ({ status: 200, body: policy({ status: 'APPLIES', applies: true }) }) }));
    const user = start('/company/payroll');
    await signIn(user);
    expect(await screen.findByText('Applies')).toBeInTheDocument();
    expect(screen.getByText(/outside the supported payroll profile/)).toBeInTheDocument();
  });
});

describe('plan section 8 page-wide items', () => {
  it('shows the limitations on every page for every role', async () => {
    for (const who of [admin, officer, employee]) {
      mockApi({ 'POST /api/auth/login': loginAs(who) });
      const user = start('/login');
      await signIn(user);
      const footer = await screen.findByRole('contentinfo', { name: 'Limitations' });
      expect(footer).toHaveTextContent('released only after the external payment is recorded');
      expect(footer).toHaveTextContent('does not meet the Regulation 9 timing requirement');
      expect(footer).toHaveTextContent('not a statutory-compliance guarantee');
      vi.unstubAllGlobals();
      document.body.innerHTML = '';
      setAccessToken(null);
    }
  });

  it('marks a blocked run (D-81) and a register-overdue run in the run list', async () => {
    const base = { id: 'r', intendedPaymentDate: '2026-01-30', displayedRevisionNo: 1, includedEmployees: 1, blockedEmployees: 0, totals: null, submittedAt: null, approvedAt: null, paidAt: null, actualPaymentDate: null, hasActiveRegisterRecord: false, blockedReason: null, csvAvailable: false };
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/payroll/runs': () => ({ status: 200, body: { runs: [
        { ...base, id: 'r1', wageMonth: '2026-01', status: 'BLOCKED_UNSUPPORTED', registerOverdue: true },
        { ...base, id: 'r2', wageMonth: '2026-02', status: 'DRAFT', registerOverdue: false },
      ] } }),
    });
    const user = start('/payroll');
    await signIn(user);
    const rows = await screen.findAllByRole('row');
    const jan = rows.find((r) => within(r).queryByRole('link', { name: '2026-01' }))!;
    const feb = rows.find((r) => within(r).queryByRole('link', { name: '2026-02' }))!;
    expect(within(jan).getByText('Remediation is external')).toBeInTheDocument();
    expect(within(jan).getByText('Register overdue')).toBeInTheDocument();
    expect(within(feb).queryByText('Register overdue')).not.toBeInTheDocument();
  });
});

