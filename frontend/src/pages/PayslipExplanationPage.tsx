import { useEffect, useRef, useState } from 'react';
import { Link, useParams } from 'react-router-dom';
import { ApiError, api } from '../api';
import { ErrorState, Loading, useLoad } from '../components';
import type { ExplanationEvidence, PayslipExplanation } from '../types';
import { NOT_AVAILABLE, UUID } from './PayslipsPage';

/**
 * How long to keep checking while a queued explanation is processed: a check every `intervalMs`, at most `maxAttempts` of them (30 x 2 s =
 * one minute), then the page stops and offers a manual check. The result is saved on the server, so leaving and returning shows it.
 * Exported so tests can shorten it.
 */
export const explanationPolling = { intervalMs: 2000, maxAttempts: 30 };

/** Amounts are shown exactly as saved (the server sends decimal strings); nothing is parsed, rounded or recomputed here. */
const rm = (saved: string) => `RM ${saved}`;

/** One cited value in its own unit: money as RM (a signed difference keeps its sign in front), days and minutes as counted things. */
export function figure(e: ExplanationEvidence): string {
  const n = Number(e.amount);
  switch (e.unit) {
    case 'DAYS': return `${e.amount} ${n === 1 ? 'day' : 'days'}`;
    case 'MINUTES': return `${e.amount} ${n === 1 ? 'minute' : 'minutes'}`;
    case 'COUNT': return e.amount;
    default: {
      const sign = e.amount.startsWith('-') || e.amount.startsWith('+') ? e.amount[0] : '';
      return `${sign}RM ${sign ? e.amount.slice(1) : e.amount}`;
    }
  }
}

/** A server-resolved evidence link is followed only if it is exactly this payslip's existing authorized route; anything else is shown as text. */
/** Only a link to one of the caller's own payslip routes is followed: this payslip, or (for a comparison) the earlier month's, which the server names the same way. */
const payslipLink = (link: string, runId: string) => link === `/payslips?payslip=${encodeURIComponent(runId)}` || /^\/payslips\?payslip=[0-9a-fA-F-]{36}$/.test(link);

/**
 * The one guided question for one Paid payslip: "Explain my pay". Wording from the saved revision, read-only. By default no AI model is called; when the server includes accepted `statements`, they are shown with their evidence.
 * A missing, unpaid or not-the-caller's payslip shows the same neutral message and nothing else.
 */
/** The server's plain-sample label becomes a plain description of the default breakdown; an AI-assisted or fallback label is shown exactly as the server states it. */
function breakdownLabel(serverLabel: string): string {
  return serverLabel.startsWith('Sample explanation') ? 'Based on your saved payslip' : serverLabel;
}

/**
 * One cited figure with where it came from: a link to this payslip, or, for the earlier month, to that month's own payslip and to the
 * comparison of the two months. Only the caller's own payslip routes are followed (see payslipLink); anything else is plain text.
 */
function EvidenceItem({ e, runId }: { e: ExplanationEvidence; runId: string }) {
  const followable = payslipLink(e.link, runId);
  const other = followable ? /^\/payslips\?payslip=([0-9a-fA-F-]{36})$/.exec(e.link)?.[1] : undefined;
  const earlier = other && other.toLowerCase() !== runId.toLowerCase() ? other : undefined;
  return (
    <li>
      <span>{e.label}: {figure(e)}</span>
      {followable ? <Link to={e.link}>View in payslip</Link> : null}
      {earlier ? <Link to={`/payslips/${encodeURIComponent(runId)}/compare/${encodeURIComponent(earlier)}`}>Compare the two months</Link> : null}
    </li>
  );
}

export function PayslipExplanationPage() {
  const { runId = '' } = useParams();
  // A malformed id never reaches the API: it gets the same neutral message as an unavailable payslip. The loader below is keyed by the
  // validated id, so a different payslip always starts with fresh state and can never show the previous payslip's statements, amounts or links.
  const valid = UUID.test(runId);
  return (
    <section aria-labelledby="explain-h" className="explain-page max-w-[52rem]">
      <h1 id="explain-h">Explain my pay</h1>
      {valid ? (
        <ExplanationLoader key={runId.toLowerCase()} runId={runId} />
      ) : (
        <>
          <p role="alert" className="state state-error">{NOT_AVAILABLE}</p>
          <p><Link to="/payslips" className="back-link">Back to my payslips</Link></p>
        </>
      )}
    </section>
  );
}

function ExplanationLoader({ runId }: { runId: string }) {
  const { data, error, loading, reload } = useLoad<PayslipExplanation>(() => api.myPayslipExplanation(runId), [runId]);
  // A newer view from the POST or a poll replaces the loaded one; the saved breakdown is always part of whichever view is current.
  const [live, setLive] = useState<PayslipExplanation | null>(null);
  const [asking, setAsking] = useState(false);
  const [problem, setProblem] = useState<string | null>(null);
  const [gaveUp, setGaveUp] = useState(false);
  const [tick, setTick] = useState(0);
  const attempts = useRef(0);
  const view = live ?? data;
  const queued = view?.jobState === 'QUEUED';
  const unavailable = error instanceof ApiError && error.status === 404;

  // Bounded polling: only while queued; stops on unmount, on a refusal, at the attempt limit, and as soon as the job is no longer queued.
  useEffect(() => {
    if (!queued || problem || gaveUp) return undefined;
    if (attempts.current >= explanationPolling.maxAttempts) {
      setGaveUp(true);
      return undefined;
    }
    let cancelled = false;
    const timer = setTimeout(async () => {
      attempts.current += 1;
      try {
        const next = await api.myPayslipExplanation(runId, true);
        if (!cancelled) {
          setLive(next);
          setTick((t) => t + 1);
        }
      } catch (err) {
        if (!cancelled) setProblem(err instanceof ApiError && err.status === 404 ? NOT_AVAILABLE : 'The explanation status could not be checked.');
      }
    }, explanationPolling.intervalMs);
    return () => {
      cancelled = true;
      clearTimeout(timer);
    };
  }, [queued, problem, gaveUp, tick, runId]);

  const ask = async () => {
    setAsking(true);
    setProblem(null);
    try {
      const next = await api.requestPayslipExplanation(runId);
      attempts.current = 0;
      setGaveUp(false);
      setLive(next);
    } catch (err) {
      setProblem(err instanceof ApiError && err.status === 404 ? NOT_AVAILABLE : 'The explanation could not be requested. Try again.');
    } finally {
      setAsking(false);
    }
  };
  const checkAgain = () => {
    attempts.current = 0;
    setGaveUp(false);
    setProblem(null);
    setTick((t) => t + 1);
  };

  return (
    <>
      {loading && <Loading />}
      {!loading && unavailable && <p role="alert" className="state state-error">{NOT_AVAILABLE}</p>}
      {!loading && error != null && !unavailable && <ErrorState error={error} onRetry={reload} />}
      {!loading && !error && view && (
        <>
          <p className="border-l-4 border-rule py-2 pl-3 text-ink2" role="note">{breakdownLabel(view.sample)}</p>
          {view.jobState === 'NOT_REQUESTED' && (
            <p className="flex flex-wrap items-center gap-x-3 gap-y-2">
              <button type="button" className="button primary" onClick={ask} disabled={asking}>{asking ? 'Requesting…' : 'Get an AI-assisted explanation'}</button>
              {' '}<span className="muted">The saved breakdown and the points below are already available without an AI model. This only asks an AI model to choose which of those existing points to show first; it writes nothing new and is sent no amounts.</span>
            </p>
          )}
          {queued && !gaveUp && !problem && (
            <p role="status" className="border-l-4 border-accent bg-wash p-3">Your explanation is being prepared. The saved breakdown below is already available; this page checks for the result.</p>
          )}
          {queued && gaveUp && !problem && (
            <p role="status" className="border-l-4 border-accent bg-wash p-3">This is taking longer than usual. It is saved on the server: come back to this page later, or{' '}
              <button type="button" className="button" onClick={checkAgain}>check again</button>.</p>
          )}
          {problem && <p role="alert" className="state state-error">{problem}</p>}
          <div className="figure-hero">
            <div>
              <span className="label">Your pay for the month</span>
              <strong className="value">Net pay: {rm(view.netPay)}</strong>
            </div>
          </div>
          <dl className="details">
            <div><dt>Pay month</dt><dd>{view.wageMonth}</dd></div>
            <div><dt>Status</dt><dd>{view.status}</dd></div>
          </dl>
          {view.statements && view.statements.length > 0 ? (
            // Server-rendered statements replace the paragraph (their text is that explanation), so it is never shown twice.
            <ul className="insight-list" aria-label="Explanation">
              {view.statements.map((st, i) => (
                <li key={`${st.type}-${i}`} className="insight">
                  <p>{st.text}</p>
                  <ul aria-label="Saved figures cited" className="evidence">
                    {st.evidence.map((e) => <EvidenceItem key={e.id} e={e} runId={runId} />)}
                  </ul>
                </li>
              ))}
            </ul>
          ) : <p>{view.explanation}</p>}
          {view.insights && view.insights.length > 0 && (
            <section aria-labelledby="insights-h">
              <h2 id="insights-h">What your saved payslip shows</h2>
              <ul className="insight-list" aria-label="Insights">
                {view.insights.map((st, i) => (
                  <li key={`${st.type}-${i}`} className="insight">
                    <p>{st.text}</p>
                    <ul aria-label="Saved figures behind this point" className="evidence">
                      {st.evidence.map((e) => <EvidenceItem key={e.id} e={e} runId={runId} />)}
                    </ul>
                  </li>
                ))}
              </ul>
            </section>
          )}
          <h2>Saved earnings</h2>
          <dl className="details">
            {view.earnings.map((l) => <div key={l.code}><dt>{l.label}</dt><dd>{rm(l.amount)}</dd></div>)}
            <div><dt>Gross pay</dt><dd>{rm(view.gross)}</dd></div>
          </dl>
          <h2>Saved deductions</h2>
          <dl className="details">
            {view.deductions.map((l) => <div key={l.code}><dt>{l.label}</dt><dd>{rm(l.amount)}</dd></div>)}
            <div><dt>Total deductions</dt><dd>{rm(view.totalDeductions)}</dd></div>
          </dl>
        </>
      )}
      <p><Link to={`/payslips?payslip=${encodeURIComponent(runId)}`} className="back-link">Back to this payslip</Link></p>
    </>
  );
}
