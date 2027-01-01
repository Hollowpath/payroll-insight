import { useId, type ReactNode, type Ref } from 'react';
import { Link } from 'react-router-dom';
import { TableRegion } from '../../components';
import { plainText } from '../../plainText';
import type { ReviewAnswer, ReviewFinding, ReviewMemory, ReviewSide } from '../../types';
import { reviewStatus, WORDS, type AnswerWords } from './labels';

const BASIS_TONE: Record<ReviewFinding['basis'], string> = {
  PERSISTED: 'badge-supported',
  DERIVED: '',
  INFERRED: 'badge-incomplete',
  UNAVAILABLE: 'badge-unsupported',
};

const STATE_WORDS: Record<string, { en: string; ms: string }> = {
  COMPARED: { en: 'Compared', ms: 'Dibandingkan' },
  INCLUDED: { en: 'Included', ms: 'Dimasukkan' },
  BLOCKED: { en: 'Blocked', ms: 'Disekat' },
  BLOCKED_IN_SELECTED: { en: 'Blocked in selected', ms: 'Disekat pada pihak dipilih' },
  BLOCKED_IN_BASE: { en: 'Blocked in comparison', ms: 'Disekat pada pihak perbandingan' },
  BLOCKED_BOTH: { en: 'Blocked in both', ms: 'Disekat pada kedua-duanya' },
};

/** The server's own decimal string with the currency placed after its sign. Nothing is parsed or recomputed in the browser. */
/** Display only: large amounts in server sentences get thousands separators. The digits are untouched. */
export const tidy = (text: string) => text.replace(/RM ?(\d+)(?=\.\d\d)/g, (_, whole: string) => `RM ${whole.replace(/\B(?=(\d{3})+$)/g, ',')}`);

/** Keeps each amount on one line with its "RM", without changing the text. */
export const keep = (text: string) => text.split(/((?:[+-])?RM \d[\d,]*\.\d\d)/).map((part, i) =>
  (i % 2 ? <span key={i} className="nowrap">{part}</span> : part));

/** The first sentence is the answer; the rest is read at ordinary weight. The text itself is unchanged. */
function Headline({ text }: { text: string }) {
  const end = text.length > 150 ? text.indexOf('. ') + 1 : 0;   // a short headline stays one piece
  return end ? <>{keep(text.slice(0, end))}<span className="review-headline-rest">{keep(text.slice(end))}</span></> : <>{keep(text)}</>;
}

export const ringgit = (value: string) => {
  const sign = /^[+-]/.test(value) ? value[0] : '';
  // Grouping is done on the digits of the server's string, so no figure is ever converted to a number.
  return `${sign}RM ${value.slice(sign.length).replace(/^\d+/, (whole) => whole.replace(/\B(?=(\d{3})+$)/g, ','))}`;
};

/** Only application payroll routes are followed; anything else is shown as plain text. */
function AppLink({ href, children }: { href: string; children: ReactNode }) {
  return href.startsWith('/payroll/') ? <Link to={href}>{children}</Link> : <span>{children}</span>;
}

const side = (s: ReviewSide, w: AnswerWords, language: ReviewAnswer['language']) =>
  `${s.wageMonth}, ${w.revision} ${s.revisionNo} (${reviewStatus(s.status, language)})`;

interface Props {
  answer: ReviewAnswer;
  /** Only the latest answer offers clarification and follow-up buttons; an earlier one is a record. */
  onChoice?: (question: string, context: ReviewMemory | null, label: string) => void;
  onFollowUp?: (question: string, label: string) => void;
  onAskOwn?: () => void;
  headingRef?: Ref<HTMLHeadingElement>;
}

export function AnswerView({ answer, onChoice, onFollowUp, onAskOwn, headingRef }: Props) {
  const w = WORDS[answer.language] ?? WORDS.en;
  const id = useId();
  const { comparison, focus, reconciliation, contributors, findings, unavailable, clarification, followUps } = answer;
  // The "cannot be proven" text is also in `unavailable`, shown once under "still needs investigation".
  const shownFindings = unavailable.length > 0 ? findings.filter((f) => f.id !== 'limits') : findings;
  const amount = (v: string | null) => (v === null ? w.notAvailable : <span className="nowrap">{ringgit(v)}</span>);
  return (
    <article className="card review-answer" lang={answer.language} aria-labelledby={`${id}-headline`}>
      <p className="review-badges">
        <span className={`badge ${answer.status === 'ANSWERED' ? '' : 'badge-incomplete'}`}>{w.status[answer.status]}</span>
      </p>
      <h2 id={`${id}-headline`} ref={headingRef} tabIndex={-1} className="review-headline"><Headline text={tidy(plainText(answer.headline))} /></h2>
      {/* How the answer was produced: ordinary text under the answer, in full, so it is read without competing with it. */}
      <p className="review-mode">{answer.modeLabel}</p>
      {onFollowUp && followUps.length > 0 && (
        <section aria-labelledby={`${id}-next`}>
          <h3 id={`${id}-next`}>{w.followUps}</h3>
          <div className="actions">
            {followUps.map((f) => <button key={f.label} type="button" className="button" onClick={() => onFollowUp(f.question, f.label)}>{f.label}</button>)}
            {onAskOwn && <button type="button" className="link-button" onClick={onAskOwn}>{w.askOwn}</button>}
          </div>
        </section>
      )}
      {focus && <p><strong>{w.about}:</strong> {focus.employeeNo} {focus.fullName}</p>}
      {comparison && (
        <div className="review-comparison">
          <p><strong>{w.comparedWith}:</strong> {comparison.label}</p>
          <p className="muted">{w.selected} {side(comparison.selected, w, answer.language)}; {w.base} {side(comparison.base, w, answer.language)}</p>
          {comparison.notes.map((n) => <p key={n} className="warning">{plainText(n)}</p>)}
        </div>
      )}

      {clarification && (
        <section aria-labelledby={clarification.question === answer.headline ? `${id}-headline` : `${id}-clarify`}>
          {/* The server usually uses the question as the headline; it is not repeated. */}
          {clarification.question !== answer.headline && <h3 id={`${id}-clarify`}>{clarification.question}</h3>}
          {onChoice && (
            <div className="actions">
              {clarification.choices.map((c) => (
                <button key={c.label} type="button" className="button" onClick={() => onChoice(c.question, c.context, c.label)}>{c.label}</button>
              ))}
            </div>
          )}
        </section>
      )}

      {unavailable.length > 0 && (
        <section aria-labelledby={`${id}-open`}>
          <h3 id={`${id}-open`}>{w.stillNeeded}</h3>
          <ul>{unavailable.map((u) => <li key={u}>{plainText(u)}</li>)}</ul>
        </section>
      )}

      {(contributors.length > 0 || shownFindings.length > 0 || reconciliation) && (
      <details className="more">
      <summary>{w.details}</summary>
      {contributors.length > 0 && (
        <section aria-labelledby={`${id}-who`}>
          <h3 id={`${id}-who`}>{w.contributors}</h3>
          <TableRegion words={w.table}>
            <table className="table table--stacked" aria-labelledby={`${id}-who`}>
              <thead>
                <tr>
                  <th scope="col">{w.employee}</th><th scope="col">{w.presenceHead}</th><th scope="col">{w.state}</th>
                  <th scope="col" className="num">{w.gross}</th><th scope="col" className="num">{w.deductions}</th><th scope="col" className="num">{w.net}</th>
                </tr>
              </thead>
              <tbody>
                {contributors.map((c) => (
                  <tr key={c.employeeId}>
                    <th scope="row"><AppLink href={c.href}>{c.employeeNo} {c.fullName}</AppLink></th>
                    <td data-label={w.presenceHead}>{w.presence[c.presence]}</td>
                    <td data-label={w.state}>{STATE_WORDS[c.state]?.[answer.language] ?? plainText(c.state)}</td>
                    <td className="num" data-label={w.gross}>{amount(c.grossChange)}</td>
                    <td className="num" data-label={w.deductions}>{amount(c.deductionChange)}</td>
                    <td className="num figure-net" data-label={w.net}>{amount(c.netChange)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </TableRegion>
        </section>
      )}

      {shownFindings.length > 0 && (
        <section aria-labelledby={`${id}-findings`}>
          <h3 id={`${id}-findings`}>{w.findings}</h3>
          <ul className="insight-list">
            {shownFindings.map((f) => (
              <li key={f.id} className="insight">
                <h4 className="review-finding-title">{plainText(f.title)}</h4>
                <p><span className={`badge ${BASIS_TONE[f.basis]}`}>{w.basis[f.basis]}</span></p>
                <p>{plainText(f.detail)}</p>
                {f.evidence.length > 0 && (
                  <ul className="insight-links review-evidence" aria-label={`${w.evidence}: ${f.title}`}>
                    {f.evidence.map((e) => <li key={`${e.href}|${e.label}`}><AppLink href={e.href}>{e.label}</AppLink></li>)}
                  </ul>
                )}
              </li>
            ))}
          </ul>
        </section>
      )}

      {reconciliation && (
        <section aria-labelledby={`${id}-recon`}>
          <h3 id={`${id}-recon`}>{w.reconciliation}</h3>
          <p>
            <span className={`badge ${reconciliation.reconciles ? 'badge-supported' : 'badge-unsupported'}`}>
              {reconciliation.reconciles ? w.reconciles : w.notReconciles}
            </span>{' '}
            {w.residual}: {amount(reconciliation.residual)}
          </p>
          <details className="evidence-details">
            <summary>{w.showNumbers}</summary>
            <TableRegion words={w.table}>
              <table className="table table--stacked">
                <caption>{reconciliation.title}</caption>
                <thead>
                  <tr>
                    <th scope="col">{w.figure}</th><th scope="col" className="num">{w.base}</th>
                    <th scope="col" className="num">{w.selected}</th><th scope="col" className="num">{w.change}</th>
                  </tr>
                </thead>
                <tbody>
                  {reconciliation.rows.map((r) => (
                    <tr key={r.key}>
                      <th scope="row">{r.label}</th>
                      <td className="num" data-label={w.base}>{amount(r.base)}</td>
                      <td className="num" data-label={w.selected}>{amount(r.selected)}</td>
                      <td className="num" data-label={w.change}>{amount(r.change)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </TableRegion>
          </details>
        </section>
      )}

      </details>
      )}
    </article>
  );
}
