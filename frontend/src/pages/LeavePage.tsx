import { useEffect, useState, type FormEvent } from 'react';
import { ApiError, api } from '../api';
import { Empty, ErrorState, Field, Loading, TableRegion, statusTone, useLoad } from '../components';
import type { LeavePreview, LeaveRequestView, LeaveType } from '../types';
import { YearNotice } from './YearNotice';

export const statusLabel: Record<string, string> = {
  PENDING: 'Pending',
  APPROVED: 'Approved',
  REJECTED: 'Rejected',
  CANCELLED: 'Cancelled',
};
export const typeLabel: Record<LeaveType, string> = { ANNUAL: 'Annual leave', UNPAID: 'Unpaid leave' };
const monthName = (iso: string) =>
  new Date(`${iso}T00:00:00`).toLocaleDateString('en-MY', { month: 'short', year: 'numeric' });

export function MonthBreakdown({ months }: { months: { monthStart: string; countedDays: number }[] }) {
  return <>{months.map((m) => `${monthName(m.monthStart)}: ${m.countedDays}`).join(' · ')}</>;
}

/** Employee / Payroll Officer self-service: annual balance, request form with live day count, own requests. */
export function LeavePage() {
  const thisYear = new Date().getFullYear();
  const [year, setYear] = useState(thisYear);
  const balance = useLoad(() => api.myBalance(year), [year]);
  const requests = useLoad(() => api.myLeave(), []);

  const [leaveType, setLeaveType] = useState<LeaveType>('ANNUAL');
  const [start, setStart] = useState('');
  const [end, setEnd] = useState('');
  const [reason, setReason] = useState('');
  const [preview, setPreview] = useState<LeavePreview | null>(null);
  const [previewError, setPreviewError] = useState<string | null>(null);
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({});
  const [formError, setFormError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [rowError, setRowError] = useState<string | null>(null);

  // Live "working days counted" and "available after this request" (reserves nothing).
  useEffect(() => {
    setPreview(null);
    setPreviewError(null);
    if (!start || !end) return;
    let cancelled = false;
    api
      .previewLeave(leaveType, start, end)
      .then((p) => !cancelled && setPreview(p))
      .catch((e: unknown) => !cancelled && setPreviewError(e instanceof ApiError ? e.message : 'Could not preview.'));
    return () => {
      cancelled = true;
    };
  }, [leaveType, start, end, requests.data]);

  async function submit(e: FormEvent) {
    e.preventDefault();
    setBusy(true);
    setFieldErrors({});
    setFormError(null);
    setNotice(null);
    try {
      const created = await api.submitLeave(leaveType, start, end, reason);
      setNotice(`Request submitted: ${created.countedDays} working day(s), now pending approval.`);
      setStart('');
      setEnd('');
      setReason('');
      if (new Date(`${created.startDate}T00:00:00`).getFullYear() !== year) setYear(new Date(`${created.startDate}T00:00:00`).getFullYear());
    } catch (err) {
      if (err instanceof ApiError) {
        setFieldErrors(err.fieldErrors);
        setFormError(err.message);
      } else setFormError('Something went wrong.');
    } finally {
      setBusy(false);
      balance.reload();
      requests.reload();
    }
  }

  async function cancel(r: LeaveRequestView) {
    setRowError(null);
    setNotice(null);
    try {
      await api.cancelLeave(r.id);
      setNotice('Request cancelled. Its days have been released.');
    } catch (err) {
      setRowError(err instanceof ApiError ? err.message : 'Something went wrong.');
    } finally {
      balance.reload();
      requests.reload();
    }
  }

  const b = balance.data;
  return (
    <section>
      <h1>My leave</h1>
      <p className="muted">
        Annual leave uses a fixed yearly entitlement set by the Admin (January–December): no accrual, carry-forward or
        unused-leave payout. Whole days only, Monday–Friday excluding company holidays.
      </p>

      <div className="card">
        <div className="page-head">
          <h2>Annual leave balance</h2>
          <label>
            Year{' '}
            <input type="number" aria-label="Balance year" value={year} min={2000} max={2100} style={{ width: '6rem' }}
                   onChange={(e) => setYear(Number(e.target.value) || thisYear)} />
          </label>
        </div>
        <YearNotice year={year} onChange={setYear} />
        {balance.loading && <Loading label="Loading balance…" />}
        {!balance.loading && balance.error != null && <ErrorState error={balance.error} onRetry={balance.reload} />}
        {!balance.loading && !balance.error && b && (
          <>
            {!b.allocated && <p className="warning">No annual entitlement has been assigned for {b.year} yet.</p>}
            <TableRegion><table className="table table--stacked table--balance" aria-label="Annual leave balance">
              <thead>
                <tr><th>Entitlement</th><th>Approved / used</th><th>Pending / reserved</th><th>Available</th></tr>
              </thead>
              <tbody>
                <tr>
                  <td data-label="Entitlement">{b.entitlement}</td><td data-label="Approved / used">{b.used}</td><td data-label="Pending / reserved">{b.reserved}</td><td data-label="Available"><strong>{b.available}</strong></td>
                </tr>
              </tbody>
            </table></TableRegion>
          </>
        )}
      </div>

      <form className="card" onSubmit={submit} noValidate>
        <h2>Request leave</h2>
        {notice && <p role="status" className="state">{notice}</p>}
        {formError && <p role="alert" className="state state-error">{formError}</p>}
        <Field id="leave-type" label="Leave type" error={fieldErrors.leaveType}>
          <select id="leave-type" value={leaveType} onChange={(e) => setLeaveType(e.target.value as LeaveType)}>
            <option value="ANNUAL">Annual leave</option>
            <option value="UNPAID">Unpaid leave</option>
          </select>
        </Field>
        <Field id="leave-start" label="Start date" error={fieldErrors.startDate}>
          <input id="leave-start" type="date" value={start} onChange={(e) => setStart(e.target.value)} />
        </Field>
        <Field id="leave-end" label="End date" error={fieldErrors.endDate}
               hint={leaveType === 'ANNUAL' ? 'Annual leave cannot cross calendar years.' : undefined}>
          <input id="leave-end" type="date" value={end} onChange={(e) => setEnd(e.target.value)} />
        </Field>
        <Field id="leave-reason" label="Reason (optional)" error={fieldErrors.reason}>
          <input id="leave-reason" maxLength={500} value={reason} onChange={(e) => setReason(e.target.value)} />
        </Field>
        {previewError && <p className="field-error" role="alert">{previewError}</p>}
        {preview && (
          <p role="status" aria-label="Day count">
            <strong>{preview.countedDays}</strong> working day(s) counted
            {preview.months.length > 1 && <> (<MonthBreakdown months={preview.months} />)</>}.
            {preview.balance && preview.availableAfter != null && (
              <> Available now {preview.balance.available}; after this request {preview.availableAfter}.</>
            )}
          </p>
        )}
        <div className="actions">
          <button type="submit" className="button primary" disabled={busy || !start || !end}>
            Submit request
          </button>
        </div>
      </form>

      <h2>My requests</h2>
      {rowError && <p role="alert" className="state state-error">{rowError}</p>}
      {requests.loading && <Loading label="Loading requests…" />}
      {!requests.loading && requests.error != null && <ErrorState error={requests.error} onRetry={requests.reload} />}
      {!requests.loading && !requests.error && requests.data && requests.data.length === 0 && <Empty>No leave requests yet.</Empty>}
      {!requests.loading && !requests.error && requests.data && requests.data.length > 0 && (
        <TableRegion><table className="table table--stacked">
          <thead>
            <tr><th>Type</th><th>Dates</th><th>Days</th><th>Status</th><th>Decision</th><th /></tr>
          </thead>
          <tbody>
            {requests.data.map((r) => (
              <tr key={r.id}>
                <td data-label="Type">{typeLabel[r.leaveType]}</td>
                <td data-label="Dates">{r.startDate} to {r.endDate}</td>
                <td data-label="Days">{r.countedDays}</td>
                <td data-label="Status"><span className={`badge ${statusTone(r.status)}`}>{statusLabel[r.status]}</span></td>
                <td data-label="Decision">
                  {r.decidedByName ? `${r.decidedByName}${r.decisionReason ? `: ${r.decisionReason}` : ''}` : '—'}
                </td>
                <td data-label="Actions">
                  {r.status === 'PENDING' && (
                    <button type="button" className="button" onClick={() => cancel(r)}>Cancel request</button>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table></TableRegion>
      )}
    </section>
  );
}
