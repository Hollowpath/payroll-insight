import { screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { setAccessToken } from './api';
import { admin, count, loginAs, mockApi, officer, only, signIn, start, type Handler } from './test-harness';
import type { PayrollCheck, PayrollEmployeeLine, PayrollReadiness, PayrollRunSummary } from './types';

const run = (over: Partial<PayrollRunSummary> = {}): PayrollRunSummary => ({
  id: 'run-1', wageMonth: '2026-01', status: 'DRAFT', intendedPaymentDate: '2026-01-30', displayedRevisionNo: 2,
  includedEmployees: 2, blockedEmployees: 0, totals: { gross: 8000, totalDeductions: 1035.3, netPay: 6964.7, employerTotal: 1194.1 },
  submittedAt: null, approvedAt: null, paidAt: null, actualPaymentDate: null, registerOverdue: false, hasActiveRegisterRecord: false,
  blockedReason: null, csvAvailable: false, ...over,
});
const line: PayrollEmployeeLine = {
  employeeId: 'e1', employeeNo: 'EMP-0001', fullName: 'Synthetic Officer', status: 'INCLUDED', blockedReasonCode: null,
  gross: 4000, totalDeductions: 517.65, netPay: 3482.35, employerTotal: 597.05,
};
const ok = (code: string): PayrollCheck => ({ code, ok: true, message: 'ok', employees: [] });
const readiness = (over: Partial<PayrollReadiness> = {}): PayrollReadiness => ({
  month: '2026-01', ready: true, runStatus: 'DRAFT', submissionOpensAt: '2026-01-30T10:00:00Z', windowClosesAt: '2026-01-31T16:00:00Z',
  registerDeadline: '2026-02-03', checks: [ok('RUN')], ...over,
});
const action = (status: string) => ({
  status: 201,
  body: { run: { id: 'run-1', wageMonth: '2026-01', status, intendedPaymentDate: '2026-01-30', currentRevisionNo: 2, version: 4 }, revisionNo: 2, payloadChecksum: 'abc' },
});

/** A run page whose run and readiness follow `state`, so reloads after an action show the new status. */
function runRoutes(who: typeof admin, state: { run: PayrollRunSummary; ready: PayrollReadiness }, extra: Record<string, Handler> = {}) {
  return {
    'POST /api/auth/login': loginAs(who),
    'GET /api/payroll/runs/2026-01/readiness': () => ({ status: 200, body: state.ready }),
    'GET /api/payroll/runs/2026-01': () => ({ status: 200, body: { run: state.run, employees: [line] } }),
    'GET /api/payroll/runs/2026-01/revisions': () => ({ status: 404, body: { title: 'Not found', detail: 'none' } }),
    ...extra,
  };
}
const keyOf = (c: { headers: Headers }) => c.headers.get('Idempotency-Key');

beforeEach(() => setAccessToken(null));
afterEach(() => vi.unstubAllGlobals());

describe('Officer: submit', () => {
  it('needs a confirmation, is disabled while the run is not ready, and sends one keyed request', async () => {
    const state = { run: run(), ready: readiness() };
    const calls = mockApi(runRoutes(officer, state, { 'POST /api/payroll/runs/2026-01/submit': () => { state.run = run({ status: 'SUBMITTED' }); return action('SUBMITTED'); } }));
    const user = start('/payroll/2026-01');
    await signIn(user);
    const button = await screen.findByRole('button', { name: 'Submit for approval' });
    expect(button).toBeDisabled();
    await user.click(screen.getByRole('checkbox', { name: /revision 2 is ready for the Admin to review/ }));
    await user.click(button);
    await waitFor(() => expect(screen.queryByRole('button', { name: 'Submit for approval' })).not.toBeInTheDocument());
    expect(only(calls, 'POST /api/payroll/runs/2026-01/submit')).toHaveLength(1);
    expect(keyOf(only(calls, 'POST /api/payroll/runs/2026-01/submit')[0])).toMatch(/^[0-9a-f-]{36}$/);
    expect(screen.getByText(/The Admin is reviewing revision 2/)).toBeInTheDocument();
  });

  it('cannot submit while a readiness check is blocking, and tells the user why', async () => {
    const state = { run: run(), ready: readiness({ ready: false, checks: [{ code: 'SUBMISSION_TIME', ok: false, message: 'Submission opens later.', employees: [] }] }) };
    const calls = mockApi(runRoutes(officer, state));
    const user = start('/payroll/2026-01');
    await signIn(user);
    const review = await screen.findByRole('link', { name: 'Review blocking checks' });
    expect(review).toHaveAttribute('href', '#ready-h');
    expect(document.getElementById('ready-h')).toHaveTextContent('Readiness');                  // the link's target is the readiness heading
    expect(screen.queryByText(/blocking readiness checks above/)).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Submit for approval' })).toBeDisabled();
    expect(count(calls, 'POST /api/payroll/runs/2026-01/submit')).toBe(0);
  });

  it('shows the server refusal verbatim and uses a new key for the next, genuinely new, attempt', async () => {
    const state = { run: run(), ready: readiness() };
    const calls = mockApi(runRoutes(officer, state, {
      'POST /api/payroll/runs/2026-01/submit': () => ({ status: 409, body: { title: 'Conflict', detail: 'The run is not ready to submit: an input changed.' } }),
    }));
    const user = start('/payroll/2026-01');
    await signIn(user);
    await user.click(await screen.findByRole('checkbox', { name: /ready for the Admin/ }));
    await user.click(screen.getByRole('button', { name: 'Submit for approval' }));
    expect(await screen.findByText('The run is not ready to submit: an input changed.')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Submit for approval' }));
    await waitFor(() => expect(only(calls, 'POST /api/payroll/runs/2026-01/submit')).toHaveLength(2));
    const [a, b] = only(calls, 'POST /api/payroll/runs/2026-01/submit');
    expect(keyOf(a)).not.toBe(keyOf(b));                       // a 409 is a definite answer: the retry is a new action
  });

  it('reuses the same key when the same submit is retried after an uncertain network result', async () => {
    const state = { run: run(), ready: readiness() };
    let attempt = 0;
    const calls = mockApi(runRoutes(officer, state, {
      'POST /api/payroll/runs/2026-01/submit': () => {
        attempt += 1;
        if (attempt === 1) throw new TypeError('offline');
        state.run = run({ status: 'SUBMITTED' });
        return action('SUBMITTED');
      },
    }));
    const user = start('/payroll/2026-01');
    await signIn(user);
    await user.click(await screen.findByRole('checkbox', { name: /ready for the Admin/ }));
    await user.click(screen.getByRole('button', { name: 'Submit for approval' }));
    expect(await screen.findByText('The server could not be reached. Check your connection and try again.')).toBeInTheDocument();
    expect(screen.getByText(/cannot be applied twice/)).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Submit for approval' }));
    await waitFor(() => expect(screen.queryByRole('button', { name: 'Submit for approval' })).not.toBeInTheDocument());
    const [first, second] = only(calls, 'POST /api/payroll/runs/2026-01/submit');
    expect(keyOf(first)).toBe(keyOf(second));
  });

  it('a second action after a success gets a new key', async () => {
    const state = { run: run(), ready: readiness() };
    const calls = mockApi(runRoutes(officer, state, { 'POST /api/payroll/runs/2026-01/submit': () => action('SUBMITTED') }));   // the mock leaves the run a Draft
    const user = start('/payroll/2026-01');
    await signIn(user);
    for (let i = 0; i < 2; i += 1) {
      await user.click(await screen.findByRole('checkbox', { name: /ready for the Admin/ }));
      await user.click(screen.getByRole('button', { name: 'Submit for approval' }));
      await waitFor(() => expect(only(calls, 'POST /api/payroll/runs/2026-01/submit')).toHaveLength(i + 1));
      await screen.findByText('The run was submitted for approval.');
    }
    const [a, b] = only(calls, 'POST /api/payroll/runs/2026-01/submit');
    expect(keyOf(a)).not.toBe(keyOf(b));
  });

  it('does not offer the Admin a submit button', async () => {
    mockApi(runRoutes(admin, { run: run(), ready: readiness() }));
    const user = start('/payroll/2026-01');
    await signIn(user);
    expect(await screen.findByText('The Payroll Officer submits this run when it is ready.')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Submit for approval' })).not.toBeInTheDocument();
  });
});

describe('Admin: send back and approve', () => {
  const submitted = () => ({ run: run({ status: 'SUBMITTED' }), ready: readiness({ runStatus: 'SUBMITTED' }) });

  it('approves exactly the reviewed revision after a confirmation, with a key', async () => {
    const state = submitted();
    const calls = mockApi(runRoutes(admin, state, { 'POST /api/payroll/runs/2026-01/approve': () => { state.run = run({ status: 'APPROVED' }); return action('APPROVED'); } }));
    const user = start('/payroll/2026-01');
    await signIn(user);
    const approve = await screen.findByRole('button', { name: 'Approve' });
    expect(approve).toBeDisabled();
    await user.click(screen.getByRole('checkbox', { name: /I have reviewed revision 2 and approve it/ }));
    await user.click(approve);
    await screen.findByRole('button', { name: 'Record payment' });
    const [call] = only(calls, 'POST /api/payroll/runs/2026-01/approve');
    expect(JSON.parse(call.body!)).toEqual({ reviewedRevisionNo: 2 });
    expect(keyOf(call)).toMatch(/^[0-9a-f-]{36}$/);
  });

  it('shows the approval refusal exactly as the server words it', async () => {
    mockApi(runRoutes(admin, submitted(), { 'POST /api/payroll/runs/2026-01/approve': () => ({ status: 409, body: { title: 'Conflict', detail: 'Revision 2 is no longer the submitted revision.' } }) }));
    const user = start('/payroll/2026-01');
    await signIn(user);
    await user.click(await screen.findByRole('checkbox', { name: /I have reviewed revision 2/ }));
    await user.click(screen.getByRole('button', { name: 'Approve' }));
    expect(await screen.findByText('Revision 2 is no longer the submitted revision.')).toBeInTheDocument();
  });

  it('requires a reason and a confirmation to send back, and sends the reason with a key', async () => {
    const state = submitted();
    const calls = mockApi(runRoutes(admin, state, { 'POST /api/payroll/runs/2026-01/send-back': () => { state.run = run(); state.ready = readiness(); return action('DRAFT'); } }));
    const user = start('/payroll/2026-01');
    await signIn(user);
    const send = await screen.findByRole('button', { name: 'Send back' });
    expect(send).toBeDisabled();
    await user.click(screen.getByRole('checkbox', { name: /I understand this action/ }));
    await user.click(send);
    expect(await screen.findByText('A reason is required.')).toBeInTheDocument();
    expect(count(calls, 'POST /api/payroll/runs/2026-01/send-back')).toBe(0);
    await user.type(screen.getByLabelText('Reason'), 'Overtime total looks wrong');
    await user.click(screen.getByRole('button', { name: 'Send back' }));
    await screen.findByText('The Payroll Officer submits this run when it is ready.');
    const [call] = only(calls, 'POST /api/payroll/runs/2026-01/send-back');
    expect(JSON.parse(call.body!)).toEqual({ reason: 'Overtime total looks wrong' });
    expect(keyOf(call)).toMatch(/^[0-9a-f-]{36}$/);
  });

  it('keeps the same key for the same send-back after an uncertain result but not when the reason is changed', async () => {
    let attempts = 0;
    const calls = mockApi(runRoutes(admin, submitted(), { 'POST /api/payroll/runs/2026-01/send-back': () => { attempts += 1; if (attempts < 3) throw new TypeError('offline'); return action('DRAFT'); } }));
    const user = start('/payroll/2026-01');
    await signIn(user);
    await user.type(await screen.findByLabelText('Reason'), 'First reason');
    await user.click(screen.getByRole('checkbox', { name: /I understand this action/ }));
    await user.click(screen.getByRole('button', { name: 'Send back' }));
    await screen.findByText(/cannot be applied twice/);
    await user.click(screen.getByRole('button', { name: 'Send back' }));
    await waitFor(() => expect(only(calls, 'POST /api/payroll/runs/2026-01/send-back')).toHaveLength(2));
    await user.type(screen.getByLabelText('Reason'), ' (edited)');
    await user.click(screen.getByRole('button', { name: 'Send back' }));
    await waitFor(() => expect(only(calls, 'POST /api/payroll/runs/2026-01/send-back')).toHaveLength(3));
    const [a, b, c] = only(calls, 'POST /api/payroll/runs/2026-01/send-back');
    expect(keyOf(a)).toBe(keyOf(b));
    expect(keyOf(c)).not.toBe(keyOf(a));
  });

  it('gives the Officer no review controls on a Submitted run', async () => {
    mockApi(runRoutes(officer, submitted()));
    const user = start('/payroll/2026-01');
    await signIn(user);
    expect(await screen.findByText(/The Admin is reviewing revision 2/)).toBeInTheDocument();
    for (const name of ['Approve', 'Send back', 'Reopen', 'Record payment']) expect(screen.queryByRole('button', { name })).not.toBeInTheDocument();
  });
});

describe('Admin: record payment and reopen', () => {
  const approved = () => ({ run: run({ status: 'APPROVED', csvAvailable: true }), ready: readiness({ runStatus: 'APPROVED' }) });

  it('requires the payment date and a confirmation, sends the date and an optional reference with a key', async () => {
    const state = approved();
    const calls = mockApi(runRoutes(admin, state, {
      'POST /api/payroll/runs/2026-01/record-payment': () => { state.run = run({ status: 'PAID', actualPaymentDate: '2026-01-30' }); return action('PAID'); },
      'GET /api/payroll/runs/2026-01/summary.csv': () => ({ status: 200, text: 'x', headers: { 'Content-Type': 'text/csv' } }),
    }));
    const user = start('/payroll/2026-01');
    await signIn(user);
    const pay = await screen.findByRole('button', { name: 'Record payment' });
    await user.click(screen.getByRole('checkbox', { name: /payment was made on this date/ }));
    await user.click(pay);
    expect(await screen.findByText('Enter the actual payment date.')).toBeInTheDocument();
    expect(count(calls, 'POST /api/payroll/runs/2026-01/record-payment')).toBe(0);
    await user.type(screen.getByLabelText('Actual payment date'), '2026-01-30');
    await user.click(screen.getByRole('button', { name: 'Record payment' }));
    await screen.findByText(/Paid on 2026-01-30/);
    const [call] = only(calls, 'POST /api/payroll/runs/2026-01/record-payment');
    expect(JSON.parse(call.body!)).toEqual({ actualPaymentDate: '2026-01-30', reference: null });
    expect(keyOf(call)).toMatch(/^[0-9a-f-]{36}$/);
    for (const name of ['Record payment', 'Reopen', 'Approve']) expect(screen.queryByRole('button', { name })).not.toBeInTheDocument();
    expect(screen.getByText(/A Paid month cannot be changed or reopened/)).toBeInTheDocument();
  });

  it('shows the payment refusal as given (for example a backdated date)', async () => {
    mockApi(runRoutes(admin, approved(), { 'POST /api/payroll/runs/2026-01/record-payment': () => ({ status: 409, body: { title: 'Conflict', detail: 'The actual payment date cannot be backdated to before the approval date 2026-01-30 (D-81).' } }) }));
    const user = start('/payroll/2026-01');
    await signIn(user);
    await user.type(await screen.findByLabelText('Actual payment date'), '2026-01-29');
    await user.type(screen.getByLabelText('Payment reference (optional)'), ' PAY-1 ');
    await user.click(screen.getByRole('checkbox', { name: /payment was made on this date/ }));
    await user.click(screen.getByRole('button', { name: 'Record payment' }));
    expect(await screen.findByText(/cannot be backdated to before the approval date 2026-01-30/)).toBeInTheDocument();
  });

  it('reopens only with a reason and a confirmation and explains what reopening withdraws', async () => {
    const state = approved();
    const calls = mockApi(runRoutes(admin, state, { 'POST /api/payroll/runs/2026-01/reopen': () => { state.run = run(); state.ready = readiness(); return action('DRAFT'); } }));
    const user = start('/payroll/2026-01');
    await signIn(user);
    expect(await screen.findByText(/withdraws the approval and the wage-register record/)).toBeInTheDocument();
    await user.type(screen.getByLabelText('Reason'), 'Wrong overtime hours');
    await user.click(screen.getAllByRole('checkbox', { name: /I understand this action/ })[0]);
    await user.click(screen.getByRole('button', { name: 'Reopen' }));
    await screen.findByText('The Payroll Officer submits this run when it is ready.');
    const [call] = only(calls, 'POST /api/payroll/runs/2026-01/reopen');
    expect(JSON.parse(call.body!)).toEqual({ reason: 'Wrong overtime hours' });
  });

  it('shows the Officer no payment or reopen controls on an Approved run', async () => {
    mockApi(runRoutes(officer, approved()));
    const user = start('/payroll/2026-01');
    await signIn(user);
    expect(await screen.findByText(/The Admin records the payment once it has been made/)).toBeInTheDocument();
    for (const name of ['Record payment', 'Reopen']) expect(screen.queryByRole('button', { name })).not.toBeInTheDocument();
  });
});

describe('blocked run (D-81) and the cutoff explanation', () => {
  it('shows the server explanation, offers no action and still explains the window', async () => {
    mockApi(runRoutes(admin, {
      run: run({ status: 'BLOCKED_UNSUPPORTED', blockedReason: 'The payment window for 2026-01 closed before the run was Paid (D-81, D-84).', registerOverdue: true }),
      ready: readiness({ runStatus: 'BLOCKED_UNSUPPORTED', ready: false }),
    }));
    const user = start('/payroll/2026-01');
    await signIn(user);
    const blocked = (await screen.findByRole('heading', { name: 'This run is blocked' })).closest('section')!;
    expect(within(blocked).getByText('The payment window for 2026-01 closed before the run was Paid.')).toBeInTheDocument();
    expect(within(blocked).getByText(/Remediation is external/)).toBeInTheDocument();
    for (const name of ['Approve', 'Send back', 'Reopen', 'Record payment', 'Submit for approval']) expect(screen.queryByRole('button', { name })).not.toBeInTheDocument();
    const window = screen.getByRole('heading', { name: 'Cutoff and payment window' }).closest('section')!;
    expect(within(window).getByText(/18:00 on the final scheduled working day/)).toBeInTheDocument();
    expect(within(window).getByText(/cannot be approved, paid or backdated/)).toBeInTheDocument();
    expect(within(window).getByText('2026-02-03')).toBeInTheDocument();
    expect(within(window).getByRole('alert')).toHaveTextContent('wage-register record was not created within three days');
  });
});

describe('revisions and comparison', () => {
  const rev = (no: number, current: boolean, net: number) => ({
    id: `rev-${no}`, revisionNo: no, createdAt: '2026-01-20T04:00:00Z', sourceFingerprint: `fp${no}`, calculationVersion: 1, canonicalSchemaVersion: 1,
    payloadChecksum: `sum${no}`, supersededAt: current ? null : '2026-01-21T04:00:00Z', current, includedEmployees: 2, blockedEmployees: 0,
    totals: { gross: net, totalDeductions: 0, netPay: net, employerTotal: 0 },
  });
  const revisions = (n: number) => ({ run: { id: 'run-1', wageMonth: '2026-01', status: 'DRAFT', intendedPaymentDate: '2026-01-30', currentRevisionNo: n, version: 1 }, revisions: n === 1 ? [rev(1, true, 6000)] : [rev(1, false, 6000), rev(2, true, 6500)] });

  it('lists the revisions and shows only what changed between two of them', async () => {
    const calls = mockApi(runRoutes(admin, { run: run(), ready: readiness() }, {
      'GET /api/payroll/runs/2026-01/revisions': () => ({ status: 200, body: revisions(2) }),
      'GET /api/payroll/runs/2026-01/compare/1/2': () => ({ status: 200, body: {
        a: rev(1, false, 6000), b: rev(2, true, 6500), sameSourceFingerprint: false, samePayloadChecksum: false,
        employees: [
          { employeeId: 'e1', employeeNo: 'EMP-0001', change: 'CHANGED', changes: [{ field: 'overtimePay', a: '0.00', b: '500.00' }] },
          { employeeId: 'e2', employeeNo: 'EMP-0002', change: 'SAME', changes: [] },
        ],
      } }),
    }));
    const user = start('/payroll/2026-01');
    await signIn(user);
    const section = (await screen.findByRole('heading', { name: 'Revisions' })).closest('section')!;
    expect(within(section).getByText('Current')).toBeInTheDocument();
    expect(within(section).getByText('Superseded')).toBeInTheDocument();
    expect((within(section).getByLabelText('Compare from revision') as HTMLSelectElement).value).toBe('1');   // previous by default
    expect((within(section).getByLabelText('Compare to revision') as HTMLSelectElement).value).toBe('2');
    await user.click(within(section).getByRole('button', { name: 'Compare' }));
    const result = await within(section).findByLabelText('Comparison result');
    expect(within(result).getByText(/1 employee\(s\) differ/)).toBeInTheDocument();
    expect(within(result).getByText(/The inputs differed/)).toBeInTheDocument();
    expect(within(result).getByText('overtimePay: 0.00 → 500.00')).toBeInTheDocument();
    expect(within(result).queryByText('EMP-0002')).not.toBeInTheDocument();
    expect(count(calls, 'GET /api/payroll/runs/2026-01/compare/1/2')).toBe(1);
  });

  it('shows a comparison refusal, and offers no comparison with a single revision', async () => {
    mockApi(runRoutes(admin, { run: run(), ready: readiness() }, {
      'GET /api/payroll/runs/2026-01/revisions': () => ({ status: 200, body: revisions(2) }),
      'GET /api/payroll/runs/2026-01/compare/1/2': () => ({ status: 404, body: { title: 'Not found', detail: 'Revision 1 does not exist for 2026-01.' } }),
    }));
    let user = start('/payroll/2026-01');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'Compare' }));
    expect(await screen.findByText('Revision 1 does not exist for 2026-01.')).toBeInTheDocument();
    vi.unstubAllGlobals();
    document.body.innerHTML = '';
    setAccessToken(null);
    mockApi(runRoutes(admin, { run: run(), ready: readiness() }, { 'GET /api/payroll/runs/2026-01/revisions': () => ({ status: 200, body: revisions(1) }) }));
    user = start('/payroll/2026-01');
    await signIn(user);
    await screen.findByRole('heading', { name: 'Revisions' });
    expect(screen.queryByRole('button', { name: 'Compare' })).not.toBeInTheDocument();
  });
});
