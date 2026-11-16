/** The transport layer: one place for the bearer token, error mapping, JSON requests and Blob (file) downloads. */

/** A failed API call in the backend's single problem shape. */
export class ApiError extends Error {
  readonly status: number;
  readonly title: string;
  readonly fieldErrors: Record<string, string>;

  constructor(status: number, title: string, detail: string, fieldErrors: Record<string, string> = {}) {
    super(detail || title);
    this.status = status;
    this.title = title;
    this.fieldErrors = fieldErrors;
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

/**
 * Sends one request and returns the successful response. Every failure becomes an {@link ApiError}: a network failure
 * (status 0), and any non-2xx reply, whose problem-JSON body is read when there is one. A 401 while signed in also
 * signals the session handler. Both the JSON and the Blob paths go through here, so errors behave identically.
 */
async function send(path: string, init: RequestInit, accept: string): Promise<Response> {
  const headers = new Headers(init.headers);
  headers.set('Accept', accept);
  if (init.body) headers.set('Content-Type', 'application/json');
  if (accessToken) headers.set('Authorization', `Bearer ${accessToken}`);

  let response: Response;
  try {
    response = await fetch(`/api${path}`, { ...init, headers });
  } catch {
    throw new ApiError(0, 'Network error', 'The server could not be reached. Is the backend running?');
  }

  if (response.status === 401 && accessToken) {
    onUnauthorized?.();
  }
  if (!response.ok) {
    let body: { title?: string; detail?: string; errors?: Record<string, string> } = {};
    try {
      body = await response.json();
    } catch {
      /* non-JSON error body */
    }
    throw new ApiError(response.status, body.title ?? 'Request failed', body.detail ?? 'The request failed.', body.errors);
  }
  return response;
}

export async function request<T>(path: string, init: RequestInit = {}): Promise<T> {
  const response = await send(path, init, 'application/json');
  if (response.status === 204) return undefined as T;
  return (await response.json()) as T;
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
