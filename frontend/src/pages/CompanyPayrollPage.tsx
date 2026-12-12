import { useState, type FormEvent } from 'react';
import { ApiError, api } from '../api';
import { plainText } from '../plainText';
import { ErrorState, Field, Loading, useLoad } from '../components';
import type { CompanyJurisdiction, PayrollSettings } from '../types';

const JURISDICTIONS: CompanyJurisdiction[] = [
  'JOHOR', 'KEDAH', 'KELANTAN', 'MELAKA', 'NEGERI_SEMBILAN', 'PAHANG', 'PERAK', 'PERLIS', 'PULAU_PINANG',
  'SELANGOR', 'TERENGGANU', 'KUALA_LUMPUR', 'PUTRAJAYA',
];
const label = (j: string) => j.split('_').map((w) => w.charAt(0) + w.slice(1).toLowerCase()).join(' ');

function SettingsForm({ current, onSaved }: { current: PayrollSettings; onSaved: () => void }) {
  const [name, setName] = useState(current.employerName ?? '');
  const [jurisdiction, setJurisdiction] = useState<CompanyJurisdiction | ''>(current.workJurisdiction ?? '');
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({});
  const [failure, setFailure] = useState<string | null>(null);
  const [message, setMessage] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  async function save(e: FormEvent) {
    e.preventDefault();
    const errors: Record<string, string> = {};
    if (!name.trim()) errors.employerName = 'Enter the employer name.';
    if (!jurisdiction) errors.workJurisdiction = 'Choose the work jurisdiction.';
    setFieldErrors(errors);
    setFailure(null);
    setMessage(null);
    if (Object.keys(errors).length > 0 || !jurisdiction) return;
    setBusy(true);
    try {
      await api.savePayrollSettings(name.trim(), jurisdiction, current.version);
      setMessage('The settings were saved.');
      onSaved();
    } catch (err) {
      if (err instanceof ApiError) {
        setFieldErrors(err.fieldErrors);
        setFailure(plainText(err.message));
        if (err.status === 409) onSaved(); // changed by someone else: reload the current version
      } else setFailure('Something went wrong.');
    } finally {
      setBusy(false);
    }
  }

  return (
    <form className="card" onSubmit={save} noValidate aria-labelledby="settings-h">
      <h2 id="settings-h">Employer and work jurisdiction</h2>
      {current.status === 'NOT_CONFIGURED' && <p role="status" className="state state-error">Not configured yet. Payroll cannot run until these are saved.</p>}
      <p className="muted">One employer name and one work jurisdiction apply to the whole company (Peninsular Malaysia, Kuala Lumpur or Putrajaya). Payroll year {current.payrollYear}.</p>
      <Field id="employer-name" label="Employer name" error={fieldErrors.employerName}>
        <input id="employer-name" maxLength={150} value={name} onChange={(e) => setName(e.target.value)} />
      </Field>
      <Field id="work-jurisdiction" label="Work jurisdiction" error={fieldErrors.workJurisdiction}>
        <select id="work-jurisdiction" value={jurisdiction} onChange={(e) => setJurisdiction(e.target.value as CompanyJurisdiction)}>
          <option value="">Choose…</option>
          {JURISDICTIONS.map((j) => <option key={j} value={j}>{label(j)}</option>)}
        </select>
      </Field>
      {failure && <p role="alert" className="field-error">{failure}</p>}
      {message && <p role="status" className="state">{message}</p>}
      <div className="actions"><button type="submit" className="button" disabled={busy}>{busy ? 'Saving…' : 'Save settings'}</button></div>
    </form>
  );
}

function ForfeitureCard() {
  const { data, error, loading, reload } = useLoad(() => api.forfeiturePolicy(), []);
  const [applies, setApplies] = useState<'yes' | 'no' | ''>('');
  const [confirmed, setConfirmed] = useState(false);
  const [failure, setFailure] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  async function declare() {
    if (!applies) return;
    setBusy(true);
    setFailure(null);
    try {
      await api.declareForfeiturePolicy(applies === 'yes');
      setConfirmed(false);
      reload();
    } catch (err) {
      setFailure(err instanceof ApiError ? plainText(err.message) : 'Something went wrong.');
    } finally {
      setBusy(false);
    }
  }

  return (
    <section className="card" aria-labelledby="forf-h">
      <h2 id="forf-h">Holiday-pay forfeiture policy ({data?.policyYear ?? 2026})</h2>
      {loading && <Loading />}
      {!loading && error != null && <ErrorState error={error} onRetry={reload} />}
      {!loading && !error && data && (
        data.status === 'NOT_DECLARED' ? (
          <>
            <p role="status" className="state state-error">Not declared. Payroll cannot run until the company declares whether it applies the s.60D(2) forfeiture rule.</p>
            <fieldset>
              <legend>Does the company apply the s.60D(2) forfeiture rule in {data.policyYear}?</legend>
              <label><input type="radio" name="forf" checked={applies === 'no'} onChange={() => setApplies('no')} /> No, it does not apply</label>{' '}
              <label><input type="radio" name="forf" checked={applies === 'yes'} onChange={() => setApplies('yes')} /> Yes, it applies</label>
            </fieldset>
            <p className="warning">This declaration is made once and cannot be changed afterwards. A company to which it applies is outside the supported payroll profile.</p>
            <label><input type="checkbox" checked={confirmed} onChange={(e) => setConfirmed(e.target.checked)} /> I confirm this declaration for {data.policyYear}.</label>
            {failure && <p role="alert" className="field-error">{failure}</p>}
            <div className="actions"><button type="button" className="button" disabled={!applies || !confirmed || busy} onClick={declare}>Declare policy</button></div>
          </>
        ) : (
          <>
            <p><span className={`badge ${data.status === 'APPLIES' ? 'badge-unsupported' : 'badge-supported'}`}>{data.status === 'APPLIES' ? 'Applies' : 'Does not apply'}</span>
              {data.declaredAt && <span className="muted"> declared {new Date(data.declaredAt).toLocaleDateString('en-MY')}</span>}</p>
            <p className="muted">Declared once and not changeable here.{data.status === 'APPLIES' ? ' The company is outside the supported payroll profile.' : ''}</p>
          </>
        )
      )}
    </section>
  );
}

function GlossaryCard() {
  const { data, error, loading, reload } = useLoad(() => api.glossaryStatus(), []);
  return (
    <section className="card" aria-labelledby="gloss-h">
      <h2 id="gloss-h">Payslip glossary</h2>
      {loading && <Loading />}
      {!loading && error != null && <ErrorState error={error} onRetry={reload} />}
      {!loading && !error && data && (
        !data.released ? (
          <p role="status" className="state state-error">
            No reviewed glossary has been released, so payslip PDFs are not generated. A release is supplied by the owner after a human reviewer has
            approved the Bahasa Malaysia and English wording; it cannot be created or changed from this screen.
          </p>
        ) : data.verified ? (
          <p role="status" className="state">
            Release {data.versionId} is in force and verified: the glossary prerequisite is satisfied. This does not by itself mean payslip PDFs are being
            generated: that also needs the document worker to be running, and a payslip containing a character the bundled Noto Sans fonts lack stays
            pending instead of being issued.
          </p>
        ) : (
          <p role="alert" className="state state-error">Release {data.versionId} does not verify (its file or checksum does not match), so payslip PDFs are not generated until a corrected release is supplied.</p>
        )
      )}
    </section>
  );
}

/** Admin: the company payroll settings, the one-time forfeiture-policy declaration and the read-only glossary status. */
export function CompanyPayrollPage() {
  const settings = useLoad(() => api.payrollSettings(), []);
  return (
    <section>
      <h1>Company payroll</h1>
      {settings.loading && <Loading />}
      {!settings.loading && settings.error != null && <ErrorState error={settings.error} onRetry={settings.reload} />}
      {!settings.loading && !settings.error && settings.data && (
        <SettingsForm key={`${settings.data.version}-${settings.data.status}`} current={settings.data} onSaved={settings.reload} />
      )}
      <ForfeitureCard />
      <GlossaryCard />
    </section>
  );
}
