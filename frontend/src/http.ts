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

// Hosted mode: the session is an HttpOnly same-origin cookie the script never sees. No bearer token is ever attached, and the
// CSRF token (a readable cookie) is echoed in a header on unsafe requests. Nothing is written to browser storage in either mode.
let hosted = false;

export function setHostedMode(on: boolean): void {
  hosted = on;
}

const CSRF_COOKIE = 'XSRF-TOKEN';
const CSRF_HEADER = 'X-XSRF-TOKEN';

/** The current CSRF token, read fresh from the cookie on every call (the server rotates it at sign-in). */
export function csrfToken(): string | null {
  for (const part of document.cookie.split(';')) {
    const eq = part.indexOf('=');
    if (eq > 0 && part.slice(0, eq).trim() === CSRF_COOKIE) {
      const value = part.slice(eq + 1).trim();
      try {
        return value ? decodeURIComponent(value) : null;
      } catch {
        return null;
      }
    }
  }
  return null;
}

const SAFE_METHODS = new Set(['GET', 'HEAD', 'OPTIONS']);

/** The backend's stable problem type for a refused CSRF token (see HostedSessionFilter.CSRF_PROBLEM_TYPE). */
export const CSRF_PROBLEM_TYPE = 'urn:hrpayroll:problem:csrf-refused';

/** A 403 the server gave because the CSRF token check failed: the session may still be valid, so it is not "signed out". */
export function isCsrfRefusal(error: unknown): boolean {
  return error instanceof ApiError && error.status === 403 && error.type === CSRF_PROBLEM_TYPE;
}

/**
 * Sends one request and returns the successful response. Every failure becomes an {@link ApiError}: a network failure
 * (status 0), and any non-2xx reply, whose problem-JSON body is read when there is one. A 401 while signed in also
 * signals the session handler. Both the JSON and the Blob paths go through here, so errors behave identically.
 * A request the caller has aborted (init.signal) never signals the session handler, even if its answer arrived first.
 */
async function send(path: string, init: RequestInit, accept: string): Promise<Response> {
  const headers = new Headers(init.headers);
  headers.set('Accept', accept);
  if (init.body) headers.set('Content-Type', 'application/json');
  if (hosted) {
    if (!SAFE_METHODS.has((init.method ?? 'GET').toUpperCase())) {
      const token = csrfToken();
      if (token) headers.set(CSRF_HEADER, token);
    }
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
  if (init.signal?.aborted) throw new ApiError(0, 'Request abandoned', 'This request was abandoned.');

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
    // After a hosted rehearsal's end the server refuses every business operation with a 503; say so in plain words.
    if (response.status === 503 && body.title === 'Rehearsal ended') {
      throw new ApiError(503, 'Session period ended', 'This environment is no longer accepting changes or payroll actions, so this action was not completed.');
    }
    throw new ApiError(response.status, body.title ?? 'Request failed', body.detail ?? 'The request failed.', body.errors, typeof body.type === 'string' ? body.type : null);
  }
  return response;
}

export async function request<T>(path: string, init: RequestInit = {}): Promise<T> {
  const response = await send(path, init, 'application/json');
  if (response.status === 204) return undefined as T;
  return (await response.json()) as T;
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
  const response = await send(path, init, accept);
  const blob = await response.blob();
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
