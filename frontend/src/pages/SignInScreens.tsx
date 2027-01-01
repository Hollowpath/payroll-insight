import { Link, Navigate } from 'react-router-dom';
import { useAuth } from '../auth';
import { AuthFrame } from '../components';
import { browser } from '../navigation';

/** Shown while the backend is asked how users sign in. */
export function AuthLoading() {
  return (
    <AuthFrame>
      <p role="status" className="state">Loading…</p>
    </AuthFrame>
  );
}

/** Mode discovery or session restore failed. There is no guess and no sign-in form here: only a retry. */
export function AuthUnavailable() {
  const { retry } = useAuth();
  return (
    <AuthFrame>
      <h1>Sign-in unavailable</h1>
      <p role="alert" className="state state-error">We could not reach the sign-in service. Please try again.</p>
      <button type="button" className="button primary" onClick={retry}>Try again</button>
    </AuthFrame>
  );
}

/**
 * Hosted mode: the browser now holds another account's session. Nothing of the earlier account is shown, and the only way on is a full
 * reload, which starts again from whoever is signed in. It signs nobody out.
 */
export function AccountChanged() {
  return (
    <AuthFrame>
      <h1>A different account is signed in</h1>
      <p role="alert" className="state state-error">
        A different account is signed in in this browser, so this page has stopped. Reload it to continue.
      </p>
      <button type="button" className="button primary" onClick={() => browser.reload()}>Reload the page</button>
    </AuthFrame>
  );
}

/**
 * Hosted mode, signed-out screens: always offered, because the sign-in service can keep its own session after the app's has ended and this
 * screen cannot tell. It states nothing about whether anyone is signed in there.
 */
export function ProviderSignOut() {
  const { signOutOfProvider, providerSigningOut, providerSignOutError } = useAuth();
  return (
    <div style={{ marginTop: 'var(--space-4)' }}>
      {providerSignOutError && <p role="alert" className="state state-error">{providerSignOutError}</p>}
      {/* aria-disabled, not disabled: a disabled button loses focus. */}
      <button type="button" className="button" onClick={providerSigningOut ? undefined : signOutOfProvider} aria-disabled={providerSigningOut}>
        Sign out of the sign-in service
      </button>
    </div>
  );
}

/**
 * Hosted mode: a sign-out the server has not confirmed. No payroll page is shown, and nothing here claims the person is signed out.
 */
export function SignOutUnconfirmed() {
  const { signOutProblem, retrySignOut, startHostedSignIn, notice } = useAuth();
  if (!signOutProblem) return null;
  const { state, remembered } = signOutProblem;
  return (
    <AuthFrame>
      <h1>Sign-out not confirmed</h1>
      <p role="alert" className="state state-error">Sign-out could not be confirmed. Your session may still be active.</p>
      {(state === 'unconfirmed' || state === 'retrying') && (
        <>
          <p className="state">Check your connection, then try again. On a shared computer, do not leave until this succeeds.</p>
          {/* aria-disabled, not disabled: a disabled button loses focus. */}
          <button type="button" className="button primary" onClick={state === 'retrying' ? undefined : retrySignOut} aria-disabled={state === 'retrying'}>
            {state === 'retrying' ? 'Trying to sign out…' : 'Try sign-out again'}
          </button>
        </>
      )}
      {state === 'stale' && (
        <>
          <p className="state">This page is out of date, so nothing more is sent from it. Reopen the app to check who is signed in, then sign out from there.</p>
          <button type="button" className="button primary" onClick={() => browser.reload()}>Reopen the app</button>
        </>
      )}
      {state === 'superseded' && <p className="state">A newer sign-in was started in this browser, so nothing more is sent for the earlier one.</p>}
      {state === 'unendable' && <p className="state">This browser no longer holds what is needed to end that session. An unused session ends by itself after 30 minutes.</p>}
      {!remembered && <p className="state">This browser did not keep this warning, so a reload will not show it.</p>}
      {notice && <p role="status" className="state">{notice}</p>}
      {(state === 'superseded' || state === 'unendable') && (
        <button type="button" className="button primary" onClick={startHostedSignIn}>Sign in</button>
      )}
      {state === 'unendable' && <ProviderSignOut />}
    </AuthFrame>
  );
}

/**
 * Hosted mode: a live session in a browser that cannot protect it (see attempt.ts). No payroll page is shown; signing out stays possible.
 */
export function BrowserUnsupported() {
  const { logout, loggingOut } = useAuth();
  return (
    <AuthFrame>
      <h1>This browser cannot be used</h1>
      <p role="alert" className="state state-error">
        This browser cannot protect a sign-in. Allow cookies and site storage for this site, or use an up-to-date browser, then reload.
      </p>
      <p className="state">A session is still signed in here.</p>
      {/* aria-disabled, not disabled: a disabled button loses focus. */}
      <button type="button" className="button primary" onClick={loggingOut ? undefined : logout} aria-disabled={loggingOut}>Sign out</button>
    </AuthFrame>
  );
}

/**
 * The generic outcome pages the backend redirects to. They say nothing about the account (no subject, no reason) and never start
 * a sign-in by themselves: the user must choose to try again, so a refused account cannot loop through the provider.
 */
export function SignInRefused({ kind }: { kind: 'not-authorized' | 'error' }) {
  const { status, user, notice, startHostedSignIn, sessionFoundLive } = useAuth();
  if (sessionFoundLive) {
    if (status === 'loading') return <AuthLoading />;
    if (status === 'error') return <AuthUnavailable />;
    if (user) return <Navigate to="/" replace />;
  }
  return (
    <AuthFrame>
      <h1>{kind === 'not-authorized' ? 'Not authorized' : 'Sign-in failed'}</h1>
      <p role="alert" className="state state-error">
        {kind === 'not-authorized'
          ? 'This account is not authorized to use this application. Contact your administrator.'
          : 'Sign-in could not be completed.'}
      </p>
      {notice && <p role="status" className="state">{notice}</p>}
      {status === 'hosted' ? (
        <button type="button" className="button primary" onClick={startHostedSignIn}>Sign in again</button>
      ) : (
        <Link to="/login" className="button">Back to sign in</Link>
      )}
      {status === 'hosted' && <ProviderSignOut />}
    </AuthFrame>
  );
}
