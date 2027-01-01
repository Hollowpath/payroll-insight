/**
 * The sign-in marker: a random value written on each click of Sign in, BEFORE the browser leaves. The server only reads it, and every
 * session and pending sign-in is bound to the value of its own click, so after a later click this browser no longer matches an earlier one,
 * even if that later request never reaches the server.
 *
 * That refusal is browser-side, NOT revocation: if the server did not hear of the click, the earlier session stays live there (an earlier
 * callback can even still create one), and putting the earlier value back into the browser makes it work again until it expires or a
 * request that reaches the server ends it. The value is not a secret and not a credential: it authenticates nothing without the HttpOnly
 * cookies. Nothing here ever restores an earlier value. A Sign in click writes it, and so does a sign-out whose outcome is unknown, but
 * only over the very value that sign-out belongs to (see replaceAttempt and signout.ts).
 */
export const ATTEMPT_COOKIE = '__Host-hrp_attempt';
const ATTEMPT_LOCK = 'hrp-attempt';
const PROBE_KEY = 'hrp-probe';
const PROBE_COOKIE = '__Host-hrp_probe';
/** Longer than a session and the sign-in before it, so it never runs out first. */
const MAX_AGE_SECONDS = 86_400;

/**
 * What the protections here need from the browser besides cookies: the lock the marker writers take, and storage that keeps a value (an
 * unconfirmed sign-out is remembered and shared through it). Asked at each use, because storage settings can change under an open page.
 */
export function locksAndStorageWork(): boolean {
  if (!navigator.locks) return false;
  try {
    localStorage.setItem(PROBE_KEY, '1');
    const kept = localStorage.getItem(PROBE_KEY) === '1';
    localStorage.removeItem(PROBE_KEY);
    return kept;
  } catch {
    return false;
  }
}

/** All of the above, and a script-written cookie (the marker is one). */
export function browserCanProtectSignIn(): boolean {
  if (!locksAndStorageWork()) return false;
  const probe = `${PROBE_COOKIE}=1; Path=/; SameSite=Strict; Secure`;
  document.cookie = `${probe}; Max-Age=60`;
  const kept = document.cookie.split('; ').includes(`${PROBE_COOKIE}=1`);
  document.cookie = `${probe}; Max-Age=0`;
  return kept;
}

/** The marker the browser holds now, or null if it holds none (or more than one). */
export function currentAttempt(): string | null {
  const held = document.cookie.split('; ').filter((c) => c.startsWith(`${ATTEMPT_COOKIE}=`));
  return held.length === 1 ? held[0].slice(ATTEMPT_COOKIE.length + 1) : null;
}

/**
 * Runs `work` while no other tab of this application is writing the marker. Without the Web Locks API it runs at once: enough for a click,
 * but not for replaceAttempt, which then does nothing. False if the browser refused the lock, and `work` did not run.
 */
export async function withAttemptLock(work: () => void): Promise<boolean> {
  if (!navigator.locks) {
    work();
    return true;
  }
  let ran = false;
  try {
    await navigator.locks.request(ATTEMPT_LOCK, () => {
      ran = true;
      work();
    });
  } catch (e) {
    if (ran) throw e;
    return false;
  }
  return true;
}

/**
 * Writes a new marker ONLY over `expected`, so that a later Sign in, in any tab, is never overwritten. Reading and writing a cookie is not
 * one step, so this holds the lock every writer takes; without that lock nothing is written. `beforeWrite` records the new value first, so
 * that no tab can see the marker change before the reason for it; if it cannot, nothing is written.
 */
export function replaceAttempt(expected: string, beforeWrite: (next: string) => boolean): void {
  if (!navigator.locks) return;
  void withAttemptLock(() => {
    if (currentAttempt() !== expected) return;
    const next = randomValue();
    if (beforeWrite(next)) write(next);
  });
}

/** Writes a new marker and reads it back: null if the browser did not keep it (the caller must then not navigate). */
export function newAttempt(): string | null {
  const value = randomValue();
  return write(value) ? value : null;
}

function randomValue(): string {
  const bytes = crypto.getRandomValues(new Uint8Array(32));
  return btoa(String.fromCharCode(...bytes)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

function write(value: string): boolean {
  document.cookie = `${ATTEMPT_COOKIE}=${value}; Path=/; Max-Age=${MAX_AGE_SECONDS}; SameSite=Strict; Secure`;
  return currentAttempt() === value;
}
