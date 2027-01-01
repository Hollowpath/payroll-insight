import { act, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { setAccessToken } from './api';
import { explanationPolling } from './pages/PayslipExplanationPage';
import { payslipPolling } from './pages/PayslipsPage';
import { admin, count, employee, loginAs, mockApi, officer, only, open, signIn, start } from './test-harness';
import type { OwnPayslip, OwnPayslipSummary } from './types';
import { tidy } from './pages/review/AnswerView';

const defaults = { ...payslipPolling };
const explainDefaults = { ...explanationPolling };
beforeEach(() => {
  setAccessToken(null);
  Object.assign(payslipPolling, { intervalMs: 20, maxAttempts: 4 });
  Object.assign(explanationPolling, { intervalMs: 20, maxAttempts: 4 });
});
afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
  Object.assign(payslipPolling, defaults);
  Object.assign(explanationPolling, explainDefaults);
});

const summary = (over: Partial<OwnPayslipSummary> = {}): OwnPayslipSummary => ({
  runId: 'run-1', wageMonth: '2026-01', actualPaymentDate: '2026-01-30', gross: 4000, totalDeductions: 517.65, netPay: 3482.35,
  documentStatus: 'READY', ...over,
});
const slip: OwnPayslip = {
  runId: 'run-1', wageMonth: '2026-01', actualPaymentDate: '2026-01-30', employerName: 'Example Sdn Bhd (synthetic)',
  employeeNo: 'EMP-0002', fullName: 'Synthetic Employee', identitySuffix: '2222',
  dayCounts: { scheduledNormalWorkingDays: 22, paidNormalWorkingDays: 22, annualLeaveDays: 0, unpaidWorkingDays: 0, prorationEligibleCalendarDays: 31, prorationCalendarDaysInMonth: 31 },
  earnings: { contractualMonthlyRate: '4000.00', basicPayable: '4000.00', overtimeMinutes: 0, overtimePay: '0.00', gross: '4000.00' },
  deductions: { epf: '440.00', socso: '19.75', skbbk: '0.00', eis: '7.90', pcb: '50.00' },
  totalDeductions: '517.65', netPay: '3482.35',
  employerContributionsInformational: { epf: '520.00', socso: '69.15', eis: '7.90', total: '597.05' },
};
const list = (...p: OwnPayslipSummary[]) => ({ status: 200, body: { payslips: p } });
const base = { 'POST /api/auth/login': loginAs(employee) };

describe('navigation and access', () => {
  it('gives the Employee and the Officer a Payslips link and the Admin none, and keeps the Admin out of the page', async () => {
    for (const [who, expected] of [[employee, true], [officer, true], [admin, false]] as const) {
      mockApi({ 'POST /api/auth/login': loginAs(who) });
      const user = start('/login');
      await signIn(user);
      const nav = await screen.findByRole('navigation', { name: 'Main' });
      expect(!!within(nav).queryByRole('link', { name: 'Payslips' })).toBe(expected);
      vi.unstubAllGlobals();
      document.body.innerHTML = '';
      setAccessToken(null);
    }
    const calls = mockApi({ 'POST /api/auth/login': loginAs(admin) });
    const user = start('/payslips');
    await signIn(user);
    expect(await screen.findByText('This page is not available for your role.')).toBeInTheDocument();
    expect(calls.some((c) => c.key.includes('/api/me/payslips'))).toBe(false);
  });
});

describe('payslip history and details', () => {
  it('lists only the caller\'s Paid months, with the product limitations always visible', async () => {
    mockApi({ ...base, 'GET /api/me/payslips': () => list(summary(), summary({ runId: 'run-0', wageMonth: '2025-12', documentStatus: null })) });
    const user = start('/payslips');
    await signIn(user);
    expect(await screen.findByText('2026-01')).toBeInTheDocument();
    expect(screen.getByText('2025-12')).toBeInTheDocument();
    expect(screen.getByLabelText('About payslips')).toHaveTextContent(
      'A payslip appears here only after the payment has been recorded as made. This application does not make or execute any payment, and it is not a guarantee of statutory compliance.');
    expect(screen.getAllByText(/3,482\.35/)).not.toHaveLength(0);
    expect(screen.getByText('No document')).toBeInTheDocument();
  });

  it('shows the empty state and an error with a working retry', async () => {
    let fail = true;
    mockApi({ ...base, 'GET /api/me/payslips': () => (fail ? { status: 500, body: { title: 'Error', detail: 'Payslips are unavailable.' } } : list()) });
    const user = start('/payslips');
    await signIn(user);
    expect(await screen.findByText('Payslips are unavailable.')).toBeInTheDocument();
    fail = false;
    await user.click(screen.getByRole('button', { name: 'Try again' }));
    expect(await screen.findByText(/You have no payslips yet/)).toBeInTheDocument();
    expect(screen.getByLabelText('About payslips')).toBeInTheDocument();
  });

  it('puts net pay and Explain my pay directly under the details heading, before the full breakdown', async () => {
    mockApi({ ...base, 'GET /api/me/payslips': () => list(summary()), 'GET /api/me/payslips/run-1': () => ({ status: 200, body: slip }) });
    const user = start('/payslips');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'View details for 2026-01' }));
    const heading = await screen.findByRole('heading', { name: 'Payslip details' });
    const detail = heading.closest('section')!;
    const net = within(detail).getByText(/Net pay: .*3,482\.35/);
    const explain = within(detail).getByRole('link', { name: 'Explain my pay' });
    const employer = within(detail).getByText('Employer');
    const follows = (a: Node, b: Node) => Boolean(a.compareDocumentPosition(b) & Node.DOCUMENT_POSITION_FOLLOWING);
    expect(follows(heading, net)).toBe(true);
    expect(follows(net, explain)).toBe(true);
    expect(follows(explain, employer)).toBe(true);                                      // both come before the breakdown
    expect(within(detail).getAllByText(/Net pay: /)).toHaveLength(1);                   // moved, not duplicated
    expect(within(detail).getByRole('button', { name: 'Close details' })).toBeInTheDocument();
  });

  it('shows the details and component totals without the full identity number or any management-only field', async () => {
    mockApi({ ...base, 'GET /api/me/payslips': () => list(summary()), 'GET /api/me/payslips/run-1': () => ({ status: 200, body: slip }) });
    const user = start('/payslips');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'View details for 2026-01' }));
    const detail = (await screen.findByRole('heading', { name: 'Payslip details' })).closest('section')!;
    expect(within(detail).getByText('********2222')).toBeInTheDocument();
    expect(within(detail).getByText('Synthetic Employee (EMP-0002)')).toBeInTheDocument();
    expect(within(detail).getByText('Basic pay payable').nextSibling).toHaveTextContent('4,000.00');
    expect(within(detail).getByText('Overtime (minutes)').nextSibling).toHaveTextContent('0');
    expect(within(detail).getByText('EPF').nextSibling).toHaveTextContent('440.00');
    expect(within(detail).getByText('PCB (monthly tax deduction)').nextSibling).toHaveTextContent('50.00');
    expect(within(detail).getByText('Total deductions').nextSibling).toHaveTextContent('517.65');
    expect(within(detail).getByText(/Net pay: .*3,482\.35/)).toBeInTheDocument();
    expect(within(detail).getByText(/information only, not deducted from you/)).toBeInTheDocument();
    expect(within(detail).getByText('Employer total').nextSibling).toHaveTextContent('597.05');
    expect(detail.textContent).not.toMatch(/000000222222|ruleId|annualTax|k2|intermediate/i);
    await user.click(within(detail).getByRole('button', { name: 'Close details' }));
    expect(screen.queryByRole('heading', { name: 'Payslip details' })).not.toBeInTheDocument();
  });

  it('shows one neutral message when the details are not available, whatever the reason', async () => {
    mockApi({ ...base, 'GET /api/me/payslips': () => list(summary()), 'GET /api/me/payslips/run-1': () => ({ status: 404, body: { title: 'Not found', detail: 'This payslip is not available.' } }) });
    const user = start('/payslips');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'View details for 2026-01' }));
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent(/^This payslip is not available\.$/);
  });
});

describe('PDF download (shared Blob path)', () => {
  const pdfReply = { status: 200, text: '%PDF-1.7 synthetic', headers: { 'Content-Type': 'application/pdf', 'Content-Disposition': 'attachment; filename="payslip-2026-01.pdf"', 'Cache-Control': 'no-store' } };
  const stubUrl = () => {
    const create = vi.fn((b: Blob) => { void b; return 'blob:fake'; });
    const revoke = vi.fn();
    Object.assign(URL, { createObjectURL: create, revokeObjectURL: revoke });
    const names: string[] = [];
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) { names.push(this.download); });
    return { create, revoke, names };
  };

  it('asks for application/pdf with the token only in the header, never caches, saves the PDF and releases the URL', async () => {
    const { create, revoke, names } = stubUrl();
    const setItem = vi.spyOn(Storage.prototype, 'setItem');
    const calls = mockApi({ ...base, 'GET /api/me/payslips': () => list(summary()), 'GET /api/me/payslips/run-1/document': () => pdfReply });
    const user = start('/payslips');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'Download payslip PDF for 2026-01' }));
    await waitFor(() => expect(names).toEqual(['payslip-2026-01.pdf']));
    const [call] = only(calls, 'GET /api/me/payslips/run-1/document');
    expect(call.headers.get('Accept')).toBe('application/pdf');
    expect(call.headers.get('Authorization')).toBe('Bearer token-for-test');
    expect(call.key).toBe('GET /api/me/payslips/run-1/document');                       // no query string, no token or employee id in the URL
    const init = (globalThis.fetch as unknown as { mock: { calls: [string, RequestInit][] } }).mock.calls.find((c) => String(c[0]).endsWith('/document'))![1];
    expect(init.cache).toBe('no-store');
    expect(await create.mock.calls[0][0].text()).toBe('%PDF-1.7 synthetic');
    expect(revoke).toHaveBeenCalledWith('blob:fake');
    expect(setItem).not.toHaveBeenCalled();                                              // nothing is written to browser storage
    expect(JSON.stringify(Object.entries(localStorage)) + JSON.stringify(Object.entries(sessionStorage))).not.toMatch(/token-for-test|PDF/);
  });

  it('saves nothing when the reply is not a PDF', async () => {
    const { create } = stubUrl();
    mockApi({ ...base, 'GET /api/me/payslips': () => list(summary()), 'GET /api/me/payslips/run-1/document': () => ({ status: 200, text: '<html>', headers: { 'Content-Type': 'text/html' } }) });
    const user = start('/payslips');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'Download payslip PDF for 2026-01' }));
    expect(await screen.findByText('The server did not return a PDF, so nothing was saved.')).toBeInTheDocument();
    expect(create).not.toHaveBeenCalled();
  });

  it('shows the neutral message for a 404, the server message for a 409 and a network failure, saving nothing', async () => {
    const { create } = stubUrl();
    let reply: () => { status: number; body?: unknown } = () => ({ status: 404, body: { title: 'Not found', detail: 'This payslip is not available.' } });
    mockApi({ ...base, 'GET /api/me/payslips': () => list(summary()), 'GET /api/me/payslips/run-1/document': () => reply() });
    const user = start('/payslips');
    await signIn(user);
    const button = await screen.findByRole('button', { name: 'Download payslip PDF for 2026-01' });
    await user.click(button);
    expect(await screen.findByText('This payslip is not available.')).toBeInTheDocument();
    reply = () => ({ status: 409, body: { title: 'Conflict', detail: 'Your payslip document failed its integrity check. Contact payroll.' } });
    await user.click(button);
    expect(await screen.findByText('Your payslip document failed its integrity check. Contact payroll.')).toBeInTheDocument();
    reply = () => { throw new TypeError('offline'); };
    await user.click(button);
    expect(await screen.findByText('The server could not be reached. Check your connection and try again.')).toBeInTheDocument();
    expect(create).not.toHaveBeenCalled();
  });

  it('offers a PDF to the Payroll Officer as an employee, through the same self-service endpoint', async () => {
    stubUrl();
    const calls = mockApi({ 'POST /api/auth/login': loginAs(officer), 'GET /api/me/payslips': () => list(summary()), 'GET /api/me/payslips/run-1/document': () => pdfReply });
    const user = start('/payslips');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'Download payslip PDF for 2026-01' }));
    await waitFor(() => expect(count(calls, 'GET /api/me/payslips/run-1/document')).toBe(1));
    expect(calls.some((c) => c.key.startsWith('GET /api/payroll'))).toBe(false);          // never the management payroll views
  });
});

describe('document status polling', () => {
  it('says the payslip is being prepared, checks a few times, and stops as soon as it is ready', async () => {
    let n = 0;
    const calls = mockApi({ ...base, 'GET /api/me/payslips': () => { n += 1; return list(summary({ documentStatus: n >= 3 ? 'READY' : 'PENDING' })); } });
    const user = start('/payslips');
    await signIn(user);
    expect(await screen.findByText('Your payslip is being prepared')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /Download payslip PDF/ })).not.toBeInTheDocument();
    expect(await screen.findByRole('button', { name: 'Download payslip PDF for 2026-01' })).toBeInTheDocument();
    const after = count(calls, 'GET /api/me/payslips');
    await act(async () => { await new Promise((r) => setTimeout(r, 120)); });
    expect(count(calls, 'GET /api/me/payslips')).toBe(after);                              // no polling after READY
    expect(screen.queryByText('Checking whether your payslip is ready…')).not.toBeInTheDocument();
  });

  it('stops at the attempt limit, says it is taking longer, and resumes only when asked', async () => {
    const calls = mockApi({ ...base, 'GET /api/me/payslips': () => list(summary({ documentStatus: 'PENDING' })) });
    const user = start('/payslips');
    await signIn(user);
    expect(await screen.findByText(/taking longer than usual/)).toBeInTheDocument();
    expect(count(calls, 'GET /api/me/payslips')).toBe(1 + payslipPolling.maxAttempts);
    await act(async () => { await new Promise((r) => setTimeout(r, 120)); });
    expect(count(calls, 'GET /api/me/payslips')).toBe(1 + payslipPolling.maxAttempts);       // really stopped
    await user.click(screen.getByRole('button', { name: 'Check again' }));
    await waitFor(() => expect(count(calls, 'GET /api/me/payslips')).toBe(1 + 2 * payslipPolling.maxAttempts));
  });

  it('stops on a refusal and shows it', async () => {
    let n = 0;
    const calls = mockApi({ ...base, 'GET /api/me/payslips': () => { n += 1; return n === 1 ? list(summary({ documentStatus: 'PENDING' })) : { status: 500, body: { title: 'Error', detail: 'The status service is down.' } }; } });
    const user = start('/payslips');
    await signIn(user);
    expect(await screen.findByText('The status service is down.')).toBeInTheDocument();
    await act(async () => { await new Promise((r) => setTimeout(r, 120)); });
    expect(count(calls, 'GET /api/me/payslips')).toBe(2);
    expect(screen.getByRole('button', { name: 'Check again' })).toBeInTheDocument();
  });

  it('stops when the user leaves the page', async () => {
    const calls = mockApi({ ...base, 'GET /api/me/payslips': () => list(summary({ documentStatus: 'PENDING' })) });
    const user = start('/payslips');
    await signIn(user);
    await screen.findByText('Your payslip is being prepared');
    await open('/leave');
    const at = count(calls, 'GET /api/me/payslips');
    await act(async () => { await new Promise((r) => setTimeout(r, 150)); });
    expect(count(calls, 'GET /api/me/payslips')).toBe(at);
  });
});

describe('Explain my pay (one guided, fixed-wording question)', () => {
  const RUN = '3f2b8c1e-5d4a-4e7b-9a10-2c6d8e0f1a23';
  const explanation = {
    runId: RUN, wageMonth: '2026-01', status: 'Paid',
    explanation: 'For 2026-01, your saved gross pay is RM 4000.00, made up of Basic pay payable RM 4000.00, Overtime pay RM 0.00. '
      + 'Your saved deductions total RM 517.65: EPF RM 440.00, SOCSO RM 19.75, SKBBK RM 0.00, EIS RM 7.90, PCB (monthly tax deduction) RM 50.00. '
      + 'Your saved net pay is RM 3482.35.',
    earnings: [{ code: 'basicPayable', label: 'Basic pay payable', amount: '4000.00' }, { code: 'overtimePay', label: 'Overtime pay', amount: '0.00' }],
    deductions: [
      { code: 'epf', label: 'EPF', amount: '440.00' }, { code: 'socso', label: 'SOCSO', amount: '19.75' }, { code: 'skbbk', label: 'SKBBK', amount: '0.00' },
      { code: 'eis', label: 'EIS', amount: '7.90' }, { code: 'pcb', label: 'PCB (monthly tax deduction)', amount: '50.00' },
    ],
    gross: '4000.00', totalDeductions: '517.65', netPay: '3482.35', sample: 'Sample explanation — no AI model called.',
  };
  const routes = (explainer: () => { status: number; body: unknown }) => ({
    ...base,
    'GET /api/me/payslips': () => list(summary({ runId: RUN })),
    [`GET /api/me/payslips/${RUN}`]: () => ({ status: 200, body: { ...slip, runId: RUN } }),
    [`GET /api/me/payslips/${RUN}/explanation`]: explainer,
  });

  it('opens from a selected payslip, shows month, Paid status, the exact saved amounts and the sample label, and links back to the same payslip', async () => {
    const calls = mockApi(routes(() => ({ status: 200, body: explanation })));
    const user = start('/payslips');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'View details for 2026-01' }));
    await user.click(await screen.findByRole('link', { name: 'Explain my pay' }));
    expect(await screen.findByRole('heading', { name: 'Explain my pay' })).toBeInTheDocument();
    expect(screen.getByRole('note')).toHaveTextContent('Based on your saved payslip');
    const page = screen.getByRole('heading', { name: 'Explain my pay' }).closest('section')!;
    expect(within(page).getByText('Pay month').nextSibling).toHaveTextContent('2026-01');
    expect(within(page).getByText('Status').nextSibling).toHaveTextContent('Paid');
    expect(within(page).getByText('Gross pay').nextSibling).toHaveTextContent('RM 4,000.00');
    expect(within(page).getByText('Total deductions').nextSibling).toHaveTextContent('RM 517.65');
    expect(within(page).getByText(/Net pay: RM 3,482\.35/)).toBeInTheDocument();
    expect(within(page).getByText('EPF').nextSibling).toHaveTextContent('RM 440.00');
    expect(within(page).getByText('PCB (monthly tax deduction)').nextSibling).toHaveTextContent('RM 50.00');
    expect(page).toHaveTextContent(tidy(explanation.explanation));
    // Read-only: the only request the page made was the one GET.
    expect(calls.filter((c) => c.key.includes('/explanation')).map((c) => c.key)).toEqual([`GET /api/me/payslips/${RUN}/explanation`]);
    await user.click(screen.getByRole('link', { name: 'Back to this payslip' }));
    expect(await screen.findByRole('heading', { name: 'Payslip details' })).toBeInTheDocument();
  });

  const ACCEPTED = 'AI-assisted explanation — an Amazon Bedrock model chose which saved figures to show. The wording, amounts and links come from your saved payslip, not from the model.';
  const link = `/payslips?payslip=${RUN}`;
  const withStatements = {
    ...explanation, sample: ACCEPTED,
    explanation: 'Gross pay for 2026-01: Basic pay payable RM 4000.00; Gross pay RM 4000.00. Net pay for 2026-01: Net pay RM 3482.35.',
    statements: [
      { type: 'GROSS_PAY_COMPOSITION', text: 'Gross pay for 2026-01: Basic pay payable RM 4000.00; Gross pay RM 4000.00.',
        evidence: [{ id: 'earn.basicPayable', label: 'Basic pay payable', amount: '4000.00', link }, { id: 'total.gross', label: 'Gross pay', amount: '4000.00', link }] },
      { type: 'NET_PAY_SUMMARY', text: 'Net pay for 2026-01: Net pay RM 3482.35.',
        evidence: [{ id: 'total.net', label: 'Net pay', amount: '3482.35', link: 'https://example.invalid/steal' }] },
    ],
  };

  it('shows server-rendered statements with their evidence, shows the explanation once, and follows only the authorized payslip route', async () => {
    const calls = mockApi(routes(() => ({ status: 200, body: withStatements })));
    const user = start('/payslips');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'View details for 2026-01' }));
    await user.click(await screen.findByRole('link', { name: 'Explain my pay' }));
    const page = (await screen.findByRole('heading', { name: 'Explain my pay' })).closest('section')!;
    expect(screen.getByRole('note')).toHaveTextContent(ACCEPTED);
    expect(screen.queryByText(/no AI model called/)).not.toBeInTheDocument();
    const list = within(page).getByRole('list', { name: 'Explanation' });
    expect(within(list).getAllByText(/Gross pay for 2026-01:/)).toHaveLength(1);
    expect(within(list).getAllByText(/Net pay for 2026-01:/)).toHaveLength(1);
    // The combined explanation string is not rendered a second time.
    expect(within(page).queryByText(withStatements.explanation)).not.toBeInTheDocument();
    // Evidence amounts are exactly what the server returned.
    const cited = within(page).getAllByRole('list', { name: 'Saved figures cited' });
    expect(cited).toHaveLength(2);
    expect(cited[0]).toHaveTextContent('Basic pay payable: RM 4,000.00');
    expect(cited[0]).toHaveTextContent('Gross pay: RM 4,000.00');
    expect(cited[1]).toHaveTextContent('Net pay: RM 3,482.35');
    // Only the link to this payslip's own route is a link; a foreign link from the response is shown as text only.
    expect(within(cited[0].closest('li')!).getAllByRole('link', { name: 'View in payslip' })).toHaveLength(1);
    expect(within(page).getByRole('heading', { name: 'How your gross pay is made up' })).toBeInTheDocument();
    expect(within(cited[1].closest('li')!).queryByRole('link')).not.toBeInTheDocument();
    expect(page.querySelector('a[href*="example.invalid"]')).toBeNull();
    // The saved breakdown is still there, and the page made only the one GET.
    expect(within(page).getByText('EPF').nextSibling).toHaveTextContent('RM 440.00');
    expect(calls.filter((c) => c.key.includes('/explanation')).map((c) => c.key)).toEqual([`GET /api/me/payslips/${RUN}/explanation`]);
    await user.click(within(cited[0].closest('li')!).getByRole('link', { name: 'View in payslip' }));
    expect(await screen.findByRole('heading', { name: 'Payslip details' })).toBeInTheDocument();
  });

  it('starts a different explanation with fresh state: no previous statements, amounts or evidence links while pending, then the neutral message on a 404', async () => {
    const OTHER = '9a8b7c6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d';
    let release: (r: { status: number; body: unknown }) => void = () => {};
    const pending = new Promise<{ status: number; body: unknown }>((resolve) => { release = resolve; });
    const calls = mockApi({
      ...routes(() => ({ status: 200, body: withStatements })),
      [`GET /api/me/payslips/${OTHER}/explanation`]: () => pending,
    });
    const user = start('/payslips');
    await signIn(user);
    await open(`/payslips/${RUN}/explanation`);
    expect(await screen.findByRole('list', { name: 'Explanation' })).toBeInTheDocument();
    expect(screen.getAllByRole('link', { name: 'View in payslip' }).length).toBeGreaterThan(0);
    expect(screen.getByText(/Net pay RM 3,482\.35/)).toBeInTheDocument();

    // Straight to a different valid explanation, whose response is still pending: nothing from the first may remain.
    await open(`/payslips/${OTHER}/explanation`);
    await waitFor(() => expect(calls.some((c) => c.key === `GET /api/me/payslips/${OTHER}/explanation`)).toBe(true));
    expect(screen.queryByRole('list', { name: 'Explanation' })).not.toBeInTheDocument();
    expect(screen.queryByRole('list', { name: 'Saved figures cited' })).not.toBeInTheDocument();
    expect(screen.queryByText(/Gross pay for 2026-01/)).not.toBeInTheDocument();
    expect(screen.queryByText(/RM /)).not.toBeInTheDocument();
    expect(screen.queryByRole('note')).not.toBeInTheDocument();
    expect(screen.queryByRole('link', { name: 'View in payslip' })).not.toBeInTheDocument();
    expect(document.querySelector(`a[href*="${RUN}"]`)).toBeNull();                                      // no link to the first payslip survives

    await act(async () => { release({ status: 404, body: { title: 'Not found', detail: 'This payslip is not available.' } }); });
    expect(await screen.findByText('This payslip is not available.')).toBeInTheDocument();
    expect(screen.queryByText(/RM /)).not.toBeInTheDocument();
    expect(screen.queryByRole('list', { name: 'Explanation' })).not.toBeInTheDocument();
    expect(screen.queryByRole('link', { name: 'View in payslip' })).not.toBeInTheDocument();
    expect(document.querySelector(`a[href*="${RUN}"]`)).toBeNull();
  });

  it('shows the explanation paragraph and saved breakdown, with the fallback label, when the response has no statements', async () => {
    const FALLBACK = 'Saved breakdown — an Amazon Bedrock explanation was attempted but not used.';
    mockApi(routes(() => ({ status: 200, body: { ...explanation, sample: FALLBACK } })));
    const user = start('/payslips');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'View details for 2026-01' }));
    await user.click(await screen.findByRole('link', { name: 'Explain my pay' }));
    const page = (await screen.findByRole('heading', { name: 'Explain my pay' })).closest('section')!;
    expect(screen.getByRole('note')).toHaveTextContent(FALLBACK);
    expect(within(page).getAllByText(tidy(explanation.explanation))).toHaveLength(1);
    expect(page).toHaveTextContent('your saved gross pay is RM 4,000.00');             // grouped in the paragraph too
    expect(within(page).queryByRole('list', { name: 'Explanation' })).not.toBeInTheDocument();
    expect(within(page).queryByRole('list', { name: 'Saved figures cited' })).not.toBeInTheDocument();
    expect(within(page).getByText('Gross pay').nextSibling).toHaveTextContent('RM 4,000.00');
    expect(within(page).getByText(/Net pay: RM 3,482\.35/)).toBeInTheDocument();
  });

  it('shows the same neutral message for an unavailable payslip and none of the explanation', async () => {
    mockApi(routes(() => ({ status: 404, body: { title: 'Not Found', detail: 'This payslip is not available.' } })));
    const user = start('/payslips');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'View details for 2026-01' }));
    await user.click(await screen.findByRole('link', { name: 'Explain my pay' }));
    expect(await screen.findByText('This payslip is not available.')).toBeInTheDocument();
    expect(screen.queryByText(/Sample explanation/)).not.toBeInTheDocument();
    expect(screen.queryByText(/Net pay/)).not.toBeInTheDocument();
  });

  const detailCalls = (calls: { key: string }[]) => calls.filter((c) => /\/api\/me\/payslips\/[^/]+(\/explanation)?$/.test(c.key.split(' ')[1]));

  it('shows the neutral message for a malformed explanation link and makes no detail request', async () => {
    for (const bad of ['run-1', '%20', 'not-a-uuid', '3f2b8c1e-5d4a-4e7b-9a10-2c6d8e0f1a2', '..%2Fx']) {
      const calls = mockApi(routes(() => ({ status: 200, body: explanation })));
      const user = start('/payslips');
      await signIn(user);
      await screen.findByText('2026-01');
      await open(`/payslips/${bad}/explanation`);
      expect(await screen.findByText('This payslip is not available.')).toBeInTheDocument();
      expect(screen.queryByText(/Sample explanation/)).not.toBeInTheDocument();
      expect(detailCalls(calls)).toEqual([]);
      vi.unstubAllGlobals();
      document.body.innerHTML = '';
      setAccessToken(null);
    }
  });

  it("ignores a payslip query string that is malformed or not in the caller's own list, and reopens a listed one", async () => {
    const other = '9a8b7c6d-1111-4222-8333-444455556666';
    for (const q of ['run-1', 'not-a-uuid', other]) {
      const calls = mockApi(routes(() => ({ status: 200, body: explanation })));
      const user = start('/payslips');
      await signIn(user);
      await screen.findByText('2026-01');
      await open(`/nowhere`);
      await open(`/payslips?payslip=${q}`);
      await screen.findByText('2026-01');
      expect(screen.queryByRole('heading', { name: 'Payslip details' })).not.toBeInTheDocument();
      expect(detailCalls(calls)).toEqual([]);
      vi.unstubAllGlobals();
      document.body.innerHTML = '';
      setAccessToken(null);
    }
    const calls = mockApi(routes(() => ({ status: 200, body: explanation })));
    const user = start('/payslips');
    await signIn(user);
    await screen.findByText('2026-01');
    await open(`/nowhere`);
    await open(`/payslips?payslip=${RUN}`);
    expect(await screen.findByRole('heading', { name: 'Payslip details' })).toBeInTheDocument();
    expect(detailCalls(calls).map((c) => c.key)).toEqual([`GET /api/me/payslips/${RUN}`]);
  });
});

describe('Why did my net pay change? (selected month minus a chosen comparison month)', () => {
  const FEB = '3f2b8c1e-5d4a-4e7b-9a10-2c6d8e0f1a23';
  const JAN = '7a1c9d20-8b3e-4f56-a7c8-90d1e2f3a4b5';
  const line = (kind: string, code: string, label: string, previous: string, selected: string, change: string, changed: boolean) =>
    ({ kind, code, label, previous, selected, change, changed });
  const comparison = (over: Record<string, unknown> = {}) => ({
    selected: { runId: FEB, wageMonth: '2026-02' }, comparison: { runId: JAN, wageMonth: '2026-01' },
    direction: 'Changes are the selected payslip minus the comparison payslip.',
    source: 'These figures come from your saved payroll results, not from current employee data.',
    explanation: 'Your saved net pay is RM 3482.35 in 2026-02 and RM 3482.35 in 2026-01. These saved amounts differ: Basic pay payable +100.00; PCB (monthly tax deduction) +100.00. '
      + 'They offset each other, so net pay did not change. The saved results do not record why an amount changed, so no cause is given.',
    components: [
      line('EARNING', 'basicPayable', 'Basic pay payable', '4000.00', '4100.00', '+100.00', true),
      line('EARNING', 'overtimePay', 'Overtime pay', '0.00', '0.00', '0.00', false),
      line('DEDUCTION', 'epf', 'EPF', '440.00', '440.00', '0.00', false),
      line('DEDUCTION', 'pcb', 'PCB (monthly tax deduction)', '50.00', '150.00', '+100.00', true),
    ],
    totals: [line('TOTAL', 'gross', 'Gross pay', '4000.00', '4100.00', '+100.00', true), line('TOTAL', 'totalDeductions', 'Total deductions', '517.65', '617.65', '+100.00', true)],
    net: line('NET', 'netPay', 'Net pay', '3482.35', '3482.35', '0.00', false),
    sample: 'Sample explanation — no AI model called.', ...over,
  });
  const months = () => list(summary({ runId: FEB, wageMonth: '2026-02' }), summary({ runId: JAN, wageMonth: '2026-01' }));
  const routes = (handler: () => { status: number; body: unknown }) => ({
    ...base,
    'GET /api/me/payslips': months,
    [`GET /api/me/payslips/${FEB}`]: () => ({ status: 200, body: { ...slip, runId: FEB, wageMonth: '2026-02' } }),
    [`GET /api/me/payslips/${JAN}`]: () => ({ status: 200, body: { ...slip, runId: JAN } }),
    [`GET /api/me/payslips/${FEB}/compare/${JAN}`]: handler,
  });
  const compareCalls = (calls: { key: string }[]) => calls.filter((c) => c.key.includes('/compare/')).map((c) => c.key);

  it('needs an explicit choice of month, shows both months, the direction, signed changes even when they offset, and links back to both payslips', async () => {
    const calls = mockApi(routes(() => ({ status: 200, body: comparison() })));
    const user = start('/payslips');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'View details for 2026-02' }));
    // Nothing is chosen for the caller: the action is disabled until they pick a month, and the selected month is not offered.
    const chooser = await screen.findByLabelText('Compare with');
    expect(screen.getByRole('button', { name: 'Why did my net pay change?' })).toBeDisabled();
    expect(within(chooser).queryByRole('option', { name: '2026-02' })).not.toBeInTheDocument();
    expect(compareCalls(calls.map((c) => ({ key: c.key })))).toEqual([]);
    await user.selectOptions(chooser, JAN);
    await user.click(screen.getByRole('link', { name: 'Why did my net pay change?' }));

    expect(await screen.findByRole('heading', { name: 'Why did my net pay change?' })).toBeInTheDocument();
    const page = screen.getByRole('heading', { name: 'Why did my net pay change?' }).closest('section')!;
    // The heading is static; the figures arrive with the response. Wait for them before asserting synchronously (a busy machine made this race).
    expect(await screen.findByRole('note')).toHaveTextContent('Based on saved payroll figures');
    await within(page).findByText('Selected month');
    expect(within(page).getByText('Selected month').nextSibling).toHaveTextContent('2026-02');
    expect(within(page).getByText('Comparison month').nextSibling).toHaveTextContent('2026-01');
    expect(within(page).getByText('Changes are the selected payslip minus the comparison payslip.')).toBeInTheDocument();
    expect(within(page).getByText(/come from your saved payroll results/)).toBeInTheDocument();
    // Offsetting: net pay is flat, yet both changed components are shown with their exact previous, selected and signed values.
    expect(within(page).getByText('Net pay change').nextSibling).toHaveTextContent('RM 0.00 (no change)');
    const basic = within(page).getByRole('row', { name: /Basic pay payable/ });
    expect(basic).toHaveTextContent('RM 4,000.00'); expect(basic).toHaveTextContent('RM 4,100.00'); expect(basic).toHaveTextContent('+RM 100.00 (changed)');
    const pcb = within(page).getByRole('row', { name: /PCB/ });
    expect(pcb).toHaveTextContent('RM 50.00'); expect(pcb).toHaveTextContent('RM 150.00'); expect(pcb).toHaveTextContent('+RM 100.00 (changed)');
    expect(within(page).getByRole('row', { name: /^EPF/ })).toHaveTextContent('RM 0.00 (no change)');
    expect(within(page).getByRole('row', { name: /Net pay/ })).toHaveTextContent('RM 0.00 (no change)');
    expect(page).toHaveTextContent('so no cause is given');
    expect(compareCalls(calls.map((c) => ({ key: c.key })))).toEqual([`GET /api/me/payslips/${FEB}/compare/${JAN}`]);

    // Navigation back to both authorized payslips.
    await user.click(screen.getByRole('link', { name: 'View January payslip' }));
    expect(await screen.findByRole('heading', { name: 'Payslip details' })).toBeInTheDocument();
    expect(calls.some((c) => c.key === `GET /api/me/payslips/${JAN}`)).toBe(true);
    await user.click(screen.getByRole('button', { name: 'View details for 2026-02' }));
    await open(`/payslips/${FEB}/compare/${JAN}`);
    await user.click(await screen.findByRole('link', { name: 'Back to February payslip' }));
    expect(await screen.findByRole('heading', { name: 'Payslip details' })).toBeInTheDocument();
    expect(calls.some((c) => c.key === `GET /api/me/payslips/${FEB}`)).toBe(true);
  });

  it('shows a real net-pay change with its sign for two distinct months', async () => {
    const c = comparison({
      net: line('NET', 'netPay', 'Net pay', '3482.35', '3582.35', '+100.00', true),
      explanation: 'Your saved net pay is RM 3582.35 in 2026-02 and RM 3482.35 in 2026-01: a change of +100.00 (higher in the selected month).',
    });
    mockApi(routes(() => ({ status: 200, body: c })));
    const user = start('/payslips');
    await signIn(user);
    await open(`/payslips/${FEB}/compare/${JAN}`);
    expect(await screen.findByText('Net pay change')).toBeInTheDocument();
    expect(screen.getByText('Net pay change').nextSibling).toHaveTextContent('+RM 100.00 (changed)');
    expect(screen.getByRole('row', { name: /Net pay/ })).toHaveTextContent('RM 3,482.35');
    expect(screen.getByRole('row', { name: /Net pay/ })).toHaveTextContent('RM 3,582.35');
  });

  it('shows the neutral message and no figures or payslip links when the server refuses, and for malformed or identical ids', async () => {
    const calls = mockApi(routes(() => ({ status: 404, body: { title: 'Not found', detail: 'This payslip is not available.' } })));
    const user = start('/payslips');
    await signIn(user);
    await open(`/payslips/${FEB}/compare/${JAN}`);
    expect(await screen.findByText('This payslip is not available.')).toBeInTheDocument();
    expect(screen.queryByText(/Sample explanation/)).not.toBeInTheDocument();
    expect(screen.queryByText(/RM /)).not.toBeInTheDocument();
    expect(screen.queryByRole('link', { name: /Back to the (selected|comparison) payslip/ })).not.toBeInTheDocument();
    expect(compareCalls(calls)).toEqual([`GET /api/me/payslips/${FEB}/compare/${JAN}`]);
    for (const bad of [`run-1/compare/${JAN}`, `${FEB}/compare/not-a-uuid`, `${FEB}/compare/${FEB}`, `%20/compare/%20`]) {
      await open(`/payslips/${bad}`);
      expect(await screen.findByText('This payslip is not available.')).toBeInTheDocument();
      expect(screen.queryByText(/RM /)).not.toBeInTheDocument();
    }
    // Only the one well-formed, distinct pair ever reached the API.
    expect(compareCalls(calls)).toHaveLength(1);
  });

  it('starts a different pair with fresh state: no previous figures or payslip links while pending, then the neutral message and the generic link on a 404', async () => {
    const MAR = '5c4d3e2f-1a0b-4c9d-8e7f-6a5b4c3d2e1f';
    let release: (r: { status: number; body: unknown }) => void = () => {};
    const pending = new Promise<{ status: number; body: unknown }>((resolve) => { release = resolve; });
    const calls = mockApi({
      ...routes(() => ({ status: 200, body: comparison() })),
      [`GET /api/me/payslips/${MAR}/compare/${JAN}`]: () => pending,
    });
    const user = start('/payslips');
    await signIn(user);
    await open(`/payslips/${FEB}/compare/${JAN}`);
    expect(await screen.findByText('Net pay change')).toBeInTheDocument();
    // Back returns to the payslip the question was asked from; the other action opens the comparison month's own payslip.
    expect(screen.getByRole('link', { name: 'Back to February payslip' })).toHaveAttribute('href', `/payslips?payslip=${FEB}`);
    expect(screen.getByRole('link', { name: 'View January payslip' })).toHaveAttribute('href', `/payslips?payslip=${JAN}`);
    expect(screen.getByRole('heading', { level: 1, name: 'Why did my net pay change?' }).parentElement).toContainElement(screen.getByRole('navigation', { name: 'Payslips in this comparison' }));

    // Straight to a different valid pair, whose response is still pending: nothing from the first pair may remain.
    await open(`/payslips/${MAR}/compare/${JAN}`);
    await waitFor(() => expect(calls.some((c) => c.key === `GET /api/me/payslips/${MAR}/compare/${JAN}`)).toBe(true));
    expect(screen.queryByText('Net pay change')).not.toBeInTheDocument();
    expect(screen.queryByText(/RM /)).not.toBeInTheDocument();
    expect(screen.queryByText(/Sample explanation/)).not.toBeInTheDocument();
    expect(screen.queryByRole('link', { name: /Back to the (selected|comparison) payslip/ })).not.toBeInTheDocument();

    await act(async () => { release({ status: 404, body: { title: 'Not found', detail: 'This payslip is not available.' } }); });
    expect(await screen.findByText('This payslip is not available.')).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'Back to my payslips' })).toHaveAttribute('href', '/payslips');
    expect(screen.queryByText(/RM /)).not.toBeInTheDocument();
    expect(screen.queryByRole('link', { name: /Back to the (selected|comparison) payslip/ })).not.toBeInTheDocument();
  });
});

describe('Explain my pay (asynchronous: POST queues, bounded polling, persisted result)', () => {
  const RUN = '3f2b8c1e-5d4a-4e7b-9a10-2c6d8e0f1a23';
  const EXPLAIN = `/api/me/payslips/${RUN}/explanation`;
  const saved = {
    runId: RUN, wageMonth: '2026-01', status: 'Paid',
    explanation: 'For 2026-01, your saved gross pay is RM 4000.00. Your saved net pay is RM 3482.35.',
    earnings: [{ code: 'basicPayable', label: 'Basic pay payable', amount: '4000.00' }],
    deductions: [{ code: 'epf', label: 'EPF', amount: '440.00' }],
    gross: '4000.00', totalDeductions: '517.65', netPay: '3482.35', sample: 'Sample explanation — no AI model called.',
  };
  const ACCEPTED = 'AI-assisted explanation — a provider chose which saved figures to show. The wording, amounts and links come from your saved payslip.';
  const FALLBACK = 'Saved breakdown — a provider was asked but its answer was not used.';
  const done = {
    ...saved, sample: ACCEPTED, jobState: 'SUCCEEDED',
    explanation: 'Net pay for 2026-01: Net pay RM 3482.35.',
    statements: [{ type: 'NET_PAY_SUMMARY', text: 'Net pay for 2026-01: Net pay RM 3482.35.',
      evidence: [{ id: 'total.net', label: 'Net pay', amount: '3482.35', link: `/payslips?payslip=${RUN}` }] }],
  };
  const routes = (extra: Record<string, () => { status: number; body: unknown }>) => ({
    ...base,
    'GET /api/me/payslips': () => list(summary({ runId: RUN })),
    [`GET /api/me/payslips/${RUN}`]: () => ({ status: 200, body: { ...slip, runId: RUN } }),
    ...extra,
  });
  const explainCalls = (calls: { key: string }[], method: string) => calls.filter((c) => c.key === `${method} ${EXPLAIN}`).length;
  const noteText = () => screen.getByRole('note').textContent;

  it('answers what changed first, as sentences, and keeps the details closed until asked', async () => {
    const changes = ['You took home RM 49.79 more than in January 2026, mainly because of overtime.', 'Your basic pay stayed at RM 3,500.00.'];
    mockApi(routes({ [`GET ${EXPLAIN}`]: () => ({ status: 200, body: { ...saved, jobState: 'UNAVAILABLE', changes } }) }));
    const user = start(`/payslips/${RUN}/explanation`);
    await signIn(user);
    const section = (await screen.findByRole('heading', { name: 'What changed' })).closest('section')!;
    expect(section).toHaveTextContent(changes[0]);
    expect(section).toHaveTextContent(changes[1]);
    expect(section).toHaveTextContent('not by AI');
    const details = screen.getByText('Details behind your pay').closest('details')!;
    expect(details.open).toBe(false);
    await user.click(screen.getByText('Details behind your pay'));
    expect(details.open).toBe(true);
  });

  it('shows no button and makes no POST when the feature is unavailable (the default sample experience)', async () => {
    const calls = mockApi(routes({ [`GET ${EXPLAIN}`]: () => ({ status: 200, body: { ...saved, jobState: 'UNAVAILABLE' } }) }));
    const user = start(`/payslips/${RUN}/explanation`);
    await signIn(user);
    expect(await screen.findByText(/Net pay: RM 3,482\.35/)).toBeInTheDocument();
    expect(noteText()).toBe('Based on your saved payslip');
    expect(screen.queryByRole('button', { name: /AI-assisted/ })).not.toBeInTheDocument();
    expect(screen.queryByRole('status')).not.toBeInTheDocument();
    expect(explainCalls(calls, 'POST')).toBe(0);
    expect(explainCalls(calls, 'GET')).toBe(1);
  });

  it('shows the saved breakdown immediately, queues once on click, polls boundedly and then shows the persisted result', async () => {
    let state: 'NOT_REQUESTED' | 'QUEUED' | 'DONE' = 'NOT_REQUESTED';
    let polls = 0;
    const calls = mockApi(routes({
      [`GET ${EXPLAIN}`]: () => {
        if (state !== 'NOT_REQUESTED') polls += 1;
        if (state === 'QUEUED' && polls >= 3) state = 'DONE';
        return { status: 200, body: state === 'DONE' ? done : { ...saved, jobState: state } };
      },
      [`POST ${EXPLAIN}`]: () => { state = 'QUEUED'; return { status: 202, body: { ...saved, jobState: 'QUEUED' } }; },
    }));
    const user = start(`/payslips/${RUN}/explanation`);
    await signIn(user);
    expect(await screen.findByText(/Net pay: RM 3,482\.35/)).toBeInTheDocument();                // the saved breakdown, before anything is requested
    expect(screen.getByText(tidy(saved.explanation))).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Get an AI-assisted explanation' }));
    expect(await screen.findByRole('status')).toHaveTextContent('Your explanation is being prepared');
    expect(screen.getByText(/Net pay: RM 3,482\.35/)).toBeInTheDocument();                       // still visible while waiting
    expect(await screen.findByText('Net pay for 2026-01: Net pay RM 3,482.35.')).toBeInTheDocument();
    expect(noteText()).toBe(ACCEPTED);
    expect(screen.queryByRole('status')).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Get an AI-assisted explanation' })).not.toBeInTheDocument();
    const after = calls.length;
    await new Promise((r) => setTimeout(r, 120));                                                // polling has stopped
    expect(calls.length).toBe(after);
    expect(explainCalls(calls, 'POST')).toBe(1);
  });

  it('stops polling at the attempt limit, says so, and offers a manual check that resumes', async () => {
    let finished = false;
    const calls = mockApi(routes({
      [`GET ${EXPLAIN}`]: () => ({ status: 200, body: finished ? done : { ...saved, jobState: 'QUEUED' } }),
    }));
    const user = start(`/payslips/${RUN}/explanation`);
    await signIn(user);
    expect(await screen.findByText(/taking longer than usual/)).toBeInTheDocument();
    expect(explainCalls(calls, 'GET')).toBe(1 + explanationPolling.maxAttempts);                 // the load plus a bounded number of polls
    await new Promise((r) => setTimeout(r, 120));
    expect(explainCalls(calls, 'GET')).toBe(1 + explanationPolling.maxAttempts);                 // and no more
    finished = true;
    await user.click(screen.getByRole('button', { name: 'check again' }));
    expect(await screen.findByText('Net pay for 2026-01: Net pay RM 3,482.35.')).toBeInTheDocument();
    expect(explainCalls(calls, 'POST')).toBe(0);                                                 // returning never queues anything by itself
  });

  it('shows a saved result when the employee returns, with no POST and no polling', async () => {
    const calls = mockApi(routes({ [`GET ${EXPLAIN}`]: () => ({ status: 200, body: done }) }));
    const user = start(`/payslips/${RUN}/explanation`);
    await signIn(user);
    expect(await screen.findByText('Net pay for 2026-01: Net pay RM 3,482.35.')).toBeInTheDocument();
    expect(screen.getByText(/^Net pay: RM 3,482\.35$/, { selector: 'strong' })).toBeInTheDocument();   // the saved breakdown is still there
    await new Promise((r) => setTimeout(r, 120));
    expect(explainCalls(calls, 'GET')).toBe(1);
    expect(explainCalls(calls, 'POST')).toBe(0);
  });

  it('shows the saved breakdown with the fallback label and no statements for a terminal fallback', async () => {
    mockApi(routes({ [`GET ${EXPLAIN}`]: () => ({ status: 200, body: { ...saved, sample: FALLBACK, jobState: 'FALLBACK' } }) }));
    const user = start(`/payslips/${RUN}/explanation`);
    await signIn(user);
    expect(await screen.findByText(tidy(saved.explanation))).toBeInTheDocument();
    expect(noteText()).toBe(FALLBACK);
    expect(screen.queryByRole('button', { name: /AI-assisted/ })).not.toBeInTheDocument();
    expect(screen.queryByRole('status')).not.toBeInTheDocument();
  });

  it('shows the neutral message when the POST or a poll is refused with the neutral 404, and stops polling', async () => {
    const calls = mockApi(routes({
      [`GET ${EXPLAIN}`]: () => ({ status: 200, body: { ...saved, jobState: 'NOT_REQUESTED' } }),
      [`POST ${EXPLAIN}`]: () => ({ status: 404, body: { title: 'Not found', detail: 'This payslip is not available.' } }),
    }));
    const user = start(`/payslips/${RUN}/explanation`);
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'Get an AI-assisted explanation' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('This payslip is not available.');
    expect(explainCalls(calls, 'GET')).toBe(1);
  });
});
