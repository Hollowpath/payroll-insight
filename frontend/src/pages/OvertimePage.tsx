import { useState, type FormEvent } from 'react';
import { ApiError, api } from '../api';
import { Empty, ErrorState, Field, Loading, TableRegion, statusTone, useLoad } from '../components';

export const overtimeStatusLabel: Record<string, string> = {
  PENDING: 'Pending',
  APPROVED: 'Approved',
  REJECTED: 'Rejected',
  INVALIDATED: 'Invalidated by Admin',
};

/** Whole minutes with the equivalent hours, e.g. "90 min (1.5 h)". */
export const minutesLabel = (minutes: number) => `${minutes} min (${Number((minutes / 60).toFixed(2))} h)`;

export const formatWhen = (iso: string | null) =>
  iso ? new Date(iso).toLocaleString('en-MY', { timeZone: 'Asia/Kuala_Lumpur', dateStyle: 'medium', timeStyle: 'short' }) : '—';

const MAX_MINUTES = 240;
const MAX_REASON = 500;

/** Employee / Payroll Officer self-service: submit normal-day overtime (hours only) and see own entries. */
export function OvertimePage() {
  const entries = useLoad(() => api.myOvertime(), []);
  const [workDate, setWorkDate] = useState('');
  const [minutes, setMinutes] = useState('');
  const [reason, setReason] = useState('');
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({});
  const [formError, setFormError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  async function submit(e: FormEvent) {
    e.preventDefault();
    setNotice(null);
    setFormError(null);
    const local: Record<string, string> = {};
    const trimmed = reason.trim();
    if (!workDate) local.workDate = 'Choose the work date.';
    if (!/^\d+$/.test(minutes.trim()) || Number(minutes) < 1 || Number(minutes) > MAX_MINUTES) {
      local.minutes = `Enter whole minutes from 1 to ${MAX_MINUTES}.`;
    }
    if (trimmed === '') local.reason = 'Enter a reason.';
    else if (trimmed.length > MAX_REASON) local.reason = `The reason can be at most ${MAX_REASON} characters.`;
    setFieldErrors(local);
    if (Object.keys(local).length > 0) return; // obvious failures never reach the server

    setBusy(true);
    try {
      await api.submitOvertime(workDate, Number(minutes), trimmed);
      setNotice('Overtime submitted, now pending approval.');
      setWorkDate('');
      setMinutes('');
      setReason('');
      entries.reload();
    } catch (err) {
      if (err instanceof ApiError) {
        setFieldErrors(err.fieldErrors);
        setFormError(err.message);
      } else setFormError('Something went wrong.');
    } finally {
      setBusy(false);
    }
  }

  return (
    <section>
      <h1>Overtime</h1>
      <p className="muted">
        Record normal-day overtime in whole minutes (1–{MAX_MINUTES} per entry). Entries wait for approval; a rejected
        entry frees its date again.
      </p>

      <form className="card" onSubmit={submit} noValidate>
        <h2>Submit overtime</h2>
        {notice && <p role="status" className="state">{notice}</p>}
        {formError && <p role="alert" className="state state-error">{formError}</p>}
        <Field id="ot-date" label="Work date" error={fieldErrors.workDate}>
          <input id="ot-date" type="date" value={workDate} onChange={(e) => setWorkDate(e.target.value)} />
        </Field>
        <Field id="ot-minutes" label="Minutes" error={fieldErrors.minutes} hint={`Whole minutes, 1 to ${MAX_MINUTES}.`}>
          <input id="ot-minutes" inputMode="numeric" value={minutes} onChange={(e) => setMinutes(e.target.value)} />
        </Field>
        <Field id="ot-reason" label="Reason" error={fieldErrors.reason}>
          <input id="ot-reason" value={reason} onChange={(e) => setReason(e.target.value)} />
        </Field>
        <div className="actions">
          <button type="submit" className="button primary" disabled={busy}>Submit overtime</button>
        </div>
      </form>

      <h2>My overtime</h2>
      {entries.loading && <Loading label="Loading overtime…" />}
      {!entries.loading && entries.error != null && <ErrorState error={entries.error} onRetry={entries.reload} />}
      {!entries.loading && !entries.error && entries.data && entries.data.length === 0 && <Empty>No overtime entries yet.</Empty>}
      {!entries.loading && !entries.error && entries.data && entries.data.length > 0 && (
        <TableRegion><table className="table table--stacked" aria-label="My overtime">
          <thead>
            <tr><th>Date</th><th>Time</th><th>Reason</th><th>Status</th><th>Decision note</th><th>Submitted</th><th>Decided</th></tr>
          </thead>
          <tbody>
            {entries.data.map((r) => (
              <tr key={r.id}>
                <td data-label="Date">{r.workDate}</td>
                <td data-label="Time">{minutesLabel(r.minutes)}</td>
                <td data-label="Reason">{r.reason}</td>
                <td data-label="Status"><span className={`badge ${statusTone(r.status)}`}>{overtimeStatusLabel[r.status]}</span></td>
                <td data-label="Decision note">{r.status === 'INVALIDATED' ? (r.invalidationReason ?? '—') : (r.decisionReason ?? '—')}</td>
                <td data-label="Submitted">{formatWhen(r.submittedAt)}</td>
                <td data-label="Decided">{formatWhen(r.decidedAt)}</td>
              </tr>
            ))}
          </tbody>
        </table></TableRegion>
      )}
    </section>
  );
}
