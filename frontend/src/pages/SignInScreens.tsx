import { Link } from 'react-router-dom';
import { useAuth } from '../auth';

/** Shown while the backend is asked how users sign in. */
export function AuthLoading() {
  return (
    <main className="card narrow">
      <p role="status" className="state">Loading…</p>
    </main>
  );
}

/** Mode discovery or session restore failed. There is no guess and no sign-in form here: only a retry. */
export function AuthUnavailable() {
  const { retry } = useAuth();
  return (
    <main className="card narrow">
      <h1>Sign-in unavailable</h1>
      <p role="alert" className="state state-error">We could not reach the sign-in service. Please try again.</p>
      <button type="button" className="button primary" onClick={retry}>Try again</button>
    </main>
  );
}

/**
 * The generic outcome pages the backend redirects to. They say nothing about the account (no subject, no reason) and never start
 * a sign-in by themselves: the user must choose to try again, so a refused account cannot loop through the provider.
 */
export function SignInRefused({ kind }: { kind: 'not-authorized' | 'error' }) {
  const { status, startHostedSignIn } = useAuth();
  return (
    <main className="card narrow">
      <h1>{kind === 'not-authorized' ? 'Not authorized' : 'Sign-in failed'}</h1>
      <p role="alert" className="state state-error">
        {kind === 'not-authorized'
          ? 'This account is not authorized to use this application. Contact your administrator.'
          : 'Sign-in could not be completed.'}
      </p>
      {status === 'hosted' ? (
        <button type="button" className="button primary" onClick={startHostedSignIn}>Sign in again</button>
      ) : (
        <Link to="/login" className="button">Back to sign in</Link>
      )}
    </main>
  );
}
