import { useState, type FormEvent } from 'react';
import { ApiError, api } from '../api';
import { Empty, ErrorState, Field, Loading, TableRegion, roleLabel, useLoad } from '../components';
import type { AllocationHistoryEntry, AllocationRow } from '../types';
import { YearNotice } from './YearNotice';

/** Admin: assign or change each person's yearly annual-leave entitlement (reason required, history kept). */
export function AllocationsPage() {
  const [year, setYear] = useState(new Date().getFullYear());
  const { data, error, loading, reload } = useLoad(() => api.allocations(year), [year]);
  const [target, setTarget] = useState<AllocationRow | null>(null);
  const [days, setDays] = useState('');
  const [reason, setReason] = useState('');
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({});
  const [failure, setFailure] = useState<string | null>(null);
  const [message, setMessage] = useState<string | null>(null);
  const [history, setHistory] = useState<{ row: AllocationRow; entries: AllocationHistoryEntry[] } | null>(null);

  function open(row: AllocationRow) {
    setTarget(row);
    setDays(row.balance.allocated ? String(row.balance.entitlement) : '');
    setReason('');
    setFieldErrors({});
    setFailure(null);
    setMessage(null);
  }

  async function save(e: FormEvent) {
    e.preventDefault();
    if (!target) return;
    setFailure(null);
    setFieldErrors({});
    try {
      await api.setAllocation(target.employeeId, year, Number(days), reason, target.balance.allocationVersion);
      setMessage(`Entitlement for ${target.employeeName} saved.`);
      setTarget(null);
    } catch (err) {
      if (err instanceof ApiError) {
        setFieldErrors(err.fieldErrors);
        setFailure(err.message);
      } else setFailure('Something went wrong.');
    } finally {
      reload();
    }
  }

  async function showHistory(row: AllocationRow) {
    try {
      setHistory({ row, entries: await api.allocationHistory(row.employeeId, year) });
    } catch {
      setFailure('Could not load the history.');
    }
  }

  return (
    <section>
      <h1>Annual leave entitlements</h1>
      <p className="muted">
        Whole days per calendar year, set by you. Unused days expire; nothing carries forward. An entitlement cannot be
        lowered below the days already approved plus those reserved by pending requests.
      </p>
      <label>
        Year{' '}
        <input type="number" aria-label="Entitlement year" value={year} min={2000} max={2100} style={{ width: '6rem' }}
               onChange={(e) => { setYear(Number(e.target.value) || year); setTarget(null); setHistory(null); }} />
      </label>
      <YearNotice year={year} onChange={(y) => { setYear(y); setTarget(null); setHistory(null); }} />
      {message && <p role="status" className="state">{message}</p>}
      {failure && !target && <p role="alert" className="state state-error">{failure}</p>}

      {loading && <Loading label="Loading entitlements…" />}
      {!loading && error != null && <ErrorState error={error} onRetry={reload} />}
      {!loading && !error && data && data.length === 0 && <Empty>No employees yet.</Empty>}
      {!loading && !error && data && data.length > 0 && (
        <TableRegion><table className="table table--stacked">
          <thead>
            <tr><th>Employee</th><th>Entitlement</th><th>Approved / used</th><th>Pending / reserved</th><th>Available</th><th /></tr>
          </thead>
          <tbody>
            {data.map((r) => (
              <tr key={r.employeeId}>
                <td data-label="Employee">{r.employeeName}<br /><small className="muted">{r.employeeNo} · {roleLabel[r.role]}</small></td>
                <td data-label="Entitlement">{r.balance.allocated ? r.balance.entitlement : 'Not assigned'}</td>
                <td data-label="Approved / used">{r.balance.used}</td>
                <td data-label="Pending / reserved">{r.balance.reserved}</td>
                <td data-label="Available">{r.balance.available}</td>
                <td>
                  <div className="actions">
                    <button type="button" className="button" onClick={() => open(r)}>
                      {r.balance.allocated ? 'Change' : 'Assign'} {r.employeeName}
                    </button>
                    {r.balance.allocated && (
                      <button type="button" className="button" onClick={() => showHistory(r)}>History {r.employeeName}</button>
                    )}
                  </div>
                </td>
              </tr>
            ))}
          </tbody>
        </table></TableRegion>
      )}

      {target && (
        <form className="card" onSubmit={save} noValidate aria-label={`Entitlement for ${target.employeeName}`}>
          <h2>{target.employeeName}: {year} entitlement</h2>
          {failure && <p role="alert" className="state state-error">{failure}</p>}
          <Field id="ent-days" label="Entitlement (whole days)" error={fieldErrors.entitlementDays}>
            <input id="ent-days" type="number" min={0} max={366} step={1} value={days} onChange={(e) => setDays(e.target.value)} />
          </Field>
          <Field id="ent-reason" label="Reason (required)" error={fieldErrors.reason}>
            <input id="ent-reason" maxLength={300} value={reason} onChange={(e) => setReason(e.target.value)} />
          </Field>
          <div className="actions">
            <button type="submit" className="button primary" disabled={days === '' || !reason.trim()}>Save entitlement</button>
            <button type="button" className="button" onClick={() => setTarget(null)}>Cancel</button>
          </div>
        </form>
      )}

      {history && (
        <div className="card">
          <h2>History: {history.row.employeeName}, {year}</h2>
          <TableRegion><table className="table table--stacked">
            <thead><tr><th>When</th><th>Change</th><th>Reason</th><th>By</th></tr></thead>
            <tbody>
              {history.entries.map((h) => (
                <tr key={h.id}>
                  <td data-label="When">{new Date(h.changedAt).toLocaleString('en-MY')}</td>
                  <td data-label="Change">{h.previousDays == null ? 'Assigned' : `${h.previousDays} →`} {h.newDays}</td>
                  <td data-label="Reason">{h.reason}</td>
                  <td data-label="By">{h.changedByName ?? '—'}</td>
                </tr>
              ))}
            </tbody>
          </table></TableRegion>
          <button type="button" className="button" onClick={() => setHistory(null)}>Close history</button>
        </div>
      )}
    </section>
  );
}
