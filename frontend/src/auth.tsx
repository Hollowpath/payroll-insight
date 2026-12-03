import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { api, ApiError, setAccessToken, setUnauthorizedHandler } from './api';
import { setHostedMode } from './http';
import { browser } from './navigation';
import type { Me } from './types';

/**
 * loading: asking the backend how users sign in (and, when hosted, who the session cookie belongs to).
 * error: that could not be determined; the UI offers a retry and NEVER falls back to a sign-in form.
 */
export type AuthStatus = 'loading' | 'error' | 'local' | 'hosted';

export const HOSTED_LOGIN_PATH = '/api/auth/hosted/login';
const SESSION_ENDED = 'Your session has ended. Please sign in again.';

interface AuthState {
  status: AuthStatus;
  user: Me | null;
  notice: string | null;
  /** Local mode only. */
  login: (email: string, password: string) => Promise<void>;
  /** Hosted mode: leaves the SPA for the backend, which redirects to the provider. Only ever called from a user action. */
  startHostedSignIn: () => void;
  logout: () => void;
  logoutError: string | null;
  loggingOut: boolean;
  /** Repeats mode discovery and session restore after a failure. */
  retry: () => void;
}

const AuthContext = createContext<AuthState | null>(null);

export function AuthProvider({ children }: { children: ReactNode }) {
  const [status, setStatus] = useState<AuthStatus>('loading');
  const [user, setUser] = useState<Me | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [logoutError, setLogoutError] = useState<string | null>(null);
  const [loggingOut, setLoggingOut] = useState(false);
  const [attempt, setAttempt] = useState(0);
  const userRef = useRef<Me | null>(null);
  userRef.current = user;

  // Mode discovery, then (hosted only) restoring the user from the session cookie. Local mode has no restore: the bearer token is
  // memory-only, so a reload signs out by design.
  useEffect(() => {
    let live = true;
    setStatus('loading');
    (async () => {
      try {
        const { mode } = await api.authMode();
        if (mode !== 'local' && mode !== 'hosted') throw new Error('unknown mode');
        setHostedMode(mode === 'hosted');
        if (mode === 'hosted') {
          try {
            const me = await api.sessionMe();
            if (live) setUser(me);
          } catch (e) {
            if (!(e instanceof ApiError && e.status === 401)) throw e;      // 401: simply not signed in
          }
        }
        if (live) setStatus(mode);
      } catch {
        if (live) setStatus('error');
      }
    })();
    return () => {
      live = false;
    };
  }, [attempt]);

  useEffect(() => {
    setUnauthorizedHandler(() => {
      if (!userRef.current) return;               // nobody was signed in: nothing ended
      setAccessToken(null);
      setUser(null);
      setNotice(SESSION_ENDED);
    });
    return () => setUnauthorizedHandler(null);
  }, []);

  const login = useCallback(async (email: string, password: string) => {
    const result = await api.login(email, password);
    setAccessToken(result.accessToken);
    setNotice(null);
    setUser(result.user);
  }, []);

  const startHostedSignIn = useCallback(() => browser.go(HOSTED_LOGIN_PATH), []);

  const logout = useCallback(() => {
    if (status !== 'hosted') {
      setAccessToken(null);
      setUser(null);
      return;
    }
    setLoggingOut(true);
    setLogoutError(null);
    api.hostedLogout().then(
      (result) => {
        // The server has revoked the session. Only now is local state cleared and the provider's logout page followed.
        setUser(null);
        setNotice(null);
        setLoggingOut(false);
        const target = providerLogoutTarget(result?.logoutUrl);
        if (target) browser.go(target);
      },
      (e: unknown) => {
        // Nothing was revoked (the backend rolls the sign-out back), so the user stays signed in and may retry.
        setLoggingOut(false);
        if (e instanceof ApiError && e.status === 401) return;       // already ended: the unauthorized handler handled it
        setLogoutError('Sign-out could not be completed. You are still signed in; please try again.');
      },
    );
  }, [status]);

  const retry = useCallback(() => setAttempt((n) => n + 1), []);

  const value = useMemo(
    () => ({ status, user, notice, login, startHostedSignIn, logout, logoutError, loggingOut, retry }),
    [status, user, notice, login, startHostedSignIn, logout, logoutError, loggingOut, retry],
  );
  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

/** Follows only an absolute https URL; anything else (missing, relative, javascript:) is ignored and the user lands on sign-in. */
function providerLogoutTarget(url: unknown): string | null {
  if (typeof url !== 'string') return null;
  try {
    return new URL(url).protocol === 'https:' ? url : null;
  } catch {
    return null;
  }
}

export function useAuth(): AuthState {
  const ctx = useContext(AuthContext);
  if (!ctx) throw new Error('useAuth must be used inside AuthProvider');
  return ctx;
}
