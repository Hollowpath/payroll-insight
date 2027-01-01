import { RESET_SIGN_IN_HELP } from '../passwordResetText';
import { useState, type FormEvent } from 'react';
import { Navigate } from 'react-router-dom';
import { ApiError } from '../api';
import { useAuth } from '../auth';
import { Field, AuthFrame } from '../components';
import { AuthLoading, AuthUnavailable, ProviderSignOut } from './SignInScreens';

export function LoginPage() {
  const { status, user, login, notice, startHostedSignIn } = useAuth();
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);

  // "/" resolves to the signed-in role's home page (Landing in App.tsx).
  if (user) return <Navigate to="/" replace />;
  // Until the backend has stated the mode, no sign-in UI is shown, and a failed discovery never selects the password form.
  if (status === 'loading') return <AuthLoading />;
  if (status === 'error') return <AuthUnavailable />;
  if (status === 'hosted') {
    return (
      <AuthFrame>
        <h1>Sign in</h1>
        {notice && (
          <p role="status" className="state">
            {notice}
          </p>
        )}
        <button type="button" className="button primary" onClick={startHostedSignIn}>Continue to sign in</button>
        <ProviderSignOut />
        <div className="muted" style={{ marginTop: 'var(--space-4)' }}>
          <p><strong>First time?</strong> Sign in with the temporary password your administrator gave you, or the one in your invitation email.</p>
          <p><strong>Forgot your password?</strong> Choose that option on the next screen.</p>
          <p>{RESET_SIGN_IN_HELP}</p>
        </div>
      </AuthFrame>
    );
  }

  async function submit(e: FormEvent) {
    e.preventDefault();
    if (!email.trim() || !password) {
      setError('Enter your email and password.');
      return;
    }
    setSubmitting(true);
    setError(null);
    try {
      await login(email, password);
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'Sign-in failed.');
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <AuthFrame>
      <h1>Sign in</h1>
      <p className="muted">
        Local demonstration with synthetic accounts only. There is no sign-up, invitation or password email.
      </p>
      {notice && (
        <p role="status" className="state">
          {notice}
        </p>
      )}
      <form onSubmit={submit} noValidate>
        <Field id="email" label="Email">
          <input id="email" type="email" autoComplete="username" value={email}
                 onChange={(e) => setEmail(e.target.value)} />
        </Field>
        <Field id="password" label="Password">
          <input id="password" type="password" autoComplete="current-password" value={password}
                 onChange={(e) => setPassword(e.target.value)} />
        </Field>
        {error && (
          <p role="alert" className="field-error">
            {error}
          </p>
        )}
        <button type="submit" className="button primary" disabled={submitting}>
          {submitting ? 'Signing in…' : 'Sign in'}
        </button>
      </form>
    </AuthFrame>
  );
}
