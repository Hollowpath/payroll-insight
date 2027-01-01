import { useState, type ReactNode } from 'react';
import { ArrowLeftIcon, DocumentTextIcon, QueueListIcon } from '@heroicons/react/24/outline';
import { Link, useParams } from 'react-router-dom';
import { monthNames } from '../months';
import { ApiError, api } from '../api';
import { plainText } from '../plainText';
import { ErrorState, Loading, TableRegion, useLoad } from '../components';
import type { PayrollAmountChange, PayrollCompanyChange, PayrollEmployeeChange } from '../types';
import { statusText } from './PayrollPage';
import { tidy } from './review/AnswerView';

const MONTH = /^\d{4}-(0[1-9]|1[0-2])$/;

/** Saved amounts and signed changes are shown exactly as the server sent them; nothing is parsed, rounded or recomputed here. */
const rm = (saved: string | null) => (saved === null ? 'Unavailable' : `RM ${saved}`);
/** The saved signed change with its currency, e.g. "+48.50" reads "+RM 48.50"; the digits are the server's own string. */
const headline = (change: string) => (/^[+-]/.test(change) ? `${change[0]}RM ${change.slice(1)}` : `RM ${change}`);
const delta = (a: PayrollAmountChange) => (a.change === null ? 'Unavailable' : a.change);

const OUTCOME: Record<PayrollEmployeeChange['outcome'], string> = {
  COMPARED: 'In both months',
  ADDED: 'Added (only in the selected month)',
  REMOVED: 'Removed (only in the comparison month)',
  BLOCKED: 'Blocked result',
};

function Totals({ data }: { data: PayrollCompanyChange }) {
  const rows: [string, PayrollAmountChange][] = [['Gross pay', data.gross!], ['Total deductions', data.totalDeductions!], ['Net pay', data.netPay!]];
  return (
    <TableRegion><table className="table table--totals table--stacked">
      <caption>Company totals (included employees)</caption>
      <thead>
        <tr><th scope="col">Figure</th><th scope="col">Comparison ({data.comparison.wageMonth})</th><th scope="col">Selected ({data.selected.wageMonth})</th><th scope="col">Change (selected minus comparison)</th></tr>
      </thead>
      <tbody>
        {rows.map(([label, a]) => <tr key={label} className={label === 'Net pay' ? 'row-net' : undefined}><th scope="row">{label}</th><td data-label={`Comparison (${data.comparison.wageMonth})`}><span className="nowrap">{rm(a.previous)}</span></td><td data-label={`Selected (${data.selected.wageMonth})`}><span className="nowrap">{rm(a.selected)}</span></td><td data-label="Change (selected minus comparison)"><span className="nowrap">{delta(a)}</span></td></tr>)}
      </tbody>
    </table></TableRegion>
  );
}

/** Gross pay, total deductions and net pay on three labelled lines, using the API's strings; a missing or blocked value reads Unavailable. */
function Figures({ e, pick, omitNet = false }: { e: PayrollEmployeeChange; pick: (a: PayrollAmountChange) => string; omitNet?: boolean }) {
  return (
    <>
      <div>Gross: {pick(e.gross)}</div>
      <div>Deductions: {pick(e.totalDeductions)}</div>
      {!omitNet && <div className="figure-net">Net pay: {pick(e.netPay)}</div>}
    </>
  );
}

function EmployeeRow({ e, data }: { e: PayrollEmployeeChange; data: PayrollCompanyChange }) {
  const blockedNote = (status: string | null, reason: string | null, month: string) =>
    status === 'BLOCKED' ? <div className="muted">Blocked in {month}{reason ? ` (${plainText(reason)})` : ''}: no amount</div> : null;
  return (
    <tr>
      <th scope="row">{e.employeeNo} {e.fullName}</th>
      <td className="num figure-net">{delta(e.netPay)}</td>
      <td>
        {OUTCOME[e.outcome]}{e.outcome === 'COMPARED' && !e.changed ? ' — no change' : ''}
        {blockedNote(e.comparisonStatus, e.comparisonBlockedReason, data.comparison.wageMonth)}
        {blockedNote(e.selectedStatus, e.selectedBlockedReason, data.selected.wageMonth)}
      </td>
      <td><Figures e={e} pick={(a) => rm(a.previous)} /></td>
      <td><Figures e={e} pick={(a) => rm(a.selected)} /></td>
      <td><Figures e={e} pick={delta} omitNet /></td>
      <td>
        {/* Each month's record on its own line, captioned with the role that month plays, so the two are told apart by more than a date. */}
        {e.selectedStatus !== null && (
          <div className="flex items-baseline gap-2 whitespace-nowrap">
            <span className="w-[6.25rem] text-[0.8125rem] font-bold tracking-wide text-ink2 uppercase">Selected</span>
            <Link to={`/payroll/${data.selected.wageMonth}/employees/${e.employeeId}`} aria-label={`Breakdown for ${e.fullName} in ${data.selected.wageMonth}`}>{data.selected.wageMonth}</Link>
          </div>
        )}
        {e.comparisonStatus !== null && (
          <div className="flex items-baseline gap-2 whitespace-nowrap">
            <span className="w-[6.25rem] text-[0.8125rem] font-bold tracking-wide text-ink2 uppercase">Comparison</span>
            <Link to={`/payroll/${data.comparison.wageMonth}/employees/${e.employeeId}`} aria-label={`Breakdown for ${e.fullName} in ${data.comparison.wageMonth}`}>{data.comparison.wageMonth}</Link>
          </div>
        )}
      </td>
    </tr>
  );
}

type EmployeeSort = 'EMPLOYEE_NO' | 'NET_CHANGE';

/** Absolute value of a signed decimal string as a scaled integer, for ordering only (never displayed); null when it is not a plain decimal. */
function absScaled(change: string | null): bigint | null {
  if (change === null) return null;
  const m = /^[+-]?(\d+)(?:\.(\d+))?$/.exec(change);
  if (!m || (m[2] ?? '').length > 12) return null;
  return BigInt(m[1] + (m[2] ?? '').padEnd(12, '0'));
}

/** Server order is employee-number order and stays the default. "Largest net-pay change" orders by the absolute net-pay change, unavailable last, ties by employee number. */
export function arrange(employees: PayrollEmployeeChange[], changesOnly: boolean, sort: EmployeeSort): PayrollEmployeeChange[] {
  const rows = changesOnly ? employees.filter((e) => e.changed) : [...employees];
  const byNo = (a: PayrollEmployeeChange, b: PayrollEmployeeChange) => (a.employeeNo < b.employeeNo ? -1 : a.employeeNo > b.employeeNo ? 1 : 0);
  if (sort === 'EMPLOYEE_NO') return rows;
  return rows.sort((a, b) => {
    const x = absScaled(a.netPay.change);
    const y = absScaled(b.netPay.change);
    if (x === null || y === null) return x === y ? byNo(a, b) : x === null ? 1 : -1;
    return x === y ? byNo(a, b) : x > y ? -1 : 1;
  });
}

function EmployeeChanges({ data }: { data: PayrollCompanyChange }) {
  const [changesOnly, setChangesOnly] = useState(false);
  const [sort, setSort] = useState<EmployeeSort>('EMPLOYEE_NO');
  const rows = arrange(data.employees, changesOnly, sort);
  return (
    <>
      <div className="my-3 flex flex-wrap items-center gap-x-6 gap-y-2 border-y border-rule py-3">
        <label className="inline-flex items-center gap-2 font-semibold"><input type="checkbox" checked={changesOnly} onChange={(e) => setChangesOnly(e.target.checked)} /> Show changes only</label>
        <label className="inline-flex items-center gap-2 font-semibold">Sort by{' '}
          <select className="w-auto" value={sort} onChange={(e) => setSort(e.target.value as EmployeeSort)}>
            <option value="EMPLOYEE_NO">Employee number</option>
            <option value="NET_CHANGE">Largest net-pay change</option>
          </select>
        </label>
      </div>
      {changesOnly && rows.length === 0 && <p role="status">No employees are marked as changed.</p>}
      <h2 id="pchange-emp-h">Employees matched by employee ID</h2>
      <TableRegion><table className="table table--figures" aria-labelledby="pchange-emp-h">
        <thead>
          <tr><th scope="col">Employee</th><th scope="col" className="num">Net-pay change</th><th scope="col">Result</th><th scope="col">Comparison ({data.comparison.wageMonth})</th><th scope="col">Selected ({data.selected.wageMonth})</th><th scope="col">Change (selected minus comparison)</th><th scope="col">Records</th></tr>
        </thead>
        <tbody>{rows.map((e) => <EmployeeRow key={e.employeeId} e={e} data={data} />)}</tbody>
      </table></TableRegion>
    </>
  );
}

const BACK = <p><Link to="/payroll" className="back-link">← All payroll runs</Link></p>;

/** The page title with, beside it, the actions that apply to it; each action wraps or stacks as a unit on a narrow screen. */
function PageHead({ children }: { children?: ReactNode }) {
  return (
    <div className="mb-4 flex flex-wrap items-start justify-between gap-x-6 gap-y-3">
      <h1 id="pchange-h" className="m-0">What changed in this month&apos;s company payroll?</h1>
      {children}
    </div>
  );
}

const actionClass = 'button min-h-11 gap-2 whitespace-nowrap no-underline';

/**
 * "What changed in this month's company payroll?" for Admin and Payroll Officer: the selected month minus a month they chose.
 * Fixed wording from saved revisions, read-only, no AI model. The route component only validates the pair; the loader is keyed by
 * that pair, so a different pair always starts with fresh state and can never show the previous pair's figures or links.
 */
export function PayrollChangePage() {
  const { month = '', comparisonMonth = '' } = useParams();
  const valid = MONTH.test(month) && MONTH.test(comparisonMonth) && month !== comparisonMonth;
  return (
    <section aria-labelledby="pchange-h" className="pay-statement">
      {valid ? (
        <ChangeLoader key={`${month}|${comparisonMonth}`} month={month} comparisonMonth={comparisonMonth} />
      ) : (
        <>
          <PageHead />
          <p role="alert" className="state state-error">Choose two different months in the form YYYY-MM.</p>
          {BACK}
        </>
      )}
    </section>
  );
}

function ChangeLoader({ month, comparisonMonth }: { month: string; comparisonMonth: string }) {
  const { data, error, loading, reload } = useLoad<PayrollCompanyChange>(() => api.payrollChange(month, comparisonMonth), [month, comparisonMonth]);
  const refused = error instanceof ApiError && (error.status === 404 || error.status === 400);
  // Labels come from the two months in the URL: Back goes to the selected month's run, View to the comparison month's run, and All to the list.
  const [selectedName, comparisonName] = monthNames(month, comparisonMonth);
  return (
    <>
      <PageHead>
        <nav aria-label="Runs in this comparison" className="flex flex-wrap gap-3 max-[40rem]:w-full max-[40rem]:flex-col">
          <Link className={`${actionClass} primary`} to={`/payroll/${month}`}>
            <ArrowLeftIcon className="size-5 shrink-0" aria-hidden="true" />
            Back to {selectedName} run
          </Link>
          <Link className={actionClass} to={`/payroll/${comparisonMonth}`}>
            <DocumentTextIcon className="size-5 shrink-0" aria-hidden="true" />
            View {comparisonName} run
          </Link>
          <Link className={actionClass} to="/payroll">
            <QueueListIcon className="size-5 shrink-0" aria-hidden="true" />
            All payroll runs
          </Link>
        </nav>
      </PageHead>
      {loading && <Loading />}
      {!loading && refused && <p role="alert" className="state state-error">{(error as ApiError).message}</p>}
      {!loading && error != null && !refused && <ErrorState error={error} onRetry={reload} />}
      {!loading && !error && data && (
        <>
          <p className="muted" role="note">Based on saved payroll figures</p>
          {data.comparable && data.netPay?.change != null && (
            <p className="my-4">
              <span className="block text-xs font-bold tracking-[0.09em] text-ink2 uppercase">Company net-pay change</span>
              <span className="mt-1 block text-[clamp(2.75rem,9vw,5.25rem)] leading-none font-bold tracking-[-0.045em] text-accent tabular-nums">{headline(data.netPay.change)}</span>
            </p>
          )}
          <TableRegion><table className="table table--runs table--stacked">
            <caption>The two runs</caption>
            <thead><tr><th scope="col">Role</th><th scope="col">Month</th><th scope="col">Run status</th><th scope="col">Revision</th></tr></thead>
            <tbody>
              {([['Selected month', data.selected], ['Comparison month', data.comparison]] as const).map(([role, s]) => (
                <tr key={role}>
                  <th scope="row">{role}</th>
                  <td data-label="Month"><Link to={`/payroll/${s.wageMonth}`}>{s.wageMonth}</Link></td>
                  <td data-label="Run status">{statusText(s.status)}</td>
                  <td data-label="Revision">{s.revisionNo ?? 'None saved'}</td>
                </tr>
              ))}
            </tbody>
          </table></TableRegion>
          {data.warnings.map((w) => <p key={w} role="alert" className="warning">{w}</p>)}
          <p>{data.direction}</p>
          {!data.comparable ? (
            <>
              {data.missing.map((m) => <p key={m} role="status">{m}</p>)}
              <p>{tidy(data.explanation)}</p>
            </>
          ) : (
            <>
              <p>{tidy(data.explanation)}</p>
              <Totals data={data} />
              <EmployeeChanges data={data} />
            </>
          )}
          <p className="muted">{data.source}</p>
        </>
      )}
    </>
  );
}
