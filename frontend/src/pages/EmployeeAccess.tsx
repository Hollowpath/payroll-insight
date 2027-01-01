import { RESET_ADMIN_STARTED } from '../passwordResetText';
import { useState, type FormEvent } from 'react';
import { ApiError, api } from '../api';
import { ErrorState, Loading, useLoad } from '../components';
import { AdminEmailChange } from './EmailChange';
import type { AccessStatus, EmployeeAccess } from '../types';

const statusText: Record<AccessStatus, string> = {
  NOT_APPLICABLE: 'Not applicable',
  NOT_INVITED: 'Not invited',
  PENDING: 'Invitation pending',
  ACTIVE: 'Active',
  SUSPENDED: 'Suspended',
  REVOKED: 'Revoked',
};

const badgeClass: Record<AccessStatus, string> = {
  NOT_APPLICABLE: 'badge',
  NOT_INVITED: 'badge',
  PENDING: 'badge badge-incomplete',
  ACTIVE: 'badge badge-supported',
  SUSPENDED: 'badge badge-incomplete',
  REVOKED: 'badge badge-unsupported',
};

const when = (iso: string | null) => (iso ? new Date(iso).toLocaleString('en-MY', { timeZone: 'Asia/Kuala_Lumpur', dateStyle: 'medium', timeStyle: 'short' }) : null);

/**
 * Hosted mode, Admin only, Employee and Payroll Officer records: invite or re-send the invitation, see whether access is pending, active,
 * suspended or revoked, suspend and reinstate it (reversible), or revoke it (permanent). The last working day is a separate fact on the employee record and never changes access. No address, provider
 * identity or password is shown here: the person chooses their own password from the provider's invitation message.
 */
/** `onChanged` runs after every action settles (success or failure: the server audits both), so the audit history can refresh. */
export function EmployeeAccessSection({ employeeId, onChanged }: { employeeId: string; onChanged?: () => void }) {
  const { data, error, loading, reload } = useLoad(() => api.employeeAccess(employeeId), [employeeId]);
  const [override, setOverride] = useState<EmployeeAccess | null>(null);
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState<string | null>(null);
  const [problem, setProblem] = useState<string | null>(null);
  type Mode = 'revoke' | 'suspend' | 'reinstate';
  const [mode, setMode] = useState<Mode | null>(null);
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
      onChanged?.();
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
      onChanged?.();
    }
  }

  const modeText: Record<Mode, { label: string; confirm: string; busy: string; done: string; failed: string }> = {
    revoke: { label: 'Reason for revoking access', confirm: 'Confirm revoke access', busy: 'Revoking…', done: 'Access revoked. Every signed-in session for this person has ended.', failed: 'Access could not be revoked.' },
    suspend: { label: 'Reason for suspending access', confirm: 'Confirm suspend access', busy: 'Suspending…', done: 'Access suspended. Every signed-in session for this person has ended; you can reinstate access later.', failed: 'Access could not be suspended.' },
    reinstate: { label: 'Reason for reinstating access', confirm: 'Confirm reinstate access', busy: 'Reinstating…', done: 'Access reinstated. The person can sign in again, with a new session.', failed: 'Access could not be reinstated.' },
  };

  function closeForm() {
    setMode(null);
    setReason('');
    setReasonError(null);
  }

  async function submitReason(e: FormEvent) {
    e.preventDefault();
    if (!mode) return;
    if (!reason.trim()) {
      setReasonError('A reason is required.');
      return;
    }
    setReasonError(null);
    setBusy(true);
    setMessage(null);
    setProblem(null);
    try {
      const call = mode === 'revoke' ? api.revokeEmployeeAccess : mode === 'suspend' ? api.suspendEmployeeAccess : api.reinstateEmployeeAccess;
      setOverride(await call(employeeId, reason.trim()));
      setMessage(modeText[mode].done);
      closeForm();
    } catch (err) {
      setProblem(err instanceof ApiError ? err.message : modeText[mode].failed);
    } finally {
      setBusy(false);
      onChanged?.();
    }
  }

  async function simple(call: () => Promise<EmployeeAccess>, done: string, failed: string) {
    setBusy(true);
    setMessage(null);
    setProblem(null);
    try {
      setOverride(await call());
      setMessage(done);
    } catch (err) {
      setProblem(err instanceof ApiError ? err.message : failed);
    } finally {
      setBusy(false);
      onChanged?.();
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
          {view.status === 'SUSPENDED' && (
            <p className="muted">
              Access is suspended: the person cannot sign in and every session has ended. Employment and payroll records are unchanged.
              Reinstating restores sign-in; revoking is permanent.
            </p>
          )}
          {(view.providerSync === 'FAILED' || view.providerSync === 'PENDING') && (
            <p role="alert" className="state state-error">
              The sign-in provider has not been brought up to date yet. The application already enforces the decision above.
              Use “Re-check sign-in provider” to retry.
            </p>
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

          {!mode && !cancelling && (
            <div className="actions">
              {view.invitationsEnabled && (view.status === 'NOT_INVITED' || view.status === 'PENDING') && (
                <button type="button" className="button primary" disabled={!view.canInvite || busy} onClick={send}>
                  {busy ? 'Sending…' : view.status === 'PENDING' ? 'Resend invitation' : view.lastSendFailed ? 'Try sending again' : 'Send invitation'}
                </button>
              )}{' '}
              {view.canCancel && (
                <button type="button" className="button" disabled={busy} onClick={() => setCancelling(true)}>Cancel invitation</button>
              )}
              {view.canSuspend && (
                <button type="button" className="button" disabled={busy} onClick={() => setMode('suspend')}>Suspend access</button>
              )}
              {view.canReinstate && (
                <button type="button" className="button primary" disabled={busy} onClick={() => setMode('reinstate')}>Reinstate access</button>
              )}
              {view.canResetPassword && (
                <button type="button" className="button" disabled={busy}
                  onClick={() => simple(() => api.resetEmployeePassword(employeeId), RESET_ADMIN_STARTED, 'The password reset could not be started.')}>
                  Send password reset
                </button>
              )}
              {(view.providerSync === 'FAILED' || view.providerSync === 'PENDING') && (
                <button type="button" className="button" disabled={busy}
                  onClick={() => simple(() => api.reconcileEmployeeAccess(employeeId), 'The sign-in provider is up to date.', 'The sign-in provider could not be re-checked.')}>
                  Re-check sign-in provider
                </button>
              )}
              {view.canRevoke && !view.canCancel && (
                <button type="button" className="button" disabled={busy} onClick={() => setMode('revoke')}>Revoke access</button>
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

          {mode && (
            <form onSubmit={submitReason} noValidate>
              <p className="warning">
                {mode === 'revoke' && 'This permanently ends every signed-in session for this person at once, and access can never be restored. Their employment, pay and payslip records are not changed, and recording a last working day does not change access.'}
                {mode === 'suspend' && 'This ends every signed-in session for this person at once and blocks sign-in until you reinstate access. Their employment, pay and payslip records are not changed.'}
                {mode === 'reinstate' && 'This lets the person sign in again. Their earlier sessions do not come back; they sign in afresh.'}
              </p>
              <div className="field">
                <label htmlFor="revoke-reason">{modeText[mode].label}</label>
                <input id="revoke-reason" maxLength={200} value={reason} onChange={(e) => setReason(e.target.value)} />
                {reasonError && <small role="alert" className="field-error">{reasonError}</small>}
              </div>
              <div className="actions">
                <button type="submit" className="button primary" disabled={busy}>{busy ? modeText[mode].busy : modeText[mode].confirm}</button>
                <button type="button" className="button" disabled={busy} onClick={closeForm}>Cancel</button>
              </div>
            </form>
          )}

          {view.status === 'ACTIVE' && !mode && <AdminEmailChange employeeId={employeeId} />}
        </>
      )}
    </section>
  );
}
