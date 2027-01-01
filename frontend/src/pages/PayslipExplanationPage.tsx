import { useEffect, useRef, useState } from 'react';
import { Link, useParams } from 'react-router-dom';
import { ApiError, api } from '../api';
import { ErrorState, Loading, useLoad } from '../components';
import type { ExplanationEvidence, ExplanationStatement, PayslipExplanation } from '../types';
import { NOT_AVAILABLE, UUID } from './PayslipsPage';
import { rm as grouped } from './calculator/format';
import { keep, ringgit, tidy } from './review/AnswerView';

/**
 * How long to keep checking while a queued explanation is processed: a check every `intervalMs`, at most `maxAttempts` of them (30 x 2 s =
 * one minute), then the page stops and offers a manual check. The result is saved on the server, so leaving and returning shows it.
 * Exported so tests can shorten it.
 */
export const explanationPolling = { intervalMs: 2000, maxAttempts: 30 };

/** Amounts are shown exactly as saved (the server sends decimal strings); nothing is parsed, rounded or recomputed here. */
const rm = (saved: string) => grouped(saved);

/** One cited value in its own unit: money as RM (a signed difference keeps its sign in front), days and minutes as counted things. */
export function figure(e: ExplanationEvidence): string {
  const n = Number(e.amount);
  switch (e.unit) {
    case 'DAYS': return `${e.amount} ${n === 1 ? 'day' : 'days'}`;
    case 'MINUTES': return `${e.amount} ${n === 1 ? 'minute' : 'minutes'}`;
    case 'COUNT': return e.amount;
    default: return ringgit(e.amount);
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

/** What each kind of statement is about, as a heading. Unknown kinds (a newer server) get a neutral heading rather than a code name. */
const HEADINGS: Record<string, string> = {
  DAYS_SUMMARY: 'Working days and leave',
  BASIC_PAY_DERIVATION: 'How your basic pay was worked out',
  OVERTIME_SUMMARY: 'Overtime you were paid for',
  CONTRIBUTION_BASIS: 'What your contributions were based on',
  PCB_CONTEXT: 'Your monthly tax deduction (PCB)',
  MONTH_COMPARISON: 'Compared with the previous month',
  DEDUCTION_GLOSSARY: 'What each deduction is',
  NET_PAY_SUMMARY: 'Your net pay',
  GROSS_PAY_COMPOSITION: 'How your gross pay is made up',
  DEDUCTIONS_COMPOSITION: 'What was deducted',
};
export const statementHeading = (type: string) => HEADINGS[type] ?? 'About your pay';

const PAYSLIP_ID = /^\/payslips\?payslip=([0-9a-fA-F-]{36})$/;

/** The id of another of the caller's payslips that this evidence points at, if it is a followable payslip route and not this payslip. */
function earlierPayslip(e: ExplanationEvidence, runId: string): string | undefined {
  if (!payslipLink(e.link, runId)) return undefined;
  const other = PAYSLIP_ID.exec(e.link)?.[1];
  return other && other.toLowerCase() !== runId.toLowerCase() ? other : undefined;
}

/**
 * One point: a heading that says what it is about, the sentence, and the way on. The saved figures behind it sit in an expandable section,
 * so the card reads as a sentence first. There is one link to this payslip per card, not one per figure; a figure that belongs to another
 * month links to that month's own payslip, and the two months to their comparison. Only the caller's own payslip routes are followed
 * (see payslipLink); anything else is plain text.
 */
function StatementCard({ st, runId, evidenceLabel }: { st: ExplanationStatement; runId: string; evidenceLabel: string }) {
  const own = st.evidence.some((e) => payslipLink(e.link, runId) && !earlierPayslip(e, runId));
  const earlierId = st.evidence.map((e) => earlierPayslip(e, runId)).find((id) => id !== undefined);
  return (
    <li className="insight">
      <h3>{statementHeading(st.type)}</h3>
      <p>{tidy(st.text)}</p>
      {(own || earlierId) && (
        <p className="insight-links">
          {own && <Link to={`/payslips?payslip=${encodeURIComponent(runId)}`}>View in payslip</Link>}
          {earlierId && <Link to={`/payslips/${encodeURIComponent(runId)}/compare/${encodeURIComponent(earlierId)}`}>Compare the two months</Link>}
        </p>
      )}
      <details className="evidence-details">
        <summary>Saved figures behind this point ({st.evidence.length})</summary>
        <ul aria-label={evidenceLabel} className="evidence">
          {st.evidence.map((e) => {
            const other = earlierPayslip(e, runId);
            return (
              <li key={e.id}>
                <span>{e.label}: {figure(e)}</span>
                {other ? <Link to={e.link}>View earlier payslip</Link> : null}
              </li>
            );
          })}
        </ul>
      </details>
    </li>
  );
}

/**
 * Net pay's change from the previous Paid month, from the server's own comparison point (saved figures only; no cause is given).
 * Absent when the payslip has no comparison point.
 */
function monthChange(view: PayslipExplanation, runId: string) {
  const st = [...(view.insights ?? []), ...(view.statements ?? [])].find((s) => s.type === 'MONTH_COMPARISON');
  const change = st?.evidence.find((e) => e.id === 'cmp.netChange');
  const prev = st?.evidence.find((e) => e.id === 'prev.net');
  if (!st || !change || !prev) return undefined;
  const earlier = earlierPayslip(prev, runId);
  const month = prev.label.replace(/^Net pay in /, '');
  const sign = change.amount.startsWith('-') ? 'lower' : change.amount.startsWith('+') || Number(change.amount) > 0 ? 'higher' : 'the same';
  return { change, month, earlier, sign, zero: Number(change.amount) === 0 };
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
  const change = view ? monthChange(view, runId) : undefined;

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
          {view.changes && view.changes.length > 0 && (
            <section aria-labelledby="changed-h">
              <h2 id="changed-h">What changed</h2>
              <p className="answer-lead">{keep(tidy(view.changes[0]))}</p>
              {view.changes.length > 1 && <p className="answer-rest">{keep(tidy(view.changes.slice(1).join(' ')))}</p>}
              <p className="muted">Worked out from your two saved payslips, not by AI. They do not record why an amount changed.</p>
            </section>
          )}
          <div className="figure-hero">
            <div>
              <span className="label">Your pay for the month</span>
              <strong className="value">Net pay: {rm(view.netPay)}</strong>
            </div>
            {change && (
              <div>
                <span className="label">Change from {change.month}</span>
                <strong className="value sm">{figure(change.change)}</strong>
                <span className="note">{change.zero ? `The same as ${change.month}.` : `${change.sign === 'lower' ? 'Lower' : 'Higher'} than ${change.month}.`}{change.earlier && <>{' '}<Link to={`/payslips/${encodeURIComponent(runId)}/compare/${encodeURIComponent(change.earlier)}`}>Compare the two months</Link></>}</span>
              </div>
            )}
          </div>
          <dl className="details">
            <div><dt>Pay month</dt><dd>{view.wageMonth}</dd></div>
            <div><dt>Status</dt><dd>{view.status}</dd></div>
          </dl>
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
          {/* Open when there is no short answer above: then these points are the answer. */}
          <details className="more" open={!view.changes?.length}>
            <summary>Details behind your pay</summary>
            {view.statements && view.statements.length > 0 ? (
              // Server-rendered statements replace the paragraph (their text is that explanation), so it is never shown twice.
              <ul className="insight-list" aria-label="Explanation">
                {view.statements.map((st, i) => <StatementCard key={`${st.type}-${i}`} st={st} runId={runId} evidenceLabel="Saved figures cited" />)}
              </ul>
            ) : <p>{tidy(view.explanation)}</p>}
            {view.insights && view.insights.length > 0 && (
              <section aria-labelledby="insights-h">
                <h2 id="insights-h">What your saved payslip shows</h2>
                <ul className="insight-list" aria-label="Insights">
                  {view.insights.map((st, i) => <StatementCard key={`${st.type}-${i}`} st={st} runId={runId} evidenceLabel="Saved figures behind this point" />)}
                </ul>
              </section>
            )}
          </details>
          <details className="more">
            <summary>All earnings and deductions</summary>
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
          </details>
        </>
      )}
      <p><Link to={`/payslips?payslip=${encodeURIComponent(runId)}`} className="back-link">Back to this payslip</Link></p>
    </>
  );
}
