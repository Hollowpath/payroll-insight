import { useState, type FormEvent } from 'react';
import { Link, useNavigate, useParams } from 'react-router-dom';
import { ApiError, api } from '../api';
import {
  ErrorState,
  Field,
  Loading,
  dependantsLabel,
  maritalLabel,
  residencyLabel,
  roleLabel,
  useLoad,
} from '../components';
import type { AdminEmployeeView, CreatedEmployee, EmployeeFormValues } from '../types';

const EMPTY: EmployeeFormValues = {
  fullName: '',
  identityNumber: '',
  dateOfBirth: '',
  loginEmail: '',
  phone: '',
  joinDate: '',
  lastWorkingDay: '',
  role: 'EMPLOYEE',
  monthlyBasicSalary: '',
  joinMonthSalary: '',
  taxResidency: 'NOT_DECLARED',
  maritalStatus: 'NOT_DECLARED',
  dependants: 'NOT_DECLARED',
};

function validate(v: EmployeeFormValues, creating: boolean, needsJoinSalary: boolean): Record<string, string> {
  const e: Record<string, string> = {};
  if (v.fullName.trim().length < 2) e.fullName = 'Enter the full name.';
  if (!/^[0-9]{12}$/.test(v.identityNumber.replace(/[-\s]/g, ''))) e.identityNumber = 'Must be 12 digits (hyphens allowed).';
  if (!v.dateOfBirth) e.dateOfBirth = 'Enter the date of birth.';
  if (!/^\S+@\S+\.\S+$/.test(v.loginEmail)) e.loginEmail = 'Enter a valid email address.';
  if (!v.joinDate) e.joinDate = 'Enter the join date.';
  if (v.lastWorkingDay && v.joinDate && v.lastWorkingDay < v.joinDate) {
    e.lastWorkingDay = 'The last working day cannot be before the join date.';
  }
  if (creating && (!v.monthlyBasicSalary || Number(v.monthlyBasicSalary) <= 0)) {
    e.monthlyBasicSalary = 'Enter a salary greater than zero.';
  }
  if (needsJoinSalary && (!v.joinMonthSalary || Number(v.joinMonthSalary) <= 0)) {
    e.joinMonthSalary = 'Enter the salary that applies from the new join month.';
  }
  return e;
}

function EmployeeForm({ initial, existing }: { initial: EmployeeFormValues; existing?: AdminEmployeeView }) {
  const creating = !existing;
  const navigate = useNavigate();
  const [values, setValues] = useState(initial);
  const [errors, setErrors] = useState<Record<string, string>>({});
  const [formError, setFormError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [created, setCreated] = useState<CreatedEmployee | null>(null);
  const [acknowledged, setAcknowledged] = useState(false);

  const set = <K extends keyof EmployeeFormValues>(key: K, value: EmployeeFormValues[K]) =>
    setValues((prev) => ({ ...prev, [key]: value }));

  // Moving the join date into a month before the first salary needs a salary from that month, saved together with
  // the correction. (Ordinary salary changes still cannot start before the join month.)
  const earliestSalaryMonth = existing?.salaryHistory.map((s) => s.effectiveFrom).sort()[0];
  const newJoinMonth = values.joinDate ? `${values.joinDate.slice(0, 7)}-01` : '';
  const needsJoinSalary = !!existing && !!earliestSalaryMonth && !!newJoinMonth && newJoinMonth < earliestSalaryMonth;

  async function submit(e: FormEvent) {
    e.preventDefault();
    const local = validate(values, creating, needsJoinSalary);
    setErrors(local);
    setFormError(null);
    if (Object.keys(local).length > 0) return;
    setBusy(true);
    try {
      const common = {
        fullName: values.fullName,
        identityNumber: values.identityNumber,
        dateOfBirth: values.dateOfBirth,
        loginEmail: values.loginEmail,
        phone: values.phone.trim() || null,
        joinDate: values.joinDate,
        taxResidency: values.taxResidency,
        maritalStatus: values.maritalStatus,
        dependants: values.dependants,
      };
      if (existing) {
        await api.updateEmployee(existing.id, {
          ...common,
          lastWorkingDay: values.lastWorkingDay || null,
          joinMonthSalary: needsJoinSalary ? values.joinMonthSalary : null,
          version: existing.version,
        });
        navigate(`/employees/${existing.id}`);
      } else {
        const result = await api.createEmployee({
          ...common,
          citizenship: 'MALAYSIAN',
          role: values.role,
          monthlyBasicSalary: values.monthlyBasicSalary,
        });
        setCreated(result);
      }
    } catch (err) {
      if (err instanceof ApiError) {
        setErrors(err.fieldErrors);
        setFormError(err.status === 409 && !Object.keys(err.fieldErrors).length ? `${err.message}` : err.message);
      } else {
        setFormError('The employee could not be saved.');
      }
    } finally {
      setBusy(false);
    }
  }

  if (created) {
    // Hosted mode creates the account without a password (initialPassword is null): there is nothing to record, and the person
    // can sign in only after an Admin links their organization account.
    const passwordless = created.initialPassword === null;
    return (
      <section className="card" aria-live="polite">
        <h1>Employee created</h1>
        {passwordless ? (
          <p>
            <strong>{created.employee.fullName}</strong> ({created.employee.employeeNo}) has no password. They can sign in with
            their organization account once it has been linked to this employee.
          </p>
        ) : (
          <>
            <p>
              <strong>{created.employee.fullName}</strong> ({created.employee.employeeNo}) can now sign in with{' '}
              {created.employee.loginEmail}.
            </p>
            <p className="warning" role="alert">
              This one-time password is shown only now. It is not stored or emailed, so give it to the employee through a
              secure channel and do not paste it elsewhere.
            </p>
            <p>
              Initial password: <code data-testid="initial-password">{created.initialPassword}</code>
            </p>
            <label>
              <input type="checkbox" checked={acknowledged} onChange={(e) => setAcknowledged(e.target.checked)} /> I have
              recorded the password
            </label>
          </>
        )}
        <p>
          <button type="button" className="button primary" disabled={!passwordless && !acknowledged}
                  onClick={() => navigate(`/employees/${created.employee.id}`)}>
            Continue to employee
          </button>
        </p>
      </section>
    );
  }

  return (
    <form onSubmit={submit} noValidate className="card">
      <h1>{creating ? 'Add employee' : `Edit ${existing?.fullName}`}</h1>
      {formError && (
        <p role="alert" className="state state-error">
          {formError}
        </p>
      )}
      <Field id="fullName" label="Full name" error={errors.fullName}>
        <input id="fullName" maxLength={120} value={values.fullName} onChange={(e) => set('fullName', e.target.value)} />
      </Field>
      <Field id="identityNumber" label="Identity number" error={errors.identityNumber} hint="12 digits. Visible to the Admin only.">
        <input id="identityNumber" inputMode="numeric" maxLength={20} value={values.identityNumber}
               onChange={(e) => set('identityNumber', e.target.value)} />
      </Field>
      <Field id="dateOfBirth" label="Date of birth" error={errors.dateOfBirth}>
        <input id="dateOfBirth" type="date" value={values.dateOfBirth} onChange={(e) => set('dateOfBirth', e.target.value)} />
      </Field>
      <p className="muted">Citizenship: Malaysian (the only supported value).</p>
      <Field id="loginEmail" label="Login email" error={errors.loginEmail}>
        <input id="loginEmail" type="email" autoComplete="off" value={values.loginEmail}
               onChange={(e) => set('loginEmail', e.target.value)} />
      </Field>
      <Field id="phone" label="Phone (optional)" error={errors.phone}>
        <input id="phone" inputMode="tel" maxLength={20} value={values.phone} onChange={(e) => set('phone', e.target.value)} />
      </Field>
      <Field id="joinDate" label="Join date" error={errors.joinDate}>
        <input id="joinDate" type="date" value={values.joinDate} onChange={(e) => set('joinDate', e.target.value)} />
      </Field>
      {needsJoinSalary && (
        <Field id="joinMonthSalary" label="Salary from the new join month (MYR)" error={errors.joinMonthSalary}
               hint="The join date is moving into a month before the first recorded salary. Enter the salary that applies from that month; it is added to the salary history together with this correction, and existing history is kept.">
          <input id="joinMonthSalary" inputMode="decimal" value={values.joinMonthSalary}
                 onChange={(e) => set('joinMonthSalary', e.target.value)} />
        </Field>
      )}
      {!creating && (
        <Field id="lastWorkingDay" label="Last working day (leavers only)" error={errors.lastWorkingDay}>
          <input id="lastWorkingDay" type="date" value={values.lastWorkingDay}
                 onChange={(e) => set('lastWorkingDay', e.target.value)} />
        </Field>
      )}
      {creating && (
        <>
          <Field id="role" label="Role" error={errors.role}
                 hint="Only one Payroll Officer can exist. The role cannot be changed later.">
            <select id="role" value={values.role} onChange={(e) => set('role', e.target.value as EmployeeFormValues['role'])}>
              <option value="EMPLOYEE">{roleLabel.EMPLOYEE}</option>
              <option value="PAYROLL_OFFICER">{roleLabel.PAYROLL_OFFICER}</option>
            </select>
          </Field>
          <Field id="monthlyBasicSalary" label="Monthly basic salary (MYR)" error={errors.monthlyBasicSalary}
                 hint="Becomes the initial salary from the join month.">
            <input id="monthlyBasicSalary" inputMode="decimal" value={values.monthlyBasicSalary}
                   onChange={(e) => set('monthlyBasicSalary', e.target.value)} />
          </Field>
        </>
      )}
      <fieldset>
        <legend>Tax declarations</legend>
        <p className="muted">"Not declared" is never treated as "none". Only tax resident, single, no dependants is in the starting supported profile.</p>
        <Field id="taxResidency" label="Tax residency" error={errors.taxResidency}>
          <select id="taxResidency" value={values.taxResidency}
                  onChange={(e) => set('taxResidency', e.target.value as EmployeeFormValues['taxResidency'])}>
            {Object.entries(residencyLabel).map(([k, l]) => <option key={k} value={k}>{l}</option>)}
          </select>
        </Field>
        <Field id="maritalStatus" label="Marital status" error={errors.maritalStatus}>
          <select id="maritalStatus" value={values.maritalStatus}
                  onChange={(e) => set('maritalStatus', e.target.value as EmployeeFormValues['maritalStatus'])}>
            {Object.entries(maritalLabel).map(([k, l]) => <option key={k} value={k}>{l}</option>)}
          </select>
        </Field>
        <Field id="dependants" label="Dependants" error={errors.dependants}>
          <select id="dependants" value={values.dependants}
                  onChange={(e) => set('dependants', e.target.value as EmployeeFormValues['dependants'])}>
            {Object.entries(dependantsLabel).map(([k, l]) => <option key={k} value={k}>{l}</option>)}
          </select>
        </Field>
      </fieldset>
      <div className="actions">
        <button type="submit" className="button primary" disabled={busy}>
          {busy ? 'Saving…' : creating ? 'Create employee' : 'Save changes'}
        </button>
        <Link to={existing ? `/employees/${existing.id}` : '/employees'} className="button">
          Cancel
        </Link>
      </div>
    </form>
  );
}

export function EmployeeCreatePage() {
  return <EmployeeForm initial={EMPTY} />;
}

export function EmployeeEditPage() {
  const { id = '' } = useParams();
  const { data, error, loading, reload } = useLoad(() => api.getEmployee(id), [id]);
  if (loading) return <Loading label="Loading employee…" />;
  if (error != null) return <ErrorState error={error} onRetry={reload} />;
  if (!data || data.projection !== 'ADMIN') return <ErrorState error={new ApiError(403, 'Forbidden', 'Only the Admin can edit employees.')} />;
  const initial: EmployeeFormValues = {
    fullName: data.fullName,
    identityNumber: data.identityNumber,
    dateOfBirth: data.dateOfBirth,
    loginEmail: data.loginEmail,
    phone: data.phone ?? '',
    joinDate: data.joinDate,
    lastWorkingDay: data.lastWorkingDay ?? '',
    role: data.role === 'ADMIN' ? 'EMPLOYEE' : data.role,
    monthlyBasicSalary: '',
    joinMonthSalary: '',
    taxResidency: data.declarations.taxResidency,
    maritalStatus: data.declarations.maritalStatus,
    dependants: data.declarations.dependants,
  };
  return <EmployeeForm initial={initial} existing={data} />;
}
