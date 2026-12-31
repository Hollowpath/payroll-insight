import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { api, ApiError, setAccessToken, setUnauthorizedHandler } from './api';
import { newAttempt } from './attempt';
import { pinAccount, recheckAccount, setAccountChangedHandler, setHostedMode, unpinAccount } from './http';
import { browser } from './navigation';
import type { Me, SessionTiming } from './types';

/**
 * loading: asking the backend how users sign in (and, when hosted, who the session cookie belongs to).
 * error: that could not be determined; the UI offers a retry and NEVER falls back to a sign-in form.
 */
export type AuthStatus = 'loading' | 'error' | 'local' | 'hosted';

export const HOSTED_LOGIN_PATH = '/api/auth/hosted/login';
const SESSION_ENDED = 'Your session has ended. Please sign in again.';
const SESSION_LIVE_PROBLEM_TYPE = 'urn:hrpayroll:problem:session-live';
const SIGN_IN_COOKIE_BLOCKED = 'This browser did not keep a cookie that signing in needs. Allow cookies for this site, then try again.';
const PROVIDER_SIGN_OUT_FAILED = 'Sign-out of the sign-in service could not be started. Please try again.';
const SESSION_STILL_LIVE = 'You are still signed in to Payroll Insight here. To sign out, use Sign out in the account menu.';
const SESSION_ENDED_DURING_RESTORE = 'Your session ended before it could be restored here. Please sign in again.';

/**
 * How the browser keeps track of the session's two limits (the server enforces them; this only tells the person in time).
 * pollMs: how often the end times are read (never counts as activity). warnMs: how long before an end the warning appears.
 * reportMs: the least time between two reports of the person's own keyboard or pointer use, which is what keeps a form being filled in
 * (no requests) from timing out as idle. Mutable so tests can shorten them.
 */
export const sessionTiming = { pollMs: 30_000, warnMs: 5 * 60_000, reportMs: 5 * 60_000 };

/** idle: ends soon for lack of activity and "Stay signed in" prevents it. absolute: ends at the eight-hour limit whatever is done. */
export interface SessionWarning {
  kind: 'idle' | 'absolute';
  /** Epoch milliseconds on the server's clock. */
  endsAt: number;
  /** idle only: the absolute limit too, when it is also near, so both are explained. */
  absoluteEndsAt?: number;
}

interface AuthState {
  status: AuthStatus;
  user: Me | null;
  /** Hosted mode: another account is signed in in this browser. The app stays unmounted until the page is reloaded. */
  accountChanged: boolean;
  notice: string | null;
  /** Local mode only. */
  login: (email: string, password: string) => Promise<void>;
  /** Hosted mode: leaves the SPA for the backend, which redirects to the provider. Only ever called from a user action. */
  startHostedSignIn: () => void;
  logout: () => void;
  /** Hosted mode only: set while the session is about to end. */
  sessionWarning: SessionWarning | null;
  /** The person's own "Stay signed in": records activity now. Does nothing for the absolute limit. */
  staySignedIn: () => Promise<void>;
  /** The server's clock as the browser sees it, for showing the end time and a countdown. */
  serverNow: () => number;
  logoutError: string | null;
  loggingOut: boolean;
  /** Hosted mode: signs out of the sign-in service when there is no app session. Only ever called from a user action. */
  signOutOfProvider: () => void;
  providerSigningOut: boolean;
  providerSignOutError: string | null;
  /** Hosted mode: that request found a live app session, so the signed-in shell is being restored. */
  sessionFoundLive: boolean;
  /** Repeats mode discovery and session restore after a failure. */
  retry: () => void;
}

const AuthContext = createContext<AuthState | null>(null);

export function AuthProvider({ children }: { children: ReactNode }) {
  const [status, setStatus] = useState<AuthStatus>('loading');
  const [user, setUser] = useState<Me | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [accountChanged, setAccountChanged] = useState(false);
  const [logoutError, setLogoutError] = useState<string | null>(null);
  const [loggingOut, setLoggingOut] = useState(false);
  const [attempt, setAttempt] = useState(0);
  const [providerSigningOut, setProviderSigningOut] = useState(false);
  const [providerSignOutError, setProviderSignOutError] = useState<string | null>(null);
  const [sessionFoundLive, setSessionFoundLive] = useState(false);
  // Numbers the person's choices about leaving (sign in, sign out). An answer to an earlier choice never navigates, reports or restores.
  const latestChoice = useRef(0);
  const lookingUpProvider = useRef(false);
  // The unanswered hosted Sign out, if any. Once it is no longer the one held here, nothing it answers is acted on.
  const pendingLogout = useRef<AbortController | null>(null);
  // Set from a session-live answer until the restore it starts has found out whether there is still a session.
  const restoringLiveSession = useRef(false);
  const userRef = useRef<Me | null>(null);
  userRef.current = user;
  const [sessionWarning, setSessionWarning] = useState<SessionWarning | null>(null);
  const clockOffset = useRef(0);
  const stay = useRef<() => Promise<void>>(async () => undefined);
  const serverNow = useCallback(() => Date.now() + clockOffset.current, []);

  /**
   * Gives up on an unanswered Sign out, which belongs to an earlier session, so that its answer changes nothing on screen. In the
   * browser a late answer can only expire the proof cookies that request presented, each under its own sign-in's name, so it cannot
   * remove a newer sign-in's proof; sign-out never rewrites the start secret.
   */
  const abandonLogout = useCallback(() => {
    pendingLogout.current?.abort();
    pendingLogout.current = null;
    setLoggingOut(false);
  }, []);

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
            if (live) {
              abandonLogout();
              restoringLiveSession.current = false;
              pinAccount(me);
              setUser(me);
            }
          } catch (e) {
            if (!(e instanceof ApiError && e.status === 401)) throw e;      // 401: simply not signed in
            if (live && restoringLiveSession.current) {
              // The session that was reported as live is over: say that, not that the person is still signed in.
              restoringLiveSession.current = false;
              setLogoutError(null);
              setNotice(SESSION_ENDED_DURING_RESTORE);
            }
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
  }, [attempt, abandonLogout]);

  useEffect(() => {
    setUnauthorizedHandler(() => {
      if (!userRef.current) return;               // nobody was signed in: nothing ended
      setAccessToken(null);
      unpinAccount();
      setUser(null);
      setNotice(SESSION_ENDED);
    });
    return () => setUnauthorizedHandler(null);
  }, []);

  useEffect(() => {
    setAccountChangedHandler(() => {
      abandonLogout();
      setUser(null);
      setNotice(null);
      setLogoutError(null);
      setAccountChanged(true);
    });
    return () => setAccountChangedHandler(null);
  }, [abandonLogout]);

  // Hosted mode: on coming back to the page, ask who is signed in now, so a page left behind by another sign-in stops showing its data.
  useEffect(() => {
    if (status !== 'hosted' || !user) return undefined;
    const check = () => {
      if (document.visibilityState === 'hidden') return;
      recheckAccount().catch(() => undefined);      // a 401 is the shared handler's business; anything else is checked again next time
    };
    window.addEventListener('focus', check);
    window.addEventListener('pageshow', check);
    document.addEventListener('visibilitychange', check);
    return () => {
      window.removeEventListener('focus', check);
      window.removeEventListener('pageshow', check);
      document.removeEventListener('visibilitychange', check);
    };
  }, [status, user]);

  // Hosted mode: watch the two limits. The end times are read every pollMs with the background marker, so reading them never extends the session.
  // The person's own keyboard or pointer use is reported when it happens (at most once per reportMs), never queued and replayed later, because a long
  // form involves no requests and must not count as idle. Requests are numbered: an answer older than one already applied, or from an earlier sign-in,
  // is ignored, and a poll is never started while another is still in flight.
  useEffect(() => {
    if (status !== 'hosted' || !user) {
      setSessionWarning(null);
      stay.current = async () => undefined;
      return undefined;
    }
    let live = true;
    let idleEnd = 0;
    let absoluteEnd = 0;
    let issued = 0;
    let applied = 0;
    let polling = false;
    let reporting = false;
    let lastReport = Date.now();
    const evaluate = () => {
      const now = Date.now() + clockOffset.current;
      const idleSoon = idleEnd > 0 && idleEnd - now <= sessionTiming.warnMs;
      const absoluteSoon = absoluteEnd > 0 && absoluteEnd - now <= sessionTiming.warnMs;
      if (idleSoon && idleEnd < absoluteEnd) {
        // Inactivity ends it first: staying signed in helps, but only up to the absolute limit, which is also named when it is near.
        setSessionWarning({ kind: 'idle', endsAt: idleEnd, absoluteEndsAt: absoluteSoon ? absoluteEnd : undefined });
      } else if (absoluteSoon) {
        setSessionWarning({ kind: 'absolute', endsAt: absoluteEnd });
      } else {
        setSessionWarning(null);
      }
    };
    const run = async (read: () => Promise<SessionTiming>) => {
      const mine = ++issued;
      try {
        const t = await read();
        if (!live || mine < applied) return;      // another session's answer, or one older than what is already shown
        applied = mine;
        clockOffset.current = Date.parse(t.serverTime) - Date.now();
        idleEnd = Date.parse(t.idleExpiresAt);
        absoluteEnd = Date.parse(t.absoluteExpiresAt);
        evaluate();
      } catch {
        if (live) evaluate();      // a 401 is the shared handler's business; any other failure keeps the last known end times
      }
    };
    stay.current = () => run(() => api.sessionActivity());
    const tick = () => {
      if (polling) return;
      polling = true;
      void run(() => api.sessionTiming()).finally(() => {
        polling = false;
      });
    };
    const used = () => {
      if (reporting || Date.now() - lastReport < sessionTiming.reportMs) return;
      reporting = true;
      lastReport = Date.now();
      void run(() => api.sessionActivity()).finally(() => {
        reporting = false;
      });
    };
    const events = ['keydown', 'pointerdown', 'wheel', 'touchstart'] as const;
    events.forEach((e) => window.addEventListener(e, used, { passive: true }));
    tick();      // read the end times now, so a page opened close to an end warns at once instead of one poll later
    const timer = setInterval(tick, sessionTiming.pollMs);
    return () => {
      live = false;
      clearInterval(timer);
      events.forEach((e) => window.removeEventListener(e, used));
      stay.current = async () => undefined;
      setSessionWarning(null);
    };
  }, [status, user]);

  const staySignedIn = useCallback(() => stay.current(), []);

  const login = useCallback(async (email: string, password: string) => {
    const result = await api.login(email, password);
    setAccessToken(result.accessToken);
    setNotice(null);
    setUser(result.user);
  }, []);

  /** Supersedes whatever is pending, and unlocks the provider lookup so that it can be chosen again. */
  const newChoice = useCallback(() => {
    lookingUpProvider.current = false;
    setProviderSigningOut(false);
    return ++latestChoice.current;
  }, []);

  const startHostedSignIn = useCallback(() => {
    const attempt = newAttempt();      // on this click only, and before leaving: see attempt.ts
    if (!attempt) {
      setNotice(SIGN_IN_COOKIE_BLOCKED);
      return;                          // no new choice was made: a pending sign-out still finishes
    }
    newChoice();
    browser.go(`${HOSTED_LOGIN_PATH}?attempt=${attempt}`);
  }, [newChoice]);

  const signOutOfProvider = useCallback(() => {
    if (lookingUpProvider.current) return;
    const mine = newChoice();
    lookingUpProvider.current = true;
    setProviderSigningOut(true);
    setProviderSignOutError(null);
    setSessionFoundLive(false);
    const settled = () => {
      lookingUpProvider.current = false;
      setProviderSigningOut(false);
    };
    api.providerLogout().then(
      (result) => {
        if (mine !== latestChoice.current) return;
        settled();
        const target = providerLogoutTarget(result?.logoutUrl);
        if (target) browser.go(target);
        else setProviderSignOutError(PROVIDER_SIGN_OUT_FAILED);
      },
      (e: unknown) => {
        if (mine !== latestChoice.current) return;
        settled();
        if (e instanceof ApiError && e.status === 409 && e.type === SESSION_LIVE_PROBLEM_TYPE) {
          // Signed in again since this screen loaded (another tab, for example): show that session rather than leave it.
          abandonLogout();
          restoringLiveSession.current = true;
          setNotice(null);
          setLogoutError(SESSION_STILL_LIVE);
          setSessionFoundLive(true);
          setAttempt((n) => n + 1);
          return;
        }
        setProviderSignOutError(PROVIDER_SIGN_OUT_FAILED);
      },
    );
  }, [newChoice, abandonLogout]);

  const logout = useCallback(() => {
    if (status !== 'hosted') {
      setAccessToken(null);
      setUser(null);
      return;
    }
    const mine = newChoice();
    abandonLogout();
    const attempted = new AbortController();
    pendingLogout.current = attempted;
    setLoggingOut(true);
    setLogoutError(null);
    api.hostedLogout(attempted.signal).then(
      (result) => {
        if (pendingLogout.current !== attempted) return;
        pendingLogout.current = null;
        // The server has revoked the session. Only now is local state cleared and the provider's logout page followed.
        unpinAccount();
        setUser(null);
        setNotice(null);
        setLoggingOut(false);
        const target = providerLogoutTarget(result?.logoutUrl);
        // A background poll can bring up the sign-in screen first; if the person has chosen something there, stay with that.
        if (target && mine === latestChoice.current) browser.go(target);
      },
      (e: unknown) => {
        if (pendingLogout.current !== attempted) return;
        pendingLogout.current = null;
        // The outcome is unknown: a lost response can follow a completed sign-out. The view is kept so the person can retry.
        setLoggingOut(false);
        if (mine !== latestChoice.current) return;
        if (e instanceof ApiError && e.status === 401) {
          // Already over here (the unauthorized handler cleared it), but the person asked to sign out: finish at the sign-in service.
          signOutOfProvider();
          return;
        }
        setLogoutError('Sign-out could not be confirmed. Please try again.');
      },
    );
  }, [status, newChoice, abandonLogout, signOutOfProvider]);

  const retry = useCallback(() => setAttempt((n) => n + 1), []);

  const value = useMemo(
    () => ({ status, user, accountChanged, notice, login, startHostedSignIn, logout, sessionWarning, staySignedIn, serverNow, logoutError, loggingOut, signOutOfProvider, providerSigningOut, providerSignOutError, sessionFoundLive, retry }),
    [status, user, accountChanged, notice, login, startHostedSignIn, logout, sessionWarning, staySignedIn, serverNow, logoutError, loggingOut, signOutOfProvider, providerSigningOut, providerSignOutError, sessionFoundLive, retry],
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
