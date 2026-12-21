import { screen, waitFor, within } from '@testing-library/react';
import { fireEvent } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { setAccessToken } from './http';
import { admin, count, loginAs, mockApi, only, signIn, start } from './test-harness';
import type { SubstituteHoliday } from './types';

const sub = (over: Partial<SubstituteHoliday> = {}): SubstituteHoliday => ({
  id: 's1', employeeId: 'e2', employeeNo: 'EMP-0002', employeeName: 'Synthetic Employee', leaveRequestId: 'l1',
  leaveStartDate: '2026-03-02', leaveEndDate: '2026-03-06', originDate: '2026-03-04', originHolidayType: 'MANDATORY', status: 'ENTITLED',
  scheduledDate: null, scheduledAt: null, version: 0, scheduleYear: 2026, ...over,
});
const s2 = () => sub({ id: 's2', employeeNo: 'EMP-0003', employeeName: 'Other Employee', originDate: '2026-03-05' });
const input1 = () => screen.getByLabelText('Date for EMP-0002 origin 2026-03-04') as HTMLInputElement;
const input2 = () => screen.getByLabelText('Date for EMP-0003 origin 2026-03-05') as HTMLInputElement;
const type = (el: HTMLElement, value: string) => fireEvent.change(el, { target: { value } });

afterEach(() => {
  vi.unstubAllGlobals();
  setAccessToken(null);
});

async function open(extra: Parameters<typeof mockApi>[0], items: SubstituteHoliday[] = [sub(), s2()]) {
  const calls = mockApi({
    'POST /api/auth/login': loginAs(admin),
    'GET /api/substitute-holidays': () => ({ status: 200, body: items }),
    ...extra,
  });
  const user = start('/substitute-days');
  await signIn(user);
  await screen.findByLabelText('Date for EMP-0002 origin 2026-03-04');
  return { calls, user };
}

describe('scheduling a substitute day: validation and refreshes', () => {
  it('keeps the typed date and shows the server\'s clash message without refreshing the list', async () => {
    const { calls, user } = await open({
      'POST /api/substitute-holidays/s1/schedule': () => ({ status: 409, body: { title: 'Conflict', detail: 'x', errors: { scheduledDate: 'The employee has pending or approved leave on 2026-03-10.' } } }),
    });
    type(input1(), '2026-03-10');
    const loads = count(calls, 'GET /api/substitute-holidays');
    await user.click(screen.getAllByRole('button', { name: 'Schedule' })[0]);
    expect(await screen.findByText('The employee has pending or approved leave on 2026-03-10.')).toBeInTheDocument();
    expect(input1().value).toBe('2026-03-10');
    expect(input1()).toHaveAttribute('aria-invalid', 'true');
    expect(count(calls, 'GET /api/substitute-holidays')).toBe(loads);
  });

  it('keeps the date and the message after a 400 field error', async () => {
    const { user } = await open({
      'POST /api/substitute-holidays/s1/schedule': () => ({ status: 400, body: { title: 'Validation failed', detail: 'x', errors: { scheduledDate: 'The date is before the employee\'s join date (2026-03-09).' } } }),
    });
    type(input1(), '2026-03-10');
    await user.click(screen.getAllByRole('button', { name: 'Schedule' })[0]);
    expect(await screen.findByText(/before the employee's join date/)).toBeInTheDocument();
    expect(input1().value).toBe('2026-03-10');
  });

  it('on a stale version refreshes the list but keeps every typed date, and says why', async () => {
    let loads = 0;
    const { user } = await open({
      'GET /api/substitute-holidays': () => { loads++; return { status: 200, body: [sub({ version: loads }), s2()] }; },
      'POST /api/substitute-holidays/s1/schedule': () => ({ status: 409, body: { title: 'Conflict', detail: 'The substitute holiday was changed by someone else. Reload and try again.' } }),
    });
    type(input1(), '2026-03-10');
    type(input2(), '2026-03-11');
    await user.click(screen.getAllByRole('button', { name: 'Schedule' })[0]);
    expect(await screen.findByText(/changed by someone else and the list has been refreshed/)).toBeInTheDocument();
    await waitFor(() => expect(loads).toBe(2));
    expect(input1().value).toBe('2026-03-10');
    expect(input2().value).toBe('2026-03-11');           // the other row's draft survived the refresh
  });

  it('one row failing leaves another row\'s draft and message alone', async () => {
    const { user } = await open({
      'POST /api/substitute-holidays/s1/schedule': () => ({ status: 409, body: { title: 'Conflict', detail: 'x', errors: { scheduledDate: 'Clash one.' } } }),
      'POST /api/substitute-holidays/s2/schedule': () => ({ status: 409, body: { title: 'Conflict', detail: 'x', errors: { scheduledDate: 'Clash two.' } } }),
    });
    type(input1(), '2026-03-10');
    type(input2(), '2026-03-11');
    const buttons = screen.getAllByRole('button', { name: 'Schedule' });
    await user.click(buttons[0]);
    await user.click(buttons[1]);
    expect(await screen.findByText('Clash one.')).toBeInTheDocument();
    expect(await screen.findByText('Clash two.')).toBeInTheDocument();
    expect(input1().value).toBe('2026-03-10');
    expect(input2().value).toBe('2026-03-11');
  });

  it('explains empty, wrong-year, weekend, origin and unchanged dates beside the input and sends nothing', async () => {
    const { calls, user } = await open({}, [sub(), sub({ id: 's3', employeeNo: 'EMP-0004', originDate: '2026-03-06', status: 'SCHEDULED', scheduledDate: '2026-03-12', version: 1 })]);
    const button = screen.getAllByRole('button', { name: /Schedule|Reschedule/ })[0];
    await user.click(button);
    expect(await screen.findByText('Choose the date to schedule.')).toBeInTheDocument();
    type(input1(), '2027-03-10');
    await user.click(button);
    expect(await screen.findByText('Choose a date in 2026.')).toBeInTheDocument();
    type(input1(), '2026-03-07');                                             // a Saturday
    await user.click(button);
    expect(await screen.findByText('Choose a Monday to Friday working day.')).toBeInTheDocument();
    type(input1(), '2026-03-04');
    await user.click(button);
    expect(await screen.findByText('The substitute day cannot be the holiday it stands in for.')).toBeInTheDocument();
    const other = screen.getByLabelText('Date for EMP-0004 origin 2026-03-06');
    await user.click(screen.getByRole('button', { name: 'Reschedule' }));
    expect(await screen.findByText('The substitute day is already scheduled for 2026-03-12.')).toBeInTheDocument();
    expect((other as HTMLInputElement).value).toBe('2026-03-12');
    expect(only(calls, 'POST /api/substitute-holidays/s1/schedule')).toHaveLength(0);
    expect(only(calls, 'POST /api/substitute-holidays/s3/schedule')).toHaveLength(0);
    // Editing the date removes the stale message.
    type(input1(), '2026-03-10');
    expect(screen.queryByText('The substitute day cannot be the holiday it stands in for.')).not.toBeInTheDocument();
  });

  it('a successful save clears only that row\'s draft and shows the scheduled date', async () => {
    let item = sub();
    const { user } = await open({
      'GET /api/substitute-holidays': () => ({ status: 200, body: [item, s2()] }),
      'POST /api/substitute-holidays/s1/schedule': () => { item = sub({ status: 'SCHEDULED', scheduledDate: '2026-03-10', version: 1 }); return { status: 200, body: item }; },
    });
    type(input1(), '2026-03-10');
    type(input2(), '2026-03-11');
    await user.click(screen.getAllByRole('button', { name: 'Schedule' })[0]);
    expect(await screen.findByRole('button', { name: 'Reschedule' })).toBeInTheDocument();
    const row = screen.getByLabelText('Date for EMP-0002 origin 2026-03-04').closest('tr')!;
    expect(within(row).getByText('Scheduled')).toBeInTheDocument();
    expect(input1().value).toBe('2026-03-10');
    expect(input2().value).toBe('2026-03-11');
  });

  it('keeps a newer date typed while the save is pending, after the save succeeds', async () => {
    let item = sub();
    let finish: () => void = () => {};
    const { user } = await open({
      'GET /api/substitute-holidays': () => ({ status: 200, body: [item, s2()] }),
      'POST /api/substitute-holidays/s1/schedule': async () => {
        await new Promise<void>((r) => { finish = r; });
        item = sub({ status: 'SCHEDULED', scheduledDate: '2026-03-10', version: 1 });
        return { status: 200, body: item };
      },
    });
    type(input1(), '2026-03-10');
    await user.click(screen.getAllByRole('button', { name: 'Schedule' })[0]);
    type(input1(), '2026-03-12');                                    // typed while the request is in flight
    finish();
    expect(await screen.findByRole('button', { name: 'Reschedule' })).toBeInTheDocument();
    expect(input1().value).toBe('2026-03-12');                       // not deleted by the earlier request's success
  });

  it('does not show a refusal of a date the Admin has already replaced beside the new date', async () => {
    let finish: () => void = () => {};
    const { user } = await open({
      'POST /api/substitute-holidays/s1/schedule': async () => {
        await new Promise<void>((r) => { finish = r; });
        return { status: 409, body: { title: 'Conflict', detail: 'x', errors: { scheduledDate: 'The employee has pending or approved leave on 2026-03-10.' } } };
      },
    });
    type(input1(), '2026-03-10');
    await user.click(screen.getAllByRole('button', { name: 'Schedule' })[0]);
    type(input1(), '2026-03-12');
    finish();
    await waitFor(() => expect(screen.getAllByRole('button', { name: 'Schedule' })[0]).toBeEnabled());
    expect(screen.queryByText(/pending or approved leave on 2026-03-10/)).not.toBeInTheDocument();
    expect(input1().value).toBe('2026-03-12');
    expect(input1()).not.toHaveAttribute('aria-invalid');
  });
});
