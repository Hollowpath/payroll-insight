import { screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { setAccessToken } from './api';
import { admin, count, employee, location, loginAs, mockApi, officer, only, signIn, start } from './test-harness';
import type { BindingResult, CalendarYearView, NotificationItem, SubstituteHoliday } from './types';

beforeEach(() => setAccessToken(null));
afterEach(() => vi.unstubAllGlobals());

const note = (over: Partial<NotificationItem> = {}): NotificationItem => ({
  id: 'n1', eventType: 'PAYROLL_SUBMITTED', subjectType: 'PAYROLL_RUN', subjectId: 'run-1', linkPath: '/payroll',
  params: { wageMonth: '2026-01', decidedByRole: 'PAYROLL_OFFICER' }, createdAt: '2026-01-30T10:05:00Z', readAt: null, ...over,
});

describe('notification bell', () => {
  it('shows the unread count, lists the notifications in plain words and marks one read from the list', async () => {
    let read = false;
    const calls = mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/notifications': () => ({ status: 200, body: { unreadCount: read ? 1 : 2, notifications: [
        note({ readAt: read ? '2026-01-30T11:00:00Z' : null }),
        note({ id: 'n2', eventType: 'LEAVE_SUBMITTED', subjectType: 'LEAVE_REQUEST', linkPath: '/approvals', params: { requesterName: 'Synthetic Employee', startDate: '2026-03-02', endDate: '2026-03-04' } }),
      ] } }),
      'POST /api/notifications/n1/read': () => { read = true; return { status: 200, body: note({ readAt: '2026-01-30T11:00:00Z' }) }; },
    });
    const user = start('/employees');
    await signIn(user);
    const bell = await screen.findByRole('button', { name: 'Notifications, 2 unread' });
    await user.click(bell);
    const panel = await screen.findByRole('region', { name: 'Notifications' });
    expect(within(panel).getByText('Payroll for 2026-01 was submitted for your approval.')).toBeInTheDocument();
    expect(within(panel).getByText('Synthetic Employee submitted a leave request (2026-03-02 to 2026-03-04).')).toBeInTheDocument();
    await user.click(within(panel).getAllByRole('button', { name: 'Mark read' })[0]);
    await waitFor(() => expect(screen.getByRole('button', { name: 'Notifications, 1 unread' })).toBeInTheDocument());
    expect(count(calls, 'POST /api/notifications/n1/read')).toBe(1);
    expect(within(panel).getAllByRole('button', { name: 'Mark read' })).toHaveLength(1);
  });

  it('Open: waits for the mark-read to succeed, then closes the panel and follows the link', async () => {
    let release: () => void = () => {};
    const gate = new Promise<void>((r) => { release = r; });
    const calls = mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/notifications': () => ({ status: 200, body: { unreadCount: 1, notifications: [note()] } }),
      'POST /api/notifications/n1/read': async () => { await gate; return { status: 200, body: note({ readAt: '2026-01-30T11:00:00Z' }) }; },
      'GET /api/payroll/runs': () => ({ status: 200, body: { runs: [] } }),
    });
    const user = start('/employees');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'Notifications, 1 unread' }));
    await user.click(within(await screen.findByRole('region', { name: 'Notifications' })).getByRole('link', { name: 'Open' }));
    // The request is still in flight: nothing has moved and the panel is still open.
    await waitFor(() => expect(count(calls, 'POST /api/notifications/n1/read')).toBe(1));
    expect(location()).toBe('/employees');
    expect(screen.getByRole('region', { name: 'Notifications' })).toBeInTheDocument();
    release();
    await waitFor(() => expect(location()).toBe('/payroll'));
    expect(screen.queryByRole('region', { name: 'Notifications' })).not.toBeInTheDocument();
  });

  it('Open: when marking read is refused, stays on the page with the panel open and the refusal visible', async () => {
    const calls = mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/notifications': () => ({ status: 200, body: { unreadCount: 1, notifications: [note()] } }),
      'POST /api/notifications/n1/read': () => ({ status: 404, body: { title: 'Not found', detail: 'Notification not found.' } }),
      'GET /api/payroll/runs': () => ({ status: 200, body: { runs: [] } }),
    });
    const user = start('/employees');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'Notifications, 1 unread' }));
    const panel = await screen.findByRole('region', { name: 'Notifications' });
    await user.click(within(panel).getByRole('link', { name: 'Open' }));
    expect(await within(panel).findByText('Notification not found.')).toBeInTheDocument();
    expect(location()).toBe('/employees');
    expect(screen.getByRole('region', { name: 'Notifications' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Notifications, 1 unread' })).toBeInTheDocument();
    expect(calls.some((c) => c.key === 'GET /api/payroll/runs')).toBe(false);
  });

  it('Open: an already-read notification navigates at once without another mark-read request', async () => {
    const calls = mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/notifications': () => ({ status: 200, body: { unreadCount: 0, notifications: [note({ readAt: '2026-01-30T11:00:00Z' })] } }),
      'GET /api/payroll/runs': () => ({ status: 200, body: { runs: [] } }),
    });
    const user = start('/employees');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'Notifications' }));
    await user.click(within(await screen.findByRole('region', { name: 'Notifications' })).getByRole('link', { name: 'Open' }));
    await waitFor(() => expect(location()).toBe('/payroll'));
    expect(count(calls, 'POST /api/notifications/n1/read')).toBe(0);
    expect(screen.queryByRole('region', { name: 'Notifications' })).not.toBeInTheDocument();
  });

  it('links the payslip notification to the payslips page for an Employee', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(employee),
      'GET /api/notifications': () => ({ status: 200, body: { unreadCount: 1, notifications: [note({ id: 'n9', eventType: 'PAYSLIP_AVAILABLE', subjectType: 'PAYSLIP_DOCUMENT', linkPath: '/payslips', params: { wageMonth: '2026-01' } })] } }),
      'POST /api/notifications/n9/read': () => ({ status: 200, body: note({ id: 'n9', readAt: '2026-01-30T11:00:00Z' }) }),
      'GET /api/me/payslips': () => ({ status: 200, body: { payslips: [] } }),
    });
    const user = start('/leave');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'Notifications, 1 unread' }));
    const panel = await screen.findByRole('region', { name: 'Notifications' });
    expect(within(panel).getByText('Your payslip for 2026-01 is available.')).toBeInTheDocument();
    await user.click(within(panel).getByRole('link', { name: 'Open' }));
    await waitFor(() => expect(location()).toBe('/payslips'));
    expect(await screen.findByRole('heading', { name: 'My payslips' })).toBeInTheDocument();
  });

  it('shows a mark-read failure and leaves the unread count alone', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/notifications': () => ({ status: 200, body: { unreadCount: 1, notifications: [note()] } }),
      'POST /api/notifications/n1/read': () => ({ status: 404, body: { title: 'Not found', detail: 'Notification not found.' } }),
    });
    const user = start('/employees');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'Notifications, 1 unread' }));
    await user.click(await screen.findByRole('button', { name: 'Mark read' }));
    expect(await screen.findByText('Notification not found.')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Notifications, 1 unread' })).toBeInTheDocument();
  });

  it('shows the empty state and a load failure without breaking the page', async () => {
    mockApi({ 'POST /api/auth/login': loginAs(admin) });
    let user = start('/employees');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'Notifications' }));
    expect(await screen.findByText('You have no notifications.')).toBeInTheDocument();
    vi.unstubAllGlobals();
    document.body.innerHTML = '';
    setAccessToken(null);
    mockApi({ 'POST /api/auth/login': loginAs(admin), 'GET /api/notifications': () => ({ status: 500, body: { title: 'Error', detail: 'Notifications are unavailable.' } }) });
    user = start('/employees');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'Notifications' }));
    expect(await screen.findByText('Notifications are unavailable.')).toBeInTheDocument();
    expect(screen.getByRole('navigation', { name: 'Main' })).toBeInTheDocument();
  });
});

const sub = (over: Partial<SubstituteHoliday> = {}): SubstituteHoliday => ({
  id: 's1', employeeId: 'e2', employeeNo: 'EMP-0002', employeeName: 'Synthetic Employee', leaveRequestId: 'l1',
  leaveStartDate: '2026-03-02', leaveEndDate: '2026-03-06', originDate: '2026-03-04', originHolidayType: 'MANDATORY', status: 'ENTITLED',
  scheduledDate: null, scheduledAt: null, version: 0, ...over,
});

describe('substitute days', () => {
  it('lets the Admin schedule with the entitlement version and shows the server refusal as given', async () => {
    let refuse = true;
    let item = sub();
    const calls = mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/substitute-holidays': () => ({ status: 200, body: [item] }),
      'POST /api/substitute-holidays/s1/schedule': () => {
        if (refuse) return { status: 409, body: { title: 'Conflict', detail: 'That day is already a holiday. No change was made.', errors: { scheduledDate: 'That day is already a holiday.' } } };
        item = sub({ status: 'SCHEDULED', scheduledDate: '2026-03-09', version: 1 });
        return { status: 200, body: item };
      },
    });
    const user = start('/substitute-days');
    await signIn(user);
    const date = await screen.findByLabelText('Date for EMP-0002 origin 2026-03-04');
    await user.click(screen.getByRole('button', { name: 'Schedule' }));
    expect(await screen.findByText('Choose the date to schedule.')).toBeInTheDocument();
    await user.type(date, '2026-03-05');
    await user.click(screen.getByRole('button', { name: 'Schedule' }));
    expect(await screen.findByText('That day is already a holiday.')).toBeInTheDocument();
    refuse = false;
    await user.clear(screen.getByLabelText('Date for EMP-0002 origin 2026-03-04'));
    await user.type(screen.getByLabelText('Date for EMP-0002 origin 2026-03-04'), '2026-03-09');
    await user.click(screen.getByRole('button', { name: 'Schedule' }));
    expect(await screen.findByRole('button', { name: 'Reschedule' })).toBeInTheDocument();
    const posts = only(calls, 'POST /api/substitute-holidays/s1/schedule');
    expect(JSON.parse(posts[1].body!)).toEqual({ scheduledDate: '2026-03-09', version: 0 });
    expect(screen.getByText('Scheduled')).toBeInTheDocument();
  });

  it('is read only for the Officer, who also sees their own entitlements', async () => {
    mockApi({
      'POST /api/auth/login': loginAs(officer),
      'GET /api/substitute-holidays': () => ({ status: 200, body: [sub()] }),
      'GET /api/leave/my/substitute-holidays': () => ({ status: 200, body: [sub({ id: 's2', employeeNo: 'EMP-0001', employeeName: 'Synthetic Officer' })] }),
    });
    const user = start('/substitute-days');
    await signIn(user);
    expect(await screen.findByRole('heading', { name: 'All entitlements (read only)' })).toBeInTheDocument();
    expect(screen.getByRole('heading', { name: 'My substitute days' })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Schedule' })).not.toBeInTheDocument();
  });

  it('shows an Employee only their own entitlements and never asks for the management list', async () => {
    const calls = mockApi({
      'POST /api/auth/login': loginAs(employee),
      'GET /api/leave/my/substitute-holidays': () => ({ status: 200, body: [sub()] }),
    });
    const user = start('/substitute-days');
    await signIn(user);
    expect(await screen.findByRole('heading', { name: 'My substitute days' })).toBeInTheDocument();
    expect(screen.queryByRole('heading', { name: /All entitlements/ })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /chedule/ })).not.toBeInTheDocument();
    expect(calls.some((c) => c.key.startsWith('GET /api/substitute-holidays'))).toBe(false);
  });

  it('shows the empty state and an error with retry', async () => {
    let fail = true;
    mockApi({
      'POST /api/auth/login': loginAs(admin),
      'GET /api/substitute-holidays': () => (fail ? { status: 500, body: { title: 'Error', detail: 'Substitute days are unavailable.' } } : { status: 200, body: [] }),
    });
    const user = start('/substitute-days');
    await signIn(user);
    expect(await screen.findByText('Substitute days are unavailable.')).toBeInTheDocument();
    fail = false;
    await user.click(screen.getByRole('button', { name: 'Try again' }));
    expect(await screen.findByText('No substitute-day entitlements.')).toBeInTheDocument();
  });
});

const YEAR = new Date().getFullYear();
const draftYear: CalendarYearView = {
  year: YEAR, status: 'DRAFT', completedAt: null, completedByName: null, completionRulesVersion: null, jurisdiction: null,
  noticeDeclaredAt: null, legacyComplete: false, unclassifiedCount: 0, completionBlockers: [],
};
const result = (over: Partial<BindingResult> = {}): BindingResult => ({
  holiday: { id: 'h1', date: `${YEAR}-09-16`, name: 'Added Day', version: 0, type: 'ADDITIONAL_FEDERAL', mandatoryKind: null, replacesHolidayId: null, replacementReason: null },
  leaveRecounted: 2, entitlementsCreated: 1, overtimeInvalidated: 0, substitutesDisplaced: 0, ...over,
});

describe('calendar: binding and optional holidays', () => {
  const base = (extra = {}) => ({
    'POST /api/auth/login': loginAs(admin),
    'GET /api/leave/holidays': () => ({ status: 200, body: [] }),
    [`GET /api/leave/calendar-years/${YEAR}`]: () => ({ status: 200, body: draftYear }),
    ...extra,
  });

  it('records a binding Federal holiday only after a confirmation and shows what the server changed', async () => {
    const calls = mockApi(base({ 'POST /api/leave/holidays/binding-federal': () => ({ status: 201, body: result() }) }));
    const user = start('/calendar');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'Add holiday' }));
    await user.click(screen.getByRole('radio', { name: 'Binding Federal holiday' }));
    const form = (await screen.findByRole('heading', { name: 'Record a binding Federal holiday' })).closest('form')!;
    await user.type(within(form).getByLabelText('Binding holiday date'), `${YEAR}-09-16`);
    await user.type(within(form).getByLabelText('Binding holiday name'), 'Added Day');
    expect(within(form).getByRole('button', { name: 'Record binding holiday' })).toBeDisabled();
    await user.click(within(form).getByRole('checkbox'));
    await user.click(within(form).getByRole('button', { name: 'Record binding holiday' }));
    expect(await screen.findByText(/2 leave request\(s\) recounted, 1 substitute entitlement\(s\) created, 0 overtime entry\(ies\) invalidated, 0 substitute day\(s\) displaced/)).toBeInTheDocument();
    const [call] = only(calls, 'POST /api/leave/holidays/binding-federal');
    expect(JSON.parse(call.body!)).toEqual({ date: `${YEAR}-09-16`, name: 'Added Day', confirmed: true });
  });

  it('shows the optional-adoption refusal exactly as given (for example a locked payroll month)', async () => {
    mockApi(base({ 'POST /api/leave/holidays/optional-adoption': () => ({ status: 409, body: { title: 'Conflict', detail: 'Payroll month 2026-01 is Submitted; return it to Draft first.' } }) }));
    const user = start('/calendar');
    await signIn(user);
    await user.click(await screen.findByRole('button', { name: 'Add holiday' }));
    await user.click(screen.getByRole('radio', { name: 'Optional State event' }));
    const form = (await screen.findByRole('heading', { name: 'Adopt an optional State event' })).closest('form')!;
    await user.type(within(form).getByLabelText('Optional holiday date'), `${YEAR}-01-20`);
    await user.type(within(form).getByLabelText('Optional holiday name'), 'State Event');
    await user.click(within(form).getByRole('checkbox'));
    await user.click(within(form).getByRole('button', { name: 'Adopt optional holiday' }));
    expect(await within(form).findByRole('alert')).toHaveTextContent('Payroll month 2026-01 is Submitted; return it to Draft first.');
  });

  it('keeps the calendar pages Admin only: the Officer gets the neutral message', async () => {
    const calls = mockApi({ 'POST /api/auth/login': loginAs(officer) });
    const user = start('/calendar');
    await signIn(user);
    expect(await screen.findByText('This page is not available for your role.')).toBeInTheDocument();
    expect(calls.some((c) => c.key.includes('binding-federal') || c.key.includes('/api/leave/holidays'))).toBe(false);
  });
});
