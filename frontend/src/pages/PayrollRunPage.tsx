import { useState } from 'react';
import { Link, useParams } from 'react-router-dom';
import { ApiError, api } from '../api';
import { plainText } from '../plainText';
import { UNCERTAIN_NOTE, useGuardedAction } from '../actions';
import { useAuth } from '../auth';
import { ErrorState, Loading, money, useLoad } from '../components';
import type { PayrollCheck, PayrollEmployeeLine, PayrollReadiness, PayrollRunDetail, PayrollRunList } from '../types';
import { BlockedPanel, PaymentNotice, TransitionPanel, WindowExplanation } from './PayrollActions';
import { CsvButton, statusText } from './PayrollPage';
import { PayrollRevisions } from './PayrollRevisions';

const CHECK_TITLE: Record<string, string> = {
  SETTINGS: 'Company settings',
  RUN: 'Run and calculated revision',
  EMPLOYEE_JURISDICTION: 'Employee work jurisdiction',
  EMPLOYEE_CLASSIFICATION: 'Employee classification',
  EMPLOYEE_CALCULATED: 'Every employee calculated',
  PENDING_REQUESTS: 'No pending leave or overtime requests',
  SUBSTITUTES_SCHEDULED: 'Substitute days scheduled',
  DECLARATION_MONTH_END_INPUTS: 'Month-end inputs declared (Payroll Officer)',
  DECLARATION_UNSUPPORTED_WAGE_ITEMS: 'Unsupported wage items declared (Admin)',
  FRESH_FINGERPRINT: 'Revision up to date with the inputs',
  SUBMISSION_TIME: 'Submission window',
  FORFEITURE_POLICY: 'Holiday-pay forfeiture declaration',
  CALENDAR: 'Holiday calendar complete',
  PRIOR_MONTHS_PAID: 'Earlier months paid',
};

const when = (iso: string | null) =>
  iso ? new Date(iso).toLocaleString('en-MY', { timeZone: 'Asia/Kuala_Lumpur', dateStyle: 'medium', timeStyle: 'short' }) : '—';

/** Resolves the employee ids a check is about to the names the run lists, falling back to the id. */
function whoLabel(ids: string[], lines: PayrollEmployeeLine[]): string {
  return ids.map((id) => {
    const line = lines.find((l) => l.employeeId === id);
    return line ? `${line.fullName} (${line.employeeNo})` : id;
  }).join(', ');
}

function CheckItem({ check, lines }: { check: PayrollCheck; lines: PayrollEmployeeLine[] }) {
  return (
    <li>
      <span className={`badge ${check.ok ? 'badge-supported' : 'badge-unsupported'}`}>{check.ok ? 'Met' : 'Blocking'}</span>{' '}
      <strong>{CHECK_TITLE[check.code] ?? check.code}</strong>
      <div>{plainText(check.message)}</div>
      {!check.ok && check.employees.length > 0 && <div className="muted">Affects: {whoLabel(check.employees, lines)}</div>}
    </li>
  );
}

/**
 * One declaration card. The server decides who may declare; the card shows the control only to the role that owns it, and
 * everyone else sees the state without one. The control needs a confirmation and is offered only while the run is a Draft
 * with a calculated current revision and the declaration is not yet in force (a recalculation clears it).
 */
function DeclarationCard(props: {
  title: string;
  statement: string;
  owner: string;
  done: boolean;
  canDeclare: boolean;
  canAct: boolean;
  actionLabel: string;
  onDeclare: () => Promise<void>;
}) {
  const [confirmed, setConfirmed] = useState(false);
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState<string | null>(null);
  async function declare() {
    setBusy(true);
    setFailure(null);
    try {
      await props.onDeclare();
      setConfirmed(false);
    } catch (err) {
      setFailure(err instanceof ApiError ? plainText(err.message) : 'Something went wrong.');
    } finally {
      setBusy(false);
    }
  }
  return (
    <div className="card">
      <h3>{props.title}</h3>
      <p>{props.done ? <span className="badge badge-supported">Declared</span> : <span className="badge badge-incomplete">Not declared</span>}</p>
      {props.canDeclare ? (
        props.done ? (
          <p className="muted">Declared for the current revision. Recalculating makes a new revision and this must be declared again.</p>
        ) : props.canAct ? (
          <>
            <label>
              <input type="checkbox" checked={confirmed} onChange={(e) => setConfirmed(e.target.checked)} /> {props.statement}
            </label>
            <p className="muted">The declaration is recorded with your name in the audit trail.</p>
            <div className="actions">
              <button type="button" className="button" disabled={!confirmed || busy} onClick={declare}>
                {busy ? 'Declaring…' : props.actionLabel}
              </button>
            </div>
          </>
        ) : (
          <p className="muted">It can be declared while the run is a Draft with a calculated revision.</p>
        )
      ) : (
        <p className="muted">Only the {props.owner} makes this declaration.</p>
      )}
      {failure && <p role="alert" className="field-error">{failure}</p>}
    </div>
  );
}

/**
 * "What changed in this month's company payroll?": the caller explicitly chooses a second month that has a saved revision; nothing is
 * pre-selected. Only months that have a saved revision are offered, and the page it opens compares them as saved.
 */
function CompanyChangeChooser({ month }: { month: string }) {
  const runs = useLoad<PayrollRunList>(() => api.payrollRuns(), []);
  const [other, setOther] = useState('');
  const choices = (runs.data?.runs ?? []).filter((r) => r.wageMonth !== month && r.displayedRevisionNo !== null);
  return (
    <section className="card" aria-labelledby="chg-h">
      <h2 id="chg-h">What changed in this month&apos;s company payroll?</h2>
      {runs.loading && <Loading />}
      {!runs.loading && runs.error != null && <p className="muted">The other months could not be loaded.</p>}
      {!runs.loading && !runs.error && choices.length === 0 && <p className="muted">No other month has a saved revision to compare with yet.</p>}
      {!runs.loading && !runs.error && choices.length > 0 && (
        <div className="actions">
          <label>
            Compare with{' '}
            <select value={other} onChange={(e) => setOther(e.target.value)}>
              <option value="">Choose a month</option>
              {choices.map((r) => <option key={r.wageMonth} value={r.wageMonth}>{r.wageMonth} ({statusText(r.status)}, revision {r.displayedRevisionNo})</option>)}
            </select>
          </label>
          {other ? <Link className="button" to={`/payroll/${month}/changes/${other}`}>Show what changed</Link>
            : <button type="button" className="button" disabled>Show what changed</button>}
        </div>
      )}
    </section>
  );
}

/** Admin and Payroll Officer: one month's run, its readiness (with the reason for every blocking check) and the declarations. */
export function PayrollRunPage() {
  const { month = '' } = useParams();
  const { user } = useAuth();
  const valid = /^\d{4}-(0[1-9]|1[0-2])$/.test(month);
  const readiness = useLoad<PayrollReadiness | null>(() => (valid ? api.payrollReadiness(month) : Promise.resolve(null)), [month]);
  const detail = useLoad<PayrollRunDetail | null>(
    () => (valid ? api.payrollRun(month).catch((e: unknown) => {
      if (e instanceof ApiError && e.status === 404) return null; // no run prepared yet
      throw e;
    }) : Promise.resolve(null)),
    [month],
  );
  const calc = useGuardedAction();
  const isOfficer = user?.role === 'PAYROLL_OFFICER';
  const isAdmin = user?.role === 'ADMIN';

  if (!valid) return <p role="alert" className="state state-error">Use a month in the form YYYY-MM.</p>;

  const reloadAll = () => {
    readiness.reload();
    detail.reload();
  };

  async function calculate() {
    // One key per calculation action; a retry after an uncertain result reuses it and cannot make a second revision.
    await calc.run(`calculate|${month}|${detail.data?.run.displayedRevisionNo ?? 0}`, (key) => api.calculatePayrollRun(month, key));
    reloadAll();
  }

  const r = readiness.data;
  const run = detail.data?.run ?? null;
  const lines = detail.data?.employees ?? [];
  const check = (code: string) => r?.checks.find((c) => c.code === code);
  const hasRevision = check('RUN')?.ok === true;
  const draft = r?.runStatus === 'DRAFT';
  const canAct = draft && hasRevision;
  const blocking = r?.checks.filter((c) => !c.ok) ?? [];

  async function declare(action: () => Promise<unknown>) {
    await action();
    reloadAll();
  }

  return (
    <section>
      <p><Link to="/payroll">← All payroll runs</Link></p>
      <div className="page-head"><h1>Payroll {month}</h1></div>
      <PaymentNotice />
      {(readiness.loading || detail.loading) && <Loading />}
      {!readiness.loading && readiness.error != null && <ErrorState error={readiness.error} onRetry={reloadAll} />}
      {!detail.loading && detail.error != null && <ErrorState error={detail.error} onRetry={reloadAll} />}

      {!readiness.loading && !readiness.error && r && (
        <>
          <section className="card" aria-labelledby="run-h">
            <h2 id="run-h">Run</h2>
            {run ? (
              <dl className="details">
                <div><dt>Status</dt><dd>{statusText(run.status)}</dd></div>
                <div><dt>Revision</dt><dd>{run.displayedRevisionNo ?? '—'}</dd></div>
                <div><dt>Intended payment date</dt><dd>{run.intendedPaymentDate ?? '—'}</dd></div>
                <div><dt>Employees</dt><dd>{run.includedEmployees} included, {run.blockedEmployees} blocked</dd></div>
                {run.totals && <div><dt>Net pay (included)</dt><dd>{money(run.totals.netPay)}</dd></div>}
              </dl>
            ) : (
              <p className="muted">No run has been prepared for this month. The Payroll Officer prepares it from the Payroll page.</p>
            )}
            <div className="actions">
              {isOfficer && draft && (
                <button type="button" className="button" disabled={calc.busy} onClick={calculate}>
                  {calc.busy ? 'Calculating…' : hasRevision ? 'Recalculate' : 'Calculate'}
                </button>
              )}
              {run?.csvAvailable && <CsvButton month={month} />}
            </div>
            {calc.failure && <p role="alert" className="field-error">{calc.failure}</p>}
            {calc.uncertain && <p role="status" className="muted">{UNCERTAIN_NOTE}</p>}
          </section>

          {run && <CompanyChangeChooser month={month} />}

          {run?.status === 'BLOCKED_UNSUPPORTED' && <BlockedPanel run={run} />}
          {run && user && <TransitionPanel month={month} run={run} readiness={r} role={user.role} onChanged={reloadAll} />}
          <WindowExplanation readiness={r} run={run} />

          <section className="card" aria-labelledby="ready-h">
            <h2 id="ready-h">Readiness</h2>
            <p role="status" className={r.ready ? 'state' : 'state state-error'}>
              {r.ready ? 'Ready: every check is met.' : `Not ready: ${blocking.length} check${blocking.length === 1 ? '' : 's'} blocking.`}
            </p>
            <p className="muted">
              Submission opens {when(r.submissionOpensAt)}; the payment window closes {when(r.windowClosesAt)}
              {r.registerDeadline ? `; wage register due ${r.registerDeadline}` : ''} (Asia/Kuala_Lumpur).
            </p>
            <ul className="audit">{r.checks.map((c) => <CheckItem key={c.code} check={c} lines={lines} />)}</ul>
          </section>

          <section aria-labelledby="decl-h">
            <h2 id="decl-h">Declarations</h2>
            <DeclarationCard
              title="Month-end inputs"
              statement={`I declare the month-end inputs for the current revision${run?.displayedRevisionNo ? ` (revision ${run.displayedRevisionNo})` : ''}.`}
              owner="Payroll Officer"
              done={check('DECLARATION_MONTH_END_INPUTS')?.ok === true}
              canDeclare={isOfficer}
              canAct={canAct}
              actionLabel="Declare month-end inputs"
              onDeclare={() => declare(() => api.declareMonthEndInputs(month))}
            />
            <DeclarationCard
              title="Unsupported wage items"
              statement={`I declare that no unsupported wage item applies to the current revision${run?.displayedRevisionNo ? ` (revision ${run.displayedRevisionNo})` : ''}.`}
              owner="Admin"
              done={check('DECLARATION_UNSUPPORTED_WAGE_ITEMS')?.ok === true}
              canDeclare={isAdmin}
              canAct={canAct}
              actionLabel="Declare no unsupported wage items"
              onDeclare={() => declare(() => api.declareUnsupportedWageItems(month))}
            />
          </section>

          {lines.length > 0 && (
            <section aria-labelledby="emp-h">
              <h2 id="emp-h">Employees in this run</h2>
              <table className="table">
                <thead>
                  <tr><th scope="col">No.</th><th scope="col">Name</th><th scope="col">Status</th><th scope="col">Gross</th><th scope="col">Net pay</th></tr>
                </thead>
                <tbody>
                  {lines.map((l) => (
                    <tr key={l.employeeId}>
                      <td>{l.employeeNo}</td>
                      <td><Link to={`/payroll/${month}/employees/${l.employeeId}`} aria-label={`Breakdown for ${l.fullName}`}>{l.fullName}</Link></td>
                      <td>
                        {l.status === 'BLOCKED'
                          ? <><span className="badge badge-unsupported">Blocked</span> {l.blockedReasonCode}</>
                          : <span className="badge badge-supported">Included</span>}
                      </td>
                      <td>{l.gross != null ? money(l.gross) : '—'}</td>
                      <td>{l.netPay != null ? money(l.netPay) : '—'}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </section>
          )}
          {run && <PayrollRevisions key={`${run.status}-${run.displayedRevisionNo}`} month={month} />}
        </>
      )}
    </section>
  );
}
