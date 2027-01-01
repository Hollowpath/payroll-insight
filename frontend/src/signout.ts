/**
 * The one thing remembered about a sign-out that was not confirmed, so that the warning survives a reload and reaches other tabs: the sign-in
 * marker it belongs to, and the marker written after it failed. Neither is secret or a credential (see attempt.ts), and nothing about the
 * account or payroll is stored. While the browser holds either marker the application shows the warning instead of restoring pages.
 */
export const SIGN_OUT_KEY = 'hrp-signout-unconfirmed';

export interface Unconfirmed {
  /** The marker of the sign-in being signed out. */
  from: string | null;
  /** The marker written after the failure; equal to `from` if none was. */
  to: string | null;
  /** The server refused a sign-out's CSRF token: the session in the browser is not the one it was for. Nothing more is sent for it. */
  stale?: boolean;
}

export function concerns(record: Unconfirmed, marker: string | null): boolean {
  return marker !== null && (marker === record.from || marker === record.to);
}

export function readUnconfirmed(): Unconfirmed | null {
  try {
    const value: unknown = JSON.parse(localStorage.getItem(SIGN_OUT_KEY) ?? 'null');
    if (!value || typeof value !== 'object') return null;
    const { from, to, stale } = value as Record<string, unknown>;
    return typeof from === 'string' && typeof to === 'string' ? { from, to, ...(stale === true && { stale }) } : null;
  } catch {
    return null;
  }
}

/** False if the browser would not keep it: the warning then lasts only as long as this page. */
export function saveUnconfirmed(record: Unconfirmed): boolean {
  try {
    localStorage.setItem(SIGN_OUT_KEY, JSON.stringify(record));
    return true;
  } catch {
    return false;
  }
}

/** Forgets the record. With `from`, only the record of that sign-in, so one tab cannot forget another's. */
export function clearUnconfirmed(from?: string | null): void {
  try {
    if (from !== undefined && readUnconfirmed()?.from !== from) return;
    localStorage.removeItem(SIGN_OUT_KEY);
  } catch {
    // Nothing was kept, so there is nothing to forget.
  }
}
