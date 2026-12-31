/**
 * The sign-in marker: a random value written on each click of Sign in, BEFORE the browser leaves. The server only reads it, and every
 * session and pending sign-in is bound to the value of its own click, so after a later click this browser no longer matches an earlier one,
 * even if that later request never reaches the server.
 *
 * That refusal is browser-side, NOT revocation: if the server did not hear of the click, the earlier session stays live there (an earlier
 * callback can even still create one), and putting the earlier value back into the browser makes it work again until it expires or a
 * request that reaches the server ends it. The value is not a secret and not a credential: it authenticates nothing without the HttpOnly
 * cookies. Nothing here ever restores an earlier value, and nothing but a click writes it.
 */
export const ATTEMPT_COOKIE = '__Host-hrp_attempt';
/** Longer than a session and the sign-in before it, so it never runs out first. */
const MAX_AGE_SECONDS = 86_400;

/** Writes a new marker and reads it back: null if the browser did not keep it (the caller must then not navigate). */
export function newAttempt(): string | null {
  const bytes = crypto.getRandomValues(new Uint8Array(32));
  const value = btoa(String.fromCharCode(...bytes)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  document.cookie = `${ATTEMPT_COOKIE}=${value}; Path=/; Max-Age=${MAX_AGE_SECONDS}; SameSite=Strict; Secure`;
  const kept = document.cookie.split('; ').filter((c) => c.startsWith(`${ATTEMPT_COOKIE}=`));
  return kept.length === 1 && kept[0] === `${ATTEMPT_COOKIE}=${value}` ? value : null;
}
