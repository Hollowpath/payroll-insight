import { useEffect, useMemo, useState, type FormEvent } from 'react';
import { ApiError, api } from '../../api';
import { ErrorState, Loading } from '../../components';
import type { CalculatorComparison, CalculatorDefaults, CalculatorSource } from '../../types';
import { fieldPaths, missingInputs, toDraft, toScenario, type Draft } from './draft';
import { changeText, rm } from './format';
import { AdvancedInputs, MainInputs, inputId } from './Inputs';
import { Breakdown, TakeHome } from './Results';

/** How long typing must pause before the figures are asked for again. */
const PAUSE_MS = 300;

const sourceBadge: Record<CalculatorSource, string> = {
  PERSONAL: 'badge badge-supported',
  COMPANY: 'badge',
  SYNTHETIC: 'badge badge-incomplete',
  UNAVAILABLE: 'badge badge-unsupported',
};

interface Answer {
  /** The request this answers: results and errors are only ever shown for the inputs that produced them. */
  key: string;
  comparison?: CalculatorComparison;
  error?: unknown;
}

/**
 * Compares the scenario with the baseline whenever the inputs change. A newer request aborts the older one, and an answer is
 * applied only if its effect is still current, so a slow response can never replace a newer one.
 */
function useComparison(defaults: CalculatorDefaults, draft: Draft, ready: boolean) {
  const [answer, setAnswer] = useState<Answer | null>(null);
  const [last, setLast] = useState<CalculatorComparison | null>(null);
  const [run, setRun] = useState({ n: 0, immediate: true });
  const body = JSON.stringify(toScenario(draft));
  const key = `${run.n}:${body}`;

  useEffect(() => {
    if (!ready) return undefined;
    const controller = new AbortController();
    const send = () => {
      api.calculatorCompare(defaults.scenario, JSON.parse(body), controller.signal).then(
        (comparison) => {
          if (controller.signal.aborted) return;
          setAnswer({ key, comparison });
          setLast(comparison);
        },
        (error: unknown) => {
          if (controller.signal.aborted) return;
          setAnswer({ key, error });
          setLast(null);
        },
      );
    };
    const timer = setTimeout(send, run.immediate ? 0 : PAUSE_MS);
    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [defaults, body, key, ready, run.immediate]);

  const current = ready && answer?.key === key ? answer : null;
  return {
    comparison: ready ? (current ? (current.comparison ?? null) : last) : null,
    error: current?.error ?? null,
    pending: ready && !current,
    /** Ask again now: for Enter, the Update button and retry. */
    now: () => setRun((r) => ({ n: r.n + 1, immediate: true })),
    paused: () => setRun((r) => (r.immediate ? { ...r, immediate: false } : r)),
  };
}

/** The server names fields as "scenario.x"; errors about the baseline or the request as a whole keep their full key. */
function scenarioErrors(error: unknown): Record<string, string> {
  if (!(error instanceof ApiError) || error.status !== 400) return {};
  return Object.fromEntries(Object.entries(error.fieldErrors).map(([k, v]) => [k.replace(/^scenario\./, ''), v]));
}

export function Workspace({ month, defaults }: { month: string; defaults: CalculatorDefaults }) {
  const [draft, setDraft] = useState<Draft>(() => toDraft(defaults.scenario));
  const missing = missingInputs(draft);
  const result = useComparison(defaults, draft, missing.length === 0);
  const errors = useMemo(() => scenarioErrors(result.error), [result.error]);
  const paths = fieldPaths(draft);
  const invalid = Object.keys(errors).length > 0;
  const unplaced = Object.entries(errors).filter(([k]) => !paths.has(k));
  const firstPlaced = Object.keys(errors).find((k) => paths.has(k));
  const synthetic = defaults.source === 'SYNTHETIC';
  const unavailable = defaults.provenance.filter((p) => p.source === 'UNAVAILABLE');
  const comparison = result.comparison;

  function change(next: Draft) {
    result.paused();
    setDraft(next);
  }
  function submit(e: FormEvent) {
    e.preventDefault();
    result.now();
  }
  function reset() {
    setDraft(toDraft(defaults.scenario));
    result.now();
  }
  function goToFirstProblem() {
    const el = firstPlaced ? document.getElementById(inputId(firstPlaced)) : null;
    const group = el?.closest('details');
    if (group) group.open = true;
    el?.focus();
  }

  const announcement = !result.pending && comparison
    ? comparison.scenario.netPay === null
      ? 'This scenario cannot be calculated.'
      : `Estimated take-home pay ${rm(comparison.scenario.netPay)}. Difference from baseline: ${changeText(comparison.differences.find((d) => d.key === 'netPay')?.change ?? null)}.`
    : '';

  return (
    <>
      {synthetic ? (
        <p className="warning" role="note">
          <strong>SYNTHETIC BASELINE: invented example figures.</strong> They are not your pay or anyone else&apos;s.
        </p>
      ) : (
        <p className="state" role="note"><strong>PERSONAL baseline:</strong> started from your own records.</p>
      )}

      <p role="status" className="visually-hidden">{announcement}</p>

      <div className={result.pending && comparison ? 'calc-stale' : undefined} aria-busy={result.pending}>
        {comparison && <TakeHome comparison={comparison} month={month} synthetic={synthetic} />}
      </div>
      {result.pending && <Loading label={comparison ? 'Updating the figures… those shown are for your previous inputs.' : 'Calculating…'} />}
      {missing.length > 0 && (
        <p className="state state-empty" role="status">
          <strong>Incomplete: no figures yet.</strong> Enter {missing.join(', ')}.
        </p>
      )}
      {invalid && (
        <div className="state state-error" role="alert">
          <p><strong>No figures: the server could not accept these inputs.</strong></p>
          {unplaced.length > 0 && <ul>{unplaced.map(([k, v]) => <li key={k}>{k}: {v}</li>)}</ul>}
          {firstPlaced && <button type="button" className="button" onClick={goToFirstProblem}>Go to the first input to fix</button>}
        </div>
      )}
      {result.error != null && !invalid && <ErrorState error={result.error} onRetry={result.now} />}
      {unavailable.map((p) => (
        <p key={p.field} className="warning"><strong>Assumption, not on record: {p.label}.</strong> {p.note}</p>
      ))}

      <div className="calc-layout">
        <form className="card" onSubmit={submit} noValidate aria-label="Scenario inputs">
          <h2>Your scenario</h2>
          <MainInputs draft={draft} errors={errors} onChange={change} />
          <AdvancedInputs draft={draft} errors={errors} onChange={change} />
          <div className="actions">
            <button type="submit" className="button primary">Update figures</button>
            <button type="button" className="button" onClick={reset}>Reset to baseline</button>
          </div>
        </form>

        <section aria-label="Results" className={result.pending && comparison ? 'calc-stale' : undefined}>
          {comparison && <Breakdown comparison={comparison} />}
          <h3>Where the baseline comes from</h3>
          <ul className="calc-provenance">
            {defaults.provenance.map((p) => (
              <li key={p.field}>
                <span className={sourceBadge[p.source]}>{p.source}</span>
                <span>{p.label}</span>
                {p.note && <span className="muted">{p.note}</span>}
              </li>
            ))}
          </ul>
          {defaults.notes.length > 0 && <ul>{defaults.notes.map((n) => <li key={n}>{n}</li>)}</ul>}
        </section>
      </div>
    </>
  );
}
