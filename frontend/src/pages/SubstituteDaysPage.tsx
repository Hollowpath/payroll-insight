import { useRef, useState, type FormEvent } from 'react';
import { ApiError, api } from '../api';
import { useAuth } from '../auth';
import { Empty, ErrorState, Loading, TableRegion, statusTone, useLoad } from '../components';
import type { SubstituteHoliday } from '../types';

const statusLabel: Record<string, string> = { ENTITLED: 'Not scheduled yet', SCHEDULED: 'Scheduled' };

export interface Note {
  message: string;
  /** error: the date was refused; info: the entitlement was refreshed because someone else changed it. */
  kind: 'error' | 'info';
}

/** The checks the server also makes, with its wording, so a mistake is explained beside the input without a round trip. */
export function checkDate(date: string, item: SubstituteHoliday): string | null {
  if (!date) return 'Choose the date to schedule.';
  if (item.scheduleYear && Number(date.slice(0, 4)) !== item.scheduleYear) return `Choose a date in ${item.scheduleYear}.`;
  const day = new Date(`${date}T00:00:00Z`).getUTCDay();
  if (day === 0 || day === 6) return 'Choose a Monday to Friday working day.';
  if (date === item.originDate) return 'The substitute day cannot be the holiday it stands in for.';
  if (date === item.scheduledDate) return `The substitute day is already scheduled for ${date}.`;
  return null;
}

interface RowState {
  drafts: Record<string, string>;
  notes: Record<string, Note>;
  setDraft: (id: string, value: string) => void;
  setNote: (id: string, note: Note | null) => void;
  /** The date the Admin has typed for this entitlement right now (the latest, even before the next render). */
  current: (id: string) => string | undefined;
  /** The entitlement was saved with `submitted`: forget that draft and its message (a newer draft typed meanwhile is kept), then refresh. */
  saved: (id: string, submitted: string) => void;
  refresh: () => void;
}

/**
 * One row's form. Its draft date and its message live in the page (keyed by entitlement), not here, so a refresh of either list, or a new
 * version of the row, can never clear what the Admin typed or the message they are reading.
 */
function ScheduleRow({ item, rows }: { item: SubstituteHoliday; rows: RowState }) {
  const [busy, setBusy] = useState(false);
  const date = rows.drafts[item.id] ?? item.scheduledDate ?? '';
  const note = rows.notes[item.id];
  const label = `${item.employeeNo} origin ${item.originDate}`;
  const noteId = `sub-note-${item.id}`;

  async function save(e: FormEvent) {
    e.preventDefault();
    const problem = checkDate(date, item);
    if (problem) {
      rows.setNote(item.id, { message: problem, kind: 'error' });
      return;
    }
    setBusy(true);
    rows.setNote(item.id, null);
    // The input stays editable while saving. What was submitted is remembered, and a result only touches the draft and message if the
    // Admin has not typed something newer meanwhile.
    const submitted = date;
    try {
      await api.scheduleSubstitute(item, submitted);
      rows.saved(item.id, submitted);
    } catch (err) {
      const stillThisDate = (rows.current(item.id) ?? item.scheduledDate ?? '') === submitted;
      if (err instanceof ApiError && err.status === 409 && !err.fieldErrors.scheduledDate) {
        // A stale version: the entitlement changed under the Admin. Refresh the list, keep what was typed, and say why.
        rows.setNote(item.id, { message: 'This entitlement was changed by someone else and the list has been refreshed. Check the date, then save again.', kind: 'info' });
        rows.refresh();
      } else if (stillThisDate) {
        // A refusal the Admin can fix by choosing another date (or a network failure): the date stays, no refresh. (A refusal of a date
        // they have already replaced is not shown beside the new one.)
        rows.setNote(item.id, { message: err instanceof ApiError ? (err.fieldErrors.scheduledDate ?? err.message) : 'Something went wrong.', kind: 'error' });
      }
    } finally {
      setBusy(false);
    }
  }

  return (
    <form onSubmit={save} className="search" aria-label={`Schedule substitute day for ${label}`} noValidate>
      <input
        type="date"
        aria-label={`Date for ${label}`}
        value={date}
        min={item.scheduleYear ? `${item.scheduleYear}-01-01` : undefined}
        max={item.scheduleYear ? `${item.scheduleYear}-12-31` : undefined}
        aria-invalid={note?.kind === 'error' ? true : undefined}
        aria-describedby={note ? noteId : undefined}
        onChange={(e) => {
          rows.setDraft(item.id, e.target.value);
          if (note?.kind === 'error') rows.setNote(item.id, null);
        }}
      />
      <button type="submit" className="button" disabled={busy}>{item.status === 'SCHEDULED' ? 'Reschedule' : 'Schedule'}</button>
      {note && <span id={noteId} role={note.kind === 'error' ? 'alert' : 'status'} className={note.kind === 'error' ? 'field-error' : 'muted'}>{note.message}</span>}
    </form>
  );
}

function Table({ items, canSchedule, showEmployee, rows }: { items: SubstituteHoliday[]; canSchedule: boolean; showEmployee: boolean; rows: RowState }) {
  return (
    <TableRegion><table className="table table--stacked">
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
            {showEmployee && <td data-label="Employee">{s.employeeNo} {s.employeeName}</td>}
            <td data-label="Holiday on leave">{s.originDate}</td>
            <td data-label="Leave">{s.leaveStartDate}{s.leaveEndDate !== s.leaveStartDate ? ` to ${s.leaveEndDate}` : ''}</td>
            <td data-label="Status"><span className={`badge ${statusTone(s.status)}`}>{statusLabel[s.status] ?? s.status}</span></td>
            <td data-label="Substitute day">{s.scheduledDate ?? '—'}</td>
            {canSchedule && <td data-label="Schedule"><ScheduleRow item={s} rows={rows} /></td>}
          </tr>
        ))}
      </tbody>
    </table></TableRegion>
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
  const [drafts, setDrafts] = useState<Record<string, string>>({});
  const [notes, setNotes] = useState<Record<string, Note>>({});
  const latest = useRef<Record<string, string>>({});
  const rows: RowState = {
    drafts,
    notes,
    setDraft: (id, value) => {
      latest.current = { ...latest.current, [id]: value };
      setDrafts((d) => ({ ...d, [id]: value }));
    },
    current: (id) => latest.current[id],
    setNote: (id, note) => setNotes((n) => {
      const next = { ...n };
      if (note) next[id] = note; else delete next[id];
      return next;
    }),
    saved: (id, submitted) => {
      if ((latest.current[id] ?? submitted) === submitted) {
        const next = { ...latest.current };
        delete next[id];
        latest.current = next;
        setDrafts((d) => { const n = { ...d }; delete n[id]; return n; });
        setNotes((n) => { const next2 = { ...n }; delete next2[id]; return next2; });
      }
      reloadAll();
    },
    refresh: reloadAll,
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
            : <Table items={all.data} canSchedule={user?.role === 'ADMIN'} showEmployee rows={rows} />)}
        </section>
      )}
      {hasOwn && (
        <section aria-labelledby="sub-own-h">
          <h2 id="sub-own-h">My substitute days</h2>
          {own.loading && <Loading />}
          {!own.loading && own.error != null && <ErrorState error={own.error} onRetry={own.reload} />}
          {!own.loading && !own.error && own.data && (own.data.length === 0
            ? <Empty>You have no substitute-day entitlements.</Empty>
            : <Table items={own.data} canSchedule={false} showEmployee={false} rows={rows} />)}
        </section>
      )}
    </section>
  );
}
