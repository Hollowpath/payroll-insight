import { api } from '../api';
import { OwnPayrollDeclarations } from './PayrollDeclarations';
import type { OccupationalClassification } from '../types';
import { DefinitionList, ErrorState, Loading, dependantsLabel, maritalLabel, residencyLabel, roleLabel, useLoad } from '../components';

const classificationLabel: Record<OccupationalClassification, string> = {
  STANDARD_NON_MANUAL: 'Standard non-manual',
  MANUAL_LABOUR: 'Manual labour',
  VEHICLE_OPERATOR: 'Vehicle operator',
  MANUAL_LABOUR_SUPERVISOR: 'Manual-labour supervisor',
  DOMESTIC_EMPLOYEE: 'Domestic employee',
};

/** The signed-in employee's own classification, read-only; never another employee's. */
function OwnClassification() {
  const { data, error, loading, reload } = useLoad(() => api.myClassification(), []);
  return (
    <section aria-labelledby="my-cls-h">
      <h2 id="my-cls-h">Occupational classification</h2>
      {loading && <Loading label="Loading classification…" />}
      {!loading && error != null && <ErrorState error={error} onRetry={reload} />}
      {!loading && !error && data && (
        data.status === 'NOT_DECLARED' || !data.classification ? (
          <p>Not declared</p>
        ) : (
          <p>
            <strong>{classificationLabel[data.classification]}</strong>
            {data.effectiveFrom && <span className="muted"> · in force from {data.effectiveFrom}</span>}
          </p>
        )
      )}
    </section>
  );
}

export function ProfilePage() {
  const { data, error, loading, reload } = useLoad(() => api.profile(), []);
  return (
    <section>
      <h1>My profile</h1>
      {loading && <Loading label="Loading your profile…" />}
      {!loading && error != null && <ErrorState error={error} onRetry={reload} />}
      {!loading && !error && data && (
        <>
          <p className="muted">
            This is your own record. Contact the Admin to correct anything: profiles cannot be edited here.
          </p>
          <DefinitionList
            className="details--profile"
            items={[
              ['Employee no.', data.employeeNo],
              ['Name', data.fullName],
              ['Role', roleLabel[data.role]],
              ['Identity number', data.maskedIdentityNumber],
              ['Date of birth', data.dateOfBirth],
              ['Login email', data.loginEmail ? <span className="wrap-value">{data.loginEmail}</span> : null],
              ['Phone', data.phone],
              ['Join date', data.joinDate],
              ['Last working day', data.lastWorkingDay],
              ['Tax residency', residencyLabel[data.declarations.taxResidency]],
              ['Marital status', maritalLabel[data.declarations.maritalStatus]],
              ['Dependants', dependantsLabel[data.declarations.dependants]],
            ]}
          />
          <OwnPayrollDeclarations />
          <OwnClassification />
        </>
      )}
    </section>
  );
}
