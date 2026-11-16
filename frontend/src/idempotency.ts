import { ApiError } from './http';

/** True when the outcome of a request is not known: no reply at all (network failure) or a server-side failure. */
export function isUncertain(err: unknown): boolean {
  return !(err instanceof ApiError) || err.status === 0 || err.status >= 500;
}

/**
 * The Idempotency-Key of one user action. The same key is reused when that same action (same fingerprint: same inputs) is
 * retried after an uncertain result, so the server can replay it without repeating the change. After a success, or after a
 * definite refusal (a 4xx the server answered), the action is over: the next attempt is a new action with a new key. Changing
 * the inputs is also a new action.
 */
export class ActionKey {
  private current: { fingerprint: string; key: string } | null = null;

  keyFor(fingerprint: string): string {
    if (!this.current || this.current.fingerprint !== fingerprint) {
      this.current = { fingerprint, key: crypto.randomUUID() };
    }
    return this.current.key;
  }

  succeeded(): void {
    this.current = null;
  }

  failed(err: unknown): void {
    if (!isUncertain(err)) this.current = null;
  }
}
