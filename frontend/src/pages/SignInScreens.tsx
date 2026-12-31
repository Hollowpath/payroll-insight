import { Link, Navigate } from 'react-router-dom';
import { useAuth } from '../auth';
import { AuthFrame } from '../components';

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
