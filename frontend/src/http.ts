/** The transport layer: one place for the bearer token, error mapping, JSON requests and Blob (file) downloads. */

/** A failed API call in the backend's single problem shape. */
export class ApiError extends Error {
  readonly status: number;
  readonly title: string;
  readonly fieldErrors: Record<string, string>;
  /** The problem's stable machine-readable type (a URN), when the server gave one. Decisions key on this, never on the text. */
  readonly type: string | null;

  constructor(status: number, title: string, detail: string, fieldErrors: Record<string, string> = {}, type: string | null = null) {
    super(detail || title);
    this.status = status;
    this.title = title;
    this.fieldErrors = fieldErrors;
    this.type = type;
  }
}

// The bearer token lives only in memory: it is not written to local/session storage and is lost on reload.
let accessToken: string | null = null;
let onUnauthorized: (() => void) | null = null;

export function setAccessToken(token: string | null): void {
  accessToken = token;
}

export function setUnauthorizedHandler(handler: (() => void) | null): void {
  onUnauthorized = handler;
}

// Hosted mode: the session is an HttpOnly same-origin cookie the script never sees. No bearer token is ever attached. The page is bound
// to the account it is showing: that account's id and CSRF token come from /auth/me, live only in memory, and travel on every
// authenticated request, so the server refuses the request if the browser's cookie now belongs to someone else. Nothing is written to
// browser storage in either mode.
let hosted = false;

interface Binding {
  userId: string;
  csrf: string | null;
}
let binding: Binding | null = null;
// Changes whenever the identity this page acts as changes. A reply to a request started before that is discarded.
let epoch = 0;
// Set once another account is found in this browser. Nothing more is sent: only a full reload of the page gets out of it.
let blocked = false;
let onAccountChanged: (() => void) | null = null;

export function setHostedMode(on: boolean): void {
  if (on === hosted) return;
  hosted = on;
  binding = null;
  blocked = false;
  epoch++;
}

/** Binds the page to the account it is about to show. Only for a restore or sign-in, never for a background re-check. */
export function pinAccount(me: { userId: string; csrfToken?: string }): void {
  binding = { userId: me.userId, csrf: me.csrfToken ?? null };
  epoch++;
}

/** Signed out. Replies still on the way are not discarded: the answer to Sign out may follow the news that the session is over. */
export function unpinAccount(): void {
  binding = null;
}

export function setAccountChangedHandler(handler: (() => void) | null): void {
  onAccountChanged = handler;
}

const EXPECTED_ACCOUNT_HEADER = 'X-Expected-Account';
const CSRF_HEADER = 'X-XSRF-TOKEN';

/** The pinned CSRF token, if any. */
export function csrfToken(): string | null {
  return binding?.csrf ?? null;
}

const SAFE_METHODS = new Set(['GET', 'HEAD', 'OPTIONS']);
/** The paths the server does not bind to an account: they say who is signed in, or work without a session. */
const UNBOUND_PATHS = /^\/(auth\/(me|mode)$|auth\/hosted\/|health)/;

/** The backend's stable problem type for a refused CSRF token (see HostedSessionFilter.CSRF_PROBLEM_TYPE). */
export const CSRF_PROBLEM_TYPE = 'urn:hrpayroll:problem:csrf-refused';
/** The session in this browser belongs to another account than the one the request named. */
export const ACCOUNT_CHANGED_PROBLEM_TYPE = 'urn:hrpayroll:problem:account-changed';

/** A 403 the server gave because the CSRF token check failed: the session may still be valid, so it is not "signed out". */
export function isCsrfRefusal(error: unknown): boolean {
  return error instanceof ApiError && error.status === 403 && error.type === CSRF_PROBLEM_TYPE;
}

const abandoned = () => new ApiError(0, 'Request abandoned', 'This request was abandoned.');
const accountChanged = () =>
  new ApiError(409, 'Account changed', 'A different account is signed in in this browser.', {}, ACCOUNT_CHANGED_PROBLEM_TYPE);

function discardIfStale(started: number): void {
  if (started !== epoch) throw abandoned();
}

function block(): void {
  if (blocked) return;
  blocked = true;
  binding = null;
  epoch++;
  onAccountChanged?.();
}

/**
 * Asks who is signed in now and blocks the page if it is not the pinned account. It adopts nothing from the answer, and it does not
 * count as activity.
 */
export async function recheckAccount(): Promise<void> {
  const pin = binding;
  if (!hosted || !pin) return;
  const me = await request<{ userId: string }>('/auth/me', background());
  if (binding === pin && me.userId !== pin.userId) block();
}

/**
 * After a refused CSRF token: reads it again and returns only if the same account is still signed in, so that the request may be sent
 * once more. It throws for another account.
 */
async function refreshCsrfToken(pin: Binding, started: number, refusal: ApiError): Promise<void> {
  let me: { userId: string; csrfToken?: string };
  try {
    me = await request('/auth/me', background());
  } catch (e) {
    discardIfStale(started);
    throw e instanceof ApiError && e.status === 401 ? e : refusal;
  }
  discardIfStale(started);
  if (me.userId !== pin.userId) {
    block();
    throw accountChanged();
  }
  if (binding !== pin) throw refusal;
  pin.csrf = me.csrfToken ?? null;
}

/**
 * Sends one request and returns the successful response. Every failure becomes an {@link ApiError}: a network failure
 * (status 0), and any non-2xx reply, whose problem-JSON body is read when there is one. A 401 while signed in also
 * signals the session handler. Both the JSON and the Blob paths go through here, so errors behave identically.
 * A request the caller has aborted (init.signal), or one started under a previous identity, never signals a handler, even if
 * its answer arrived first.
 */
async function send(path: string, init: RequestInit, accept: string, mayRetry = true): Promise<Response> {
  if (blocked) throw accountChanged();
  const started = epoch;
  const pin = hosted ? binding : null;
  const headers = new Headers(init.headers);
  headers.set('Accept', accept);
  if (init.body) headers.set('Content-Type', 'application/json');
  if (hosted) {
    if (pin && !UNBOUND_PATHS.test(path)) headers.set(EXPECTED_ACCOUNT_HEADER, pin.userId);
    if (pin?.csrf && !SAFE_METHODS.has((init.method ?? 'GET').toUpperCase())) headers.set(CSRF_HEADER, pin.csrf);
  } else if (accessToken) {
    headers.set('Authorization', `Bearer ${accessToken}`);
  }

  let response: Response;
  try {
    response = await fetch(`/api${path}`, { ...init, headers, credentials: 'same-origin' });
  } catch {
    throw new ApiError(0, 'Network error', 'The server could not be reached. Check your connection and try again.');
  }

  // An answer to an abandoned request says nothing about the session there is now.
  if (init.signal?.aborted) throw abandoned();
  discardIfStale(started);

  // Only a 401 ends a session; the handler decides whether anyone was signed in (the first /auth/me of a page load is a normal 401).
  if (response.status === 401 && (hosted || accessToken)) {
    onUnauthorized?.();
  }
  if (!response.ok) {
    let body: { type?: string; title?: string; detail?: string; errors?: Record<string, string> } = {};
    try {
      body = await response.json();
    } catch {
      /* non-JSON error body */
    }
    discardIfStale(started);
    // After a hosted rehearsal's end the server refuses every business operation with a 503; say so in plain words.
    if (response.status === 503 && body.title === 'Rehearsal ended') {
      throw new ApiError(503, 'Session period ended', 'This environment is no longer accepting changes or payroll actions, so this action was not completed.');
    }
    const error = new ApiError(response.status, body.title ?? 'Request failed', body.detail ?? 'The request failed.', body.errors, typeof body.type === 'string' ? body.type : null);
    if (pin && response.status === 409 && error.type === ACCOUNT_CHANGED_PROBLEM_TYPE) {
      block();
    } else if (pin && mayRetry && binding === pin && isCsrfRefusal(error)) {
      await refreshCsrfToken(pin, started, error);
      if (init.signal?.aborted) throw abandoned();
      return send(path, init, accept, false);
    }
    throw error;
  }
  return response;
}

/** `resendAfterCsrfRefusal: false` for a request that must only ever act on the session whose token this page already holds. */
export async function request<T>(path: string, init: RequestInit = {}, { resendAfterCsrfRefusal = true } = {}): Promise<T> {
  const started = epoch;
  const response = await send(path, init, 'application/json', resendAfterCsrfRefusal);
  if (response.status === 204) return undefined as T;
  const body = (await response.json()) as T;
  discardIfStale(started);
  return body;
}

/**
 * Marks a request as a periodic check the person did not make. The server still authenticates it but does NOT count it as activity, so
 * background polling can never keep an abandoned session alive (see HostedSessionFilter.BACKGROUND_HEADER). Safe methods only.
 */
export const BACKGROUND_HEADER = 'X-Background-Poll';

export function background(init: RequestInit = {}): RequestInit {
  const headers = new Headers(init.headers);
  headers.set(BACKGROUND_HEADER, '1');
  return { ...init, headers };
}

/** A downloaded file: its bytes, the type the server declared and the file name it suggested (sanitized), if any. */
export interface Downloaded {
  blob: Blob;
  contentType: string;
  filename: string | null;
}

/** Reads the suggested file name from Content-Disposition, keeping only the last path segment. */
export function filenameFrom(disposition: string | null): string | null {
  if (!disposition) return null;
  const match = /filename\*?=(?:UTF-8'')?"?([^";]+)"?/i.exec(disposition);
  if (!match) return null;
  let name = match[1].trim();
  try {
    name = decodeURIComponent(name);
  } catch {
    /* keep the raw value */
  }
  const last = name.split(/[\\/]/).pop()?.trim() ?? '';
  return last === '' || last === '.' || last === '..' ? null : last;
}

/** A binary or text download (CSV now, PDF later). Errors arrive as the same {@link ApiError} as for JSON. */
export async function requestBlob(path: string, init: RequestInit = {}, accept = '*/*'): Promise<Downloaded> {
  const started = epoch;
  const response = await send(path, init, accept);
  const blob = await response.blob();
  discardIfStale(started);
  return {
    blob,
    contentType: response.headers.get('Content-Type') ?? blob.type,
    filename: filenameFrom(response.headers.get('Content-Disposition')),
  };
}

export const json = (value: unknown): RequestInit => ({ body: JSON.stringify(value) });

/**
 * Adds an Idempotency-Key (the server replays a repeated request without repeating the change). Callers that can retry pass the
 * key of the action (see ActionKey); a call with no key gets a fresh one.
 */
export function idempotent(init: RequestInit = {}, key: string = crypto.randomUUID()): RequestInit {
  const headers = new Headers(init.headers);
  headers.set('Idempotency-Key', key);
  return { ...init, headers };
}
