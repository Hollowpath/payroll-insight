import { useState } from 'react';
import { ApiError, api } from '../api';
import { useApprovalsCount } from '../approvalsCount';
import { Empty, ErrorState, Loading, TableRegion, roleLabel, statusTone, useLoad } from '../components';
import type { LeaveRequestView, OvertimeApprovalView } from '../types';
import { MonthBreakdown, statusLabel, typeLabel } from './LeavePage';
import { formatWhen, minutesLabel, overtimeStatusLabel } from './OvertimePage';

/** The single approvals inbox, leave and overtime in separate sections: the Officer decides Employees', the Admin the Officer's. */
export function ApprovalsPage() {
  const [filter, setFilter] = useState<'PENDING' | 'ALL'>('PENDING');
  const { data, error, loading, reload } = useLoad(() => api.approvals(filter), [filter]);
  const overtime = useLoad(() => api.overtimeApprovals(filter), [filter]);
  const { refresh } = useApprovalsCount();
  const [notes, setNotes] = useState<Record<string, string>>({});
  const [message, setMessage] = useState<string | null>(null);
  const [failure, setFailure] = useState<string | null>(null);
  const [busyId, setBusyId] = useState<string | null>(null);
  const [otNotes, setOtNotes] = useState<Record<string, string>>({});
  const [otMessage, setOtMessage] = useState<string | null>(null);
  const [otFailure, setOtFailure] = useState<string | null>(null);
  const [otBusyId, setOtBusyId] = useState<string | null>(null);

  async function decide(r: LeaveRequestView, approve: boolean) {
    const note = (notes[r.id] ?? '').trim();
    setMessage(null);
    setFailure(null);
    if (!approve && note === '') {
      // A rejection needs a reason; an approval note is optional. The server enforces this too.
      setFailure(`Enter a reason before rejecting ${r.employeeName}'s request.`);
      return;
    }
    setBusyId(r.id);
    try {
      await (approve ? api.approve(r.id, note) : api.reject(r.id, note));
      setMessage(`${r.employeeName}'s ${typeLabel[r.leaveType].toLowerCase()} was ${approve ? 'approved' : 'rejected'}.`);
    } catch (err) {
      // Stale/duplicate decisions land here (409); the refreshed list shows the real state.
      setFailure(err instanceof ApiError ? err.message : 'Something went wrong.');
    } finally {
      setBusyId(null);
      reload();
      overtime.reload();
      refresh();
    }
  }

  async function decideOvertime(r: OvertimeApprovalView, approve: boolean) {
    const note = (otNotes[r.id] ?? '').trim();
    setOtMessage(null);
    setOtFailure(null);
    if (!approve && note === '') {
      setOtFailure(`Enter a reason before rejecting ${r.employeeName}'s overtime.`);
      return;
    }
    if (note.length > 500) {
      setOtFailure('The note can be at most 500 characters.');
      return;
    }
    setOtBusyId(r.id);
    try {
      await (approve ? api.approveOvertime(r.id, note) : api.rejectOvertime(r.id, note));
      setOtMessage(`${r.employeeName}'s overtime on ${r.workDate} was ${approve ? 'approved' : 'rejected'}.`);
    } catch (err) {
      // Stale/duplicate decisions and failed rechecks land here (409); the refreshed list shows the real state.
      setOtFailure(err instanceof ApiError ? err.message : 'Something went wrong.');
    } finally {
      setOtBusyId(null);
      reload();
      overtime.reload();
      refresh();
    }
  }

  return (
    <section>
      <h1>Approvals</h1>
      <p className="muted">
        Leave requests and overtime entries you decide. You cannot decide your own, and there is no fallback approver.
        The decision note is required to reject a request and optional to approve one.
      </p>
      <div className="segmented" role="group" aria-label="Which requests to show">
        <button type="button" aria-pressed={filter === 'PENDING'} onClick={() => setFilter('PENDING')}>
          Pending
        </button>
        <button type="button" aria-pressed={filter === 'ALL'} onClick={() => setFilter('ALL')}>
          All / history
        </button>
      </div>

      <h2>Leave requests{data ? ` (${data.pendingCount} pending)` : ''}</h2>
      {message && <p role="status" className="state">{message}</p>}
      {failure && <p role="alert" className="state state-error">{failure}</p>}
      {loading && <Loading label="Loading approvals…" />}
      {!loading && error != null && <ErrorState error={error} onRetry={reload} />}
      {!loading && !error && data && data.items.length === 0 && <Empty>Nothing to show here.</Empty>}
      {!loading && !error && data && data.items.length > 0 && (
        <TableRegion><table className="table table--stacked" aria-label="Leave approvals">
          <thead>
            <tr><th>Requester</th><th>Type</th><th>Dates</th><th>Days</th><th>Reason</th><th>Status</th><th>Decision</th></tr>
          </thead>
          <tbody>
            {data.items.map((r) => (
              <tr key={r.id}>
                <td data-label="Requester">{r.employeeName}<br /><small className="muted">{r.employeeNo} · {roleLabel[r.requesterRole]}</small></td>
                <td data-label="Type">{typeLabel[r.leaveType]}</td>
                <td data-label="Dates">
                  {r.startDate} to {r.endDate}
                  {r.months.length > 1 && <><br /><small className="muted"><MonthBreakdown months={r.months} /></small></>}
                </td>
                <td data-label="Days">{r.countedDays}</td>
                <td data-label="Reason">{r.reason ?? '—'}</td>
                <td data-label="Status"><span className={`badge ${statusTone(r.status)}`}>{statusLabel[r.status]}</span></td>
                <td data-label="Decision">
                  {r.status === 'PENDING' ? (
                    <div>
                      <label className="visually-hidden" htmlFor={`note-${r.id}`}>Note for {r.employeeName} (required to reject, optional to approve)</label>
                      <input id={`note-${r.id}`} placeholder="Note (required to reject)" maxLength={500} value={notes[r.id] ?? ''}
                             onChange={(e) => setNotes({ ...notes, [r.id]: e.target.value })} />
                      <div className="actions">
                        <button type="button" className="button primary" disabled={busyId === r.id}
                                aria-label={`Approve ${r.employeeName} ${r.startDate}`} onClick={() => decide(r, true)}>Approve</button>
                        <button type="button" className="button" disabled={busyId === r.id}
                                aria-label={`Reject ${r.employeeName} ${r.startDate}`} onClick={() => decide(r, false)}>Reject</button>
                      </div>
                    </div>
                  ) : (
                    r.decidedByName ? `${r.decidedByName}${r.decisionReason ? `: ${r.decisionReason}` : ''}` : '—'
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table></TableRegion>
      )}

      <h2>Overtime{overtime.data ? ` (${overtime.data.pendingCount} pending)` : ''}</h2>
      {otMessage && <p role="status" className="state">{otMessage}</p>}
      {otFailure && <p role="alert" className="state state-error">{otFailure}</p>}
      {overtime.loading && <Loading label="Loading overtime approvals…" />}
      {!overtime.loading && overtime.error != null && <ErrorState error={overtime.error} onRetry={overtime.reload} />}
      {!overtime.loading && !overtime.error && overtime.data && overtime.data.items.length === 0 && <Empty>No overtime to show here.</Empty>}
      {!overtime.loading && !overtime.error && overtime.data && overtime.data.items.length > 0 && (
        <TableRegion><table className="table table--stacked" aria-label="Overtime approvals">
          <thead>
            <tr><th>Requester</th><th>Date</th><th>Time</th><th>Reason</th><th>Status</th><th>Decision</th></tr>
          </thead>
          <tbody>
            {overtime.data.items.map((r) => (
              <tr key={r.id}>
                <td data-label="Requester">{r.employeeName}<br /><small className="muted">{r.employeeNo} · {roleLabel[r.requesterRole]}</small></td>
                <td data-label="Date">{r.workDate}</td>
                <td data-label="Time">{minutesLabel(r.minutes)}</td>
                <td data-label="Reason">{r.reason}</td>
                <td data-label="Status"><span className={`badge ${statusTone(r.status)}`}>{overtimeStatusLabel[r.status]}</span></td>
                <td data-label="Decision">
                  {r.status === 'PENDING' ? (
                    <div>
                      <label className="visually-hidden" htmlFor={`ot-note-${r.id}`}>Overtime note for {r.employeeName} (required to reject, optional to approve)</label>
                      <input id={`ot-note-${r.id}`} placeholder="Note (required to reject)" maxLength={500} value={otNotes[r.id] ?? ''}
                             onChange={(e) => setOtNotes({ ...otNotes, [r.id]: e.target.value })} />
                      <div className="actions">
                        <button type="button" className="button primary" disabled={otBusyId === r.id}
                                aria-label={`Approve overtime ${r.employeeName} ${r.workDate}`} onClick={() => decideOvertime(r, true)}>Approve</button>
                        <button type="button" className="button" disabled={otBusyId === r.id}
                                aria-label={`Reject overtime ${r.employeeName} ${r.workDate}`} onClick={() => decideOvertime(r, false)}>Reject</button>
                      </div>
                    </div>
                  ) : (
                    <>
                      {r.status === 'INVALIDATED'
                        ? `${r.invalidatedByName ?? 'Admin'}: ${r.invalidationReason ?? ''}`
                        : r.decidedByName ? `${r.decidedByName}${r.decisionReason ? `: ${r.decisionReason}` : ''}` : '—'}
                      {r.decidedAt && <><br /><small className="muted">{formatWhen(r.decidedAt)}</small></>}
                    </>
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
