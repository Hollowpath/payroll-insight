import { useState, type FormEvent } from 'react';
import { ApiError, api } from '../api';
import { useAuth } from '../auth';
import { Empty, ErrorState, Loading, useLoad } from '../components';
import type { SubstituteHoliday } from '../types';

const statusLabel: Record<string, string> = { ENTITLED: 'Not scheduled yet', SCHEDULED: 'Scheduled' };

function ScheduleRow({ item, onDone }: { item: SubstituteHoliday; onDone: () => void }) {
  const [date, setDate] = useState(item.scheduledDate ?? '');
  const [failure, setFailure] = useState<{ message: string; field?: string } | null>(null);
  const [busy, setBusy] = useState(false);

  async function save(e: FormEvent) {
    e.preventDefault();
    if (!date) {
      setFailure({ message: 'Choose the date to schedule.' });
      return;
    }
    setBusy(true);
    setFailure(null);
    try {
      await api.scheduleSubstitute(item, date);
      onDone();
    } catch (err) {
      // The server's message is shown as given (a stale version, a non-working day, a clash with leave, and so on).
      setFailure({ message: err instanceof ApiError ? (err.fieldErrors.scheduledDate ?? err.message) : 'Something went wrong.' });
      if (err instanceof ApiError && err.status === 409) onDone();
    } finally {
      setBusy(false);
    }
  }

  return (
    <form onSubmit={save} className="search" aria-label={`Schedule substitute day for ${item.employeeNo} origin ${item.originDate}`} noValidate>
      <input type="date" aria-label={`Date for ${item.employeeNo} origin ${item.originDate}`} value={date} onChange={(e) => setDate(e.target.value)} />
      <button type="submit" className="button" disabled={busy}>{item.status === 'SCHEDULED' ? 'Reschedule' : 'Schedule'}</button>
      {failure && <span role="alert" className="field-error">{failure.message}</span>}
    </form>
  );
}

function Table({ items, canSchedule, showEmployee, onDone }: { items: SubstituteHoliday[]; canSchedule: boolean; showEmployee: boolean; onDone: () => void }) {
  return (
    <table className="table">
      <thead>
        <tr>
          {showEmployee && <th scope="col">Employee</th>}
          <th scope="col">Holiday on leave</th><th scope="col">Leave</th><th scope="col">Status</th><th scope="col">Substitute day</th>
          {canSchedule && <th scope="col">Schedule</th>}
        </tr>
      </thead>
      <tbody>
        {items.map((s) => (
          <tr key={s.id}>
            {showEmployee && <td>{s.employeeNo} {s.employeeName}</td>}
            <td>{s.originDate}</td>
            <td>{s.leaveStartDate}{s.leaveEndDate !== s.leaveStartDate ? ` to ${s.leaveEndDate}` : ''}</td>
            <td><span className="badge">{statusLabel[s.status] ?? s.status}</span></td>
            <td>{s.scheduledDate ?? '—'}</td>
            {canSchedule && <td><ScheduleRow key={`${s.id}-${s.version}`} item={s} onDone={onDone} /></td>}
          </tr>
        ))}
      </tbody>
    </table>
  );
}

/**
 * Substitute days. The Admin sees every entitlement and schedules or reschedules them; the Payroll Officer reads every
 * entitlement (and their own); an Employee reads only their own. The server enforces all of it.
 */
export function SubstituteDaysPage() {
  const { user } = useAuth();
  const manages = user?.role === 'ADMIN' || user?.role === 'PAYROLL_OFFICER';
  const hasOwn = user?.role === 'EMPLOYEE' || user?.role === 'PAYROLL_OFFICER';
  const all = useLoad(() => (manages ? api.substituteHolidays() : Promise.resolve([] as SubstituteHoliday[])), [manages]);
  const own = useLoad(() => (hasOwn ? api.mySubstituteHolidays() : Promise.resolve([] as SubstituteHoliday[])), [hasOwn]);
  const reloadAll = () => {
    all.reload();
    own.reload();
  };

  return (
    <section>
      <h1>Substitute days</h1>
      <p className="muted">
        When a public holiday falls on a day an employee was on leave or a rest day, the employee is entitled to a substitute
        day. The Admin schedules it; the employee is notified.
      </p>
      {manages && (
        <section aria-labelledby="sub-all-h">
          <h2 id="sub-all-h">{user?.role === 'ADMIN' ? 'All entitlements' : 'All entitlements (read only)'}</h2>
          {all.loading && <Loading />}
          {!all.loading && all.error != null && <ErrorState error={all.error} onRetry={all.reload} />}
          {!all.loading && !all.error && all.data && (all.data.length === 0
            ? <Empty>No substitute-day entitlements.</Empty>
            : <Table items={all.data} canSchedule={user?.role === 'ADMIN'} showEmployee onDone={reloadAll} />)}
        </section>
      )}
      {hasOwn && (
        <section aria-labelledby="sub-own-h">
          <h2 id="sub-own-h">My substitute days</h2>
          {own.loading && <Loading />}
          {!own.loading && own.error != null && <ErrorState error={own.error} onRetry={own.reload} />}
          {!own.loading && !own.error && own.data && (own.data.length === 0
            ? <Empty>You have no substitute-day entitlements.</Empty>
            : <Table items={own.data} canSchedule={false} showEmployee={false} onDone={reloadAll} />)}
        </section>
      )}
    </section>
  );
}
