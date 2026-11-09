import { api } from '../api';
import { DefinitionList, ErrorState, Loading, dependantsLabel, maritalLabel, residencyLabel, roleLabel, useLoad } from '../components';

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
            items={[
              ['Employee no.', data.employeeNo],
              ['Name', data.fullName],
              ['Role', roleLabel[data.role]],
              ['Identity number', data.maskedIdentityNumber],
              ['Date of birth', data.dateOfBirth],
              ['Login email', data.loginEmail],
              ['Phone', data.phone],
              ['Join date', data.joinDate],
              ['Last working day', data.lastWorkingDay],
              ['Tax residency', residencyLabel[data.declarations.taxResidency]],
              ['Marital status', maritalLabel[data.declarations.maritalStatus]],
              ['Dependants', dependantsLabel[data.declarations.dependants]],
            ]}
          />
        </>
      )}
    </section>
  );
}
