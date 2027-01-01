import { screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { setAccessToken } from './api';
import { admin, count, employee, loginAs, mockApi, officer, only, open, signIn, start, type Handler, type Reply } from './test-harness';
import type { ReviewAnswer, ReviewMemory, ReviewOptions, ReviewRequest } from './types';

beforeEach(() => setAccessToken(null));
afterEach(() => vi.unstubAllGlobals());

const PATH = '/api/payroll/runs/2026-02/review';
const POST = `POST ${PATH}`;
const ALPHA = '3f2c1a9e-1111-4222-8333-444455556666';

const options = (over: Partial<ReviewOptions> = {}): ReviewOptions => ({
  wageMonth: '2026-02', runStatus: 'DRAFT', displayedRevisionNo: 2, revisionNos: [1, 2],
  previousPaid: { wageMonth: '2026-01', revisionNo: 3, status: 'PAID' },
  suggestions: { en: ['Why did net pay change?'], ms: ['Mengapa gaji bersih berubah?'] }, ...over,
});

const memory = (over: Partial<ReviewMemory> = {}): ReviewMemory => ({
  comparisonKind: 'PREVIOUS_PAID', baseMonth: '2026-01', baseRevisionNo: 3, selectedRevisionNo: 2, focusEmployeeId: null, intent: 'NET_CHANGE', topics: ['net'], ...over,
});

const answer = (over: Partial<ReviewAnswer> = {}): ReviewAnswer => ({
  status: 'ANSWERED', mode: 'OFFLINE', modeLabel: 'Offline analysis (no AI model)', language: 'en',
  comparison: {
    kind: 'PREVIOUS_PAID', selected: { wageMonth: '2026-02', revisionNo: 2, status: 'DRAFT' }, base: { wageMonth: '2026-01', revisionNo: 3, status: 'PAID' },
    label: 'February 2026 compared with Paid January 2026', notes: ['February is not Paid yet.'],
  },
  focus: null, headline: 'Net pay rose by RM 100.00',
  findings: [{
    id: 'f1', title: 'Overtime was added', detail: 'Alpha has overtime in February.', basis: 'PERSISTED',
    evidence: [{ label: 'Alpha February breakdown', href: `/payroll/2026-02/employees/${ALPHA}` }],
  }, { id: 'f2', title: 'Likely cause', detail: 'The overtime probably explains it.', basis: 'INFERRED', evidence: [] }],
  reconciliation: {
    title: 'Net pay reconciliation', residual: '0.00', reconciles: true,
    rows: [{ key: 'netPay', label: 'Net pay', base: '10500.00', selected: '10600.00', change: '+100.00' }, { key: 'x', label: 'Other', base: null, selected: null, change: null }],
  },
  contributors: [{
    employeeId: ALPHA, employeeNo: 'EMP-0001', fullName: 'Synthetic Alpha', presence: 'BOTH', state: 'Included',
    grossChange: '+120.00', deductionChange: '+20.00', netChange: '+100.00', href: `/payroll/2026-02/employees/${ALPHA}`,
  }],
  unavailable: ['Why the overtime was worked is not recorded.'],
  clarification: null,
  followUps: [{ label: 'Show deductions', question: 'What happened to deductions?' }],
  context: memory(), ...over,
});

const ok = (body: ReviewAnswer): Reply => ({ status: 200, body });

function routes(reply: Handler = () => ok(answer()), who = admin, opts: ReviewOptions = options()) {
  return mockApi({
    'POST /api/auth/login': loginAs(who),
    [`GET ${PATH}`]: () => ({ status: 200, body: opts }),
    [POST]: reply,
  });
}

async function openReview(path = '/payroll/2026-02/review') {
  const user = start(path);
  await signIn(user);
  return user;
}

const sent = (calls: ReturnType<typeof mockApi>, i: number) => JSON.parse(only(calls, POST)[i].body!) as ReviewRequest;
const ready = () => screen.findByLabelText('Your question');
const headline = (name = 'Net pay rose by RM 100.00') => screen.findByRole('heading', { level: 2, name });

/** A reply the test releases when it chooses. */
function held() {
  let release!: (r: Reply) => void;
  const promise = new Promise<Reply>((resolve) => { release = resolve; });
  return { promise, release };
}

describe('AI Payroll Review', () => {
  it('shows the month, revision, run status, comparison and suggestions, with a way back to the run', async () => {
    routes(undefined, officer);
    await openReview();
    await ready();
    expect(screen.getByRole('link', { name: /Back to February 2026 run/ })).toHaveAttribute('href', '/payroll/2026-02');
    expect(screen.getByLabelText('Revision')).toHaveValue('2');
    expect(screen.getByLabelText('Compare with')).toHaveDisplayValue('Previous Paid month: January 2026, revision 3');
    expect(screen.getByText(/Run status:/)).toHaveTextContent('February 2026');
    expect(screen.getByRole('button', { name: 'Why did net pay change?' })).toBeInTheDocument();
    expect(screen.getByLabelText('Your question')).toHaveAttribute('maxlength', '500');
    expect(screen.queryByRole('button', { name: 'Start new investigation' })).not.toBeInTheDocument();
  });

  it('explains when nothing is available to compare with', async () => {
    routes(undefined, admin, options({ previousPaid: null, displayedRevisionNo: 1, revisionNos: [1] }));
    await openReview();
    await ready();
    expect(screen.getByText(/No comparison is available/)).toBeInTheDocument();
    expect(screen.getByLabelText('Compare with')).toBeDisabled();
  });

  it('asks a typed question and shows headline, comparison, mode, contributors, reconciliation and evidence, with focus on the headline', async () => {
    const calls = routes();
    const user = await openReview();
    await user.type(await ready(), 'Why did net pay change?{Enter}');
    const h = await headline();
    expect(h).toHaveFocus();
    expect(sent(calls, 0)).toEqual({ question: 'Why did net pay change?', language: 'en', revisionNo: 2, compare: null, context: null });
    const article = h.closest('article')!;
    expect(within(article).getByText('Offline analysis (no AI model)')).toBeInTheDocument();
    expect(within(article).getByText(/February 2026 compared with Paid January 2026/)).toBeInTheDocument();
    expect(within(article).getByText('February is not Paid yet.')).toBeInTheDocument();
    expect(within(article).getByRole('link', { name: 'EMP-0001 Synthetic Alpha' })).toHaveAttribute('href', `/payroll/2026-02/employees/${ALPHA}`);
    expect(within(article).getByRole('link', { name: 'Alpha February breakdown' })).toHaveAttribute('href', `/payroll/2026-02/employees/${ALPHA}`);
    expect(within(article).getByText('Saved record')).toBeInTheDocument();
    expect(within(article).getByText('Inference')).toBeInTheDocument();
    expect(within(article).getByText('Still needs investigation')).toBeInTheDocument();
    expect(within(article).getByText('Why the overtime was worked is not recorded.')).toBeInTheDocument();
    expect(within(article).getByText('Reconciles')).toBeInTheDocument();
    const summary = within(article).getByText('Numerical reconciliation');
    const details = summary.closest('details')!;
    expect(details.open).toBe(false);
    await user.click(summary);
    expect(details.open).toBe(true);
    expect(within(details).getByText('RM 10,600.00')).toBeInTheDocument();
    expect(within(details).getAllByText('Not available')).toHaveLength(3);
  });

  it('sends the context with a follow-up, keeps earlier turns collapsed, and clears it with a new investigation', async () => {
    let n = 0;
    const calls = routes(() => ok(answer(++n === 1 ? {} : { headline: `Answer ${n}` })));
    const user = await openReview();
    await user.click(await screen.findByRole('button', { name: 'Why did net pay change?' }));
    await user.click(await screen.findByRole('button', { name: 'Show deductions' }));
    await headline('Answer 2');
    expect(sent(calls, 1)).toMatchObject({ question: 'What happened to deductions?', context: memory() });
    const earlier = screen.getByRole('heading', { name: 'Earlier in this investigation' }).closest('section')!;
    expect(earlier.querySelector('details')!.open).toBe(false);
    expect(within(earlier).getByText('Why did net pay change?')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Start new investigation' }));
    expect(screen.queryByRole('article')).not.toBeInTheDocument();
    await user.type(screen.getByLabelText('Your question'), 'Again{Enter}');
    await headline('Answer 3');
    expect(sent(calls, 2).context).toBeNull();
  });

  it('offers clarification choices as buttons that send their own question and context', async () => {
    const chosen = memory({ comparisonKind: 'REVISION', baseMonth: null, baseRevisionNo: 1 });
    let n = 0;
    const calls = routes(() => ok(++n === 1 ? answer({
      status: 'NEEDS_CLARIFICATION', headline: 'Which comparison do you mean?', comparison: null, reconciliation: null, contributors: [], findings: [], unavailable: [], followUps: [],
      clarification: { question: 'Compare with what?', choices: [{ label: 'Revision 1', question: 'Compare with revision 1', context: chosen }] },
    }) : answer()));
    const user = await openReview();
    await user.type(await ready(), 'What changed?{Enter}');
    await user.click(await screen.findByRole('button', { name: 'Revision 1' }));
    await headline();
    expect(sent(calls, 1)).toMatchObject({ question: 'Compare with revision 1', context: chosen, compare: null });
  });

  it('states an unavailable answer and what is still unknown', async () => {
    routes(() => ok(answer({
      status: 'UNAVAILABLE', headline: 'There is nothing to compare with', comparison: null, reconciliation: null, contributors: [], findings: [], followUps: [], context: null,
      unavailable: ['No previous Paid month is saved.'],
    })));
    const user = await openReview();
    await user.type(await ready(), 'What changed?{Enter}');
    const article = (await headline('There is nothing to compare with')).closest('article')!;
    expect(within(article).getByText('Not available')).toBeInTheDocument();
    expect(within(article).getByText('No previous Paid month is saved.')).toBeInTheDocument();
  });

  it('can cancel a request, and ignores the response that arrives afterwards', async () => {
    const first = held();
    routes(() => first.promise);
    const user = await openReview();
    await user.type(await ready(), 'Slow question{Enter}');
    await user.click(await screen.findByRole('button', { name: 'Cancel' }));
    expect(screen.getByText('Request cancelled.')).toBeInTheDocument();
    expect(screen.getByLabelText('Your question')).toHaveValue('Slow question');
    first.release(ok(answer()));
    await new Promise((r) => setTimeout(r, 0));
    expect(screen.queryByRole('article')).not.toBeInTheDocument();
  });

  it('passes an abort signal to the request and aborts it on Cancel', async () => {
    let signal: AbortSignal | null | undefined;
    routes((init) => { signal = init?.signal; return held().promise; });
    const user = await openReview();
    await user.type(await ready(), 'Slow{Enter}');
    await waitFor(() => expect(signal).toBeDefined());
    expect(signal!.aborted).toBe(false);
    await user.click(screen.getByRole('button', { name: 'Cancel' }));
    expect(signal!.aborted).toBe(true);
  });

  it('offers Retry after a failure, sending the same question', async () => {
    let n = 0;
    const calls = routes(() => (++n === 1 ? { status: 500, body: { title: 'Error', detail: 'The review could not be prepared.' } } : ok(answer())));
    const user = await openReview();
    await user.type(await ready(), 'What changed?{Enter}');
    expect(await screen.findByRole('alert')).toHaveTextContent('The review could not be prepared.');
    await user.click(screen.getByRole('button', { name: 'Try again' }));
    await headline();
    expect(sent(calls, 1)).toEqual(sent(calls, 0));
  });

  it('keeps only the newest answer when an older request finishes late', async () => {
    const first = held();
    let n = 0;
    routes(() => (++n === 1 ? first.promise : ok(answer({ headline: 'Newer answer' }))));
    const user = await openReview();
    await user.type(await ready(), 'First{Enter}');
    await screen.findByRole('button', { name: 'Cancel' });
    await user.type(screen.getByLabelText('Your question'), 'Second{Enter}');
    await headline('Newer answer');
    first.release(ok(answer({ headline: 'Older answer' })));
    await new Promise((r) => setTimeout(r, 0));
    expect(screen.queryByText('Older answer')).not.toBeInTheDocument();
    expect(screen.getAllByRole('article')).toHaveLength(1);
  });

  it('clears the transcript and context when the revision or comparison changes, and sends the explicit comparison', async () => {
    const calls = routes();
    const user = await openReview();
    await user.type(await ready(), 'One{Enter}');
    await headline();
    await user.selectOptions(screen.getByLabelText('Compare with'), '1');
    expect(screen.queryByRole('article')).not.toBeInTheDocument();
    await user.type(screen.getByLabelText('Your question'), 'Two{Enter}');
    await headline();
    expect(sent(calls, 1)).toMatchObject({ compare: { kind: 'REVISION', revisionNo: 1 }, context: null });
    await user.selectOptions(screen.getByLabelText('Revision'), '1');
    expect(screen.queryByRole('article')).not.toBeInTheDocument();
    expect(screen.getByLabelText('Compare with')).toHaveValue('default');
    await user.type(screen.getByLabelText('Your question'), 'Three{Enter}');
    await headline();
    expect(sent(calls, 2)).toMatchObject({ revisionNo: 1, compare: null, context: null });
  });

  const three = () => options({ displayedRevisionNo: 3, revisionNos: [1, 2, 3] });
  const revisionPair = (selected: number, base: number) =>
    memory({ comparisonKind: 'REVISION', baseMonth: '2026-02', baseRevisionNo: base, selectedRevisionNo: selected });
  const controls = () => [screen.getByLabelText(/^(Revision|Semakan)$/) as HTMLSelectElement, screen.getByLabelText(/^(Compare with|Bandingkan dengan)$/) as HTMLSelectElement]
    .map((s) => s.value);

  it('shows the pair the answer actually compared and repeats it on the next turn', async () => {
    const calls = routes(() => ok(answer({ context: revisionPair(2, 1) })), admin, three());
    const user = await openReview();
    await user.type(await ready(), 'Compare revision 2 versus 1{Enter}');
    await headline();
    expect(controls()).toEqual(['2', '1']);
    await user.type(screen.getByLabelText('Your question'), 'What about overtime?{Enter}');
    await waitFor(() => expect(only(calls, POST)).toHaveLength(2));
    expect(sent(calls, 1)).toMatchObject({ revisionNo: 2, compare: null, context: revisionPair(2, 1) });
  });

  it('lets a typed comparison replace an earlier dropdown choice, for the question and the clarification choice that follow', async () => {
    let n = 0;
    const clarify = answer({
      status: 'NEEDS_CLARIFICATION', headline: 'Which employee?', comparison: null, reconciliation: null, contributors: [], findings: [], unavailable: [], followUps: [],
      context: revisionPair(3, 1),
      clarification: { question: 'Which employee?', choices: [{ label: 'Alpha', question: 'Why did that employee change?', context: revisionPair(3, 1) }] },
    });
    const calls = routes(() => ok(++n === 2 ? clarify : answer({ context: revisionPair(3, n === 1 ? 2 : 1) })), admin, three());
    const user = await openReview();
    await ready();
    await user.selectOptions(screen.getByLabelText('Compare with'), '2');
    await user.type(screen.getByLabelText('Your question'), 'Compare revision 3 with revision 1{Enter}');
    await headline();
    expect(sent(calls, 0).compare).toEqual({ kind: 'REVISION', revisionNo: 2 });
    await user.type(screen.getByLabelText('Your question'), 'And that employee?{Enter}');
    await user.click(await screen.findByRole('button', { name: 'Alpha' }));
    await waitFor(() => expect(only(calls, POST)).toHaveLength(3));
    expect(sent(calls, 1)).toMatchObject({ revisionNo: 3, compare: null });
    expect(sent(calls, 2)).toMatchObject({ revisionNo: 3, compare: null, context: revisionPair(3, 1) });
  });

  it('shows a named month as the active comparison, and keeps the active revision when the comparison is changed', async () => {
    const calls = routes(() => ok(answer({ context: memory({ comparisonKind: 'MONTH', baseMonth: '2026-03', baseRevisionNo: 1, selectedRevisionNo: 2 }) })), admin, three());
    const user = await openReview();
    await user.type(await ready(), 'Compare with March{Enter}');
    await headline();
    expect(screen.getByLabelText('Compare with')).toHaveDisplayValue('March 2026, revision 1');
    expect(controls()[0]).toBe('2');
    await user.selectOptions(screen.getByLabelText('Compare with'), '1');
    expect(controls()).toEqual(['2', '1']);
    await user.type(screen.getByLabelText('Your question'), 'Two{Enter}');
    await waitFor(() => expect(only(calls, POST)).toHaveLength(2));
    expect(sent(calls, 1)).toMatchObject({ revisionNo: 2, compare: { kind: 'REVISION', revisionNo: 1 }, context: null });
  });

  it('clears everything when the month changes, without writing to browser storage or the URL', async () => {
    const setItem = vi.spyOn(Storage.prototype, 'setItem');
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      [`GET ${PATH}`]: () => ({ status: 200, body: options() }),
      'GET /api/payroll/runs/2026-03/review': () => ({ status: 200, body: options({ wageMonth: '2026-03' }) }),
      [POST]: () => ok(answer()),
    });
    const user = await openReview();
    await user.type(await ready(), 'One{Enter}');
    await headline();
    await open('/payroll/2026-03/review');
    await screen.findByRole('link', { name: /Back to March 2026 run/ });
    await ready();
    expect(screen.queryByRole('article')).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Start new investigation' })).not.toBeInTheDocument();
    expect(setItem).not.toHaveBeenCalled();
    setItem.mockRestore();
  });

  it('starts from nothing for the next person who signs in', async () => {
    let who = admin;
    mockApi({
      'POST /api/auth/login': (init) => loginAs(who)(init),
      [`GET ${PATH}`]: () => ({ status: 200, body: options() }),
      [POST]: () => ok(answer()),
    });
    const user = await openReview();
    await user.type(await ready(), 'One{Enter}');
    await headline();
    await user.click(screen.getByRole('button', { name: new RegExp(admin.displayName) }));
    await user.click(screen.getByRole('button', { name: /Sign out/ }));
    who = officer;
    await signIn(user);
    await ready();
    expect(screen.queryByRole('article')).not.toBeInTheDocument();
    expect(screen.queryByText('You asked: One')).not.toBeInTheDocument();
  });

  it('refuses an employee and calls no review endpoint', async () => {
    const calls = routes(undefined, employee);
    await openReview();
    expect(await screen.findByRole('heading', { name: 'Access denied' })).toBeInTheDocument();
    expect(count(calls, `GET ${PATH}`)).toBe(0);
  });

  it('asks in Malay and shows the answer headings in Malay', async () => {
    const calls = routes(() => ok(answer({ language: 'ms', headline: 'Gaji bersih naik RM 100.00', modeLabel: 'Analisis luar talian' })));
    const user = await openReview();
    await ready();
    await user.click(screen.getByRole('button', { name: 'Bahasa Melayu' }));
    await user.click(screen.getByRole('button', { name: 'Mengapa gaji bersih berubah?' }));
    const article = (await headline('Gaji bersih naik RM 100.00')).closest('article')!;
    expect(sent(calls, 0).language).toBe('ms');
    expect(article).toHaveAttribute('lang', 'ms');
    for (const name of ['Siapa yang menyumbang', 'Penemuan', 'Penyesuaian', 'Masih perlu disiasat', 'Soalan susulan']) {
      expect(within(article).getByRole('heading', { name })).toBeInTheDocument();
    }
  });

  /** The server's reply to "last week" or "minggu lepas": a request for one work date, with no figures and the pair kept. */
  const weekly = (language: 'en' | 'ms', context: ReviewMemory, focus: ReviewAnswer['focus'] = null) => answer({
    status: 'NEEDS_CLARIFICATION', language, headline: WEEK[language].ask, context, focus,
    comparison: null, reconciliation: null, contributors: [], findings: [], unavailable: [], followUps: [], clarification: null,
  });
  const day = (language: 'en' | 'ms', context: ReviewMemory, focus: ReviewAnswer['focus'] = null) => answer({
    language, headline: WEEK[language].day, context, focus, comparison: null, reconciliation: null, contributors: [], findings: [], unavailable: [], followUps: [],
  });
  const WEEK = {
    en: {
      toggle: 'English', box: 'Your question', compare: 'Compare with', revision: 'Revision', earlier: 'Earlier in this investigation', about: 'About:', question: 'What about overtime last week?', reply: '10 February', badge: 'Needs clarification', comparedWith: 'Comparison:',
      ask: 'I can check one day at a time, not a week or several days. Which work date? Write the day and month.',
      day: 'Synthetic Alpha had no approved overtime on 10 February 2026.',
    },
    ms: {
      toggle: 'Bahasa Melayu', box: 'Soalan anda', compare: 'Bandingkan dengan', revision: 'Semakan', earlier: 'Terdahulu dalam siasatan ini', about: 'Mengenai:', question: 'Bagaimana dengan kerja lebih masa minggu lepas?', reply: '10 Februari', badge: 'Perlu penjelasan', comparedWith: 'Perbandingan:',
      ask: 'Saya hanya boleh menyemak satu hari pada satu masa, bukan seminggu atau beberapa hari. Tarikh kerja yang mana? Tulis hari dan bulan.',
      day: 'Synthetic Alpha tiada kerja lebih masa yang diluluskan pada 10 Februari 2026.',
    },
  };

  const ALPHA_FOCUS = { employeeId: ALPHA, employeeNo: 'EMP-0001', fullName: 'Synthetic Alpha' };
  const BETA = '3f2c1a9e-1111-4222-8333-444455557777';
  const BETA_FOCUS = { employeeId: BETA, employeeNo: 'EMP-0002', fullName: 'Synthetic Beta' };

  /** The one line of an answer that says who it is about, or no such line when nobody is selected. */
  function expectAbout(article: HTMLElement, language: 'en' | 'ms', focus: ReviewAnswer['focus']) {
    const labels = within(article).queryAllByText(WEEK[language].about);
    if (!focus) return expect(labels).toHaveLength(0);
    expect(labels).toHaveLength(1);
    expect(labels[0].closest('p')).toHaveTextContent(`${WEEK[language].about} ${focus.employeeNo} ${focus.fullName}`);
  }
  /** A new answer takes the focus, which tells its headline apart from the same words in an earlier turn's record. */
  const latestHeadline = (name: string) => waitFor(() => {
    const h = document.activeElement as HTMLElement;
    expect(h.tagName).toBe('H2');
    expect(h.textContent).toBe(name);
    return h;
  });
  const latestArticle = async (name: string) => (await latestHeadline(name)).closest('article')!;

  /** The weekly clarification is shown, focused and in its own language, with nothing that could be read as the week's figures. */
  async function expectDateRequest(language: 'en' | 'ms') {
    const h = await latestHeadline(WEEK[language].ask);
    const article = h.closest('article')!;
    expect(article).toHaveAttribute('lang', language);
    expect(within(article).getByText(WEEK[language].badge)).toBeInTheDocument();
    expect(within(article).queryByText(WEEK[language].comparedWith)).not.toBeInTheDocument();
    expect(within(article).queryByRole('table')).not.toBeInTheDocument();
    expect(within(article).queryByRole('button')).not.toBeInTheDocument();
    expect(article).not.toHaveTextContent('RM');
    return article;
  }

  it.each(['en', 'ms'] as const)('(%s) keeps the comparison chosen before a weekly first question, and sends it with a date-only reply', async (language) => {
    const t = WEEK[language];
    const pair = revisionPair(3, 1);
    let n = 0;
    const calls = routes(() => ok(++n === 1 ? weekly(language, pair) : day(language, pair)), admin, three());
    const user = await openReview();
    await ready();
    await user.click(screen.getByRole('button', { name: t.toggle }));
    await user.selectOptions(screen.getByLabelText(t.compare), '1');
    await user.type(screen.getByLabelText(t.box), `${t.question}{Enter}`);
    expectAbout(await expectDateRequest(language), language, null);
    expect(sent(calls, 0)).toEqual({ question: t.question, language, revisionNo: 3, compare: { kind: 'REVISION', revisionNo: 1 }, context: null });
    expect(controls()).toEqual(['3', '1']);

    await user.type(screen.getByLabelText(t.box), `${t.reply}{Enter}`);
    expect(await headline(t.day)).toHaveFocus();
    expectAbout(await latestArticle(t.day), language, null);
    expect(sent(calls, 1)).toEqual({ question: t.reply, language, revisionNo: 3, compare: null, context: pair });
    expect(controls()).toEqual(['3', '1']);
    const earlier = screen.getByRole('heading', { name: t.earlier }).closest('section')!;
    expect(within(earlier).getByText(t.ask)).toBeInTheDocument();
  });

  it.each(['en', 'ms'] as const)('(%s) keeps the employee and both revisions through a weekly follow-up and its date reply', async (language) => {
    const t = WEEK[language];
    const pair = { ...revisionPair(2, 1), focusEmployeeId: ALPHA };
    let n = 0;
    const calls = routes(() => {
      n += 1;
      if (n === 2) return ok(weekly(language, pair, ALPHA_FOCUS));
      return ok(n === 3 ? day(language, pair, ALPHA_FOCUS) : answer({ language, context: pair, focus: ALPHA_FOCUS }));
    }, admin, three());
    const user = await openReview();
    await ready();
    await user.click(screen.getByRole('button', { name: t.toggle }));
    await user.type(screen.getByLabelText(t.box), 'Compare revision 2 with revision 1{Enter}');
    await headline();
    await user.type(screen.getByLabelText(t.box), `${t.question}{Enter}`);
    expectAbout(await expectDateRequest(language), language, ALPHA_FOCUS);
    expect(controls()).toEqual(['2', '1']);
    await user.type(screen.getByLabelText(t.box), `${t.reply}{Enter}`);
    expectAbout(await latestArticle(t.day), language, ALPHA_FOCUS);
    expect(sent(calls, 2)).toEqual({ question: t.reply, language, revisionNo: 2, compare: null, context: pair });
    expect(controls()).toEqual(['2', '1']);
    // The turn after the day answer still carries the same pair and employee.
    await user.type(screen.getByLabelText(t.box), 'Next{Enter}');
    await waitFor(() => expect(only(calls, POST)).toHaveLength(4));
    expect(sent(calls, 3)).toMatchObject({ revisionNo: 2, compare: null, context: pair });
  });

  it.each(['en', 'ms'] as const)('(%s) carries a date reply on a first run that has nothing to compare with', async (language) => {
    const t = WEEK[language];
    // The server sends a null comparison kind when the conversation has a revision but no comparison.
    const none = memory({ comparisonKind: null, baseMonth: null, baseRevisionNo: null, selectedRevisionNo: 1, intent: null, topics: [] });
    let n = 0;
    const calls = routes(() => ok(++n === 1 ? weekly(language, none) : day(language, none)), admin,
      options({ previousPaid: null, displayedRevisionNo: 1, revisionNos: [1] }));
    const user = await openReview();
    await ready();
    await user.click(screen.getByRole('button', { name: t.toggle }));
    await user.type(screen.getByLabelText(t.box), `${t.question}{Enter}`);
    expectAbout(await expectDateRequest(language), language, null);
    expect(controls()).toEqual(['1', 'default']);
    expect(screen.getByLabelText(t.compare)).toBeDisabled();
    await user.type(screen.getByLabelText(t.box), `${t.reply}{Enter}`);
    await headline(t.day);
    expect(sent(calls, 1)).toEqual({ question: t.reply, language, revisionNo: 1, compare: null, context: none });
  });

  it.each(['en', 'ms'] as const)('(%s) names only the employee of the latest answer after a change of employee or the whole company', async (language) => {
    const t = WEEK[language];
    const pairFor = (focusEmployeeId: string | null) => ({ ...revisionPair(2, 1), focusEmployeeId });
    const replies = [
      weekly(language, pairFor(ALPHA), ALPHA_FOCUS),
      answer({ language, headline: 'Beta', context: pairFor(BETA), focus: BETA_FOCUS }),
      weekly(language, pairFor(BETA), BETA_FOCUS),
      answer({ language, headline: 'Company', context: pairFor(null) }),
      weekly(language, pairFor(null)),
      day(language, pairFor(null)),
    ];
    let n = 0;
    const calls = routes(() => ok(replies[n++]), admin, three());
    const user = await openReview();
    await ready();
    await user.click(screen.getByRole('button', { name: t.toggle }));
    const askFor = async (text: string) => user.type(screen.getByLabelText(t.box), `${text}{Enter}`);

    await askFor(t.question);
    expectAbout(await expectDateRequest(language), language, ALPHA_FOCUS);
    await askFor('Synthetic Beta');
    expectAbout(await latestArticle('Beta'), language, BETA_FOCUS);
    await askFor(t.question);
    expectAbout(await expectDateRequest(language), language, BETA_FOCUS);
    await askFor('The whole company');
    expectAbout(await latestArticle('Company'), language, null);
    await askFor(t.question);
    // Earlier turns keep their own names inside their collapsed records; the latest prompt has none.
    await waitFor(() => expect(only(calls, POST)).toHaveLength(5));
    expectAbout(await expectDateRequest(language), language, null);
    await askFor(t.reply);
    expectAbout(await latestArticle(t.day), language, null);
    expect(sent(calls, 5).context).toEqual(pairFor(null));
  });

  const inMalay = async (user: Awaited<ReturnType<typeof openReview>>) => {
    await ready();
    await user.click(screen.getByRole('button', { name: 'Bahasa Melayu' }));
  };

  it('labels the whole page in Malay when Malay is selected, and in English again when switched back', async () => {
    routes(undefined, admin, three());
    const user = await openReview();
    await inMalay(user);
    const h1 = screen.getByRole('heading', { level: 1, name: 'Semakan Gaji AI' });
    expect(h1.closest('section')).toHaveAttribute('lang', 'ms');
    expect(screen.getByRole('link', { name: /Kembali ke larian Februari 2026/ })).toBeInTheDocument();
    expect(screen.getByText(/Baca sahaja/)).toBeInTheDocument();
    for (const name of ['Perkara yang disiasat', 'Tanya tentang larian ini']) expect(screen.getByRole('heading', { name })).toBeInTheDocument();
    expect(screen.getByText(/Status larian:/)).toHaveTextContent('Februari 2026 · Status larian: Draf');
    expect([...(screen.getByLabelText('Semakan') as HTMLSelectElement).options].map((o) => o.text))
      .toEqual(['Semakan 1', 'Semakan 2', 'Semakan 3 (di halaman larian)']);
    expect([...(screen.getByLabelText('Bandingkan dengan') as HTMLSelectElement).options].map((o) => o.text))
      .toEqual(['Bulan Dibayar sebelumnya: Januari 2026, semakan 3', 'Semakan 1 bagi bulan ini', 'Semakan 2 bagi bulan ini']);
    expect(screen.getByRole('group', { name: 'Bahasa jawapan' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'English' })).toHaveAttribute('lang', 'en');
    expect(screen.getByRole('list', { name: 'Soalan cadangan' })).toBeInTheDocument();
    expect(screen.getByLabelText('Soalan anda')).toHaveAccessibleDescription('Enter untuk menghantar, Shift+Enter untuk baris baharu. 0/500 aksara.');
    expect(screen.getByRole('button', { name: 'Tanya' })).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'English' }));
    expect(screen.getByRole('heading', { level: 1, name: 'AI Payroll Review' }).closest('section')).toHaveAttribute('lang', 'en');
    expect(screen.getByLabelText('Your question')).toBeInTheDocument();
  });

  it('says in Malay that there is nothing to compare with', async () => {
    routes(undefined, admin, options({ previousPaid: null, displayedRevisionNo: 1, revisionNos: [1] }));
    const user = await openReview();
    await inMalay(user);
    expect(screen.getByText(/Tiada perbandingan tersedia/)).toBeInTheDocument();
    expect(screen.getByLabelText('Bandingkan dengan')).toHaveDisplayValue('Tiada bulan Dibayar sebelumnya');
  });

  it('keeps the transcript, progress, cancel and retry labels in Malay, with English server errors marked as English', async () => {
    const slow = held();
    let n = 0;
    routes(() => {
      n += 1;
      if (n === 1) return slow.promise;
      if (n === 2) return { status: 500, body: { title: 'Error', detail: 'The review could not be prepared.' } };
      return ok(answer({ language: 'ms' }));
    });
    const user = await openReview();
    await inMalay(user);
    await user.type(screen.getByLabelText('Soalan anda'), 'Apa berubah?{Enter}');
    expect(await screen.findByText('Sedang menyiasat: Apa berubah?')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Batal' }));
    expect(screen.getByText('Permintaan dibatalkan.')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Tanya' }));
    expect(await screen.findByText('The review could not be prepared.')).toHaveAttribute('lang', 'en');
    await user.click(screen.getByRole('button', { name: 'Cuba lagi' }));
    await headline();
    expect(screen.getByText(/Anda bertanya:/)).toHaveTextContent('Anda bertanya: Apa berubah?');
    await user.click(screen.getByRole('button', { name: 'Mengapa gaji bersih berubah?' }));
    expect(await screen.findByRole('heading', { name: 'Terdahulu dalam siasatan ini' })).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Mulakan siasatan baharu' }));
    expect(screen.queryByRole('article')).not.toBeInTheDocument();
  });

  it('translates the hint of a table that is wider than the screen', async () => {
    const width = vi.spyOn(Element.prototype, 'scrollWidth', 'get').mockReturnValue(900);
    routes(() => ok(answer({ language: 'ms' })));
    const user = await openReview();
    await inMalay(user);
    await user.click(screen.getByRole('button', { name: 'Mengapa gaji bersih berubah?' }));
    expect(await screen.findByRole('region', { name: 'Siapa yang menyumbang, boleh ditatal ke sisi' })).toHaveAccessibleDescription(/Jadual ini lebih lebar/);
    width.mockRestore();
  });

  const COMPARISON = 'Revision 2 compared with revision 1';
  const clarifying = () => answer({
    status: 'NEEDS_CLARIFICATION', headline: 'Which first?', comparison: null, reconciliation: null, contributors: [], findings: [], unavailable: [], followUps: [],
    clarification: { question: 'Which first?', choices: [{ label: COMPARISON, question: 'Why did net pay change?', context: revisionPair(2, 1) }] },
  });

  it('shows the choice that was selected in the transcript, while sending that choice\'s own question', async () => {
    let n = 0;
    const calls = routes(() => ok(++n === 1 ? clarifying() : answer({ headline: `Answer ${n}` })), admin, three());
    const user = await openReview();
    await user.type(await ready(), 'What changed?{Enter}');
    await user.click(await screen.findByRole('button', { name: COMPARISON }));
    await headline('Answer 2');
    expect(sent(calls, 1)).toEqual({ question: 'Why did net pay change?', language: 'en', revisionNo: 2, compare: null, context: revisionPair(2, 1) });
    expect(screen.getByText(/You asked:/)).toHaveTextContent(`You asked: ${COMPARISON}`);
    await user.click(screen.getByRole('button', { name: 'Show deductions' }));
    await headline('Answer 3');
    const earlier = screen.getByRole('heading', { name: 'Earlier in this investigation' }).closest('section')!;
    expect(within(earlier).getByText(COMPARISON, { selector: 'summary *' })).toBeInTheDocument();
  });

  it('shows a follow-up button\'s label when it differs from the question it sends', async () => {
    const calls = routes();
    const user = await openReview();
    await user.click(await screen.findByRole('button', { name: 'Why did net pay change?' }));
    await user.click(await screen.findByRole('button', { name: 'Show deductions' }));
    await waitFor(() => expect(screen.getByText(/You asked:/)).toHaveTextContent('You asked: Show deductions'));
    expect(sent(calls, 1).question).toBe('What happened to deductions?');
  });

  it('keeps the chosen label through cancel and retry, resends the same request, and puts nothing untyped in the box', async () => {
    const slow = held();
    let n = 0;
    const calls = routes(() => {
      n += 1;
      if (n === 1) return ok(clarifying());
      if (n === 2) return slow.promise;
      if (n === 3) return { status: 500, body: { title: 'Error', detail: 'Failed.' } };
      return ok(answer());
    }, admin, three());
    const user = await openReview();
    await user.type(await ready(), 'What changed?{Enter}');
    await user.click(await screen.findByRole('button', { name: COMPARISON }));
    expect(await screen.findByText(`Investigating: ${COMPARISON}`)).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Cancel' }));
    expect(screen.getByLabelText('Your question')).toHaveValue('');
    await user.click(screen.getByRole('button', { name: COMPARISON }));
    await user.click(await screen.findByRole('button', { name: 'Try again' }));
    await headline();
    expect(sent(calls, 3)).toEqual(sent(calls, 2));
    expect(screen.getByText(/You asked:/)).toHaveTextContent(`You asked: ${COMPARISON}`);
  });

  /** A closed select cuts a long option off on a narrow screen, so the selected one is also written out under it. */
  it('writes out the selected comparison in full under the select, in the page language, as its description', async () => {
    routes(undefined, admin, three());
    const user = await openReview();
    await ready();
    const select = screen.getByLabelText('Compare with');
    expect(select).toHaveAttribute('id', 'review-compare');
    const full = () => document.getElementById(select.getAttribute('aria-describedby') ?? '');
    expect(select).toHaveAccessibleDescription('Previous Paid month: January 2026, revision 3');
    expect(full()?.tagName).toBe('SMALL');
    await user.selectOptions(select, '2');
    expect(select).toHaveAccessibleDescription('Revision 2 of this month');
    await user.click(screen.getByRole('button', { name: 'Bahasa Melayu' }));
    expect(select).toHaveAccessibleDescription('Semakan 2 bagi bulan ini');
    await user.selectOptions(select, 'default');
    expect(select).toHaveAccessibleDescription('Bulan Dibayar sebelumnya: Januari 2026, semakan 3');
  });

  it('writes out a named month comparison and the lack of any comparison under the select', async () => {
    routes(() => ok(answer({ context: memory({ comparisonKind: 'MONTH', baseMonth: '2026-03', baseRevisionNo: 1, selectedRevisionNo: 2 }) })),
      admin, options({ previousPaid: null }));
    const user = await openReview();
    await ready();
    expect(screen.getByLabelText('Compare with')).toHaveAccessibleDescription('No previous Paid month');
    await user.type(screen.getByLabelText('Your question'), 'Compare with March{Enter}');
    await headline();
    expect(screen.getByLabelText('Compare with')).toHaveAccessibleDescription('March 2026, revision 1');
  });
});

