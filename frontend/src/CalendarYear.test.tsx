import { act, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, useLocation, useNavigate } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from './App';
import { setAccessToken } from './api';
import { AuthProvider } from './auth';
import type { CalendarYearView, Me } from './types';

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
      return new Response(status === 204 ? null : JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
    }),
  );
  return calls;
}

const admin: Me = { userId: 'u1', role: 'ADMIN', displayName: 'Synthetic Admin', employeeId: null, employeeNo: null };
const officer: Me = { userId: 'u2', role: 'PAYROLL_OFFICER', displayName: 'Synthetic Officer', employeeId: 'e1', employeeNo: 'EMP-0001' };
const loginAs = (user: Me): Handler => () => ({
  status: 200,
  body: { accessToken: 'token-for-test', tokenType: 'Bearer', expiresInSeconds: 900, user },
});

const YEAR = new Date().getFullYear();
const STATUS = `GET /api/leave/calendar-years/${YEAR}`;
const typed = {
  completionRulesVersion: null, jurisdiction: null, noticeDeclaredAt: null, legacyComplete: false,
  unclassifiedCount: 0, completionBlockers: [] as string[],
};
const draft: CalendarYearView = { year: YEAR, status: 'DRAFT', completedAt: null, completedByName: null, ...typed };
const complete: CalendarYearView = {
  year: YEAR, status: 'COMPLETE', completedAt: '2026-05-01T00:00:00Z', completedByName: 'Synthetic Admin', ...typed,
  completionRulesVersion: 1, jurisdiction: 'SELANGOR', noticeDeclaredAt: '2026-05-01T00:00:00Z',
};
const holidays = [{
  id: 'h1', date: `${YEAR}-04-01`, name: 'Synthetic Day', version: 0, type: 'OPTIONAL_COMPANY_PAID' as const,
  mandatoryKind: null, replacesHolidayId: null, replacementReason: null,
}];
const employeeList = { items: [], page: 0, size: 20, totalElements: 0, totalPages: 0 };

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
  await waitFor(() => expect(['/', '/login']).not.toContain(currentPath));
  await act(async () => {
    goTo(path);
  });
  return user;
}

const statusSection = async () => (await screen.findByRole('heading', { name: `${YEAR} calendar status` })).closest('section')!;

beforeEach(() => setAccessToken(null));
afterEach(() => vi.unstubAllGlobals());

describe('calendar year status on the company calendar page', () => {
  it('shows how many holidays the year has, refreshes the year status and count after a removal, and keeps the action names', async () => {
    let list = [...holidays];
    let blockers = ['2 holidays are unclassified.'];
    const calls = mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/employees': () => ({ status: 200, body: employeeList }),
      'GET /api/leave/holidays': () => ({ status: 200, body: list }),
      [STATUS]: () => ({ status: 200, body: { ...draft, completionBlockers: blockers } }),
      'DELETE /api/leave/holidays/h1': () => { list = []; blockers = []; return { status: 204, body: null }; },
    });
    const user = await signInAndOpen('/calendar');
    const heading = await screen.findByRole('heading', { name: `Holidays in ${YEAR} 1 holiday` });
    expect(heading).toBeInTheDocument();
    expect(await screen.findByRole('table', { name: /Holidays in/ })).toBeInTheDocument();
    expect(await screen.findByText('2 holidays are unclassified.')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Edit Synthetic Day' })).toBeInTheDocument();
    const statusCallsBefore = calls.filter((c) => c === STATUS).length;
    await user.click(screen.getByRole('button', { name: 'Remove Synthetic Day' }));
    expect(await screen.findByRole('alertdialog', { name: 'Remove Synthetic Day?' })).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Remove holiday' }));
    expect(await screen.findByText('Holiday removed.')).toBeInTheDocument();
    await waitFor(() => expect(calls.filter((c) => c === STATUS).length).toBeGreaterThan(statusCallsBefore));
    await waitFor(() => expect(screen.queryByText('2 holidays are unclassified.')).not.toBeInTheDocument());
    expect(screen.getByText(`No holidays are configured for ${YEAR}.`)).toBeInTheDocument();
  });

  it('shows Draft, explains what needs Draft, and lets the Admin mark the year Complete', async () => {
    let current = draft;
    let sentComplete: unknown = null;
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/employees': () => ({ status: 200, body: employeeList }),
      'GET /api/leave/holidays': () => ({ status: 200, body: holidays }),
      [STATUS]: () => ({ status: 200, body: current }),
      [`POST /api/leave/calendar-years/${YEAR}/complete`]: (init) => {
        sentComplete = JSON.parse(String(init?.body));
        current = complete;
        return { status: 200, body: complete };
      },
    });
    const user = await signInAndOpen('/calendar');
    const section = await statusSection();
    expect(await within(section).findByText('Draft', { selector: '.badge' })).toBeInTheDocument();
    // The Draft requirement for date-affecting holiday changes is stated plainly.
    expect(within(section).getByText(/needs the year to be/)).toBeInTheDocument();
    expect(within(section).getByText(/renaming a holiday is always allowed/)).toBeInTheDocument();
    expect(within(section).getByText(/submit overtime for a year only while it is/)).toBeInTheDocument();
    expect(within(section).queryByLabelText('Reason for reopening')).not.toBeInTheDocument();

    // Completing needs the explicit annual-notice confirmation; the button stays disabled until it is given.
    expect(within(section).getByRole('button', { name: `Mark ${YEAR} Complete` })).toBeDisabled();
    await user.click(within(section).getByLabelText(/annual public-holiday notice/));
    await user.click(within(section).getByRole('button', { name: `Mark ${YEAR} Complete` }));
    expect(await within(section).findByText(`The ${YEAR} calendar was marked Complete.`)).toBeInTheDocument();
    expect(sentComplete).toEqual({ noticeConfirmed: true });
    expect(await within(section).findByText(/marked Complete by Synthetic Admin/)).toBeInTheDocument();
    expect(within(section).queryByRole('button', { name: `Mark ${YEAR} Complete` })).not.toBeInTheDocument();
  });

  it('requires a reason before Reopen, sends it trimmed, and then shows Draft', async () => {
    let current = complete;
    let sent: Record<string, unknown> | null = null;
    const calls = mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/employees': () => ({ status: 200, body: employeeList }),
      'GET /api/leave/holidays': () => ({ status: 200, body: holidays }),
      [STATUS]: () => ({ status: 200, body: current }),
      [`POST /api/leave/calendar-years/${YEAR}/reopen`]: (init) => {
        sent = JSON.parse(String(init?.body));
        current = draft;
        return { status: 200, body: draft };
      },
    });
    const user = await signInAndOpen('/calendar');
    const section = await statusSection();
    await within(section).findByText(/marked Complete by Synthetic Admin/);

    expect(within(section).queryByLabelText('Reason for reopening')).not.toBeInTheDocument(); // revealed only after pressing Reopen
    await user.click(within(section).getByRole('button', { name: `Reopen ${YEAR}` }));
    await user.click(within(section).getByRole('button', { name: `Confirm reopening ${YEAR}` }));
    expect(await within(section).findByText('A reason is required to reopen a year.')).toBeInTheDocument();
    await user.type(within(section).getByLabelText('Reason for reopening'), '   ');
    await user.click(within(section).getByRole('button', { name: `Confirm reopening ${YEAR}` }));
    expect(await within(section).findByText('A reason is required to reopen a year.')).toBeInTheDocument();
    expect(calls.some((c) => c.includes('/reopen'))).toBe(false); // nothing was sent

    await user.type(within(section).getByLabelText('Reason for reopening'), '  late holiday announced  ');
    await user.click(within(section).getByRole('button', { name: `Confirm reopening ${YEAR}` }));
    expect(await within(section).findByText(`The ${YEAR} calendar was reopened.`)).toBeInTheDocument();
    expect(sent).toEqual({ reason: 'late holiday announced' });
    expect(await within(section).findByText('Draft', { selector: '.badge' })).toBeInTheDocument();
    expect(within(section).queryByLabelText('Reason for reopening')).not.toBeInTheDocument();
  });

  it('shows the server refusal for a status change and leaves the status as it was', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/employees': () => ({ status: 200, body: employeeList }),
      'GET /api/leave/holidays': () => ({ status: 200, body: holidays }),
      [STATUS]: () => ({ status: 200, body: draft }),
      [`POST /api/leave/calendar-years/${YEAR}/complete`]: () => ({
        status: 409, body: { title: 'Conflict', detail: `The ${YEAR} holiday calendar is already Complete.` },
      }),
    });
    const user = await signInAndOpen('/calendar');
    const section = await statusSection();
    await user.click(await within(section).findByLabelText(/annual public-holiday notice/));
    await user.click(await within(section).findByRole('button', { name: `Mark ${YEAR} Complete` }));
    expect(await within(section).findByRole('alert')).toHaveTextContent('already Complete');
    expect(within(section).getByText('Draft', { selector: '.badge' })).toBeInTheDocument();
  });

  it('locks what a Complete year does not allow, says why, and keeps the binding Federal holiday and a rename', async () => {
    const calls = mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/employees': () => ({ status: 200, body: employeeList }),
      'GET /api/leave/holidays': () => ({ status: 200, body: holidays }),
      [STATUS]: () => ({ status: 200, body: complete }),
      'PUT /api/leave/holidays/h1': () => ({ status: 200, body: { ...holidays[0], name: 'Renamed Day', version: 1 } }),
    });
    const user = await signInAndOpen('/calendar');
    await within(await statusSection()).findByText(/marked Complete by/);
    const note = await screen.findByText(new RegExp(`${YEAR} is Complete, so holidays cannot be removed or moved`));
    // Remove is off, and the reason is attached to it.
    const remove = screen.getByRole('button', { name: 'Remove Synthetic Day' });
    expect(remove).toBeDisabled();
    expect(remove).toHaveAccessibleDescription(note.textContent!);
    // Adding: only the binding Federal holiday stays available, and it is the one selected.
    await user.click(screen.getByRole('button', { name: 'Add holiday' }));
    const dialog = screen.getByRole('dialog');
    expect(dialog).toContainElement(document.activeElement as HTMLElement);   // focus moved in even though the first radio is disabled
    expect(within(dialog).getByRole('radio', { name: 'Company holiday' })).toBeDisabled();
    expect(within(dialog).getByRole('radio', { name: 'Optional State event' })).toBeDisabled();
    expect(within(dialog).getByRole('radio', { name: 'Binding Federal holiday' })).toBeEnabled();
    expect(within(dialog).getByRole('radio', { name: 'Binding Federal holiday' })).toBeChecked();
    expect(within(dialog).getByRole('radio', { name: 'Company holiday' })).toHaveAccessibleDescription(/only a binding Federal holiday can be recorded/);
    expect(within(dialog).getByLabelText('Binding holiday date')).toBeInTheDocument();
    await user.keyboard('{Escape}');
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    // A rename is still allowed; the date is not.
    await user.click(screen.getByRole('button', { name: 'Edit Synthetic Day' }));
    expect(screen.getByLabelText('Holiday date')).toBeDisabled();
    const name = screen.getByLabelText('Holiday name');
    await user.clear(name);
    await user.type(name, 'Renamed Day');
    await user.click(screen.getByRole('button', { name: 'Save' }));
    expect(await screen.findByText('Holiday updated.')).toBeInTheDocument();
    expect(calls).toContain('PUT /api/leave/holidays/h1');
  });

  it('still shows the server refusal when the status is unknown and a holiday cannot be added', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/employees': () => ({ status: 200, body: employeeList }),
      'GET /api/leave/holidays': () => ({ status: 200, body: holidays }),
      [STATUS]: () => ({ status: 500, body: { title: 'Error', detail: 'x' } }),
      'POST /api/leave/holidays': () => ({
        status: 409,
        body: { title: 'Conflict', detail: `The ${YEAR} holiday calendar is Complete, so a holiday cannot be added, deleted or moved in it.` },
      }),
    });
    const user = await signInAndOpen('/calendar');
    await screen.findByText('The calendar status could not be loaded.');
    await user.click(screen.getByRole('button', { name: 'Add holiday' }));
    await user.type(screen.getByLabelText('Date'), `${YEAR}-05-01`);
    await user.type(screen.getByLabelText('Name'), 'Synthetic');
    await user.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Add holiday' }));
    expect(await screen.findByText(/is Complete, so a holiday cannot be added, deleted or moved/)).toBeInTheDocument();
  });

  it('keeps the page usable when the status cannot be loaded', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/employees': () => ({ status: 200, body: employeeList }),
      'GET /api/leave/holidays': () => ({ status: 200, body: holidays }),
      [STATUS]: () => ({ status: 500, body: { title: 'Unexpected error', detail: 'Something went wrong.' } }),
    });
    await signInAndOpen('/calendar');
    expect(await screen.findByText('The calendar status could not be loaded.')).toBeInTheDocument();
    expect(await screen.findByText('Synthetic Day')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: `Mark ${YEAR} Complete` })).not.toBeInTheDocument();
  });

  it('lists the completion blockers and offers to classify an unclassified holiday', async () => {
    let sent: Record<string, unknown> | null = null;
    const legacy = { ...holidays[0], id: 'h9', name: 'Old entry', type: 'UNCLASSIFIED' as const };
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/employees': () => ({ status: 200, body: employeeList }),
      'GET /api/leave/holidays': () => ({ status: 200, body: [legacy] }),
      [STATUS]: () => ({
        status: 200,
        body: { ...draft, unclassifiedCount: 1, completionBlockers: ['1 holiday is unclassified.', 'Exactly six selected holidays are required (found 0).'] },
      }),
      'POST /api/leave/holidays/h9/classify': (init) => {
        sent = JSON.parse(String(init?.body));
        return { status: 200, body: { ...legacy, type: 'MANDATORY', mandatoryKind: 'NATIONAL_DAY' } };
      },
    });
    const user = await signInAndOpen('/calendar');
    const section = await statusSection();
    const list = await within(section).findByRole('list', { name: 'Completion blockers' });
    expect(within(list).getByText('1 holiday is unclassified.')).toBeInTheDocument();
    await user.selectOptions(await screen.findByLabelText('Type for Old entry'), 'MANDATORY');
    await user.selectOptions(screen.getByLabelText('Category for Old entry'), 'NATIONAL_DAY');
    await user.click(screen.getByRole('button', { name: 'Classify Old entry' }));
    await screen.findByText('Holiday classified.');
    expect(sent).toMatchObject({ type: 'MANDATORY', mandatoryKind: 'NATIONAL_DAY', version: 0 });
  });

  it('explains a legacy-complete year and shows derived replacement days as read-only', async () => {
    const derived = { ...holidays[0], id: 'h8', name: 'Sunday event (replacement)', type: 'STATUTORY_SUBSTITUTE' as const,
      replacesHolidayId: 'h1', replacementReason: 'SUNDAY_REST_DAY' as const };
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/employees': () => ({ status: 200, body: employeeList }),
      'GET /api/leave/holidays': () => ({ status: 200, body: [holidays[0], derived] }),
      [STATUS]: () => ({ status: 200, body: { ...complete, completionRulesVersion: null, jurisdiction: null, noticeDeclaredAt: null, legacyComplete: true } }),
    });
    await signInAndOpen('/calendar');
    const section = await statusSection();
    expect(await within(section).findByText(/before holidays were classified/)).toBeInTheDocument();
    expect(await screen.findByText(/automatic, Sunday rest day/)).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Edit Sunday event (replacement)' })).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Edit Synthetic Day' })).toBeInTheDocument();
  });

  it('sends the chosen type, and the category only for a mandatory holiday', async () => {
    const sent: Record<string, unknown>[] = [];
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/employees': () => ({ status: 200, body: employeeList }),
      'GET /api/leave/holidays': () => ({ status: 200, body: holidays }),
      [STATUS]: () => ({ status: 200, body: draft }),
      'POST /api/leave/holidays': (init) => {
        sent.push(JSON.parse(String(init?.body)));
        return { status: 201, body: holidays[0] };
      },
    });
    const user = await signInAndOpen('/calendar');
    await screen.findByText('Synthetic Day');
    expect(screen.queryByRole('option', { name: 'Unclassified' })).not.toBeInTheDocument();
    expect(screen.queryByRole('option', { name: /replacement/i })).not.toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Add holiday' }));
    await user.type(screen.getByLabelText('Date'), `${YEAR}-08-31`);
    await user.type(screen.getByLabelText('Name'), 'National Day');
    await user.selectOptions(screen.getByLabelText('Type'), 'MANDATORY');
    await user.selectOptions(screen.getByLabelText('Mandatory category'), 'NATIONAL_DAY');
    await user.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Add holiday' }));
    await screen.findByText('Holiday added.');
    await user.click(screen.getByRole('button', { name: 'Add holiday' }));
    await user.selectOptions(screen.getByLabelText('Type'), 'SELECTED_SIX');
    expect(screen.queryByLabelText('Mandatory category')).not.toBeInTheDocument();
    await user.type(screen.getByLabelText('Date'), `${YEAR}-09-01`);
    await user.type(screen.getByLabelText('Name'), 'Selected');
    await user.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Add holiday' }));
    await waitFor(() => expect(sent).toHaveLength(2));
    expect(sent[0]).toEqual({ date: `${YEAR}-08-31`, name: 'National Day', type: 'MANDATORY', mandatoryKind: 'NATIONAL_DAY' });
    expect(sent[1]).toEqual({ date: `${YEAR}-09-01`, name: 'Selected', type: 'SELECTED_SIX', mandatoryKind: null });
  });

  it('gives the Payroll Officer no calendar page and therefore no Complete or Reopen controls', async () => {
    const calls = mockApi({
      'POST /api/auth/login': loginAs(officer),
      'GET /api/employees': () => ({ status: 200, body: employeeList }),
    });
    await signInAndOpen('/calendar');
    expect(await screen.findByText('This page is not available for your role.')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: new RegExp(`Mark ${YEAR} Complete|Reopen ${YEAR}`) })).not.toBeInTheDocument();
    expect(calls.some((c) => c.includes('calendar-years'))).toBe(false);
  });
});
