import { screen, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { setAccessToken } from './api';
import { figure, statementHeading } from './pages/PayslipExplanationPage';
import { employee, loginAs, mockApi, open, signIn, start } from './test-harness';
import type { ExplanationEvidence, PayslipExplanation } from './types';

afterEach(() => {
  vi.unstubAllGlobals();
  setAccessToken(null);
});

const RUN = '3f2b8c1e-5d4a-4e7b-9a10-2c6d8e0f1a23';
const link = `/payslips?payslip=${RUN}`;
const ev = (over: Partial<ExplanationEvidence>): ExplanationEvidence => ({ id: 'x', label: 'X', amount: '1', link, ...over });

describe('how a cited value is shown', () => {
  it('shows money as RM, a day count as days, minutes as minutes and keeps the sign of a difference', () => {
    expect(figure(ev({ unit: 'MYR', amount: '3483.87' }))).toBe('RM 3,483.87');
    expect(figure(ev({ amount: '3483.87' }))).toBe('RM 3,483.87');                 // an older server sent money only
    expect(figure(ev({ unit: 'MYR', amount: '-341.86' }))).toBe('-RM 341.86');
    expect(figure(ev({ unit: 'MYR', amount: '+100.97' }))).toBe('+RM 100.97');
    expect(figure(ev({ unit: 'DAYS', amount: '27' }))).toBe('27 days');
    expect(figure(ev({ unit: 'DAYS', amount: '1' }))).toBe('1 day');
    expect(figure(ev({ unit: 'MINUTES', amount: '210' }))).toBe('210 minutes');
    expect(figure(ev({ unit: 'COUNT', amount: '2' }))).toBe('2');
  });
});

describe('what each point is about', () => {
  it('gives every known kind of statement a descriptive heading, and an unknown kind a neutral one, never a code name', () => {
    expect(statementHeading('BASIC_PAY_DERIVATION')).toBe('How your basic pay was worked out');
    expect(statementHeading('PCB_CONTEXT')).toBe('Your monthly tax deduction (PCB)');
    expect(statementHeading('NET_PAY_SUMMARY')).toBe('Your net pay');
    expect(statementHeading('SOMETHING_NEW')).toBe('About your pay');
  });
});

describe('the insights on Explain my pay', () => {
  const view: PayslipExplanation = {
    runId: RUN, wageMonth: '2026-03', status: 'Paid',
    explanation: 'For 2026-03, your saved gross pay is RM 3,584.84, made up of Basic pay payable RM 3,483.87, Overtime pay RM 100.97.',
    earnings: [{ code: 'basicPayable', label: 'Basic pay payable', amount: '3483.87' }],
    deductions: [{ code: 'epf', label: 'EPF', amount: '395.00' }],
    gross: '3584.84', totalDeductions: '544.35', netPay: '3040.49', sample: 'Sample explanation — no AI model called.', jobState: 'NOT_REQUESTED',
    insights: [
      { type: 'DAYS_SUMMARY', text: 'In 2026-03 you had 19 scheduled working days.', evidence: [ev({ id: 'days.paid', label: 'Paid working days', amount: '18', unit: 'DAYS' })] },
      { type: 'OVERTIME_SUMMARY', text: 'Overtime pay of RM 100.97 is for 210 minutes (3 hours 30 minutes).',
        evidence: [ev({ id: 'ot.minutes', label: 'Approved overtime', amount: '210', unit: 'MINUTES' }), ev({ id: 'earn.overtimePay', label: 'Overtime pay', amount: '100.97', unit: 'MYR' })] },
      { type: 'MONTH_COMPARISON', text: 'Net pay is RM 3040.49 in 2026-03.',
        evidence: [ev({ id: 'cmp.netChange', label: 'Change in net pay', amount: '-341.86', unit: 'MYR', link: 'https://example.invalid/steal' })] },
    ],
  };

  async function show(body: PayslipExplanation) {
    mockApi({ 'POST /api/auth/login': loginAs(employee), [`GET /api/me/payslips/${RUN}/explanation`]: () => ({ status: 200, body }) });
    const user = start('/payslips');
    await signIn(user);
    await open(`/payslips/${RUN}/explanation`);
    return (await screen.findByRole('heading', { name: 'Explain my pay' })).closest('section')!;
  }

  it('lists the server-written points with each cited value in its own unit, with no AI model involved', async () => {
    const page = await show(view);
    const insights = await within(page).findByRole('list', { name: 'Insights' });
    expect(within(page).getByRole('heading', { name: 'What your saved payslip shows' })).toBeInTheDocument();
    expect(within(insights).getByText('In 2026-03 you had 19 scheduled working days.')).toBeInTheDocument();
    expect(within(insights).getByRole('heading', { name: 'Working days and leave' })).toBeInTheDocument();
    expect(within(insights).getByRole('heading', { name: 'Overtime you were paid for' })).toBeInTheDocument();
    expect(within(insights).getByText('Saved figures behind this point (2)')).toBeInTheDocument();
    const cited = within(insights).getAllByRole('list', { name: 'Saved figures behind this point' });
    expect(cited[0]).toHaveTextContent('Paid working days: 18 days');
    expect(cited[1]).toHaveTextContent('Approved overtime: 210 minutes');
    expect(cited[1]).toHaveTextContent('Overtime pay: RM 100.97');
    expect(cited[2]).toHaveTextContent('Change in net pay: -RM 341.86');
    expect(page).not.toHaveTextContent('210 days');
    expect(page).not.toHaveTextContent('RM 18');
    expect(screen.getByRole('note')).toHaveTextContent('Based on your saved payslip');
    // The paragraph and the saved breakdown are still there.
    expect(page).toHaveTextContent(view.explanation);
    expect(within(page).getByText('EPF').nextSibling).toHaveTextContent('RM 395.00');
    // Only this payslip's own route is a link; a foreign link from the response is text.
    // One link to the payslip per point, not one per figure; a foreign link from the response is neither a link nor a card link.
    expect(within(cited[0].closest('li')!).getAllByRole('link', { name: 'View in payslip' })).toHaveLength(1);
    expect(within(cited[0]).queryByRole('link')).not.toBeInTheDocument();
    expect(within(cited[2].closest('li')!).queryByRole('link')).not.toBeInTheDocument();
    expect(page.querySelector('a[href*="example.invalid"]')).toBeNull();
  });

  it('follows the earlier month\'s own payslip link in a comparison, and no other', async () => {
    const OTHER = '9a8b7c6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d';
    const page = await show({ ...view, insights: [{ type: 'MONTH_COMPARISON', text: 'Net pay is RM 3040.49.', evidence: [
      ev({ id: 'total.net', label: 'Net pay in 2026-03', amount: '3040.49', unit: 'MYR' }),
      ev({ id: 'prev.net', label: 'Net pay in 2026-02', amount: '3382.35', unit: 'MYR', link: `/payslips?payslip=${OTHER}` }),
      ev({ id: 'cmp.netChange', label: 'Change in net pay', amount: '-341.86', unit: 'MYR' }),
      ev({ id: 'x', label: 'Elsewhere', amount: '1.00', unit: 'MYR', link: '/employees' }),
    ] }] });
    const cited = await within(page).findByRole('list', { name: 'Saved figures behind this point' });
    const card = cited.closest('li')!;
    // This payslip once, the earlier month's own payslip once (on its figure), and the comparison once; a foreign link stays text.
    expect(within(card).getAllByRole('link', { name: 'View in payslip' }).map((l) => l.getAttribute('href'))).toEqual([link]);
    expect(within(cited).getAllByRole('link', { name: 'View earlier payslip' }).map((l) => l.getAttribute('href'))).toEqual([`/payslips?payslip=${OTHER}`]);
    expect(within(cited).getByText(/Elsewhere/).closest('li')!.querySelector('a')).toBeNull();
    expect(within(card).getAllByRole('link', { name: 'Compare the two months' }).map((l) => l.getAttribute('href')))
      .toEqual([`/payslips/${RUN}/compare/${OTHER}`]);
    // Net pay and its change from the previous month lead the page, with the comparison one click away; no cause is claimed.
    const hero = page.querySelector('.figure-hero')!;
    expect(hero).toHaveTextContent('Net pay: RM 3,040.49');
    expect(hero).toHaveTextContent('Change from 2026-02');
    expect(hero).not.toHaveTextContent(/because|due to|caused/i);
    expect(within(hero as HTMLElement).getByRole('link', { name: 'Compare the two months' })).toHaveAttribute('href', `/payslips/${RUN}/compare/${OTHER}`);
  });

  it('shows no insights section for a response without any (an older server, or nothing to say)', async () => {
    const page = await show({ ...view, insights: undefined });
    await within(page).findByText('Saved earnings');
    expect(within(page).queryByRole('list', { name: 'Insights' })).not.toBeInTheDocument();
    expect(within(page).queryByRole('heading', { name: 'What your saved payslip shows' })).not.toBeInTheDocument();
  });

  it('keeps a stored AI statement list as it was and shows the insights beside it', async () => {
    const page = await show({
      ...view, sample: 'AI-assisted explanation — an Amazon Bedrock model chose which saved figures to show. The wording, amounts and links come from your saved payslip, not from the model.',
      statements: [{ type: 'NET_PAY_SUMMARY', text: 'Net pay for 2026-03: Net pay RM 3040.49.', evidence: [ev({ id: 'total.net', label: 'Net pay', amount: '3040.49' })] }],
      jobState: 'SUCCEEDED',
    });
    expect(await within(page).findByRole('list', { name: 'Explanation' })).toHaveTextContent('Net pay for 2026-03: Net pay RM 3,040.49.');
    expect(within(page).getByRole('list', { name: 'Insights' })).toBeInTheDocument();
  });
});
