import { useEffect, useRef, useState, type FormEvent, type KeyboardEvent } from 'react';
import { api } from '../../api';
import { Empty, ErrorState, Loading } from '../../components';
import { monthName } from '../../months';
import type { ReviewAnswer, ReviewLanguage, ReviewMemory, ReviewOptions, ReviewRequest } from '../../types';
import { statusText } from '../PayrollPage';
import { AnswerView } from './AnswerView';

const MAX_QUESTION = 500;
const MAX_TURNS = 8;

interface Turn { id: number; question: string; answer: ReviewAnswer }

/**
 * One investigation of one month. Everything here (transcript, context, draft) lives in this component's memory only: nothing is
 * written to browser storage or the URL. The page keys it by month, user and role; changing the revision or comparison resets it.
 */
export function Investigation({ month, options }: { month: string; options: ReviewOptions }) {
  const [language, setLanguage] = useState<ReviewLanguage>('en');
  const [revisionChoice, setRevisionChoice] = useState<number | null>(null);
  const [compareRevision, setCompareRevision] = useState<number | null>(null);      // null: the server's default (previous Paid month)
  const [question, setQuestion] = useState('');
  const [turns, setTurns] = useState<Turn[]>([]);
  const [pending, setPending] = useState<ReviewRequest | null>(null);
  const [failed, setFailed] = useState<{ error: unknown; body: ReviewRequest } | null>(null);
  const [notice, setNotice] = useState('');
  const sequence = useRef(0);
  const turnId = useRef(0);
  const controller = useRef<AbortController | null>(null);
  const headingRef = useRef<HTMLHeadingElement>(null);
  const input = useRef<HTMLTextAreaElement>(null);

  const latest = turns[turns.length - 1];
  // Some answers carry no context ("unavailable", or a target that had to be asked about): the last pair still stands.
  const context = [...turns].reverse().find((t) => t.answer.context)?.answer.context ?? null;
  // Once an answer has named a pair the controls show that pair, however it was chosen; before that, the person's own choice.
  const revision = context?.selectedRevisionNo ?? revisionChoice ?? options.displayedRevisionNo;
  // A revision saved after the page loaded can still be the one under discussion.
  const revisionNos = revision === null || options.revisionNos.includes(revision) ? options.revisionNos : [...options.revisionNos, revision];
  const earlier = revisionNos.filter((n) => revision !== null && n < revision);
  const previous = options.previousPaid;
  const namedMonth = context?.comparisonKind === 'MONTH' && context.baseMonth ? context : null;
  const activeBase = context ? (context.comparisonKind === 'REVISION' ? context.baseRevisionNo : null) : compareRevision;
  const compareValue = namedMonth ? 'month' : activeBase ?? 'default';

  /** Drops the request in flight; a response that still arrives is ignored because its sequence number is old. */
  function abort() {
    sequence.current += 1;
    controller.current?.abort();
    controller.current = null;
  }

  useEffect(() => () => {
    sequence.current += 1;
    controller.current?.abort();
  }, []);

  useEffect(() => {
    if (latest) headingRef.current?.focus();
  }, [latest]);

  function reset() {
    abort();
    setTurns([]);
    setPending(null);
    setFailed(null);
    setNotice('');
  }

  function send(body: ReviewRequest) {
    abort();
    const mine = sequence.current;
    const current = new AbortController();
    controller.current = current;
    setPending(body);
    setFailed(null);
    setNotice('');
    api.askReview(month, body, current.signal).then(
      (answer) => {
        if (mine !== sequence.current) return;
        turnId.current += 1;
        const turn = { id: turnId.current, question: body.question, answer };
        setTurns((all) => [...all, turn].slice(-MAX_TURNS));
        setPending(null);
      },
      (error: unknown) => {
        if (mine !== sequence.current) return;
        setPending(null);
        setFailed({ error, body });
      },
    );
  }

  /** `carried` is a clarification choice's own context; other questions carry the latest answer's context. */
  function ask(text: string, carried: ReviewMemory | null = context) {
    const asked = text.trim();
    if (!asked) return;
    // A context already names the pair, so no dropdown choice is sent with it: an older choice must not override a pair
    // the person has since typed. Without one, their explicit choice goes; the default is left to the server.
    const compare = carried || compareRevision === null ? null : { kind: 'REVISION' as const, revisionNo: compareRevision };
    send({ question: asked, language, revisionNo: carried?.selectedRevisionNo ?? revision, compare, context: carried });
  }

  function submit(e?: FormEvent) {
    e?.preventDefault();
    if (!question.trim()) return;
    ask(question);
    setQuestion('');
  }

  function onKeyDown(e: KeyboardEvent<HTMLTextAreaElement>) {
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      submit();
    }
  }

  function cancel() {
    const asked = pending?.question ?? '';
    abort();
    setPending(null);
    setNotice('Request cancelled.');
    setQuestion((q) => q || asked);
    input.current?.focus();
  }

  if (options.revisionNos.length === 0) {
    return <Empty>No saved revision exists for this run yet, so there is nothing to investigate. Prepare the run first.</Empty>;
  }

  return (
    <>
      <section className="card" aria-labelledby="review-scope-h">
        <h2 id="review-scope-h">What is being investigated</h2>
        <p>
          <strong>{monthName(month, true)}</strong> · Run status: <span className="badge">{statusText(options.runStatus)}</span>
        </p>
        <div className="review-scope">
          <div className="field">
            <label htmlFor="review-revision">Revision</label>
            <select id="review-revision" value={revision ?? ''} onChange={(e) => {
              reset();
              setRevisionChoice(Number(e.target.value));
              setCompareRevision(null);
            }}>
              {revision === null && <option value="">Server default</option>}
              {revisionNos.map((n) => <option key={n} value={n}>Revision {n}{n === options.displayedRevisionNo ? ' (shown on the run page)' : ''}</option>)}
            </select>
          </div>
          <div className="field">
            <label htmlFor="review-compare">Compare with</label>
            <select id="review-compare" value={compareValue} disabled={!previous && earlier.length === 0 && !namedMonth} onChange={(e) => {
              setRevisionChoice(revision);
              reset();
              setCompareRevision(e.target.value === 'default' ? null : Number(e.target.value));
            }}>
              <option value="default">
                {previous ? `Previous Paid month: ${monthName(previous.wageMonth, true)}, revision ${previous.revisionNo}` : 'No previous Paid month'}
              </option>
              {earlier.map((n) => <option key={n} value={n}>Revision {n} of this month</option>)}
              {namedMonth && <option value="month">{monthName(namedMonth.baseMonth!, true)}, revision {namedMonth.baseRevisionNo}</option>}
            </select>
          </div>
          <div className="field">
            <span id="review-language-l" className="review-label">Answer language</span>
            <div className="segmented" role="group" aria-labelledby="review-language-l">
              <button type="button" aria-pressed={language === 'en'} onClick={() => setLanguage('en')}>English</button>
              <button type="button" aria-pressed={language === 'ms'} onClick={() => setLanguage('ms')}>Bahasa Melayu</button>
            </div>
          </div>
        </div>
        {!previous && (
          <p className="state state-empty">
            {earlier.length > 0
              ? 'No comparison with a previous month is available: there is no earlier Paid month. You can choose an earlier revision of this month.'
              : 'No comparison is available: there is no earlier Paid month and no earlier revision of this month.'}
          </p>
        )}
      </section>

      <section className="card" aria-labelledby="review-ask-h">
        <h2 id="review-ask-h">Ask about this run</h2>
        <ul className="review-suggestions" aria-label="Suggested questions" lang={language}>
          {options.suggestions[language].map((s) => (
            <li key={s}><button type="button" className="button" onClick={() => ask(s)}>{s}</button></li>
          ))}
        </ul>
        <form onSubmit={submit}>
          <div className="field">
            <label htmlFor="review-question">Your question</label>
            <textarea id="review-question" ref={input} rows={3} maxLength={MAX_QUESTION} value={question} aria-describedby="review-question-hint"
              onChange={(e) => setQuestion(e.target.value)} onKeyDown={onKeyDown} />
            <small id="review-question-hint">Enter sends, Shift+Enter starts a new line. {question.length}/{MAX_QUESTION} characters.</small>
          </div>
          <div className="actions">
            <button type="submit" className="button primary" disabled={!question.trim()}>Ask</button>
            {(turns.length > 0 || pending || failed) && (
              <button type="button" className="button" onClick={() => {
                reset();
                setQuestion('');
                input.current?.focus();
              }}>Start new investigation</button>
            )}
          </div>
        </form>
      </section>

      <p role="status" className="visually-hidden">{notice}</p>
      {pending && (
        <div className="review-pending">
          <Loading label={`Investigating: ${pending.question}`} />
          <button type="button" className="button" onClick={cancel}>Cancel</button>
        </div>
      )}
      {failed && <ErrorState error={failed.error} onRetry={() => send(failed.body)} />}

      {latest && (
        <div key={latest.id}>
          <p className="muted review-asked">You asked: {latest.question}</p>
          <AnswerView answer={latest.answer} headingRef={headingRef} onFollowUp={(q) => ask(q)} onChoice={(q, c) => ask(q, c)} />
        </div>
      )}
      {turns.length > 1 && (
        <section aria-labelledby="review-earlier-h">
          <h2 id="review-earlier-h">Earlier in this investigation</h2>
          {turns.slice(0, -1).reverse().map((t) => (
            <details key={t.id} className="evidence-details">
              <summary>{t.question}</summary>
              <AnswerView answer={t.answer} />
            </details>
          ))}
        </section>
      )}
    </>
  );
}
