import { useState } from 'react';
import { ApiError, api } from '../api';
import { plainText } from '../plainText';
import { ErrorState, Loading, TableRegion, money, useLoad } from '../components';
import type { PayrollComparison } from '../types';

const CHANGE_LABEL: Record<string, string> = { CHANGED: 'Changed', ADDED: 'Added', REMOVED: 'Removed', SAME: 'Same' };

/** Revisions of a run and a side-by-side comparison of any two, so a reviewer can see exactly what a recalculation changed. */
export function PayrollRevisions({ month }: { month: string }) {
  const revisions = useLoad(() => api.payrollRevisions(month), [month]);
  const [a, setA] = useState<number | null>(null);
  const [b, setB] = useState<number | null>(null);
  const [result, setResult] = useState<PayrollComparison | null>(null);
  const [failure, setFailure] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const list = revisions.data?.revisions ?? [];
  if (revisions.loading) return <Loading label="Loading revisions…" />;
  if (revisions.error != null) {
    // A month with no run has no revisions: not an error worth showing.
    if (revisions.error instanceof ApiError && revisions.error.status === 404) return null;
    return <ErrorState error={revisions.error} onRetry={revisions.reload} />;
  }
  if (list.length === 0) return null;

  const latest = list[list.length - 1].revisionNo;
  const previous = list.length > 1 ? list[list.length - 2].revisionNo : latest;
  const from = a ?? previous;
  const to = b ?? latest;

  async function compare() {
    setBusy(true);
    setFailure(null);
    setResult(null);
    try {
      setResult(await api.comparePayrollRevisions(month, from, to));
    } catch (err) {
      setFailure(err instanceof ApiError ? plainText(err.message) : 'Something went wrong.');
    } finally {
      setBusy(false);
    }
  }

  const changed = result?.employees.filter((e) => e.change !== 'SAME') ?? [];
  return (
    <section aria-labelledby="rev-h">
      <h2 id="rev-h">Revisions</h2>
      <TableRegion><table className="table table--stacked">
        <thead>
          <tr><th scope="col">Revision</th><th scope="col">Calculated</th><th scope="col">Employees</th><th scope="col">Net pay</th><th scope="col">State</th></tr>
        </thead>
        <tbody>
          {list.map((r) => (
            <tr key={r.id}>
              <td data-label="Revision">{r.revisionNo}</td>
              <td data-label="Calculated">{new Date(r.createdAt).toLocaleString('en-MY', { timeZone: 'Asia/Kuala_Lumpur', dateStyle: 'medium', timeStyle: 'short' })}</td>
              <td data-label="Employees">{r.includedEmployees} included{r.blockedEmployees > 0 ? `, ${r.blockedEmployees} blocked` : ''}</td>
              <td data-label="Net pay">{r.totals ? money(r.totals.netPay) : '—'}</td>
              <td data-label="State">{r.current ? <span className="badge badge-supported">Current</span> : <span className="badge">Superseded</span>}</td>
            </tr>
          ))}
        </tbody>
      </table></TableRegion>
      {list.length > 1 && (
        <div className="card">
          <h3>Compare two revisions</h3>
          <div className="search">
            <label>From{' '}
              <select aria-label="Compare from revision" value={from} onChange={(e) => setA(Number(e.target.value))}>
                {list.map((r) => <option key={r.id} value={r.revisionNo}>Revision {r.revisionNo}</option>)}
              </select>
            </label>
            <label>To{' '}
              <select aria-label="Compare to revision" value={to} onChange={(e) => setB(Number(e.target.value))}>
                {list.map((r) => <option key={r.id} value={r.revisionNo}>Revision {r.revisionNo}</option>)}
              </select>
            </label>
            <button type="button" className="button" disabled={busy || from === to} onClick={compare}>{busy ? 'Comparing…' : 'Compare'}</button>
          </div>
          {failure && <p role="alert" className="field-error">{failure}</p>}
          {result && (
            <div aria-label="Comparison result">
              <p role="status">
                {result.samePayloadChecksum ? 'The two revisions are identical.' : `${changed.length} employee(s) differ.`}{' '}
                {result.sameSourceFingerprint ? 'The inputs were the same.' : 'The inputs differed between the two calculations.'}
              </p>
              {changed.map((e) => (
                <div key={e.employeeId} className="card">
                  <strong>{e.employeeNo}</strong> <span className="badge">{CHANGE_LABEL[e.change] ?? e.change}</span>
                  <ul>
                    {e.changes.map((c) => (
                      <li key={c.field}>{c.field}: {c.a ?? '—'} → {c.b ?? '—'}</li>
                    ))}
                  </ul>
                </div>
              ))}
            </div>
          )}
        </div>
      )}
    </section>
  );
}
