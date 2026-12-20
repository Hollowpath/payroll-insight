import { useState, type FormEvent } from 'react';
import { Link, useNavigate } from 'react-router-dom';
import { ApiError, api } from '../api';
import { useAuth } from '../auth';
import { Empty, ErrorState, Field, Loading, TableRegion, money, useLoad } from '../components';
import { UNCERTAIN_NOTE, useGuardedAction } from '../actions';
import { saveDownloaded } from '../download';
import type { PayrollRunSummary } from '../types';
import { PaymentNotice } from './PayrollActions';

export const PAYROLL_YEAR = 2026;

export const runStatusLabel: Record<string, string> = {
  DRAFT: 'Draft',
  SUBMITTED: 'Submitted',
  APPROVED: 'Approved',
  PAID: 'Paid',
  BLOCKED_UNSUPPORTED: 'Blocked (unsupported)',
};

export const statusText = (status: string | null) => (status ? (runStatusLabel[status] ?? status) : 'Not prepared');

/** Downloads the Approved or Paid run's summary CSV through the Blob path; a refusal is shown, never swallowed. */
export function CsvButton({ month }: { month: string }) {
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState<string | null>(null);
  async function download() {
    setBusy(true);
    setFailure(null);
    try {
      saveDownloaded(await api.payrollCsv(month), `payroll-${month}.csv`);
    } catch (err) {
      setFailure(err instanceof ApiError ? err.message : 'The download failed.');
    } finally {
      setBusy(false);
    }
  }
  return (
    <>
      <button type="button" className="button" disabled={busy} onClick={download} aria-label={`Download summary CSV for ${month}`}>
        {busy ? 'Downloading…' : 'Summary CSV'}
      </button>
      {failure && <span role="alert" className="field-error"> {failure}</span>}
    </>
  );
}

function RunRow({ run }: { run: PayrollRunSummary }) {
  return (
    <tr>
      <td data-label="Month"><Link to={`/payroll/${run.wageMonth}`}>{run.wageMonth}</Link></td>
      <td data-label="Status">
        <span className="badge">{statusText(run.status)}</span>
        {run.status === 'BLOCKED_UNSUPPORTED' && <> <span className="badge badge-unsupported">Remediation is external</span></>}
        {run.registerOverdue && <> <span className="badge badge-unsupported">Register overdue</span></>}
      </td>
      <td data-label="Revision">{run.displayedRevisionNo != null ? `Revision ${run.displayedRevisionNo}` : '—'}</td>
      <td data-label="Employees">{run.includedEmployees} included{run.blockedEmployees > 0 && <>, <strong>{run.blockedEmployees} blocked</strong></>}</td>
      <td data-label="Net pay">{run.totals ? money(run.totals.netPay) : '—'}</td>
      <td data-label="Intended payment">{run.intendedPaymentDate ?? '—'}</td>
      <td data-label="Summary">{run.csvAvailable ? <CsvButton month={run.wageMonth} /> : <span className="muted">After approval</span>}</td>
    </tr>
  );
}

/** Payroll Officer: prepares a Draft run for a month of the payroll year. */
function PrepareForm({ existing, onPrepared }: { existing: Set<string>; onPrepared: (month: string) => void }) {
  const months = Array.from({ length: 12 }, (_, i) => `${PAYROLL_YEAR}-${String(i + 1).padStart(2, '0')}`).filter((m) => !existing.has(m));
  const [month, setMonth] = useState('');
  const [date, setDate] = useState('');
  const guard = useGuardedAction();
  const [localErrors, setLocalErrors] = useState<Record<string, string>>({});
  const fieldErrors = { ...(guard.error instanceof ApiError ? guard.error.fieldErrors : {}), ...localErrors };

  async function submit(e: FormEvent) {
    e.preventDefault();
    const chosen = month || months[0];
    const errors: Record<string, string> = {};
    if (!chosen) errors.month = 'Choose a month.';
    if (!date) errors.intendedPaymentDate = 'Enter the intended payment date.';
    setLocalErrors(errors);
    if (Object.keys(errors).length > 0) return;
    // One key per user action: a retry of the same month and date after an uncertain result reuses it.
    if (await guard.run(`${chosen}|${date}`, (key) => api.preparePayrollRun(chosen, date, key))) onPrepared(chosen);
  }

  if (months.length === 0) return <p className="muted">Every month of {PAYROLL_YEAR} already has a run.</p>;
  return (
    <form className="card" onSubmit={submit} aria-labelledby="prepare-h" noValidate>
      <h2 id="prepare-h">Prepare a run</h2>
      <p className="muted">Months must be processed in order: every earlier month has to be Paid first.</p>
      <Field id="prep-month" label="Wage month" error={fieldErrors.month}>
        <select id="prep-month" value={month || months[0]} onChange={(e) => setMonth(e.target.value)}>
          {months.map((m) => <option key={m} value={m}>{m}</option>)}
        </select>
      </Field>
      <Field id="prep-date" label="Intended payment date" error={fieldErrors.intendedPaymentDate}>
        <input id="prep-date" type="date" value={date} onChange={(e) => setDate(e.target.value)} />
      </Field>
      {guard.failure && <p role="alert" className="field-error">{guard.failure}</p>}
      {guard.uncertain && <p role="status" className="muted">{UNCERTAIN_NOTE}</p>}
      <div className="actions">
        <button type="submit" className="button" disabled={guard.busy}>{guard.busy ? 'Preparing…' : 'Prepare run'}</button>
      </div>
    </form>
  );
}

/** Admin and Payroll Officer: every payroll run with status, counts and whole-run totals. Only the Officer prepares runs. */
export function PayrollPage() {
  const { user } = useAuth();
  const navigate = useNavigate();
  const { data, error, loading, reload } = useLoad(() => api.payrollRuns(), []);

  return (
    <section>
      <div className="page-head"><h1>Payroll</h1></div>
      <PaymentNotice />
      <p className="muted">
        Runs are for {PAYROLL_YEAR}. Totals add up the employees included in the run; an employee who is blocked has no amount.
      </p>
      {loading && <Loading />}
      {!loading && error != null && <ErrorState error={error} onRetry={reload} />}
      {!loading && !error && data && (
        <>
          {data.runs.length === 0 ? (
            <Empty>No payroll run has been prepared yet.</Empty>
          ) : (
            <TableRegion><table className="table table--stacked">
              <thead>
                <tr>
                  <th scope="col">Month</th><th scope="col">Status</th><th scope="col">Revision</th><th scope="col">Employees</th>
                  <th scope="col">Net pay</th><th scope="col">Intended payment</th><th scope="col">Summary</th>
                </tr>
              </thead>
              <tbody>{data.runs.map((r) => <RunRow key={r.id} run={r} />)}</tbody>
            </table></TableRegion>
          )}
          {user?.role === 'PAYROLL_OFFICER' && (
            <PrepareForm existing={new Set(data.runs.map((r) => r.wageMonth))} onPrepared={(m) => navigate(`/payroll/${m}`)} />
          )}
        </>
      )}
    </section>
  );
}
