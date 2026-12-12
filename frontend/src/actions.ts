import { useRef, useState } from 'react';
import { ApiError } from './http';
import { ActionKey, isUncertain } from './idempotency';
import { plainText } from './plainText';

/**
 * Runs one consequential action at a time with the right Idempotency-Key behaviour: one key per user action, reused when the
 * same action is retried after an uncertain result, a new one for a genuinely new action. The server's refusal message is
 * kept verbatim in `failure`.
 */
export function useGuardedAction() {
  const keys = useRef<ActionKey | null>(null);
  if (keys.current === null) keys.current = new ActionKey();
  const running = useRef(false);
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState<string | null>(null);
  const [uncertain, setUncertain] = useState(false);
  const [error, setError] = useState<unknown>(null);

  async function run(fingerprint: string, operation: (key: string) => Promise<unknown>): Promise<boolean> {
    if (running.current) return false;
    running.current = true;
    setBusy(true);
    setFailure(null);
    setUncertain(false);
    setError(null);
    try {
      await operation(keys.current!.keyFor(fingerprint));
      keys.current!.succeeded();
      return true;
    } catch (err) {
      keys.current!.failed(err);
      setFailure(err instanceof ApiError ? plainText(err.message) : 'Something went wrong.');
      setUncertain(isUncertain(err));
      setError(err);
      return false;
    } finally {
      running.current = false;
      setBusy(false);
    }
  }

  return { run, busy, failure, uncertain, error };
}

export const UNCERTAIN_NOTE =
  'The result of that request is not known. Trying again repeats the same request safely: it cannot be applied twice.';
