import { Fragment, useCallback, useEffect, useRef, useState } from 'react';
import { Link, useSearchParams } from 'react-router-dom';
import { ApiError, api } from '../api';
import { Empty, ErrorState, Loading, TableRegion, money, useLoad } from '../components';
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

/** True at the width where the payslip table stacks (matches the 40rem rule in styles.css); false where matchMedia is missing. */
function useStackedLayout() {
  const query = '(max-width: 40rem)';
  const [stacked, setStacked] = useState(() => typeof window !== 'undefined' && typeof window.matchMedia === 'function' && window.matchMedia(query).matches);
  useEffect(() => {
    if (typeof window.matchMedia !== 'function') return undefined;
    const mq = window.matchMedia(query);
    const on = () => setStacked(mq.matches);
    on();
    mq.addEventListener('change', on);
    return () => mq.removeEventListener('change', on);
  }, []);
  return stacked;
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
        : <button type="button" className="button" disabled aria-describedby="compare-hint">Why did my net pay change?</button>}
      {!other && <span id="compare-hint" className="muted">Choose a month to compare with first.</span>}
    </div>
  );
}

function Detail({ runId, months, onClose, focusOnOpen }: { runId: string; months: OwnPayslipSummary[]; onClose: () => void; focusOnOpen: boolean }) {
  const { data, error, loading, reload } = useLoad<OwnPayslip>(() => api.myPayslip(runId), [runId]);
  const summary = months.find((m) => m.runId === runId);
  const month = summary?.wageMonth ?? data?.wageMonth;
  const monthLabel = month ? `Selected month: ${month}` : '';
  const heading = useRef<HTMLHeadingElement>(null);
  // Opening by the person's own action moves focus to the heading, so the next Tab reaches "Explain my pay".
  useEffect(() => {
    if (focusOnOpen) heading.current?.focus();
  }, [focusOnOpen]);
  return (
    <section className="mt-6 border-t-2 border-ink pt-4 pb-6 in-[.slot]:mt-0" aria-labelledby="slip-h">
      <div className="mb-3">
        <h2 id="slip-h" ref={heading} tabIndex={-1} className="m-0 border-0 p-0 text-xs font-bold tracking-[0.09em] text-ink2 uppercase">Payslip details</h2>
        <span className="mt-1.5 block text-sm font-semibold text-ink">{monthLabel}</span>
      </div>
      <div>
        {loading && <Loading />}
        {/* The same neutral message for a payslip that is not the caller's, not Paid or unknown: nothing more is revealed. */}
        {!loading && error instanceof ApiError && error.status === 404 && <p role="alert" className="state state-error">{NOT_AVAILABLE}</p>}
        {!loading && error != null && !(error instanceof ApiError && error.status === 404) && <ErrorState error={error} onRetry={reload} />}
        {!loading && !error && data && (
          <>
            <div className="flex flex-wrap items-end justify-between gap-x-6 gap-y-4">
              <p className="m-0"><strong className="block text-[clamp(2.25rem,6.5vw,3.4rem)] leading-[1.05] font-bold tracking-[-0.04em] tabular-nums">Net pay: {amount(data.netPay)}</strong></p>
              <Link className="button primary min-h-13 px-7 text-[1.05rem] max-[40rem]:w-full" to={`/payslips/${encodeURIComponent(runId)}/explanation`}>Explain my pay</Link>
              {summary?.documentStatus === 'PENDING' && (
                <p className="m-0 flex basis-full flex-wrap items-center gap-3"><span className="badge badge-incomplete">Your payslip is being prepared</span><span className="text-ink2">PDF status for this month</span></p>
              )}
            </div>
            <dl className="mt-5 grid grid-cols-5 gap-x-6 gap-y-3 border-t border-rule pt-3 max-[56rem]:grid-cols-2">
              <Meta label="Employer">{data.employerName}</Meta>
              <Meta label="Employee">{data.fullName} ({data.employeeNo})</Meta>
              <Meta label="Identity number">********{data.identitySuffix}</Meta>
              <Meta label="Wage month">{data.wageMonth}</Meta>
              <Meta label="Payment recorded on">{data.actualPaymentDate}</Meta>
            </dl>
            <div className="mt-2 grid grid-cols-2 gap-x-12 max-[56rem]:grid-cols-1">
              <div>
                <h3 className="ledger-label">Earnings</h3>
                <dl className="details"><Rows values={data.earnings} labels={EARNING_LABEL} /></dl>
                <h3 className="ledger-label">Days</h3>
                <dl className="details"><Rows values={data.dayCounts} labels={DAY_LABEL} formatMoney={false} /></dl>
              </div>
              <div>
                <h3 className="ledger-label">Deductions</h3>
                <dl className="details">
                  <Rows values={data.deductions} labels={DEDUCTION_LABEL} />
                  <div className="tot"><dt>Total deductions</dt><dd>{amount(data.totalDeductions)}</dd></div>
                </dl>
                <h3 className="ledger-label">Employer contributions (information only, not deducted from you)</h3>
                <dl className="details"><Rows values={data.employerContributionsInformational} labels={EMPLOYER_LABEL} /></dl>
              </div>
            </div>
          </>
        )}
        {!loading && !error && data && <CompareChooser runId={runId} months={months} />}
        <div className="actions">
          <button type="button" className="button" onClick={onClose}>Close details</button>
        </div>
      </div>
    </section>
  );
}

/** One labelled fact in the payslip header strip. */
function Meta({ label, children }: { label: string; children: React.ReactNode }) {
  return (
    <div>
      <dt className="text-xs font-bold tracking-[0.09em] text-ink2 uppercase">{label}</dt>
      <dd className="m-0 font-semibold wrap-anywhere">{children}</dd>
    </div>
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
  const stacked = useStackedLayout();
  const [userOpened, setUserOpened] = useState(false);
  const toggles = useRef(new Map<string, HTMLButtonElement>());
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
        const next = await api.myPayslips(true);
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

  // Closing returns focus to the same month's button (it keeps its place in both layouts).
  const closeDetail = (runId: string) => {
    setSelected(null);
    setUserOpened(false);
    requestAnimationFrame(() => toggles.current.get(runId)?.focus());
  };
  const detail = (runId: string) => <Detail key={runId} runId={runId} months={list?.payslips ?? []} focusOnOpen={userOpened} onClose={() => closeDetail(runId)} />;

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
          <TableRegion><table className="table table--stacked">
            <thead>
              <tr>
                <th scope="col">Month</th><th scope="col">Payment recorded</th><th scope="col" className="num">Net pay</th><th scope="col">Document</th><th scope="col" />
              </tr>
            </thead>
            <tbody>
              {list.payslips.map((p) => (
                <Fragment key={p.runId}>
                <tr className={selected === p.runId ? 'selected' : undefined}>
                  <td data-label="Month">{p.wageMonth}</td>
                  <td data-label="Payment recorded">{p.actualPaymentDate}</td>
                  <td data-label="Net pay" className="num">{money(p.netPay)}</td>
                  <td data-label="Document">
                    {p.documentStatus === 'READY' && <PdfButton item={p} />}
                    {p.documentStatus === 'PENDING' && <span className="badge badge-incomplete">Your payslip is being prepared</span>}
                    {p.documentStatus === null && <span className="muted">No document</span>}
                  </td>
                  <td>
                    <button type="button" className="button" aria-label={`View details for ${p.wageMonth}`} aria-expanded={selected === p.runId}
                      ref={(el) => { if (el) toggles.current.set(p.runId, el); else toggles.current.delete(p.runId); }}
                      onClick={() => { setUserOpened(selected !== p.runId); setSelected(selected === p.runId ? null : p.runId); }}>
                      {selected === p.runId ? 'Hide details' : 'View details'}
                    </button>
                  </td>
                </tr>
                {/* Stacked (narrow) layout: the details open directly beneath their own row; wider screens keep them below the table. */}
                {stacked && selected === p.runId && (
                  <tr className="slot"><td colSpan={5}>{detail(p.runId)}</td></tr>
                )}
                </Fragment>
              ))}
            </tbody>
          </table></TableRegion>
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
      {selected && !stacked && detail(selected)}
    </section>
  );
}
