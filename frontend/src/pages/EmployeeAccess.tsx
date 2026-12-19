import { useState, type FormEvent } from 'react';
import { ApiError, api } from '../api';
import { ErrorState, Loading, useLoad } from '../components';
import type { AccessStatus, EmployeeAccess } from '../types';

const statusText: Record<AccessStatus, string> = {
  NOT_APPLICABLE: 'Not applicable',
  NOT_INVITED: 'Not invited',
  PENDING: 'Invitation pending',
  ACTIVE: 'Active',
  REVOKED: 'Revoked',
};

const badgeClass: Record<AccessStatus, string> = {
  NOT_APPLICABLE: 'badge',
  NOT_INVITED: 'badge',
  PENDING: 'badge badge-incomplete',
  ACTIVE: 'badge badge-supported',
  REVOKED: 'badge badge-unsupported',
};

const when = (iso: string | null) => (iso ? new Date(iso).toLocaleString() : null);

/**
 * Hosted mode, Admin only, Employee records only: invite or re-send the invitation, see whether access is pending, active or revoked,
 * and revoke it. The last working day is a separate fact on the employee record and never changes access. No address, provider
 * identity or password is shown here: the person chooses their own password from the provider's invitation message.
 */
export function EmployeeAccessSection({ employeeId }: { employeeId: string }) {
  const { data, error, loading, reload } = useLoad(() => api.employeeAccess(employeeId), [employeeId]);
  const [override, setOverride] = useState<EmployeeAccess | null>(null);
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState<string | null>(null);
  const [problem, setProblem] = useState<string | null>(null);
  const [revoking, setRevoking] = useState(false);
  const [cancelling, setCancelling] = useState(false);
  const [reason, setReason] = useState('');
  const [reasonError, setReasonError] = useState<string | null>(null);

  const view = override ?? data;

  async function send() {
    setBusy(true);
    setMessage(null);
    setProblem(null);
    try {
      setOverride(await api.inviteEmployee(employeeId));
      setMessage('Invitation sent. The person signs in with the temporary password in the email, then chooses their own password.');
    } catch (e) {
      setProblem(e instanceof ApiError ? e.message : 'The invitation could not be sent.');
      reload();                       // the server records a failed attempt; show its state
      setOverride(null);
    } finally {
      setBusy(false);
    }
  }

  async function cancelInvitation() {
    setBusy(true);
    setMessage(null);
    setProblem(null);
    try {
      setOverride(await api.cancelEmployeeInvitation(employeeId));
      setCancelling(false);
      setMessage('Invitation cancelled. You can now send a new one.');
    } catch (err) {
      setProblem(err instanceof ApiError ? err.message : 'The invitation could not be cancelled.');
    } finally {
      setBusy(false);
    }
  }

  async function revoke(e: FormEvent) {
    e.preventDefault();
    if (!reason.trim()) {
      setReasonError('A reason is required.');
      return;
    }
    setReasonError(null);
    setBusy(true);
    setMessage(null);
    setProblem(null);
    try {
      setOverride(await api.revokeEmployeeAccess(employeeId, reason.trim()));
      setRevoking(false);
      setReason('');
      setMessage('Access revoked. Every signed-in session for this person has ended.');
    } catch (err) {
      setProblem(err instanceof ApiError ? err.message : 'Access could not be revoked.');
    } finally {
      setBusy(false);
    }
  }

  return (
    <section aria-labelledby="access-h" className="card">
      <h2 id="access-h">Sign-in access</h2>
      {loading && !view && <Loading label="Loading sign-in access…" />}
      {!loading && error != null && !view && <ErrorState error={error} onRetry={reload} />}
      {view && (
        <>
          <p>
            <span className={badgeClass[view.status]} data-testid="access-status">
              {view.status === 'PENDING' && view.invitationExpired ? 'Invitation expired' : statusText[view.status]}
            </span>
          </p>
          <dl className="details">
            {view.sentAt && <div><dt>Invitation sent</dt><dd>{when(view.sentAt)}</dd></div>}
            {view.status === 'PENDING' && view.expiresAt && (
              <div><dt>{view.invitationExpired ? 'Expired' : 'Expires'}</dt><dd>{when(view.expiresAt)}</dd></div>
            )}
            {view.acceptedAt && <div><dt>First signed in</dt><dd>{when(view.acceptedAt)}</dd></div>}
          </dl>
          {view.lastSendFailed && view.failureMessage && !problem && (
            <p role="alert" className="state state-error">The last invitation was not sent: {view.failureMessage}</p>
          )}
          {view.sending && <p role="status" className="state">An invitation is being sent. Check again in a moment.</p>}
          {message && <p role="status" className="state">{message}</p>}
          {problem && <p role="alert" className="state state-error">{problem}</p>}

          {view.status === 'NOT_INVITED' && !view.invitationsEnabled && (
            <p className="muted">Invitations are not enabled in this environment.</p>
          )}
          {view.status === 'REVOKED' && (
            <p className="muted">Access was revoked. Employment and payroll records are unchanged. Revocation is final: a new invitation cannot be sent.</p>
          )}
          {view.recipientChanged && (
            <p role="alert" className="state state-error">
              The login email was changed after this invitation was sent. It cannot be re-sent to the new address. Cancel the pending
              invitation, then send a new one.
            </p>
          )}
          {view.interrupted && !view.needsReconciliation && (
            <p role="status" className="state">An earlier send did not finish. Sending again is safe: it never links or changes an account it did not create.</p>
          )}
          {view.needsReconciliation && (
            <p role="alert" className="state state-error">
              Needs the owner: an account for this email already exists at the sign-in provider, and this application cannot tell whether it
              belongs to this invitation (for example after a send that timed out). Nothing was sent or linked and that account was not
              touched. Ask the owner to check it at the provider. It should be removed only if it is confirmed to be an orphan created by this
              invitation. If it is legitimate or ownership is unclear, it must be kept and the address conflict resolved before sending again.
            </p>
          )}
          {view.status === 'PENDING' && (
            <p className="muted">
              The person signs in with the temporary password from the invitation email, then chooses their own password. If the temporary
              password has expired or was lost, send the invitation again. Someone who forgot their password uses “Forgot your password?” on
              the sign-in page.
            </p>
          )}

          {!revoking && !cancelling && (
            <div className="actions">
              {view.invitationsEnabled && (view.status === 'NOT_INVITED' || view.status === 'PENDING') && (
                <button type="button" className="button primary" disabled={!view.canInvite || busy} onClick={send}>
                  {busy ? 'Sending…' : view.status === 'PENDING' ? 'Resend invitation' : view.lastSendFailed ? 'Try sending again' : 'Send invitation'}
                </button>
              )}{' '}
              {view.canCancel && (
                <button type="button" className="button" disabled={busy} onClick={() => setCancelling(true)}>Cancel invitation</button>
              )}
              {view.canRevoke && !view.canCancel && (
                <button type="button" className="button" disabled={busy} onClick={() => setRevoking(true)}>Revoke access</button>
              )}
            </div>
          )}

          {cancelling && (
            <div>
              <p className="warning">
                This cancels the person’s access to the app. The person has not signed in; the unused Cognito account is removed on a
                best-effort basis. The generic sign-in URL remains valid. Nothing else changes, and you can send a new invitation afterwards.
              </p>
              <div className="actions">
                <button type="button" className="button primary" disabled={busy} onClick={cancelInvitation}>{busy ? 'Cancelling…' : 'Confirm cancel invitation'}</button>
                <button type="button" className="button" disabled={busy} onClick={() => setCancelling(false)}>Keep invitation</button>
              </div>
            </div>
          )}

          {revoking && (
            <form onSubmit={revoke} noValidate>
              <p className="warning">
                This ends every signed-in session for this person at once. Their employment, pay and payslip records are not changed, and
                recording a last working day does not change access.
              </p>
              <div className="field">
                <label htmlFor="revoke-reason">Reason for revoking access</label>
                <input id="revoke-reason" maxLength={200} value={reason} onChange={(e) => setReason(e.target.value)} />
                {reasonError && <small role="alert" className="field-error">{reasonError}</small>}
              </div>
              <div className="actions">
                <button type="submit" className="button primary" disabled={busy}>{busy ? 'Revoking…' : 'Confirm revoke access'}</button>
                <button type="button" className="button" disabled={busy} onClick={() => { setRevoking(false); setReason(''); setReasonError(null); }}>Cancel</button>
              </div>
            </form>
          )}
        </>
      )}
    </section>
  );
}
