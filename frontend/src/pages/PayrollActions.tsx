import { useState, type ReactNode } from 'react';
import { UNCERTAIN_NOTE, useGuardedAction } from '../actions';
import { api } from '../api';
import { plainText } from '../plainText';
import type { PayrollReadiness, PayrollRunSummary, Role } from '../types';

const when = (iso: string | null) =>
  iso ? new Date(iso).toLocaleString('en-MY', { timeZone: 'Asia/Kuala_Lumpur', dateStyle: 'medium', timeStyle: 'short' }) : '—';

/**
 * Explains the cutoff and the payment window (D-81, D-84, D-85, D-86) with the dates the server computed, so a user can see
 * why submission is closed or why a run is blocked.
 */
export function WindowExplanation({ readiness, run }: { readiness: PayrollReadiness; run: PayrollRunSummary | null }) {
  return (
    <section className="card" aria-labelledby="window-h">
      <h2 id="window-h">Cutoff and payment window</h2>
      <ul>
        <li>
          Submission opens at <strong>{when(readiness.submissionOpensAt)}</strong>, which is 18:00 on the final scheduled working
          day of the wage month (Asia/Kuala_Lumpur).
        </li>
        <li>
          The payment window closes at <strong>{when(readiness.windowClosesAt)}</strong>, when the wage month ends. A run that is
          not Paid by then cannot be approved, paid or backdated, and later months stay blocked.
        </li>
        <li>
          Approval creates the wage-register record
          {readiness.registerDeadline ? <>, due by <strong>{readiness.registerDeadline}</strong></> : ''}.
        </li>
      </ul>
      {run?.registerOverdue && (
        <p role="alert" className="state state-error">
          The wage-register record was not created within three days after the wage period. This failure has been recorded.
        </p>
      )}
    </section>
  );
}

/** The payment limits that apply to payroll screens: payments are made outside the application and recorded in it. */
export function PaymentNotice() {
  return (
    <aside className="warning mb-4" aria-label="About payroll payments">
      <p>
        Payroll Insight does not make payments or produce bank files: the payment is made outside the application and then recorded
        here. A payslip is released only after that payment is recorded, which does not meet the Regulation 9 timing requirement.
        This is not a guarantee of statutory compliance.
      </p>
    </aside>
  );
}

/** The state in which the payment window was missed: the window was missed, nothing can be done here, and the server's own explanation is shown verbatim. */
export function BlockedPanel({ run }: { run: PayrollRunSummary }) {
  return (
    <section className="card" aria-labelledby="blocked-h" role="alert">
      <h2 id="blocked-h">This run is blocked</h2>
      <p>
        {(run.blockedReason && plainText(run.blockedReason)) ??
          'The payment window closed before this run was Paid. Approval, payment and the wage-register record cannot be backdated.'}
      </p>
      <p className="muted">
        Remediation is external and outside the first release. No approval, payment or reopening is available for this month, and
        later months stay blocked until an earlier month is Paid.
      </p>
    </section>
  );
}

function Form(props: { title: string; consequence: ReactNode; children: ReactNode; failure: string | null; uncertain: boolean; message?: string | null }) {
  return (
    <div className="card">
      <h3>{props.title}</h3>
      <p className="muted">{props.consequence}</p>
      {props.children}
      {props.failure && <p role="alert" className="field-error">{props.failure}</p>}
      {props.uncertain && <p role="status" className="muted">{UNCERTAIN_NOTE}</p>}
      {props.message && <p role="status" className="state">{props.message}</p>}
    </div>
  );
}

function SubmitForm({ month, revisionNo, ready, onChanged }: { month: string; revisionNo: number | null; ready: boolean; onChanged: () => void }) {
  const guard = useGuardedAction();
  const [confirmed, setConfirmed] = useState(false);
  const [message, setMessage] = useState<string | null>(null);
  async function submit() {
    setMessage(null);
    if (await guard.run(`submit|${month}|${revisionNo}`, (key) => api.submitPayrollRun(month, key))) {
      setConfirmed(false);
      setMessage('The run was submitted for approval.');
      onChanged();
    }
  }
  return (
    <Form title="Submit for approval" failure={guard.failure} uncertain={guard.uncertain} message={message}
          consequence="Submitting sends the current revision to the Admin to review. While it is submitted the month's inputs are locked until it is approved or sent back.">
      {!ready && <p className="muted">Submitting needs every readiness check met. <a href="#ready-h">Review blocking checks</a></p>}
      <label>
        <input type="checkbox" checked={confirmed} disabled={!ready} onChange={(e) => setConfirmed(e.target.checked)} />{' '}
        I confirm revision {revisionNo ?? '—'} is ready for the Admin to review.
      </label>
      <div className="actions">
        <button type="button" className="button" disabled={!ready || !confirmed || guard.busy} onClick={submit}>
          {guard.busy ? 'Submitting…' : 'Submit for approval'}
        </button>
      </div>
    </Form>
  );
}

function ReasonForm(props: {
  month: string; verb: string; title: string; consequence: ReactNode; fieldId: string; onChanged: () => void; done: string;
  operation: (reason: string, key: string) => Promise<unknown>;
}) {
  const guard = useGuardedAction();
  const [reason, setReason] = useState('');
  const [confirmed, setConfirmed] = useState(false);
  const [missing, setMissing] = useState<string | null>(null);
  const [message, setMessage] = useState<string | null>(null);
  async function go() {
    setMessage(null);
    if (!reason.trim()) {
      setMissing('A reason is required.');
      return;
    }
    setMissing(null);
    if (await guard.run(`${props.verb}|${props.month}|${reason.trim()}`, (key) => props.operation(reason.trim(), key))) {
      setReason('');
      setConfirmed(false);
      setMessage(props.done);
      props.onChanged();
    }
  }
  return (
    <Form title={props.title} failure={guard.failure} uncertain={guard.uncertain} message={message} consequence={props.consequence}>
      <div className="field">
        <label htmlFor={props.fieldId}>Reason</label>
        <textarea id={props.fieldId} rows={2} maxLength={500} value={reason} onChange={(e) => setReason(e.target.value)} />
        {missing && <small role="alert" className="field-error">{missing}</small>}
      </div>
      <label>
        <input type="checkbox" checked={confirmed} onChange={(e) => setConfirmed(e.target.checked)} /> I understand this action and its effect.
      </label>
      <div className="actions">
        <button type="button" className="button" disabled={!confirmed || guard.busy} onClick={go}>{props.verb}</button>
      </div>
    </Form>
  );
}

function ApproveForm({ month, revisionNo, onChanged }: { month: string; revisionNo: number | null; onChanged: () => void }) {
  const guard = useGuardedAction();
  const [confirmed, setConfirmed] = useState(false);
  const [message, setMessage] = useState<string | null>(null);
  async function approve() {
    if (revisionNo == null) return;
    setMessage(null);
    if (await guard.run(`approve|${month}|${revisionNo}`, (key) => api.approvePayrollRun(month, revisionNo, key))) {
      setConfirmed(false);
      setMessage('The run was approved and its wage-register record was created.');
      onChanged();
    }
  }
  return (
    <Form title="Approve" failure={guard.failure} uncertain={guard.uncertain} message={message}
          consequence="Approving accepts exactly the revision you reviewed and creates the wage-register record. It is refused if the revision is no longer the one submitted.">
      <label>
        <input type="checkbox" checked={confirmed} onChange={(e) => setConfirmed(e.target.checked)} /> I have reviewed revision {revisionNo ?? '—'} and approve it.
      </label>
      <div className="actions">
        <button type="button" className="button" disabled={!confirmed || revisionNo == null || guard.busy} onClick={approve}>
          {guard.busy ? 'Approving…' : 'Approve'}
        </button>
      </div>
    </Form>
  );
}

function PaymentForm({ month, onChanged }: { month: string; onChanged: () => void }) {
  const guard = useGuardedAction();
  const [date, setDate] = useState('');
  const [reference, setReference] = useState('');
  const [confirmed, setConfirmed] = useState(false);
  const [missing, setMissing] = useState<string | null>(null);
  const [message, setMessage] = useState<string | null>(null);
  async function pay() {
    setMessage(null);
    if (!date) {
      setMissing('Enter the actual payment date.');
      return;
    }
    setMissing(null);
    if (await guard.run(`pay|${month}|${date}|${reference.trim()}`, (key) => api.recordPayrollPayment(month, date, reference, key))) {
      setConfirmed(false);
      setMessage('The payment was recorded and the run is now Paid.');
      onChanged();
    }
  }
  return (
    <Form title="Record payment" failure={guard.failure} uncertain={guard.uncertain} message={message}
          consequence="This records that the payment was made outside this system, on the date you enter. A Paid month cannot be changed or reopened, and the date cannot be before the approval date or in the future.">
      <div className="field">
        <label htmlFor="pay-date">Actual payment date</label>
        <input id="pay-date" type="date" value={date} onChange={(e) => setDate(e.target.value)} />
        {missing && <small role="alert" className="field-error">{missing}</small>}
      </div>
      <div className="field">
        <label htmlFor="pay-ref">Payment reference (optional)</label>
        <input id="pay-ref" maxLength={60} value={reference} onChange={(e) => setReference(e.target.value)} />
      </div>
      <label>
        <input type="checkbox" checked={confirmed} onChange={(e) => setConfirmed(e.target.checked)} /> I confirm the payment was made on this date.
      </label>
      <div className="actions">
        <button type="button" className="button" disabled={!confirmed || guard.busy} onClick={pay}>
          {guard.busy ? 'Recording…' : 'Record payment'}
        </button>
      </div>
    </Form>
  );
}

/**
 * The lifecycle actions for this run, shown by role and status only: the Officer submits a Draft; the Admin sends back or
 * approves a Submitted run, and reopens or records payment for an Approved one. Everyone else sees whose turn it is. The
 * server enforces every rule and its refusal messages are shown as given.
 */
export function TransitionPanel(props: { month: string; run: PayrollRunSummary; readiness: PayrollReadiness; role: Role; onChanged: () => void }) {
  const { month, run, readiness, role, onChanged } = props;
  const revisionNo = run.displayedRevisionNo;
  let body: ReactNode;
  switch (run.status) {
    case 'DRAFT':
      body = role === 'PAYROLL_OFFICER'
        ? <SubmitForm month={month} revisionNo={revisionNo} ready={readiness.ready} onChanged={onChanged} />
        : <p className="muted">The Payroll Officer submits this run when it is ready.</p>;
      break;
    case 'SUBMITTED':
      body = role === 'ADMIN'
        ? (
          <>
            <ApproveForm month={month} revisionNo={revisionNo} onChanged={onChanged} />
            <ReasonForm month={month} verb="Send back" title="Send back to the Payroll Officer" fieldId="sendback-reason" done="The run was sent back to Draft."
                        consequence="The run returns to Draft. The Payroll Officer must correct it, recalculate if needed, declare again and resubmit."
                        operation={(reason, key) => api.sendBackPayrollRun(month, reason, key)} onChanged={onChanged} />
          </>
        )
        : <p className="muted">Submitted. The Admin is reviewing revision {revisionNo ?? '—'}.</p>;
      break;
    case 'APPROVED':
      body = role === 'ADMIN'
        ? (
          <>
            <PaymentForm month={month} onChanged={onChanged} />
            <ReasonForm month={month} verb="Reopen" title="Reopen this approved run" fieldId="reopen-run-reason" done="The run was reopened to Draft."
                        consequence="Reopening withdraws the approval and the wage-register record, and returns the run to Draft. It then needs a new calculation, both declarations again and a new submission."
                        operation={(reason, key) => api.reopenPayrollRun(month, reason, key)} onChanged={onChanged} />
          </>
        )
        : <p className="muted">Approved. The Admin records the payment once it has been made.</p>;
      break;
    case 'PAID':
      body = <p className="muted">Paid{run.actualPaymentDate ? ` on ${run.actualPaymentDate}` : ''}. A Paid month cannot be changed or reopened.</p>;
      break;
    default:
      body = null;
  }
  if (!body) return null;
  return (
    <section aria-labelledby="actions-h">
      <h2 id="actions-h">Actions</h2>
      {body}
    </section>
  );
}
