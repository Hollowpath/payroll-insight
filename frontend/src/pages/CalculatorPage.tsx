import { useEffect, useState } from 'react';
import { api } from '../api';
import { useAuth } from '../auth';
import { ErrorState, Field, Loading } from '../components';
import { monthName } from '../months';
import type { CalculatorDefaults } from '../types';
import { MONTHS, defaultMonth } from './calculator/format';
import { Workspace } from './calculator/Workspace';
import './calculator/calculator.css';

/** A what-if payroll calculator for every role. Nothing is saved, here or in the browser; the server does all the arithmetic. */
export function CalculatorPage() {
  const { user } = useAuth();
  // Keyed by the signed-in user: nothing typed or loaded for one person can be seen by the next.
  return <Calculator key={user?.userId ?? ''} />;
}

interface Loaded {
  month: string;
  attempt: number;
  defaults?: CalculatorDefaults;
  error?: unknown;
}

function Calculator() {
  // The month starts from the application's business date (which the local demonstration clock can move), not the browser's.
  const [month, setMonth] = useState<string | null>(null);
  const [attempt, setAttempt] = useState(0);
  const [loaded, setLoaded] = useState<Loaded | null>(null);
  const [switched, setSwitched] = useState(false);

  useEffect(() => {
    let live = true;
    const start = (date: Date) => {
      if (live) setMonth((chosen) => chosen ?? defaultMonth(date));
    };
    api.systemInfo().then(
      (info) => start(info.businessDate ? new Date(`${info.businessDate}T12:00:00`) : new Date()),
      () => start(new Date()),
    );
    return () => {
      live = false;
    };
  }, []);

  useEffect(() => {
    if (month === null) return;
    const controller = new AbortController();
    api.calculatorDefaults(month, controller.signal).then(
      (defaults) => {
        if (!controller.signal.aborted) setLoaded({ month, attempt, defaults });
      },
      (error: unknown) => {
        if (!controller.signal.aborted) setLoaded({ month, attempt, error });
      },
    );
    return () => controller.abort();
  }, [month, attempt]);

  const current = loaded && loaded.month === month && loaded.attempt === attempt ? loaded : null;

  return (
    <section aria-labelledby="calc-h">
      <h1 id="calc-h">Payroll calculator</h1>
      <p className="muted">
        <strong>Estimate, not official payroll. Nothing is saved.</strong> Change the inputs to see how a month&apos;s pay would differ.
      </p>
      <Field id="calc-month" label="Month" hint="Changing the month reloads its defaults and discards your edits.">
        <select id="calc-month" aria-describedby="calc-month-hint" value={month ?? ''} onChange={(e) => { setMonth(e.target.value); setSwitched(true); }}>
          {month === null && <option value="">Loading…</option>}
          {MONTHS.map((m) => <option key={m} value={m}>{monthName(m, true)}</option>)}
        </select>
      </Field>

      {!current && <Loading label="Loading the starting figures…" />}
      {current?.error != null && <ErrorState error={current.error} onRetry={() => setAttempt((n) => n + 1)} />}
      {month !== null && current?.defaults && (
        <>
          {switched && <p className="state" role="status">Inputs were reset to the defaults for {monthName(month, true)}.</p>}
          <Workspace key={`${month}:${attempt}`} month={month} defaults={current.defaults} />
        </>
      )}
    </section>
  );
}
