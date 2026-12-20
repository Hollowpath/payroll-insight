import { useState, type FormEvent } from 'react';
import { ApiError, api } from '../api';
import { ErrorState, Field, Loading, TableRegion, residencyLabel, useLoad } from '../components';
import type {
  CompanyJurisdiction,
  ContributionAct,
  ContributionActView,
  ContributionHistoryView,
  JurisdictionView,
  TaxProfileEntry,
  TaxProfileView,
  TaxResidency,
  TriState,
} from '../types';

/**
 * An employee's effective-dated payroll declarations: work jurisdiction, tax profile and Act 4 (SOCSO) / Act 800 (EIS)
 * contribution history. The Admin declares; the Payroll Officer and the employee read. History is append-only, a reason
 * is required, and "Not declared" is a stated unknown that is never shown as a value.
 */

const JURISDICTIONS: CompanyJurisdiction[] = [
  'JOHOR', 'KEDAH', 'KELANTAN', 'MELAKA', 'NEGERI_SEMBILAN', 'PAHANG', 'PERAK', 'PERLIS', 'PULAU_PINANG',
  'SELANGOR', 'TERENGGANU', 'KUALA_LUMPUR', 'PUTRAJAYA',
];
export const jurisdictionLabel = (j: string) => j.split('_').map((w) => w.charAt(0) + w.slice(1).toLowerCase()).join(' ');

const triLabel: Record<TriState, string> = { YES: 'Yes', NO: 'No', NOT_DECLARED: 'Not declared' };
const actLabel: Record<ContributionAct, string> = { ACT_4: 'Act 4 (SOCSO)', ACT_800: 'Act 800 (EIS)' };

type TriKey = Exclude<keyof TaxProfileEntry, 'id' | 'effectiveFrom' | 'taxResidency' | 'reason' | 'createdAt'>;
const TAX_ITEMS: [TriKey, string][] = [
  ['category1', 'Category 1 (single, individual deduction only)'],
  ['priorEmployerIncome', 'Income from a prior employer this year'],
  ['tp1OptionalClaims', 'Optional claims (Form TP1)'],
  ['zakat', 'Zakat paid through payroll'],
  ['disability', 'Disability'],
  ['dependants', 'Dependants'],
  ['benefitsInKind', 'Benefits in kind'],
  ['livingAccommodation', 'Living accommodation provided'],
  ['additionalRemuneration', 'Additional remuneration (bonus, arrears)'],
  ['specialTaxRegime', 'Special tax regime'],
];

function useSubmit<T>(run: () => Promise<T>, onDone: (v: T) => void, fallback: string) {
  const [errors, setErrors] = useState<Record<string, string>>({});
  const [formError, setFormError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  async function go(local: Record<string, string>) {
    setErrors(local);
    setFormError(null);
    if (Object.keys(local).length > 0) return;
    setBusy(true);
    try {
      onDone(await run());
    } catch (err) {
      if (err instanceof ApiError) {
        setErrors(err.fieldErrors);
        setFormError(err.message);
      } else setFormError(fallback);
    } finally {
      setBusy(false);
    }
  }
  return { errors, formError, busy, go };
}

// ---- work jurisdiction ---------------------------------------------------------------------------------------

function JurisdictionForm({ employeeId, onDone }: { employeeId: string; onDone: () => void }) {
  const [jurisdiction, setJurisdiction] = useState<CompanyJurisdiction | ''>('');
  const [effectiveFrom, setEffectiveFrom] = useState('');
  const [reason, setReason] = useState('');
  const s = useSubmit(
    () => api.declareJurisdiction(employeeId, { jurisdiction, effectiveFrom, reason: reason.trim() }),
    () => { setEffectiveFrom(''); setReason(''); setJurisdiction(''); onDone(); },
    'Could not declare the work jurisdiction.',
  );
  function submit(e: FormEvent) {
    e.preventDefault();
    const local: Record<string, string> = {};
    if (!jurisdiction) local.jurisdiction = 'Choose the work jurisdiction.';
    if (!effectiveFrom) local.effectiveFrom = 'Choose the date the declaration starts.';
    if (!reason.trim()) local.reason = 'A reason is required.';
    void s.go(local);
  }
  return (
    <form onSubmit={submit} noValidate className="card">
      <h3>Declare a work jurisdiction</h3>
      <p className="muted">History is append-only. A declaration applies from its effective date until the next one.</p>
      <Field id="jur-value" label="Work jurisdiction" error={s.errors.jurisdiction}>
        <select id="jur-value" value={jurisdiction} onChange={(e) => setJurisdiction(e.target.value as CompanyJurisdiction)}>
          <option value="">Choose…</option>
          {JURISDICTIONS.map((j) => <option key={j} value={j}>{jurisdictionLabel(j)}</option>)}
        </select>
      </Field>
      <Field id="jur-from" label="Effective from" error={s.errors.effectiveFrom}>
        <input id="jur-from" type="date" value={effectiveFrom} onChange={(e) => setEffectiveFrom(e.target.value)} />
      </Field>
      <Field id="jur-reason" label="Reason" error={s.errors.reason}>
        <input id="jur-reason" maxLength={200} value={reason} onChange={(e) => setReason(e.target.value)} />
      </Field>
      {s.formError && <p role="alert" className="field-error">{s.formError}</p>}
      <div className="actions"><button type="submit" className="button" disabled={s.busy}>{s.busy ? 'Saving…' : 'Declare work jurisdiction'}</button></div>
    </form>
  );
}

function JurisdictionPanel({ load, employeeId, canEdit, onChanged }: { load: () => Promise<JurisdictionView>; employeeId?: string; canEdit: boolean; onChanged?: () => void }) {
  const { data, error, loading, reload } = useLoad(load, [employeeId]);
  return (
    <section aria-labelledby="jur-h">
      <h2 id="jur-h">Work jurisdiction</h2>
      {loading && <Loading label="Loading work jurisdiction…" />}
      {!loading && error != null && <ErrorState error={error} onRetry={reload} />}
      {!loading && !error && data && (
        <>
          <p>
            {data.current ? (
              <>
                <strong>{jurisdictionLabel(data.current.jurisdiction)}</strong>
                <span className="muted"> · in force from {data.current.effectiveFrom}</span>
              </>
            ) : <strong>Not declared</strong>}
          </p>
          {!data.current && <p className="muted">Payroll cannot be calculated for this employee until a work jurisdiction is declared.</p>}
          {data.history.length > 0 && (
            <TableRegion><table className="table table--stacked">
              <caption className="visually-hidden">Work jurisdiction history</caption>
              <thead><tr><th>Effective from</th><th>Jurisdiction</th><th>Reason</th></tr></thead>
              <tbody>
                {data.history.map((h) => (
                  <tr key={h.id}>
                    <td data-label="Effective from">{h.effectiveFrom}</td>
                    <td data-label="Jurisdiction">{jurisdictionLabel(h.jurisdiction)}</td>
                    <td data-label="Reason">{h.reason}</td>
                  </tr>
                ))}
              </tbody>
            </table></TableRegion>
          )}
          {!canEdit && <p className="muted">Read-only. Only the Admin can declare a work jurisdiction.</p>}
        </>
      )}
      {canEdit && employeeId && <JurisdictionForm employeeId={employeeId} onDone={() => { reload(); onChanged?.(); }} />}
    </section>
  );
}

// ---- tax profile ---------------------------------------------------------------------------------------------

function TaxForm({ employeeId, onDone }: { employeeId: string; onDone: () => void }) {
  const [residency, setResidency] = useState<TaxResidency>('NOT_DECLARED');
  const [items, setItems] = useState<Record<TriKey, TriState>>(
    () => Object.fromEntries(TAX_ITEMS.map(([k]) => [k, 'NOT_DECLARED'])) as Record<TriKey, TriState>);
  const [effectiveFrom, setEffectiveFrom] = useState('');
  const [reason, setReason] = useState('');
  const s = useSubmit(
    () => api.declareTaxProfile(employeeId, { taxResidency: residency, ...items, effectiveFrom, reason: reason.trim() }),
    () => { setEffectiveFrom(''); setReason(''); onDone(); },
    'Could not record the tax declaration.',
  );
  function submit(e: FormEvent) {
    e.preventDefault();
    const local: Record<string, string> = {};
    if (!effectiveFrom) local.effectiveFrom = 'Choose the date the declaration starts.';
    if (!reason.trim()) local.reason = 'A reason is required.';
    void s.go(local);
  }
  return (
    <form onSubmit={submit} noValidate className="card">
      <h3>Record a tax declaration</h3>
      <p className="muted">
        Every item is stated: choose "Not declared" when it is unknown. History is append-only. This records what was declared; it is not a tax ruling.
      </p>
      <Field id="tax-residency" label="Tax residency">
        <select id="tax-residency" value={residency} onChange={(e) => setResidency(e.target.value as TaxResidency)}>
          {(['RESIDENT', 'NOT_RESIDENT', 'NOT_DECLARED'] as TaxResidency[]).map((r) => <option key={r} value={r}>{residencyLabel[r]}</option>)}
        </select>
      </Field>
      {TAX_ITEMS.map(([key, label]) => (
        <Field key={key} id={`tax-${key}`} label={label}>
          <select id={`tax-${key}`} value={items[key]} onChange={(e) => setItems({ ...items, [key]: e.target.value as TriState })}>
            {(['YES', 'NO', 'NOT_DECLARED'] as TriState[]).map((v) => <option key={v} value={v}>{triLabel[v]}</option>)}
          </select>
        </Field>
      ))}
      <Field id="tax-from" label="Effective from" error={s.errors.effectiveFrom}>
        <input id="tax-from" type="date" value={effectiveFrom} onChange={(e) => setEffectiveFrom(e.target.value)} />
      </Field>
      <Field id="tax-reason" label="Reason" error={s.errors.reason}>
        <input id="tax-reason" maxLength={200} value={reason} onChange={(e) => setReason(e.target.value)} />
      </Field>
      {Object.entries(s.errors).filter(([k]) => k !== 'effectiveFrom' && k !== 'reason').map(([k, m]) => <p key={k} role="alert" className="field-error">{m}</p>)}
      {s.formError && <p role="alert" className="field-error">{s.formError}</p>}
      <div className="actions"><button type="submit" className="button" disabled={s.busy}>{s.busy ? 'Saving…' : 'Record tax declaration'}</button></div>
    </form>
  );
}

function TaxEntryList({ entry }: { entry: TaxProfileEntry }) {
  return (
    <dl className="details">
      <div><dt>Tax residency</dt><dd>{residencyLabel[entry.taxResidency]}</dd></div>
      {TAX_ITEMS.map(([k, label]) => <div key={k}><dt>{label}</dt><dd>{triLabel[entry[k]]}</dd></div>)}
    </dl>
  );
}

function TaxPanel({ load, employeeId, canEdit, onChanged }: { load: () => Promise<TaxProfileView>; employeeId?: string; canEdit: boolean; onChanged?: () => void }) {
  const { data, error, loading, reload } = useLoad(load, [employeeId]);
  return (
    <section aria-labelledby="tax-h">
      <h2 id="tax-h">Payroll tax declaration</h2>
      {loading && <Loading label="Loading tax declaration…" />}
      {!loading && error != null && <ErrorState error={error} onRetry={reload} />}
      {!loading && !error && data && (
        <>
          {data.current ? (
            <>
              <p className="muted">In force from {data.current.effectiveFrom}</p>
              <TaxEntryList entry={data.current} />
            </>
          ) : (
            <>
              <p><strong>Not declared</strong></p>
              <p className="muted">Payroll cannot be calculated for this employee until a tax declaration is recorded.</p>
            </>
          )}
          {data.history.length > 1 && (
            <details>
              <summary>Earlier and future declarations ({data.history.length})</summary>
              {data.history.map((h) => (
                <div key={h.id}>
                  <h3>From {h.effectiveFrom}</h3>
                  <p className="muted">{h.reason}</p>
                  <TaxEntryList entry={h} />
                </div>
              ))}
            </details>
          )}
          {!canEdit && <p className="muted">Read-only. Only the Admin can record a tax declaration.</p>}
        </>
      )}
      {canEdit && employeeId && <TaxForm employeeId={employeeId} onDone={() => { reload(); onChanged?.(); }} />}
    </section>
  );
}

// ---- contribution history ------------------------------------------------------------------------------------

function ContributionForm({ employeeId, onDone }: { employeeId: string; onDone: () => void }) {
  const [act, setAct] = useState<ContributionAct>('ACT_4');
  const [noPrior, setNoPrior] = useState(true);
  const [first, setFirst] = useState('');
  const [effectiveFrom, setEffectiveFrom] = useState('');
  const [reason, setReason] = useState('');
  const s = useSubmit(
    () => api.declareContributionHistory(employeeId, {
      act, effectiveFrom, noPriorContribution: noPrior, firstContributionDate: noPrior ? null : first, reason: reason.trim() }),
    () => { setEffectiveFrom(''); setReason(''); setFirst(''); onDone(); },
    'Could not declare the contribution history.',
  );
  function submit(e: FormEvent) {
    e.preventDefault();
    const local: Record<string, string> = {};
    if (!effectiveFrom) local.effectiveFrom = 'Choose the date the declaration starts.';
    if (!noPrior && !first) local.firstContributionDate = 'Enter the first contribution date, or declare no prior contribution.';
    if (!reason.trim()) local.reason = 'A reason is required.';
    void s.go(local);
  }
  return (
    <form onSubmit={submit} noValidate className="card">
      <h3>Declare a contribution history</h3>
      <p className="muted">One scheme at a time. History is append-only.</p>
      <Field id="con-act" label="Scheme">
        <select id="con-act" value={act} onChange={(e) => setAct(e.target.value as ContributionAct)}>
          {(Object.keys(actLabel) as ContributionAct[]).map((a) => <option key={a} value={a}>{actLabel[a]}</option>)}
        </select>
      </Field>
      <Field id="con-prior" label="Prior contributions">
        <select id="con-prior" value={noPrior ? 'none' : 'some'} onChange={(e) => setNoPrior(e.target.value === 'none')}>
          <option value="none">No prior contribution</option>
          <option value="some">Contributed before (enter the first date)</option>
        </select>
      </Field>
      {!noPrior && (
        <Field id="con-first" label="First contribution date" error={s.errors.firstContributionDate}>
          <input id="con-first" type="date" value={first} onChange={(e) => setFirst(e.target.value)} />
        </Field>
      )}
      <Field id="con-from" label="Effective from" error={s.errors.effectiveFrom}>
        <input id="con-from" type="date" value={effectiveFrom} onChange={(e) => setEffectiveFrom(e.target.value)} />
      </Field>
      <Field id="con-reason" label="Reason" error={s.errors.reason}>
        <input id="con-reason" maxLength={200} value={reason} onChange={(e) => setReason(e.target.value)} />
      </Field>
      {s.formError && <p role="alert" className="field-error">{s.formError}</p>}
      <div className="actions"><button type="submit" className="button" disabled={s.busy}>{s.busy ? 'Saving…' : 'Declare contribution history'}</button></div>
    </form>
  );
}

function ActSummary({ view }: { view: ContributionActView }) {
  const c = view.current;
  return (
    <div>
      <h3>{actLabel[view.act]}</h3>
      {!c ? <p><strong>Not declared</strong></p> : (
        <p>
          <strong>{c.noPriorContribution ? 'No prior contribution' : `First contribution ${c.firstContributionDate}`}</strong>
          <span className="muted"> · in force from {c.effectiveFrom}</span>
        </p>
      )}
      {view.history.length > 1 && (
        <details>
          <summary>History ({view.history.length})</summary>
          <ul>
            {view.history.map((h) => (
              <li key={h.id}>
                From {h.effectiveFrom}: {h.noPriorContribution ? 'no prior contribution' : `first contribution ${h.firstContributionDate}`}. {h.reason}
              </li>
            ))}
          </ul>
        </details>
      )}
    </div>
  );
}

function ContributionPanel({ load, employeeId, canEdit, onChanged }: { load: () => Promise<ContributionHistoryView>; employeeId?: string; canEdit: boolean; onChanged?: () => void }) {
  const { data, error, loading, reload } = useLoad(load, [employeeId]);
  return (
    <section aria-labelledby="con-h">
      <h2 id="con-h">Contribution history</h2>
      {loading && <Loading label="Loading contribution history…" />}
      {!loading && error != null && <ErrorState error={error} onRetry={reload} />}
      {!loading && !error && data && (
        <>
          {data.acts.map((a) => <ActSummary key={a.act} view={a} />)}
          {!canEdit && <p className="muted">Read-only. Only the Admin can declare a contribution history.</p>}
        </>
      )}
      {canEdit && employeeId && <ContributionForm employeeId={employeeId} onDone={() => { reload(); onChanged?.(); }} />}
    </section>
  );
}

/** Admin (canEdit) or Payroll Officer (read-only) looking at one employee's declarations. */
export function PayrollDeclarationsSection({ employeeId, canEdit, onChanged }: { employeeId: string; canEdit: boolean; onChanged?: () => void }) {
  return (
    <>
      <JurisdictionPanel load={() => api.jurisdiction(employeeId)} employeeId={employeeId} canEdit={canEdit} onChanged={onChanged} />
      <TaxPanel load={() => api.taxProfile(employeeId)} employeeId={employeeId} canEdit={canEdit} onChanged={onChanged} />
      <ContributionPanel load={() => api.contributionHistory(employeeId)} employeeId={employeeId} canEdit={canEdit} onChanged={onChanged} />
    </>
  );
}

/** The signed-in Employee or Payroll Officer's own declarations, read-only. */
export function OwnPayrollDeclarations() {
  return (
    <>
      <JurisdictionPanel load={() => api.myJurisdiction()} canEdit={false} />
      <TaxPanel load={() => api.myTaxProfile()} canEdit={false} />
      <ContributionPanel load={() => api.myContributionHistory()} canEdit={false} />
    </>
  );
}
