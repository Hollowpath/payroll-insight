import { Link, useParams } from 'react-router-dom';
import { ApiError, api } from '../api';
import { ErrorState, Loading, useLoad } from '../components';
import type { PayslipExplanation } from '../types';
import { NOT_AVAILABLE, UUID } from './PayslipsPage';

/** Amounts are shown exactly as saved (the server sends decimal strings); nothing is parsed, rounded or recomputed here. */
const rm = (saved: string) => `RM ${saved}`;

/** A server-resolved evidence link is followed only if it is exactly this payslip's existing authorized route; anything else is shown as text. */
const payslipLink = (link: string, runId: string) => link === `/payslips?payslip=${encodeURIComponent(runId)}`;

/**
 * The one guided question for one Paid payslip: "Explain my pay". Wording from the saved revision, read-only. By default no AI model is called; when the server includes accepted `statements`, they are shown with their evidence.
 * A missing, unpaid or not-the-caller's payslip shows the same neutral message and nothing else.
 */
export function PayslipExplanationPage() {
  const { runId = '' } = useParams();
  // A malformed id never reaches the API: it gets the same neutral message as an unavailable payslip. The loader below is keyed by the
  // validated id, so a different payslip always starts with fresh state and can never show the previous payslip's statements, amounts or links.
  const valid = UUID.test(runId);
  return (
    <section aria-labelledby="explain-h">
      <h1 id="explain-h">Explain my pay</h1>
      {valid ? (
        <ExplanationLoader key={runId.toLowerCase()} runId={runId} />
      ) : (
        <>
          <p role="alert" className="state state-error">{NOT_AVAILABLE}</p>
          <p><Link to="/payslips">Back to my payslips</Link></p>
        </>
      )}
    </section>
  );
}

function ExplanationLoader({ runId }: { runId: string }) {
  const { data, error, loading, reload } = useLoad<PayslipExplanation>(() => api.myPayslipExplanation(runId), [runId]);
  const unavailable = error instanceof ApiError && error.status === 404;
  return (
    <>
      {loading && <Loading />}
      {!loading && unavailable && <p role="alert" className="state state-error">{NOT_AVAILABLE}</p>}
      {!loading && error != null && !unavailable && <ErrorState error={error} onRetry={reload} />}
      {!loading && !error && data && (
        <>
          <p className="muted" role="note">{data.sample}</p>
          <dl className="details">
            <div><dt>Pay month</dt><dd>{data.wageMonth}</dd></div>
            <div><dt>Status</dt><dd>{data.status}</dd></div>
          </dl>
          {data.statements && data.statements.length > 0 ? (
            // Server-rendered statements replace the paragraph (their text is that explanation), so it is never shown twice.
            <ul className="statements" aria-label="Explanation">
              {data.statements.map((st, i) => (
                <li key={`${st.type}-${i}`}>
                  <p>{st.text}</p>
                  <ul aria-label="Saved figures cited">
                    {st.evidence.map((e) => (
                      <li key={e.id}>{e.label}: {rm(e.amount)}{' '}
                        {payslipLink(e.link, runId) ? <Link to={e.link}>View in payslip</Link> : null}</li>
                    ))}
                  </ul>
                </li>
              ))}
            </ul>
          ) : <p>{data.explanation}</p>}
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
      <p><Link to={`/payslips?payslip=${encodeURIComponent(runId)}`}>Back to this payslip</Link></p>
    </>
  );
}
