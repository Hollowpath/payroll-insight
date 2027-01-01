import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { api, ApiError, setAccessToken, setUnauthorizedHandler } from './api';
import { browserCanProtectSignIn, currentAttempt, locksAndStorageWork, newAttempt, replaceAttempt, withAttemptLock } from './attempt';
import { clearUnconfirmed, concerns, readUnconfirmed, saveUnconfirmed, SIGN_OUT_KEY, type Unconfirmed } from './signout';
import { isCsrfRefusal, csrfToken, pinAccount, recheckAccount, setAccountChangedHandler, setHostedMode, unpinAccount } from './http';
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
const SIGNED_OUT_PROBLEM_TYPE = 'urn:hrpayroll:problem:signed-out';
const NOTHING_TO_END_PROBLEM_TYPE = 'urn:hrpayroll:problem:nothing-to-end';
const ATTEMPT_CHANGED_PROBLEM_TYPE = 'urn:hrpayroll:problem:attempt-changed';
const SIGN_IN_COOKIE_BLOCKED = 'This browser did not keep a cookie that signing in needs. Allow cookies for this site, then try again.';
const PROVIDER_SIGN_OUT_FAILED = 'Sign-out of the sign-in service could not be started. Please try again.';
const SESSION_STILL_LIVE = 'You are still signed in to Payroll Insight here. To sign out, use Sign out in the account menu.';
const BROWSER_UNSUPPORTED = 'This browser cannot protect a sign-in. Allow cookies and site storage for this site, or use an up-to-date browser, then try again.';
const SESSION_ENDED_DURING_RESTORE = 'Your session ended before it could be restored here. Please sign in again.';

/**
 * How the browser keeps track of the session's two limits (the server enforces them; this only tells the person in time).
 * pollMs: how often the end times are read (never counts as activity). warnMs: how long before an end the warning appears.
 * reportMs: the least time between two reports of the person's own keyboard or pointer use, which is what keeps a form being filled in
 * (no requests) from timing out as idle. Mutable so tests can shorten them.
 */
export const sessionTiming = { pollMs: 30_000, warnMs: 5 * 60_000, reportMs: 5 * 60_000 };

/** How long a Sign out waits for its answer before it counts as not confirmed. Mutable so tests can shorten it. */
export const logoutTiming = { timeoutMs: 15_000 };

/**
 * A sign-out that the server has not confirmed. unconfirmed: it can be retried. retrying: a retry is on its way. superseded: a later Sign in
 * was started in this browser, so nothing more is sent for this one. unendable: the browser no longer holds what names the session.
 */
export interface SignOutProblem {
  state: 'unconfirmed' | 'retrying' | 'superseded' | 'unendable' | 'stale';
  /** False if the browser would not keep the warning for a reload. */
  remembered: boolean;
}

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
  /** Hosted mode: leaves for the email re-verification sign-in. Only ever called from a user action. */
  /** False if this browser cannot protect a new sign-in: nothing was started. */
  startStepUp: (url: string) => Promise<boolean>;
  logout: () => void;
  /** Hosted mode only: set while the session is about to end. */
  sessionWarning: SessionWarning | null;
  /** The person's own "Stay signed in": records activity now. Does nothing for the absolute limit. */
  staySignedIn: () => Promise<void>;
  /** The server's clock as the browser sees it, for showing the end time and a countdown. */
  serverNow: () => number;
  logoutError: string | null;
  loggingOut: boolean;
  /** Hosted mode: set while a sign-out is not confirmed. No page of the application is shown meanwhile. */
  signOutProblem: SignOutProblem | null;
  /** A live session that this browser cannot protect: no payroll page, only Sign out. */
  unsupportedSession: boolean;
  reopenApp: () => void;
  /** The person's own "Try sign-out again". */
  retrySignOut: () => void;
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
  const [signOutProblem, setSignOutProblem] = useState<SignOutProblem | null>(null);
  const [unsupportedSession, setUnsupportedSession] = useState(false);
  // The sign-in this tab is showing, and the sign-out it is still waiting to have confirmed.
  const pinnedAttempt = useRef<string | null>(null);
  const unconfirmed = useRef<Unconfirmed | null>(null);
  const retrying = useRef(false);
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
    retrying.current = false;
    setLoggingOut(false);
  }, []);

  /**
   * Shows the warning for an unconfirmed sign-out. With no token of its own, and the marker never replaced, this page could only send one
   * read now, which may belong to a newer session under the same marker: it offers no retry, only reopening the app.
   */
  const showUnconfirmed = useCallback((record: Unconfirmed) => {
    unconfirmed.current = record;
    // Asked of the cookie, not the record: the record is written first, so it names a new marker even when writing the cookie then failed.
    const tokenless = csrfToken() === null && currentAttempt() === record.from;
    setSignOutProblem({ state: record.stale || tokenless ? 'stale' : 'unconfirmed', remembered: true });
  }, []);

  /** The explicit choice that gives the warning up: the next load restores whoever is signed in, and sends no sign-out. */
  const reopenApp = useCallback(() => {
    const kept = readUnconfirmed();
    if (kept && !kept.stale && concerns(kept, currentAttempt()) && !saveUnconfirmed({ ...kept, stale: true })) clearUnconfirmed(kept.from);
    browser.reload();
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
          const marker = currentAttempt();      // read before asking, and compared after: the answer belongs to this sign-in only
          const stored = readUnconfirmed();
          // A stale warning blocks nothing on a fresh load: this is the reopening it asks for, and it shows who is signed in now.
          const record = stored?.stale ? null : stored;
          if (record && concerns(record, marker)) {
            // Nothing is restored: whatever the server would answer, it is not a confirmation.
            if (live) {
              showUnconfirmed(record);
              setStatus(mode);
            }
            return;
          }
          try {
            const me = await api.sessionMe();
            const since = readUnconfirmed();      // another tab may have clicked Sign out while this was on its way
            if (live && since && !since.stale && concerns(since, currentAttempt())) {
              showUnconfirmed(since);
              setStatus(mode);
              return;
            }
            if (live && currentAttempt() !== marker) {
              setAttempt((n) => n + 1);      // a Sign in was clicked meanwhile: this answer is for the earlier one, so ask again
              return;
            }
            if (live) {
              abandonLogout();
              restoringLiveSession.current = false;
              pinnedAttempt.current = marker;
              if (!browserCanProtectSignIn()) {
                // No payroll page in this browser. The session is real, so it is pinned enough to be signed out.
                pinAccount(me);
                setUnsupportedSession(true);
                setStatus(mode);
                return;
              }
              // A session under another marker is a newer sign-in: the old warning is over.
              if (since) clearUnconfirmed(since.from);
              unconfirmed.current = null;
              setSignOutProblem(null);
              pinAccount(me);
              setUser(me);
            }
          } catch (e) {
            if (!(e instanceof ApiError && e.status === 401)) throw e;      // 401: simply not signed in
            if (live && stored?.stale) clearUnconfirmed(stored.from);
            if (live && record) {
              unconfirmed.current = record;
              setSignOutProblem({ state: 'superseded', remembered: true });
            }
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
  }, [attempt, abandonLogout, showUnconfirmed]);

  useEffect(() => {
    setUnauthorizedHandler(() => {
      if (!userRef.current) return;               // nobody was signed in: nothing ended
      // Another tab's sign-out is not confirmed: "your session has ended" would claim more than is known.
      const record = pendingLogout.current ? null : readUnconfirmed();
      if (record && !record.stale && concerns(record, currentAttempt())) {
        showUnconfirmed(record);
        setUser(null);
        return;
      }
      setAccessToken(null);
      unpinAccount();
      setUser(null);
      setNotice(pendingLogout.current ? null : SESSION_ENDED);      // unanswered Sign out: its answer says what happened
    });
    return () => setUnauthorizedHandler(null);
  }, [showUnconfirmed]);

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

  // Hosted mode: another tab started or finished a sign-out.
  useEffect(() => {
    if (status !== 'hosted') return undefined;
    const changed = (event: StorageEvent) => {
      if (event.key !== SIGN_OUT_KEY || pendingLogout.current || retrying.current) return;
      const record = readUnconfirmed();
      if (record && concerns(record, currentAttempt())) {
        showUnconfirmed(record);
        // Marked stale elsewhere: this tab keeps no record, so it stays as it is until the person reopens it.
        if (record.stale) unconfirmed.current = null;
        setUser(null);
      } else if (!record && unconfirmed.current) {
        // A moved marker means a newer sign-in ended the warning: if that session is gone by the time it is asked for, say so.
        restoringLiveSession.current = !concerns(unconfirmed.current, currentAttempt());
        unconfirmed.current = null;
        setSignOutProblem(null);
        setAttempt((n) => n + 1);                  // ask again who is signed in, if anyone
      }
    };
    window.addEventListener('storage', changed);
    return () => window.removeEventListener('storage', changed);
  }, [status, showUnconfirmed]);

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

  /**
   * An email re-verification is a new sign-in under the same marker, so a late sign-out failure could not tell it apart. It is therefore
   * not started while a sign-out is unconfirmed; one started before the Sign out click is older, and the sign-out is meant to end it.
   */
  const startStepUp = useCallback(async (url: string) => {
    if (!browserCanProtectSignIn()) return false;
    return withAttemptLock(() => {
      const record = readUnconfirmed();
      if (record && !record.stale && concerns(record, currentAttempt())) {
        showUnconfirmed(record);
        setUser(null);
        return;
      }
      browser.go(url);
    });
  }, [showUnconfirmed]);

  const startHostedSignIn = useCallback(() => {
    if (!locksAndStorageWork()) {
      setNotice(BROWSER_UNSUPPORTED);      // blocked cookie writes are reported below, by the marker write itself
      return;
    }
    void withAttemptLock(() => {
      const attempt = newAttempt();      // on this click only, and before leaving: see attempt.ts
      if (!attempt) {
        setNotice(SIGN_IN_COOKIE_BLOCKED);
        return;                          // no new choice was made: a pending sign-out still finishes
      }
      newChoice();
      browser.go(`${HOSTED_LOGIN_PATH}?attempt=${attempt}`);
    }).then((locked) => {
      if (!locked) setNotice(BROWSER_UNSUPPORTED);
    });
  }, [newChoice]);

  const lookUpProvider = useCallback((expectedAttempt?: string | null) => {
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
    api.providerLogout(expectedAttempt).then(
      (result) => {
        if (mine !== latestChoice.current) return;
        settled();
        if (expectedAttempt && currentAttempt() !== expectedAttempt) return;       // a later Sign in was clicked meanwhile
        const target = providerLogoutTarget(result?.logoutUrl);
        if (target) browser.go(target);
        else setProviderSignOutError(PROVIDER_SIGN_OUT_FAILED);
      },
      (e: unknown) => {
        if (mine !== latestChoice.current) return;
        settled();
        if (e instanceof ApiError && e.status === 409 && e.type === ATTEMPT_CHANGED_PROBLEM_TYPE) return;      // a later sign-in: leave it be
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

  /** The click on the provider sign-out button: an explicit choice, so it names no particular sign-in. */
  const signOutOfProvider = useCallback(() => lookUpProvider(), [lookUpProvider]);

  /** The server has confirmed that the app session is over. Signing out of the provider is a separate step, which can fail on its own. */
  const confirmed = useCallback((record: Unconfirmed) => {
    const marker = currentAttempt();
    clearUnconfirmed(record.from);
    unconfirmed.current = null;
    setSignOutProblem(null);
    setUnsupportedSession(false);
    unpinAccount();
    setUser(null);
    setNotice(null);
    setLogoutError(null);
    // A later Sign in may be under way in another tab: then nothing more is done on behalf of the earlier one.
    return marker === record.from || concerns(record, marker);
  }, []);

  /** Sends one sign-out and sorts its answer. `expected` is set on a retry: see the server's X-Expected-Attempt. */
  const sendLogout = useCallback((record: Unconfirmed, expected: string | null, remembered: boolean) => {
    const mine = newChoice();
    abandonLogout();
    const attempted = new AbortController();
    pendingLogout.current = attempted;
    const limit = setTimeout(() => attempted.abort(), logoutTiming.timeoutMs);
    setLoggingOut(true);
    const finished = () => {
      clearTimeout(limit);
      if (pendingLogout.current !== attempted) return false;
      pendingLogout.current = null;
      retrying.current = false;
      setLoggingOut(false);
      return true;
    };
    api.hostedLogout(attempted.signal, expected).then(
      (result) => {
        if (!finished()) return;
        const still = confirmed(record);
        const target = providerLogoutTarget(result?.logoutUrl);
        // A background poll can bring up the sign-in screen first; if the person has chosen something there, stay with that.
        if (target && still && mine === latestChoice.current) browser.go(target);
      },
      (e: unknown) => {
        if (!finished()) return;
        if (e instanceof ApiError && e.status === 401 && e.type === SIGNED_OUT_PROBLEM_TYPE) {
          if (confirmed(record) && mine === latestChoice.current) lookUpProvider(currentAttempt());
          return;
        }
        if (isCsrfRefusal(e)) {
          // This page's token is not for the session now in the browser (a newer one, for example). Reading a fresh token and sending
          // again would end that session on an old click, so this sign-out is over: marked for every tab, or removed if it cannot be.
          const kept = readUnconfirmed();
          if (kept?.from === record.from && !saveUnconfirmed({ ...kept, stale: true })) clearUnconfirmed(record.from);
          unconfirmed.current = null;
          unpinAccount();
          setSignOutProblem({ state: 'stale', remembered: true });
          setUnsupportedSession(false);
          setUser(null);
          setNotice(null);
          return;
        }
        // The outcome is unknown, or nothing was ended. From here no page is shown until the server confirms.
        if (mine !== latestChoice.current) return;
        // The record is gone: another tab had this sign-out confirmed, or restored a newer sign-in. Either way nothing is stored or marked
        // again, and this tab never picks up another session by itself.
        const forgotten = remembered && !readUnconfirmed();
        if (forgotten && currentAttempt() === record.from) {
          unconfirmed.current = null;
          setSignOutProblem(null);
          unpinAccount();
          setUser(null);
          setNotice(null);
          return;
        }
        const state = forgotten || (e instanceof ApiError && e.status === 409 && e.type === ATTEMPT_CHANGED_PROBLEM_TYPE) ? 'superseded'
          : e instanceof ApiError && e.status === 401 && e.type === NOTHING_TO_END_PROBLEM_TYPE ? 'unendable' : 'unconfirmed';
        unconfirmed.current = record;
        setSignOutProblem({ state, remembered });
        setUnsupportedSession(false);
        setUser(null);
        setNotice(null);
        // Makes a reload, another tab, or an older sign-in still in flight unusable here; never over a later sign-in's marker.
        if (state === 'unconfirmed' && record.from && record.from === record.to) {
          replaceAttempt(record.from, (next) => {
            if (remembered && !readUnconfirmed()) return false;      // confirmed elsewhere since the check above
            const marked = { from: record.from, to: next };
            if (!saveUnconfirmed(marked)) return false;
            unconfirmed.current = marked;
            return true;
          });
        }
      },
    );
  }, [newChoice, abandonLogout, confirmed, lookUpProvider]);

  const logout = useCallback(() => {
    if (status !== 'hosted') {
      setAccessToken(null);
      setUser(null);
      return;
    }
    const record = { from: pinnedAttempt.current, to: pinnedAttempt.current };
    // Recorded before sending, so that leaving or reloading this page before the answer does not lose the warning. A tab left behind by a
    // later sign-in records nothing: the warning is not about that sign-in.
    const marker = currentAttempt();
    const remembered = record.from !== marker || (record.from !== null && saveUnconfirmed(record));
    setLogoutError(null);
    // Cookies are attached when a request leaves. If a later Sign in is clicked first, the server must do nothing. A tab already left
    // behind names nothing: its Sign out still signs the browser out.
    sendLogout(record, record.from === marker ? marker : null, remembered);
  }, [status, sendLogout]);

  const retrySignOut = useCallback(() => {
    const record = unconfirmed.current;
    if (!record || retrying.current || pendingLogout.current) return;
    const marker = currentAttempt();
    const kept = readUnconfirmed();
    // Another tab's sign-out was refused for its token; or this page would have to fetch a token that may be for a newer session: the
    // marker was never replaced, or the warning that kept a re-verification from starting is gone.
    const unguarded = csrfToken() === null && (marker === record.from || (signOutProblem?.remembered === true && kept?.from !== record.from));
    if (unguarded || (kept?.stale && kept.from === record.from)) {
      unconfirmed.current = null;
      setSignOutProblem({ state: 'stale', remembered: true });
      return;
    }
    // Without a marker of its own this sign-out cannot be told from a later one, unless the browser never had one to give.
    if (marker !== null ? !concerns(record, marker) : record.from !== null) {
      setSignOutProblem((p) => p && { ...p, state: 'superseded' });
      return;
    }
    retrying.current = true;
    setSignOutProblem((p) => p && { ...p, state: 'retrying' });
    void (async () => {
      // After a reload there is no CSRF token; a still-usable session gives one. A 401 here proves nothing, so the POST is sent anyway.
      if (csrfToken() === null) {
        const limited = new AbortController();
        const limit = setTimeout(() => limited.abort(), logoutTiming.timeoutMs);
        try {
          pinAccount(await api.sessionMe(limited.signal));
        } catch {
          // Sent regardless: only its answer can confirm the sign-out.
        } finally {
          clearTimeout(limit);
        }
      }
      sendLogout(record, marker, readUnconfirmed() !== null);
    })();
  }, [sendLogout, signOutProblem?.remembered]);

  const retry = useCallback(() => setAttempt((n) => n + 1), []);

  const value = useMemo(
    () => ({ status, user, accountChanged, notice, login, startHostedSignIn, startStepUp, logout, sessionWarning, staySignedIn, serverNow, logoutError, loggingOut, signOutProblem, unsupportedSession, reopenApp, retrySignOut, signOutOfProvider, providerSigningOut, providerSignOutError, sessionFoundLive, retry }),
    [status, user, accountChanged, notice, login, startHostedSignIn, startStepUp, logout, sessionWarning, staySignedIn, serverNow, logoutError, loggingOut, signOutProblem, unsupportedSession, reopenApp, retrySignOut, signOutOfProvider, providerSigningOut, providerSignOutError, sessionFoundLive, retry],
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
