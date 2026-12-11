import { useCallback, useEffect, useRef, useState } from 'react';
import { Link, useSearchParams } from 'react-router-dom';
import { ApiError, api } from '../api';
import { Empty, ErrorState, Loading, money, useLoad } from '../components';
import { saveDownloaded } from '../download';
import type { OwnPayslip, OwnPayslipList, OwnPayslipSummary } from '../types';

/**
 * How long to keep checking while a payslip document is being prepared: a check every `intervalMs`, at most `maxAttempts` of
 * them (24 x 5 s = two minutes), then the page stops and offers a manual check. Exported so tests can shorten it.
 */
export const payslipPolling = { intervalMs: 5000, maxAttempts: 24 };

/** Same pattern as PayrollEmployeePage. */
export const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export const NOT_AVAILABLE = 'This payslip is not available.';

const DAY_LABEL: Record<string, string> = {
  scheduledNormalWorkingDays: 'Scheduled working days',
  paidNormalWorkingDays: 'Paid working days',
  annualLeaveDays: 'Annual leave days',
  unpaidWorkingDays: 'Unpaid working days',
  prorationEligibleCalendarDays: 'Calendar days counted (proration)',
  prorationCalendarDaysInMonth: 'Calendar days in the month',
};
const EARNING_LABEL: Record<string, string> = {
  contractualMonthlyRate: 'Contractual monthly rate',
  basicPayable: 'Basic pay payable',
  overtimeMinutes: 'Overtime (minutes)',
  overtimePay: 'Overtime pay',
  gross: 'Gross pay',
};
const DEDUCTION_LABEL: Record<string, string> = { epf: 'EPF', socso: 'SOCSO', skbbk: 'SKBBK', eis: 'EIS', pcb: 'PCB (monthly tax deduction)' };
const EMPLOYER_LABEL: Record<string, string> = { epf: 'EPF (employer)', socso: 'SOCSO (employer)', eis: 'EIS (employer)', total: 'Employer total' };

const amount = (v: string | number) => money(Number(v));
const NOT_MONEY = new Set(['overtimeMinutes']);

function Rows({ values, labels, formatMoney = true }: { values: Record<string, number | string>; labels: Record<string, string>; formatMoney?: boolean }) {
  return (
    <>
      {Object.keys(labels).filter((k) => k in values).map((k) => (
        <div key={k}>
          <dt>{labels[k]}</dt>
          <dd>{formatMoney && !NOT_MONEY.has(k) ? amount(values[k]) : String(values[k])}</dd>
        </div>
      ))}
    </>
  );
}

/** The product limits that apply to every payslip view. */
function Limitations() {
  return (
    <aside className="warning" aria-label="About payslips">
      <p>
        A payslip appears here only after the payment has been recorded as made. This application does not make or execute any
        payment, and it is not a guarantee of statutory compliance.
      </p>
    </aside>
  );
}

/** The explicit choice of a second month for "Why did my net pay change?": only the caller's own listed months, never pre-selected. */
function CompareChooser({ runId, months }: { runId: string; months: OwnPayslipSummary[] }) {
  const [other, setOther] = useState('');
  const choices = months.filter((m) => m.runId !== runId);
  if (choices.length === 0) return <p className="muted">Net pay changes can be explained once you have a second paid payslip.</p>;
  return (
    <div className="actions">
      <label>
        Compare with{' '}
        <select value={other} onChange={(e) => setOther(e.target.value)}>
          <option value="">Choose a month</option>
          {choices.map((m) => <option key={m.runId} value={m.runId}>{m.wageMonth}</option>)}
        </select>
      </label>
      {other ? <Link className="button" to={`/payslips/${encodeURIComponent(runId)}/compare/${encodeURIComponent(other)}`}>Why did my net pay change?</Link>
        : <button type="button" className="button" disabled>Why did my net pay change?</button>}
    </div>
  );
}

function Detail({ runId, months, onClose }: { runId: string; months: OwnPayslipSummary[]; onClose: () => void }) {
  const { data, error, loading, reload } = useLoad<OwnPayslip>(() => api.myPayslip(runId), [runId]);
  return (
    <section className="card" aria-labelledby="slip-h">
      <h3 id="slip-h">Payslip details</h3>
      {loading && <Loading />}
      {/* The same neutral message for a payslip that is not the caller's, not Paid or unknown: nothing more is revealed. */}
      {!loading && error instanceof ApiError && error.status === 404 && <p role="alert" className="state state-error">{NOT_AVAILABLE}</p>}
      {!loading && error != null && !(error instanceof ApiError && error.status === 404) && <ErrorState error={error} onRetry={reload} />}
      {!loading && !error && data && (
        <>
          <dl className="details">
            <div><dt>Employer</dt><dd>{data.employerName}</dd></div>
            <div><dt>Employee</dt><dd>{data.fullName} ({data.employeeNo})</dd></div>
            <div><dt>Identity number</dt><dd>********{data.identitySuffix}</dd></div>
            <div><dt>Wage month</dt><dd>{data.wageMonth}</dd></div>
            <div><dt>Payment recorded on</dt><dd>{data.actualPaymentDate}</dd></div>
          </dl>
          <h4>Days</h4>
          <dl className="details"><Rows values={data.dayCounts} labels={DAY_LABEL} formatMoney={false} /></dl>
          <h4>Earnings</h4>
          <dl className="details"><Rows values={data.earnings} labels={EARNING_LABEL} /></dl>
          <h4>Deductions</h4>
          <dl className="details">
            <Rows values={data.deductions} labels={DEDUCTION_LABEL} />
            <div><dt>Total deductions</dt><dd>{amount(data.totalDeductions)}</dd></div>
          </dl>
          <p className="net-pay"><strong>Net pay: {amount(data.netPay)}</strong></p>
          <h4>Employer contributions (information only, not deducted from you)</h4>
          <dl className="details"><Rows values={data.employerContributionsInformational} labels={EMPLOYER_LABEL} /></dl>
        </>
      )}
      {!loading && !error && data && <CompareChooser runId={runId} months={months} />}
      <div className="actions">
        {!loading && !error && data && <Link className="button" to={`/payslips/${encodeURIComponent(runId)}/explanation`}>Explain my pay</Link>}
        <button type="button" className="button" onClick={onClose}>Close details</button>
      </div>
    </section>
  );
}

/** Downloads the PDF through the shared Blob path. Only a real PDF is saved; the server's refusal is shown as given. */
function PdfButton({ item }: { item: OwnPayslipSummary }) {
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState<string | null>(null);
  async function download() {
    setBusy(true);
    setFailure(null);
    try {
      const file = await api.myPayslipPdf(item.runId);
      if (!file.contentType.toLowerCase().startsWith('application/pdf')) {
        setFailure('The server did not return a PDF, so nothing was saved.');
        return;
      }
      saveDownloaded(file, `payslip-${item.wageMonth}.pdf`);
    } catch (err) {
      setFailure(err instanceof ApiError ? (err.status === 404 ? NOT_AVAILABLE : err.message) : 'The download failed.');
    } finally {
      setBusy(false);
    }
  }
  return (
    <>
      <button type="button" className="button" disabled={busy} onClick={download} aria-label={`Download payslip PDF for ${item.wageMonth}`}>
        {busy ? 'Downloading…' : 'Download PDF'}
      </button>
      {failure && <span role="alert" className="field-error"> {failure}</span>}
    </>
  );
}

/**
 * Self-service payslips for an Employee and for the Payroll Officer as an employee: only the caller's own Paid months. A month
 * whose document is still being prepared says so and is checked a bounded number of times; a ready one can be downloaded.
 */
export function PayslipsPage() {
  const first = useLoad<OwnPayslipList>(() => api.myPayslips(), []);
  const [list, setList] = useState<OwnPayslipList | null>(null);
  // "Back to this payslip" from the explanation page returns here with the same payslip's details open.
  const [params] = useSearchParams();
  const [selected, setSelected] = useState<string | null>(null);
  const requested = useRef<string | null>(params.get('payslip'));
  const [pollFailure, setPollFailure] = useState<string | null>(null);
  const [gaveUp, setGaveUp] = useState(false);
  const attempts = useRef(0);
  const [tick, setTick] = useState(0);

  useEffect(() => {
    if (first.data) setList(first.data);
  }, [first.data]);

  // Reopen a payslip named in the query string only once, only if it is a well-formed id AND is in the caller's own loaded list;
  // anything else is ignored, so no detail request is ever made for it.
  useEffect(() => {
    const want = requested.current;
    if (!first.data || want === null) return;
    requested.current = null;
    if (UUID.test(want) && first.data.payslips.some((p) => p.runId === want)) setSelected(want);
  }, [first.data]);

  const pending = (list?.payslips ?? []).some((p) => p.documentStatus === 'PENDING');

  // Bounded polling: stops when nothing is pending, on unmount, on a refusal, or at the attempt limit.
  useEffect(() => {
    if (!pending || pollFailure || gaveUp) return undefined;
    if (attempts.current >= payslipPolling.maxAttempts) {
      setGaveUp(true);
      return undefined;
    }
    let cancelled = false;
    const timer = setTimeout(async () => {
      attempts.current += 1;
      try {
        const next = await api.myPayslips();
        if (!cancelled) {
          setList(next);
          setTick((t) => t + 1);
        }
      } catch (err) {
        if (!cancelled) setPollFailure(err instanceof ApiError ? err.message : 'The status could not be checked.');
      }
    }, payslipPolling.intervalMs);
    return () => {
      cancelled = true;
      clearTimeout(timer);
    };
  }, [pending, pollFailure, gaveUp, tick]);

  const checkAgain = useCallback(() => {
    attempts.current = 0;
    setGaveUp(false);
    setPollFailure(null);
    setTick((t) => t + 1);
  }, []);

  return (
    <section className="payslips-page">
      <h1>My payslips</h1>
      <Limitations />
      {first.loading && <Loading />}
      {!first.loading && first.error != null && <ErrorState error={first.error} onRetry={first.reload} />}
      {!first.loading && !first.error && list && (
        list.payslips.length === 0 ? (
          <Empty>You have no payslips yet. A month appears here after its payment has been recorded.</Empty>
        ) : (
          <table className="table table--stacked">
            <thead>
              <tr>
                <th scope="col">Month</th><th scope="col">Payment recorded</th><th scope="col">Net pay</th><th scope="col">Document</th><th scope="col" />
              </tr>
            </thead>
            <tbody>
              {list.payslips.map((p) => (
                <tr key={p.runId}>
                  <td data-label="Month">{p.wageMonth}</td>
                  <td data-label="Payment recorded">{p.actualPaymentDate}</td>
                  <td data-label="Net pay">{money(p.netPay)}</td>
                  <td data-label="Document">
                    {p.documentStatus === 'READY' && <PdfButton item={p} />}
                    {p.documentStatus === 'PENDING' && <span className="badge badge-incomplete">Your payslip is being prepared</span>}
                    {p.documentStatus === null && <span className="muted">No document</span>}
                  </td>
                  <td>
                    <button type="button" className="button" aria-label={`View details for ${p.wageMonth}`} onClick={() => setSelected(selected === p.runId ? null : p.runId)}>
                      {selected === p.runId ? 'Hide details' : 'View details'}
                    </button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )
      )}
      {pending && !pollFailure && !gaveUp && <p role="status" className="muted">Checking whether your payslip is ready…</p>}
      {pollFailure && <p role="alert" className="field-error">{pollFailure}</p>}
      {(gaveUp || pollFailure) && pending && (
        <p>
          {gaveUp ? 'Your payslip is taking longer than usual to prepare. ' : ''}
          <button type="button" className="button" onClick={checkAgain}>Check again</button>
        </p>
      )}
      {selected && <Detail key={selected} runId={selected} months={list?.payslips ?? []} onClose={() => setSelected(null)} />}
    </section>
  );
}
