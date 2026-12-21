import { Link, useParams } from 'react-router-dom';
import { ApiError, api } from '../api';
import { useAuth } from '../auth';
import { ErrorState, Loading, TableRegion, money, useLoad } from '../components';
import type { PayrollEmployeeBreakdown } from '../types';

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/** Renders the stored calculation tree exactly as the revision holds it: every rule identifier and intermediate, unchanged. */
function Tree({ value, label }: { value: unknown; label?: string }) {
  if (value !== null && typeof value === 'object') {
    const entries = Array.isArray(value) ? value.map((v, i) => [String(i), v] as const) : Object.entries(value as Record<string, unknown>);
    return (
      <div role="group" aria-label={label}>
        {label && <strong>{label}</strong>}
        <ul style={{ listStyle: 'none', paddingLeft: '1rem' }}>
          {entries.map(([k, v]) => (
            <li key={k}>
              {v !== null && typeof v === 'object' ? <Tree value={v} label={k} /> : <><span className="muted">{k}:</span> {v === null ? '—' : String(v)}</>}
            </li>
          ))}
        </ul>
      </div>
    );
  }
  return <span>{String(value)}</span>;
}

/**
 * Admin and Payroll Officer: the stored breakdown of one employee in one run (rule identifiers and PCB intermediates). The
 * name, number and identity suffix are the revision's snapshot; the current identity number is a separate current-profile
 * field (the Admin sees it in full, the Officer masked).
 */
export function PayrollEmployeePage() {
  const { month = '', id = '' } = useParams();
  const { user } = useAuth();
  const valid = /^\d{4}-(0[1-9]|1[0-2])$/.test(month) && UUID.test(id);
  const { data, error, loading, reload } = useLoad<PayrollEmployeeBreakdown | null>(
    () => (valid ? api.payrollBreakdown(month, id) : Promise.resolve(null)), [month, id]);

  if (!valid) return <p role="alert" className="state state-error">This employee breakdown is not available.</p>;
  return (
    <section>
      <p><Link to={`/payroll/${month}`} className="back-link">← Payroll {month}</Link></p>
      {loading && <Loading />}
      {!loading && error instanceof ApiError && error.status === 404 && <p role="alert" className="state state-error">{error.message}</p>}
      {!loading && error != null && !(error instanceof ApiError && error.status === 404) && <ErrorState error={error} onRetry={reload} />}
      {!loading && !error && data && (
        <>
          <div className="page-head"><h1>{data.fullName}</h1></div>
          <section className="card" aria-labelledby="snap-h">
            <h2 id="snap-h">As calculated (revision {data.revisionNo})</h2>
            <dl className="details">
              <div><dt>Employee number</dt><dd>{data.employeeNo}</dd></div>
              <div><dt>Name</dt><dd>{data.fullName}</dd></div>
              <div><dt>Identity (as printed)</dt><dd>********{data.identitySuffix}</dd></div>
              <div><dt>Run status</dt><dd>{data.runStatus}</dd></div>
            </dl>
            <p className="muted">These values are the revision&apos;s snapshot and do not change when the employee&apos;s record changes.</p>
          </section>
          <section className="card" aria-labelledby="cur-h">
            <h2 id="cur-h">Current profile</h2>
            <dl className="details">
              <div><dt>Identity number (current record)</dt><dd>{data.currentIdentityNumber ?? '—'}</dd></div>
            </dl>
            <p className="muted">
              Read from the employee&apos;s current record, not from the calculation.{' '}
              {user?.role === 'PAYROLL_OFFICER' ? 'It is masked for the Payroll Officer.' : 'Shown in full to the Admin.'}
            </p>
          </section>
          <section aria-labelledby="comp-h">
            <h2 id="comp-h">Components</h2>
            <TableRegion><table className="table table--stacked">
              <thead><tr><th scope="col">Component</th><th scope="col">Side</th><th scope="col">Amount</th><th scope="col">Facts</th></tr></thead>
              <tbody>
                {data.components.map((c, i) => (
                  <tr key={`${c.code}-${c.side}-${i}`}>
                    <td data-label="Component">{c.code}</td>
                    <td data-label="Side">{c.side === 'EMPLOYER' ? 'Employer' : 'Employee'}</td>
                    <td data-label="Amount">{money(c.amount)}</td>
                    <td data-label="Facts"><details><summary>Facts</summary><Tree value={c.facts} /></details></td>
                  </tr>
                ))}
              </tbody>
            </table></TableRegion>
          </section>
          <section className="card" aria-labelledby="res-h">
            <h2 id="res-h">Stored calculation</h2>
            <p className="muted">The calculation as stored, with every rule identifier and intermediate value.</p>
            <details><summary>Show the stored calculation</summary><Tree value={data.result} /></details>
          </section>
        </>
      )}
    </section>
  );
}
