import { Link, useParams } from 'react-router-dom';
import { ApiError, api } from '../api';
import { ErrorState, Loading, useLoad } from '../components';
import type { PayslipExplanation } from '../types';
import { NOT_AVAILABLE, UUID } from './PayslipsPage';

/** Amounts are shown exactly as saved (the server sends decimal strings); nothing is parsed, rounded or recomputed here. */
const rm = (saved: string) => `RM ${saved}`;

/**
 * The one guided question for one Paid payslip: "Explain my pay". Fixed wording from the saved revision, read-only, no AI model.
 * A missing, unpaid or not-the-caller's payslip shows the same neutral message and nothing else.
 */
export function PayslipExplanationPage() {
  const { runId = '' } = useParams();
  // A malformed id never reaches the API: it gets the same neutral message as an unavailable payslip.
  const valid = UUID.test(runId);
  const { data, error, loading, reload } = useLoad<PayslipExplanation | null>(
    () => (valid ? api.myPayslipExplanation(runId) : Promise.resolve(null)), [runId]);
  const unavailable = !valid || (error instanceof ApiError && error.status === 404);
  return (
    <section aria-labelledby="explain-h">
      <h1 id="explain-h">Explain my pay</h1>
      {valid && loading && <Loading />}
      {(!valid || (!loading && unavailable)) && <p role="alert" className="state state-error">{NOT_AVAILABLE}</p>}
      {valid && !loading && error != null && !unavailable && <ErrorState error={error} onRetry={reload} />}
      {valid && !loading && !error && data && (
        <>
          <p className="muted" role="note">{data.sample}</p>
          <dl className="details">
            <div><dt>Pay month</dt><dd>{data.wageMonth}</dd></div>
            <div><dt>Status</dt><dd>{data.status}</dd></div>
          </dl>
          <p>{data.explanation}</p>
          <h2>Saved earnings</h2>
          <dl className="details">
            {data.earnings.map((l) => <div key={l.code}><dt>{l.label}</dt><dd>{rm(l.amount)}</dd></div>)}
            <div><dt>Gross pay</dt><dd>{rm(data.gross)}</dd></div>
          </dl>
          <h2>Saved deductions</h2>
          <dl className="details">
            {data.deductions.map((l) => <div key={l.code}><dt>{l.label}</dt><dd>{rm(l.amount)}</dd></div>)}
            <div><dt>Total deductions</dt><dd>{rm(data.totalDeductions)}</dd></div>
          </dl>
          <p><strong>Net pay: {rm(data.netPay)}</strong></p>
        </>
      )}
      <p>{valid ? <Link to={`/payslips?payslip=${encodeURIComponent(runId)}`}>Back to this payslip</Link> : <Link to="/payslips">Back to my payslips</Link>}</p>
    </section>
  );
}
