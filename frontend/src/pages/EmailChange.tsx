import { useCallback, useState, type FormEvent } from 'react';
import { ApiError, api } from '../api';
import { useAuth } from '../auth';
import { Field, Loading, useLoad } from '../components';
import type { EmailChange } from '../types';

/** The one return path the step-up sign-in uses; the backend keeps the provider token only when the sign-in returns here. */
export const STEP_UP_URL = '/api/account/email-change/step-up';

const when = (iso: string | null) => (iso ? new Date(iso).toLocaleString('en-MY', { timeZone: 'Asia/Kuala_Lumpur', dateStyle: 'medium', timeStyle: 'short' }) : null);

function failure(e: unknown): string {
  return e instanceof ApiError ? e.message : 'Something went wrong. Try again.';
}

/** What the person sees about a change in progress, shared by the owner's page and the Admin's section. */
function Progress({ change }: { change: EmailChange }) {
  return (
    <>
      {change.state === 'AWAITING_CODE' && change.maskedNewEmail && (
        <p>
          A code was sent to <strong>{change.maskedNewEmail}</strong>. The current login email keeps working until the new address is verified.
          {change.expiresAt && <span className="muted"> Valid until {when(change.expiresAt)}.</span>}
        </p>
      )}
      {change.state === 'CONFIRMING' && <p className="state state-empty">A confirmation is being checked with the sign-in provider. Re-check the status in a moment; it cannot be cancelled until it finishes.</p>}
      {change.state === 'REQUESTING' && <p className="state state-empty">The request was not confirmed by the sign-in provider. Re-check it, or cancel and start again.</p>}
      {change.state === 'COMMITTED' && <p className="state state-success" role="status">The login email was changed and verified.</p>}
      {change.state === 'EXPIRED' && <p className="state state-empty">The last change expired before it was verified. Nothing was changed.</p>}
      {change.state === 'FAILED' && <p role="alert" className="state state-error">{change.failureMessage ?? 'The last change did not complete.'}</p>}
      {change.diverged && (
        <p role="alert" className="state state-error">
          The sign-in provider holds a different login email than this application, and no change is open. This needs the owner to check the account at the provider; nothing was adopted.
        </p>
      )}
    </>
  );
}

function StartForm({ onStart, busy, label }: { onStart: (email: string) => Promise<unknown>; busy: boolean; label: string }) {
  const [email, setEmail] = useState('');
  const [error, setError] = useState<string | undefined>();
  const submit = (e: FormEvent) => {
    e.preventDefault();
    if (!email.trim()) {
      setError('Enter the new email address.');
      return;
    }
    setError(undefined);
    void onStart(email.trim());
  };
  return (
    <form onSubmit={submit} noValidate>
      <Field id="new-login-email" label={label} error={error} hint="A code is sent to this address. The current login email keeps working until it is verified.">
        <input id="new-login-email" type="email" autoComplete="off" value={email} onChange={(e) => setEmail(e.target.value)} aria-invalid={error ? true : undefined} aria-describedby="new-login-email-hint" />
      </Field>
      <div className="actions">
        <button type="submit" className="button primary" disabled={busy}>Send verification code</button>
      </div>
    </form>
  );
}

/** Runs one action against the backend, with a busy flag and a message for a failure. */
function useAction(apply: (c: EmailChange) => void) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const run = useCallback(async (call: () => Promise<EmailChange>): Promise<boolean> => {
    setBusy(true);
    setError(null);
    try {
      apply(await call());
      return true;
    } catch (e) {
      setError(failure(e));
      return false;
    } finally {
      setBusy(false);
    }
  }, [apply]);
  return { busy, error, run };
}

/** Hosted mode, every role: change your own login email. Only you can complete it, with the code sent to the new address. */
export function AccountEmailPage() {
  const { user, startStepUp } = useAuth();
  const { data, error, loading, reload } = useLoad(() => api.myEmailChange(), []);
  const [local, setLocal] = useState<EmailChange | null>(null);
  const [code, setCode] = useState('');
  const [codeError, setCodeError] = useState<string | undefined>();
  const [verifyRefused, setVerifyRefused] = useState(false);
  const { busy, error: actionError, run } = useAction(setLocal);
  const change = local ?? data;

  const confirm = (e: FormEvent) => {
    e.preventDefault();
    if (!/^\d{4,10}$/.test(code.trim())) {
      setCodeError('Enter the numeric code from the email.');
      return;
    }
    setCodeError(undefined);
    void run(() => api.confirmMyEmailChange(code.trim())).then((ok) => { if (ok) setCode(''); });
  };

  return (
    <section aria-labelledby="acct-email-h" role="region">
      <h1 id="acct-email-h">Login email</h1>
      <p>Change the email address you sign in with. The new address must be verified with a code sent to it, and the current one keeps working until then. Your pay, leave and records are not affected.</p>
      {loading && <Loading label="Loading…" />}
      {!loading && error != null && (
        <p role="alert" className="state state-error">
          {failure(error)} <button type="button" className="button" onClick={reload}>Try again</button>
        </p>
      )}
      {!loading && !error && change && (
        <>
          <Progress change={change} />
          {actionError && <p role="alert" className="state state-error">{actionError}</p>}
          {change.canStart && <StartForm busy={busy} label="New login email" onStart={(email) => run(() => api.startMyEmailChange(email))} />}
          {change.canCancel && change.state === 'AWAITING_CODE' && !change.canConfirm && (
            <div>
              <p>To enter the code, confirm it is you by signing in again. You come straight back here.</p>
              <div className="actions">
                <button type="button" className="button primary" onClick={() => void startStepUp(`${STEP_UP_URL}?account=${encodeURIComponent(user?.userId ?? '')}`).then((ok) => setVerifyRefused(!ok))}>Verify it is you</button>
              </div>
              {verifyRefused && (
                <p role="alert" className="state state-error">
                  This browser cannot protect a new sign-in. Allow cookies and site storage for this site, or use an up-to-date browser, then try again.
                </p>
              )}
            </div>
          )}
          {change.canConfirm && (
            <form onSubmit={confirm} noValidate>
              <Field id="email-code" label="Verification code" error={codeError} hint="The code sent to the new address.">
                <input id="email-code" inputMode="numeric" autoComplete="one-time-code" value={code} onChange={(e) => setCode(e.target.value)} aria-invalid={codeError ? true : undefined} aria-describedby="email-code-hint" />
              </Field>
              <div className="actions">
                <button type="submit" className="button primary" disabled={busy}>Confirm new login email</button>
              </div>
            </form>
          )}
          {change.canCancel && (
            <div className="actions">
              <button type="button" className="button" disabled={busy} onClick={() => void run(() => api.reconcileMyEmailChange())}>Re-check status</button>
              <button type="button" className="button" disabled={busy} onClick={() => void run(() => api.cancelMyEmailChange())}>Cancel change</button>
            </div>
          )}
        </>
      )}
    </section>
  );
}

/** Admin, Employee and Payroll Officer records only: start or cancel a change for the person. Never completes one: only they can. */
export function AdminEmailChange({ employeeId }: { employeeId: string }) {
  const [open, setOpen] = useState(false);
  return (
    <div className="mt-4">
      {!open && <div className="actions"><button type="button" className="button" onClick={() => setOpen(true)}>Change login email</button></div>}
      {open && <AdminEmailChangeBody employeeId={employeeId} />}
    </div>
  );
}

function AdminEmailChangeBody({ employeeId }: { employeeId: string }) {
  const { data, error, loading, reload } = useLoad(() => api.employeeEmailChange(employeeId), [employeeId]);
  const [local, setLocal] = useState<EmailChange | null>(null);
  const { busy, error: actionError, run } = useAction(setLocal);
  const change = local ?? data;
  return (
    <div role="group" aria-label="Change login email">
      <h3>Change login email</h3>
      <p className="muted">
        The provider sends a code to the new address. Only the account holder can finish the change, by signing in and entering the code; until then the current address keeps working.
      </p>
      {loading && <Loading label="Loading…" />}
      {!loading && error != null && (
        <p role="alert" className="state state-error">{failure(error)} <button type="button" className="button" onClick={reload}>Try again</button></p>
      )}
      {!loading && !error && change && (
        <>
          <Progress change={change} />
          {actionError && <p role="alert" className="state state-error">{actionError}</p>}
          {change.canStart && <StartForm busy={busy} label="New login email for this person" onStart={(email) => run(() => api.startEmployeeEmailChange(employeeId, email))} />}
          {change.canCancel && (
            <div className="actions">
              <button type="button" className="button" disabled={busy} onClick={() => void run(() => api.reconcileEmployeeEmailChange(employeeId))}>Re-check status</button>
              <button type="button" className="button" disabled={busy} onClick={() => void run(() => api.cancelEmployeeEmailChange(employeeId))}>Cancel change</button>
            </div>
          )}
          {!change.canStart && !change.canCancel && <p className="muted">A login email can be changed only while the person has active sign-in access.</p>}
        </>
      )}
    </div>
  );
}
