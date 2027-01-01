import { useCallback, useState, type FormEvent } from 'react';
import { Link, useParams } from 'react-router-dom';
import { ApiError, api } from '../api';
import { useAuth } from '../auth';
import { EmployeeAccessSection } from './EmployeeAccess';
import { PayrollDeclarationsSection } from './PayrollDeclarations';
import { BreakableText, DefinitionList, Empty, ErrorState, Field, Loading, SupportBadge, TableRegion, dependantsLabel, maritalLabel, money, residencyLabel, roleLabel, useLoad } from '../components';
import type {
  AdminEmployeeView,
  ClassificationView,
  OccupationalClassification,
  OfficerEmployeeView,
  SalaryVersion,
  SupportAssessment,
  TaxDeclarations,
} from '../types';

const classificationLabel: Record<OccupationalClassification, string> = {
  STANDARD_NON_MANUAL: 'Standard non-manual',
  MANUAL_LABOUR: 'Manual labour',
  VEHICLE_OPERATOR: 'Vehicle operator',
  MANUAL_LABOUR_SUPERVISOR: 'Manual-labour supervisor',
  DOMESTIC_EMPLOYEE: 'Domestic employee',
};

function DeclareClassificationForm({ employeeId, onDeclared }: { employeeId: string; onDeclared: (v: ClassificationView) => void }) {
  const [classification, setClassification] = useState<OccupationalClassification>('STANDARD_NON_MANUAL');
  const [effectiveFrom, setEffectiveFrom] = useState('');
  const [reason, setReason] = useState('');
  const [errors, setErrors] = useState<Record<string, string>>({});
  const [formError, setFormError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  async function submit(e: FormEvent) {
    e.preventDefault();
    const local: Record<string, string> = {};
    if (!effectiveFrom) local.effectiveFrom = 'Choose the date the classification starts.';
    if (!reason.trim()) local.reason = 'A reason is required.';
    setErrors(local);
    setFormError(null);
    if (Object.keys(local).length > 0) return;
    setBusy(true);
    try {
      const updated = await api.declareClassification(employeeId, { classification, effectiveFrom, reason: reason.trim() });
      setEffectiveFrom('');
      setReason('');
      onDeclared(updated);
    } catch (err) {
      if (err instanceof ApiError) {
        setErrors(err.fieldErrors);
        setFormError(err.message);
      } else setFormError('Could not declare the classification.');
    } finally {
      setBusy(false);
    }
  }

  return (
    <form onSubmit={submit} noValidate className="card">
      <h3>Declare a classification</h3>
      <p className="muted">
        History is append-only. A declaration applies from its effective date until the next declaration. It is refused if
        it would make a pending or approved overtime entry unsupported.
      </p>
      <Field id="cls-value" label="Classification">
        <select id="cls-value" value={classification} onChange={(e) => setClassification(e.target.value as OccupationalClassification)}>
          {Object.entries(classificationLabel).map(([k, l]) => <option key={k} value={k}>{l}</option>)}
        </select>
      </Field>
      <Field id="cls-from" label="Effective from" error={errors.effectiveFrom}>
        <input id="cls-from" type="date" value={effectiveFrom} onChange={(e) => setEffectiveFrom(e.target.value)} />
      </Field>
      <Field id="cls-reason" label="Reason" error={errors.reason}>
        <input id="cls-reason" maxLength={200} value={reason} onChange={(e) => setReason(e.target.value)} />
      </Field>
      {formError && <p role="alert" className="field-error">{formError}</p>}
      <button type="submit" className="button" disabled={busy}>
        {busy ? 'Saving…' : 'Declare classification'}
      </button>
    </form>
  );
}

/** Occupational classification for overtime eligibility. Admin may declare; the Payroll Officer reads only. */
function ClassificationSection({ employeeId, canEdit, onChanged }: { employeeId: string; canEdit: boolean; onChanged?: () => void }) {
  const { data, error, loading, reload } = useLoad(() => api.classification(employeeId), [employeeId]);
  return (
    <section aria-labelledby="cls-h">
      <h2 id="cls-h">Occupational classification</h2>
      {loading && <Loading label="Loading classification…" />}
      {!loading && error != null && <ErrorState error={error} onRetry={reload} />}
      {!loading && !error && data && (
        <>
          <p>
            {data.status === 'NOT_DECLARED' || !data.classification ? (
              <strong>Not declared</strong>
            ) : (
              <>
                <strong>{classificationLabel[data.classification]}</strong>
                <span className="muted"> · effective from {data.effectiveFrom}</span>
              </>
            )}
          </p>
          {data.status === 'NOT_DECLARED' && (
            <p className="muted">Overtime cannot be submitted until a classification is declared. Only standard non-manual employees are supported.</p>
          )}
          {data.history.length > 0 && (
            <TableRegion><table className="table table--stacked">
              <caption className="visually-hidden">Classification history</caption>
              <thead>
                <tr><th>Effective from</th><th>Classification</th><th>Reason</th></tr>
              </thead>
              <tbody>
                {data.history.map((h) => (
                  <tr key={h.id}>
                    <td data-label="Effective from">{h.effectiveFrom}</td>
                    <td data-label="Classification">{classificationLabel[h.classification]}</td>
                    <td data-label="Reason">{h.reason}</td>
                  </tr>
                ))}
              </tbody>
            </table></TableRegion>
          )}
          {!canEdit && <p className="muted">Read-only. Only the Admin can declare a classification.</p>}
        </>
      )}
      {canEdit && <DeclareClassificationForm employeeId={employeeId} onDeclared={() => { reload(); onChanged?.(); }} />}
    </section>
  );
}

function Declarations({ d, support }: { d: TaxDeclarations; support?: SupportAssessment }) {
  return (
    <section aria-labelledby="decl-h">
      <h2 id="decl-h">Tax declarations</h2>
      <DefinitionList
        items={[
          ['Tax residency', residencyLabel[d.taxResidency]],
          ['Marital status', maritalLabel[d.maritalStatus]],
          ['Dependants', dependantsLabel[d.dependants]],
        ]}
      />
      {support && (
        <>
          <p>
            <SupportBadge status={support.status} />
          </p>
          {support.reasons.length > 0 && (
            <ul>
              {support.reasons.map((r) => (
                <li key={r}>{r}</li>
              ))}
            </ul>
          )}
          <p className="muted">
            This reflects what was declared against the starting supported profile (tax resident, single, no
            dependants). It is not a tax or payroll ruling, and payroll calculation is not part of this phase.
          </p>
        </>
      )}
    </section>
  );
}

function SalaryHistory({ rows }: { rows: SalaryVersion[] }) {
  return (
    <section aria-labelledby="salary-h">
      <h2 id="salary-h">Salary history</h2>
      {rows.length === 0 ? (
        <Empty>No salary recorded.</Empty>
      ) : (
        <TableRegion><table className="table table--stacked">
          <thead>
            <tr>
              <th>Effective from</th>
              <th>Monthly basic salary</th>
              <th>Reason</th>
            </tr>
          </thead>
          <tbody>
            {rows.map((s) => (
              <tr key={s.id}>
                <td data-label="Effective from">{s.effectiveFrom}</td>
                <td data-label="Monthly basic salary">{money(s.monthlyBasicSalary)}</td>
                <td data-label="Reason">{s.reason}</td>
              </tr>
            ))}
          </tbody>
        </table></TableRegion>
      )}
    </section>
  );
}

function AddSalaryForm({ employeeId, onAdded }: { employeeId: string; onAdded: (v: AdminEmployeeView) => void }) {
  const [month, setMonth] = useState('');
  const [salary, setSalary] = useState('');
  const [reason, setReason] = useState('');
  const [errors, setErrors] = useState<Record<string, string>>({});
  const [formError, setFormError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  async function submit(e: FormEvent) {
    e.preventDefault();
    const local: Record<string, string> = {};
    if (!month) local.effectiveFrom = 'Choose the month the salary starts.';
    if (!salary || Number(salary) <= 0) local.monthlyBasicSalary = 'Enter a salary greater than zero.';
    if (!reason.trim()) local.reason = 'A reason is required.';
    setErrors(local);
    setFormError(null);
    if (Object.keys(local).length > 0) return;
    setBusy(true);
    try {
      const updated = await api.addSalary(employeeId, {
        effectiveFrom: `${month}-01`,
        monthlyBasicSalary: salary,
        reason,
      });
      setMonth('');
      setSalary('');
      setReason('');
      onAdded(updated);
    } catch (err) {
      if (err instanceof ApiError) {
        setErrors(err.fieldErrors);
        setFormError(err.message);
      } else setFormError('Could not add the salary.');
    } finally {
      setBusy(false);
    }
  }

  return (
    <form onSubmit={submit} noValidate className="card">
      <h3>Add a salary change</h3>
      <p className="muted">History is append-only. A new salary applies from the first day of the chosen month.</p>
      <Field id="sal-month" label="Effective month" error={errors.effectiveFrom}>
        <input id="sal-month" type="month" value={month} onChange={(e) => setMonth(e.target.value)} />
      </Field>
      <Field id="sal-amount" label="Monthly basic salary (MYR)" error={errors.monthlyBasicSalary}>
        <input id="sal-amount" inputMode="decimal" value={salary} onChange={(e) => setSalary(e.target.value)} />
      </Field>
      <Field id="sal-reason" label="Reason" error={errors.reason}>
        <input id="sal-reason" maxLength={200} value={reason} onChange={(e) => setReason(e.target.value)} />
      </Field>
      {formError && <p role="alert" className="field-error">{formError}</p>}
      <button type="submit" className="button" disabled={busy}>
        {busy ? 'Saving…' : 'Add salary'}
      </button>
    </form>
  );
}

/**
 * The employee's audit trail. `refreshKey` is an explicit signal from the page: it changes after every mutation made on it (salary,
 * declarations, classification, access), so the list is re-read whatever else did or did not change. A refresh keeps the rows on screen.
 */
function AuditList({ employeeId, refreshKey }: { employeeId: string; refreshKey: number }) {
  const { data, error, loading, reload } = useLoad(() => api.audit(employeeId), [employeeId], refreshKey);
  return (
    <section aria-labelledby="audit-h">
      <h2 id="audit-h">Audit history</h2>
      {loading && <Loading label="Loading audit history…" />}
      {!loading && error != null && <ErrorState error={error} onRetry={reload} />}
      {!loading && !error && data && data.length === 0 && <Empty>No audit entries.</Empty>}
      {!loading && !error && data && data.length > 0 && (
        <ul className="audit">
          {data.map((a) => (
            <li key={a.id}>
              <strong>{a.action}</strong> by {a.actor} · {new Date(a.occurredAt).toLocaleString('en-MY', { timeZone: 'Asia/Kuala_Lumpur', dateStyle: 'medium', timeStyle: 'short' })}
              <pre>{JSON.stringify(a.summary, null, 1)}</pre>
            </li>
          ))}
        </ul>
      )}
    </section>
  );
}

function AdminDetail({ initial }: { initial: AdminEmployeeView }) {
  const [view, setView] = useState(initial);
  const [auditTick, setAuditTick] = useState(0);
  const auditChanged = useCallback(() => setAuditTick((n) => n + 1), []);
  const hosted = useAuth().status === 'hosted';
  return (
    <>
      <div className="page-head">
        <h1>{view.fullName}</h1>
        <Link to={`/employees/${view.id}/edit`} className="button primary">
          Edit employee
        </Link>
      </div>
      <DefinitionList
        items={[
          ['Employee no.', view.employeeNo],
          ['Role', roleLabel[view.role]],
          ['Identity number', view.identityNumber],
          ['Date of birth', view.dateOfBirth],
          ['Citizenship', 'Malaysian'],
          ['Login email', <BreakableText key="email" value={view.loginEmail} />],
          ['Phone', view.phone],
          ['Join date', view.joinDate],
          ['Last working day', view.lastWorkingDay],
        ]}
      />
      <Declarations d={view.declarations} support={view.payrollSupport} />
      <SalaryHistory rows={view.salaryHistory} />
      <AddSalaryForm employeeId={view.id} onAdded={(v) => { setView(v); auditChanged(); }} />
      {hosted && (view.role === 'EMPLOYEE' || view.role === 'PAYROLL_OFFICER') && <EmployeeAccessSection employeeId={view.id} onChanged={auditChanged} />}
      <PayrollDeclarationsSection employeeId={view.id} canEdit onChanged={auditChanged} />
      <ClassificationSection employeeId={view.id} canEdit onChanged={auditChanged} />
      <AuditList employeeId={view.id} refreshKey={auditTick} />
    </>
  );
}

function OfficerDetail({ view }: { view: OfficerEmployeeView }) {
  return (
    <>
      <h1>{view.fullName}</h1>
      <p className="muted">Payroll view: masked identity number, no contact details. Read-only.</p>
      <DefinitionList
        items={[
          ['Employee no.', view.employeeNo],
          ['Role', roleLabel[view.role]],
          ['Identity number', view.maskedIdentityNumber],
          ['Join date', view.joinDate],
          ['Last working day', view.lastWorkingDay],
        ]}
      />
      <Declarations d={view.declarations} support={view.payrollSupport} />
      <SalaryHistory rows={view.salaryHistory} />
      <PayrollDeclarationsSection employeeId={view.id} canEdit={false} />
      <ClassificationSection employeeId={view.id} canEdit={false} />
    </>
  );
}

export function EmployeeDetailPage() {
  const { id = '' } = useParams();
  const { data, error, loading, reload } = useLoad(() => api.getEmployee(id), [id]);

  return (
    <section>
      <p>
        <Link to="/employees" className="back-link">← All employees</Link>
      </p>
      {loading && <Loading label="Loading employee…" />}
      {!loading && error != null && <ErrorState error={error} onRetry={reload} />}
      {!loading && !error && data && data.projection === 'ADMIN' && <AdminDetail key={data.id} initial={data} />}
      {!loading && !error && data && data.projection === 'OFFICER' && <OfficerDetail view={data} />}
    </section>
  );
}
