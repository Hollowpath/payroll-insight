import { useState } from 'react';
import { ApiError, api } from '../api';
import { useApprovalsCount } from '../approvalsCount';
import { Empty, ErrorState, Loading, roleLabel, useLoad } from '../components';
import type { LeaveRequestView } from '../types';
import { MonthBreakdown, statusLabel, typeLabel } from './LeavePage';

/** The single approvals inbox: the Officer decides Employees' requests, the Admin decides the Officer's. */
export function ApprovalsPage() {
  const [filter, setFilter] = useState<'PENDING' | 'ALL'>('PENDING');
  const { data, error, loading, reload } = useLoad(() => api.approvals(filter), [filter]);
  const { refresh } = useApprovalsCount();
  const [notes, setNotes] = useState<Record<string, string>>({});
  const [message, setMessage] = useState<string | null>(null);
  const [failure, setFailure] = useState<string | null>(null);
  const [busyId, setBusyId] = useState<string | null>(null);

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
      refresh();
    }
  }

  return (
    <section>
      <h1>Approvals</h1>
      <p className="muted">
        Requests you decide. You cannot decide your own request, and there is no fallback approver.
        The decision note is required to reject a request and optional to approve one.
      </p>
      <div className="actions">
        <button type="button" className="button" aria-pressed={filter === 'PENDING'} onClick={() => setFilter('PENDING')}>
          Pending{data && filter === 'PENDING' ? ` (${data.pendingCount})` : ''}
        </button>
        <button type="button" className="button" aria-pressed={filter === 'ALL'} onClick={() => setFilter('ALL')}>
          All requests
        </button>
      </div>
      {message && <p role="status" className="state">{message}</p>}
      {failure && <p role="alert" className="state state-error">{failure}</p>}
      {loading && <Loading label="Loading approvals…" />}
      {!loading && error != null && <ErrorState error={error} onRetry={reload} />}
      {!loading && !error && data && data.items.length === 0 && <Empty>Nothing to show here.</Empty>}
      {!loading && !error && data && data.items.length > 0 && (
        <table className="table">
          <thead>
            <tr><th>Requester</th><th>Type</th><th>Dates</th><th>Days</th><th>Reason</th><th>Status</th><th>Decision</th></tr>
          </thead>
          <tbody>
            {data.items.map((r) => (
              <tr key={r.id}>
                <td>{r.employeeName}<br /><small className="muted">{r.employeeNo} · {roleLabel[r.requesterRole]}</small></td>
                <td>{typeLabel[r.leaveType]}</td>
                <td>
                  {r.startDate} to {r.endDate}
                  {r.months.length > 1 && <><br /><small className="muted"><MonthBreakdown months={r.months} /></small></>}
                </td>
                <td>{r.countedDays}</td>
                <td>{r.reason ?? '—'}</td>
                <td><span className="badge">{statusLabel[r.status]}</span></td>
                <td>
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
        </table>
      )}
    </section>
  );
}
