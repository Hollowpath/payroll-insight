import { useEffect, useRef, useState, type FormEvent, type KeyboardEvent } from 'react';
import { api } from '../../api';
import { Empty, ErrorState, Loading } from '../../components';
import type { ReviewAnswer, ReviewLanguage, ReviewMemory, ReviewOptions, ReviewRequest } from '../../types';
import { AnswerView } from './AnswerView';
import { PAGE, reviewMonth, reviewStatus } from './labels';

const MAX_QUESTION = 500;
const MAX_TURNS = 8;

/** What the person typed or selected, which for a button can differ from the question sent to the server. */
interface Asked { text: string; lang: ReviewLanguage }
interface Turn { id: number; asked: Asked; answer: ReviewAnswer }
interface Request { body: ReviewRequest; asked: Asked }

/**
 * One investigation of one month. Everything here (transcript, context, draft) lives in this component's memory only: nothing is
 * written to browser storage or the URL. The page keys it by month, user and role; changing the revision or comparison resets it.
 */
export function Investigation({ month, options, language, onLanguage }: {
  month: string; options: ReviewOptions; language: ReviewLanguage; onLanguage: (language: ReviewLanguage) => void;
}) {
  const w = PAGE[language];
  const [revisionChoice, setRevisionChoice] = useState<number | null>(null);
  const [compareRevision, setCompareRevision] = useState<number | null>(null);      // null: the server's default (previous Paid month)
  const [question, setQuestion] = useState('');
  const [turns, setTurns] = useState<Turn[]>([]);
  const [pending, setPending] = useState<Request | null>(null);
  const [failed, setFailed] = useState<(Request & { error: unknown }) | null>(null);
  const [cancelled, setCancelled] = useState(false);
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
  const compareOptions = [
    { value: 'default', label: previous ? w.previousPaid(reviewMonth(previous.wageMonth, language), previous.revisionNo) : w.noPreviousPaid },
    ...earlier.map((n) => ({ value: n, label: w.earlierRevision(n) })),
    ...(namedMonth ? [{ value: 'month', label: w.namedRevision(reviewMonth(namedMonth.baseMonth!, language), namedMonth.baseRevisionNo) }] : []),
  ];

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
    setCancelled(false);
  }

  function send(request: Request) {
    const { body, asked } = request;
    abort();
    const mine = sequence.current;
    const current = new AbortController();
    controller.current = current;
    setPending(request);
    setFailed(null);
    setCancelled(false);
    api.askReview(month, body, current.signal).then(
      (answer) => {
        if (mine !== sequence.current) return;
        turnId.current += 1;
        const turn = { id: turnId.current, asked, answer };
        setTurns((all) => [...all, turn].slice(-MAX_TURNS));
        setPending(null);
      },
      (error: unknown) => {
        if (mine !== sequence.current) return;
        setPending(null);
        setFailed({ error, ...request });
      },
    );
  }

  /** `carried` is a clarification choice's own context; other questions carry the latest answer's context. */
  function ask(text: string, carried: ReviewMemory | null = context, shown?: Asked) {
    const asked = text.trim();
    if (!asked) return;
    // A context already names the pair, so no dropdown choice is sent with it: an older choice must not override a pair
    // the person has since typed. Without one, their explicit choice goes; the default is left to the server.
    const compare = carried || compareRevision === null ? null : { kind: 'REVISION' as const, revisionNo: compareRevision };
    send({
      body: { question: asked, language, revisionNo: carried?.selectedRevisionNo ?? revision, compare, context: carried },
      asked: shown ?? { text: asked, lang: language },
    });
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
    // Only words the person saw go back into the box: a button's underlying question would lose the choice made.
    const draft = pending && pending.asked.text === pending.body.question ? pending.body.question : '';
    abort();
    setPending(null);
    setCancelled(true);
    setQuestion((q) => q || draft);
    input.current?.focus();
  }

  if (options.revisionNos.length === 0) {
    return <Empty>No saved revision exists for this run yet, so there is nothing to investigate. Prepare the run first.</Empty>;
  }

  return (
    <>
      <section className="card" aria-labelledby="review-scope-h">
        <h2 id="review-scope-h">{w.scopeHeading}</h2>
        <p>
          <strong>{reviewMonth(month, language)}</strong> · {w.runStatus}: <span className="badge">{reviewStatus(options.runStatus, language)}</span>
        </p>
        <div className="review-scope">
          <div className="field">
            <label htmlFor="review-revision">{w.revision}</label>
            <select id="review-revision" value={revision ?? ''} onChange={(e) => {
              reset();
              setRevisionChoice(Number(e.target.value));
              setCompareRevision(null);
            }}>
              {revision === null && <option value="">{w.serverDefault}</option>}
              {revisionNos.map((n) => <option key={n} value={n}>{w.revisionOption(n, n === options.displayedRevisionNo)}</option>)}
            </select>
          </div>
          <div className="field">
            <label htmlFor="review-compare">{w.compareWith}</label>
            <select id="review-compare" aria-describedby="review-compare-full" value={compareValue} disabled={!previous && earlier.length === 0 && !namedMonth} onChange={(e) => {
              setRevisionChoice(revision);
              reset();
              setCompareRevision(e.target.value === 'default' ? null : Number(e.target.value));
            }}>
              {compareOptions.map((o) => <option key={o.value} value={o.value}>{o.label}</option>)}
            </select>
            {/* A closed select cuts a long label off on a narrow screen; this one wraps. */}
            <small id="review-compare-full">{compareOptions.find((o) => String(o.value) === String(compareValue))?.label}</small>
          </div>
          <div className="field">
            <span id="review-language-l" className="review-label">{w.answerLanguage}</span>
            <div className="segmented" role="group" aria-labelledby="review-language-l">
              <button type="button" lang="en" aria-pressed={language === 'en'} onClick={() => onLanguage('en')}>English</button>
              <button type="button" lang="ms" aria-pressed={language === 'ms'} onClick={() => onLanguage('ms')}>Bahasa Melayu</button>
            </div>
          </div>
        </div>
        {!previous && (
          <p className="state state-empty">
            {earlier.length > 0 ? w.noPreviousMonth : w.noComparison}
          </p>
        )}
      </section>

      <section className="card" aria-labelledby="review-ask-h">
        <h2 id="review-ask-h">{w.askHeading}</h2>
        <ul className="review-suggestions" aria-label={w.suggestions}>
          {options.suggestions[language].map((s) => (
            <li key={s}><button type="button" className="button" onClick={() => ask(s)}>{s}</button></li>
          ))}
        </ul>
        <form onSubmit={submit}>
          <div className="field">
            <label htmlFor="review-question">{w.question}</label>
            <textarea id="review-question" ref={input} rows={3} maxLength={MAX_QUESTION} value={question} aria-describedby="review-question-hint"
              onChange={(e) => setQuestion(e.target.value)} onKeyDown={onKeyDown} />
            <small id="review-question-hint">{w.hint(question.length, MAX_QUESTION)}</small>
          </div>
          <div className="actions">
            <button type="submit" className="button primary" disabled={!question.trim()}>{w.ask}</button>
            {(turns.length > 0 || pending || failed) && (
              <button type="button" className="button" onClick={() => {
                reset();
                setQuestion('');
                input.current?.focus();
              }}>{w.startNew}</button>
            )}
          </div>
        </form>
      </section>

      <p role="status" className="visually-hidden">{cancelled ? w.cancelled : ''}</p>
      {pending && (
        <div className="review-pending">
          <Loading label={`${w.investigating}: ${pending.asked.text}`} />
          <button type="button" className="button" onClick={cancel}>{w.cancel}</button>
        </div>
      )}
      {failed && <ErrorState error={failed.error} words={w.error} onRetry={() => send(failed)} />}

      {latest && (
        <div key={latest.id}>
          <p className="muted review-asked">{w.asked}: <span lang={latest.asked.lang}>{latest.asked.text}</span></p>
          <AnswerView answer={latest.answer} headingRef={headingRef} onAskOwn={() => input.current?.focus()} onFollowUp={(q, label) => ask(q, context, { text: label, lang: latest.answer.language })}
            onChoice={(q, c, label) => ask(q, c, { text: label, lang: latest.answer.language })} />
        </div>
      )}
      {turns.length > 1 && (
        <section aria-labelledby="review-earlier-h">
          <h2 id="review-earlier-h">{w.earlier}</h2>
          {turns.slice(0, -1).reverse().map((t) => (
            <details key={t.id} className="evidence-details">
              <summary><span lang={t.asked.lang}>{t.asked.text}</span></summary>
              <AnswerView answer={t.answer} />
            </details>
          ))}
        </section>
      )}
    </>
  );
}
