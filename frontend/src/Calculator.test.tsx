import { act, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { setAccessToken } from './api';
import { defaultMonth, rm } from './pages/calculator/format';
import { admin, count, employee, loginAs, mockApi, officer, only, open, signIn, start, type Handler, type Reply } from './test-harness';
import type { CalculatorComparison, CalculatorDefaults, CalculatorResult, CalculatorScenario } from './types';

beforeEach(() => setAccessToken(null));
afterEach(() => vi.unstubAllGlobals());

const month = defaultMonth(new Date());

const scenario = (salary = '4000.00'): CalculatorScenario => ({
  month, dateOfBirth: '1995-05-15', joinDate: '2025-03-03', lastWorkingDay: null,
  salaries: [{ effectiveFrom: '2025-03-03', monthlyBasic: salary }], classifications: [{ effectiveFrom: '2025-03-03', classification: 'STANDARD_NON_MANUAL' }],
  companyHolidays: [], unclassifiedHolidayDates: [], substituteDates: [], leave: [], overtime: [],
  act4History: { type: 'NO_PRIOR', date: null }, act800History: { type: 'UNKNOWN', date: null },
  tax: { residency: 'RESIDENT', marital: 'SINGLE', dependants: 'NONE', noOtherItems: true },
  yearToDate: { gross: '0.00', epf: '0.00', pcb: '0.00' },
});

const defaults = (source: 'PERSONAL' | 'SYNTHETIC' = 'PERSONAL', salary = '4000.00'): CalculatorDefaults => ({
  source,
  scenario: scenario(salary),
  provenance: [
    { field: 'salaries', label: 'Basic salary', source, note: null },
    { field: 'companyHolidays', label: 'Holiday calendar', source: 'COMPANY', note: null },
    { field: 'yearToDate', label: 'Year to date', source: 'UNAVAILABLE', note: 'Assumed 0.00.' },
  ],
  notes: ['A synthetic test note.'],
});

const result = (net: string | null): CalculatorResult => ({
  status: net === null ? 'UNSUPPORTED' : 'SUPPORTED',
  reasons: net === null ? [{ component: 'PCB', message: 'Declare tax residency to calculate PCB.' }] : [],
  earnings: [], gross: net, deductions: [], totalDeductions: net && '0.00', netPay: net, employer: [], employerContributions: net && '0.00',
  totalEmployerCost: net,
  basis: {
    calendarDaysInMonth: 31, eligibleCalendarDays: 31, scheduledWorkingDays: 22, paidWorkingDays: 22, annualLeaveDays: 0,
    unpaidWorkingDays: 0, overtimeMinutes: 0, rules: [], assumptions: ['No other income.'],
  },
});

const comparison = (net: string | null, change: string | null, base = '3500.00'): CalculatorComparison => ({
  baseline: result(base),
  scenario: result(net),
  differences: [
    { key: 'netPay', label: 'Net pay', group: 'TOTAL', baseline: base, scenario: net, change },
    { key: 'epf', label: 'Employee EPF', group: 'DEDUCTION', baseline: '440.00', scenario: net && '429.00', change: net && '-11.00' },
  ],
});

const body = (init?: RequestInit) => JSON.parse(String(init?.body)) as { baseline: CalculatorScenario; scenario: CalculatorScenario };

/**
 * Answers by the scenario's salary: the higher figure only for the finished 5000.00, unchanged otherwise. A part-typed amount that
 * gets sent (typing stalled past the pause) must not produce the figure a test is waiting for.
 */
const answer: Handler = (init) => {
  const salary = body(init).scenario.salaries[0].monthlyBasic;
  return { status: 200, body: salary === '5000.00' ? comparison('1234567.80', '+1231067.80') : comparison('3500.00', '0.00') };
};

const DEFAULTS = 'GET /api/calculator/defaults';
const COMPARE = 'POST /api/calculator/compare';

async function visit(who = employee, routes: Record<string, Handler> = {}) {
  const calls = mockApi({
    'POST /api/auth/login': loginAs(who),
    [DEFAULTS]: () => ({ status: 200, body: defaults() }),
    [COMPARE]: answer,
    ...routes,
  });
  const user = start('/calculator');
  await signIn(user);
  await screen.findByRole('heading', { name: 'Payroll calculator' });
  return { calls, user };
}

const hero = () => document.querySelector('.figure-hero') as HTMLElement;
const salaryBox = () => screen.getByLabelText('Monthly basic salary (RM)');
const settled = () => waitFor(() => expect(hero()).toHaveTextContent('RM 3,500.00'));

async function retype(user: Awaited<ReturnType<typeof visit>>['user'], value: string) {
  await user.clear(salaryBox());
  await user.type(salaryBox(), value);
}

describe('money display', () => {
  it('groups digits in the server string without losing precision and keeps unavailable distinct from zero', () => {
    expect(rm('12345678901234567.89')).toBe('RM 12,345,678,901,234,567.89');
    expect(rm('-1000.00')).toBe('-RM 1,000.00');
    expect(rm(null)).toBe('Not available');
  });
});

describe('payroll calculator', () => {
  it.each([['employee', employee], ['payroll officer', officer], ['admin', admin]])('opens for the %s with the same screen', async (_, who) => {
    const { calls } = await visit(who);
    await settled();
    expect(screen.getByText('Estimate, not official payroll. Nothing is saved.')).toBeInTheDocument();
    expect(salaryBox()).toHaveValue('4000.00');
    expect(screen.getByText('PERSONAL baseline:')).toBeInTheDocument();
    expect(only(calls, `${DEFAULTS}?month=${month}`)).toHaveLength(1);
  });

  it('labels a synthetic baseline unmistakably, with provenance and assumptions', async () => {
    await visit(admin, { [DEFAULTS]: () => ({ status: 200, body: defaults('SYNTHETIC') }) });
    await settled();
    expect(screen.getByText('SYNTHETIC BASELINE: invented example figures.')).toBeInTheDocument();
    expect(hero()).toHaveTextContent('Synthetic baseline');
    for (const source of ['SYNTHETIC', 'COMPANY', 'UNAVAILABLE']) expect(screen.getByText(source)).toBeInTheDocument();
    expect(screen.getByText('Assumption, not on record: Year to date.')).toBeInTheDocument();
  });

  it('recompares on change, shows signed differences in words, and resets to the baseline', async () => {
    const { calls, user } = await visit();
    await settled();
    await retype(user, '5,000.00');
    await waitFor(() => expect(hero()).toHaveTextContent('RM 1,234,567.80'));
    expect(hero()).toHaveTextContent('▲ RM 1,231,067.80 higher');
    const sent = JSON.parse(only(calls, COMPARE).at(-1)!.body!) as { baseline: CalculatorScenario; scenario: CalculatorScenario };
    expect(sent.scenario.salaries[0].monthlyBasic).toBe('5000.00');
    expect(sent.baseline.salaries[0].monthlyBasic).toBe('4000.00');
    const deductions = screen.getByRole('table', { name: 'Employee deductions' });
    expect(within(deductions).getByText('▼ RM 11.00 lower')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Reset to baseline' }));
    expect(salaryBox()).toHaveValue('4000.00');
    await settled();
    expect(hero()).toHaveTextContent('No change');
  });

  it('keeps what is being typed when a part-typed amount is answered, and then shows the finished one', async () => {
    const { calls, user } = await visit();
    await settled();
    const lastSalary = () => (JSON.parse(only(calls, COMPARE).at(-1)!.body!) as { scenario: CalculatorScenario }).scenario.salaries[0].monthlyBasic;
    await retype(user, '5');
    await waitFor(() => expect(lastSalary()).toBe('5'));
    await waitFor(() => expect(hero().closest('[aria-busy]')).toHaveAttribute('aria-busy', 'false'));
    await user.type(salaryBox(), ',000.00');
    await waitFor(() => expect(hero()).toHaveTextContent('RM 1,234,567.80'));
    expect(lastSalary()).toBe('5000.00');
    expect(salaryBox()).toHaveValue('5,000.00');
  });

  it('adds overtime and unpaid leave from the main inputs', async () => {
    const { calls, user } = await visit();
    await settled();
    await user.click(screen.getByRole('button', { name: 'Add overtime' }));
    await user.click(screen.getByRole('button', { name: 'Add unpaid leave' }));
    await waitFor(() => {
      const sent = JSON.parse(only(calls, COMPARE).at(-1)!.body!) as { scenario: CalculatorScenario };
      expect(sent.scenario.overtime).toEqual([{ workDate: `${month}-01`, minutes: 60 }]);
      expect(sent.scenario.leave).toEqual([{ kind: 'UNPAID', start: `${month}-01`, end: `${month}-01` }]);
    });
  });

  it('shows each dated classification and sends an added change', async () => {
    const { calls, user } = await visit();
    await settled();
    await user.click(screen.getByText('Employment and salary dates'));
    expect(screen.getByLabelText('Classification effective from')).toHaveValue('2025-03-03');
    await user.click(screen.getByRole('button', { name: 'Add classification change' }));
    await user.selectOptions(screen.getAllByLabelText('Occupational classification')[1], 'MANUAL_LABOUR');
    await waitFor(() => {
      const sent = JSON.parse(only(calls, COMPARE).at(-1)!.body!) as { baseline: CalculatorScenario; scenario: CalculatorScenario };
      expect(sent.scenario.classifications).toEqual([
        { effectiveFrom: '2025-03-03', classification: 'STANDARD_NON_MANUAL' },
        { effectiveFrom: `${month}-15`, classification: 'MANUAL_LABOUR' },
      ]);
      expect(sent.baseline.classifications).toHaveLength(1);
    });
  });

  it('states what is incomplete and shows no figures', async () => {
    const { calls, user } = await visit();
    await settled();
    const before = count(calls, COMPARE);
    await user.clear(salaryBox());
    expect(screen.getByText('Incomplete: no figures yet.')).toBeInTheDocument();
    expect(hero()).toBeNull();
    expect(count(calls, COMPARE)).toBe(before);
  });

  it('shows the reasons for an unsupported scenario and no invented zero', async () => {
    await visit(employee, { [COMPARE]: () => ({ status: 200, body: comparison(null, null) }) });
    expect(await screen.findByText('This scenario cannot be calculated')).toBeInTheDocument();
    expect(screen.getByText(/Declare tax residency/)).toBeInTheDocument();
    expect(hero()).toHaveTextContent('Not calculated');
    expect(hero()).toHaveTextContent('Not available');
    expect(hero()).not.toHaveTextContent('RM 0.00');
  });

  it('puts server field errors beside their inputs, opens the group, and lists any with no input', async () => {
    const { user } = await visit(employee, {
      [COMPARE]: (init) => body(init).scenario.salaries[0].monthlyBasic === '4000.00' ? answer(init) : {
        status: 400,
        body: {
          title: 'Validation failed', detail: 'Check the inputs.',
          errors: { 'scenario.salaries[0].monthlyBasic': 'Must be greater than zero.', 'scenario.joinDate': 'Join date is too late.', 'scenario.overtime': 'Too many lines.' },
        },
      },
    });
    await settled();
    await retype(user, '-1');
    expect(await screen.findByText('Must be greater than zero.')).toBeInTheDocument();
    expect(salaryBox()).toHaveAttribute('aria-invalid', 'true');
    expect(salaryBox()).toHaveAccessibleDescription(/Must be greater than zero\./);
    expect(screen.getByLabelText('Join date').closest('details')).toHaveProperty('open', true);
    expect(screen.getByText('overtime: Too many lines.')).toBeInTheDocument();
    expect(hero()).toBeNull();
    await user.click(screen.getByRole('button', { name: 'Go to the first input to fix' }));
    expect(salaryBox()).toHaveFocus();
  });

  it('opens a failing group in the same update that shows its error, even when that update is slow', async () => {
    const { user } = await visit(employee, {
      [COMPARE]: (init) => body(init).scenario.salaries[0].monthlyBasic === '4000.00' ? answer(init) : {
        status: 400,
        body: { title: 'Validation failed', detail: 'Check the inputs.', errors: { 'scenario.salaries[0].monthlyBasic': 'Bad salary.', 'scenario.joinDate': 'Bad date.' } },
      },
    });
    await settled();
    const group = screen.getByLabelText('Join date').closest('details')!;
    // Make React's commit outlast its time slice, so that anything deferred to a later task is still pending when the DOM changes.
    const setAttribute = Element.prototype.setAttribute;
    const slow = vi.spyOn(Element.prototype, 'setAttribute').mockImplementation(function (this: Element, name, value) {
      if (name === 'aria-invalid') for (const end = performance.now() + 20; performance.now() < end; );
      setAttribute.call(this, name, value);
    });
    const openWhenShown: boolean[] = [];
    const observer = new MutationObserver(() => {
      if (screen.queryByText('Bad date.')) openWhenShown.push(group.open);
    });
    // Restored even when a step fails, so that the slow spy and the observer never outlive this test.
    try {
      observer.observe(document.body, { childList: true, subtree: true });
      await retype(user, '-1');
      await screen.findByText('Bad date.');
    } finally {
      observer.disconnect();
      slow.mockRestore();
    }
    expect(openWhenShown[0]).toBe(true);
  });

  it('offers a retry when the defaults or the comparison fail', async () => {
    let defaultsDown = true;
    let compareDown = true;
    const down: Reply = { status: 500, body: { title: 'Error', detail: 'Temporarily unavailable.' } };
    const { user } = await visit(employee, {
      [DEFAULTS]: () => (defaultsDown ? down : { status: 200, body: defaults() }),
      [COMPARE]: (init) => (compareDown ? down : answer(init)),
    });
    await screen.findByText('Temporarily unavailable.');
    defaultsDown = false;
    await user.click(screen.getByRole('button', { name: 'Try again' }));
    await screen.findByText('Temporarily unavailable.');
    compareDown = false;
    await user.click(screen.getByRole('button', { name: 'Try again' }));
    await settled();
  });

  it('reloads the defaults when the month changes and says the edits were reset', async () => {
    const other = month === '2026-01' ? '2026-02' : '2026-01';
    const { calls, user } = await visit();
    await settled();
    await retype(user, '9000');
    await user.selectOptions(screen.getByLabelText('Month'), other);
    expect(await screen.findByText(/Inputs were reset to the defaults for/)).toBeInTheDocument();
    expect(salaryBox()).toHaveValue('4000.00');
    expect(count(calls, `${DEFAULTS}?month=${other}`)).toBe(1);
    expect(within(screen.getByLabelText('Month')).getAllByRole('option')).toHaveLength(12);
  });

  it('never lets a slower, older comparison replace a newer one', async () => {
    let release: (reply: Reply) => void = () => {};
    const { calls, user } = await visit(employee, {
      [COMPARE]: (init) => {
        const salary = body(init).scenario.salaries[0].monthlyBasic;
        if (salary === '5000') return new Promise<Reply>((resolve) => { release = resolve; });
        return { status: 200, body: salary === '6000' ? comparison('6000.00', '+2500.00') : comparison('3500.00', '0.00') };
      },
    });
    await settled();
    await retype(user, '5000');
    await user.keyboard('{Enter}');
    await waitFor(() => expect(only(calls, COMPARE).some((c) => c.body!.includes('"5000"'))).toBe(true));
    await retype(user, '6000');
    await waitFor(() => expect(hero()).toHaveTextContent('RM 6,000.00'));
    await act(async () => release({ status: 200, body: comparison('5000.00', '+1500.00') }));
    expect(hero()).toHaveTextContent('RM 6,000.00');
    expect(hero()).not.toHaveTextContent('RM 5,000.00');
  });

  it('keeps nothing across a change of user and writes nothing to browser storage', async () => {
    const write = vi.spyOn(Storage.prototype, 'setItem');
    let who = employee;
    let salary = '4000.00';
    const { user } = await visit(employee, {
      'POST /api/auth/login': (init) => loginAs(who)(init),
      [DEFAULTS]: () => ({ status: 200, body: defaults('PERSONAL', salary) }),
    });
    await settled();
    await retype(user, '7777');
    await user.click(screen.getByRole('button', { name: /Synthetic Employee/ }));
    await user.click(screen.getByRole('button', { name: 'Sign out' }));
    who = officer;
    salary = '8000.00';
    await user.type(await screen.findByLabelText('Email'), 'officer@example.invalid');
    await user.type(screen.getByLabelText('Password'), 'not-a-real-password');
    await user.click(screen.getByRole('button', { name: 'Sign in' }));
    await open('/calculator');
    await waitFor(() => expect(salaryBox()).toHaveValue('8000.00'));
    expect(screen.queryByDisplayValue('7777')).not.toBeInTheDocument();
    expect(write.mock.calls.filter(([, value]) => /7777|4000|8000/.test(value))).toEqual([]);
    write.mockRestore();
  });

  it('works from the keyboard: groups, fields and Enter', async () => {
    const { calls, user } = await visit();
    await settled();
    salaryBox().focus();
    await user.tab();
    expect(screen.getByRole('button', { name: 'Add overtime' })).toHaveFocus();
    await user.keyboard('{Enter}');
    expect(screen.getByLabelText('Work date')).toBeInTheDocument();
    salaryBox().focus();
    const before = count(calls, COMPARE);
    await user.keyboard('{Enter}');
    await waitFor(() => expect(count(calls, COMPARE)).toBeGreaterThan(before));
  });
});
