import { useEffect, useState } from 'react';
import { useAuth } from './auth';

function clock(ms: number): string {
  return new Date(ms).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
}

/**
 * The warning before a session ends, for either limit.
 * Idle: no activity for a while; "Stay signed in" is real activity and keeps the session going.
 * Absolute: the eight-hour limit ends the session whatever is done, so the person is told the time to finish and save, and that signing in
 * again is needed; there is nothing to click that would extend it.
 */
export function SessionWarningBanner() {
  const { sessionWarning, staySignedIn, serverNow } = useAuth();
  const [, setTick] = useState(0);
  const [busy, setBusy] = useState(false);
  useEffect(() => {
    if (!sessionWarning) return undefined;
    const id = setInterval(() => setTick((t) => t + 1), 1000);
    return () => clearInterval(id);
  }, [sessionWarning]);
  if (!sessionWarning) return null;
  const left = Math.max(0, sessionWarning.endsAt - serverNow());
  const minutes = Math.floor(left / 60000);
  const seconds = Math.floor((left % 60000) / 1000);
  const remaining = `${minutes}:${String(seconds).padStart(2, '0')}`;
  // The announced text never changes while the warning stands (a live region that ticks every second would be read out every second); the
  // running countdown sits beside it, hidden from assistive technology. The banner lives in the sticky header, so it stays in view while scrolling.
  if (sessionWarning.kind === 'absolute') {
    return (
      <div className="session-banner">
        <div role="alert">
          <p>
            For security, your session has a maximum length and will end at {clock(sessionWarning.endsAt)} whatever you do. Finish and save what you
            are doing; you will then need to sign in again.
          </p>
        </div>
        <span className="session-clock" aria-hidden="true">{remaining} left</span>
      </div>
    );
  }
  return (
    <div className="session-banner">
      <div role="alert">
        <p>
          You have been inactive for a while. You will be signed out at {clock(sessionWarning.endsAt)} unless you stay signed in.
          {sessionWarning.absoluteEndsAt !== undefined && (
            <>
              {' '}Separately, your session reaches its maximum length at {clock(sessionWarning.absoluteEndsAt)} and will end then whatever you do, so staying
              signed in only helps until then.
            </>
          )}
        </p>
      </div>
      <span className="session-clock" aria-hidden="true">{remaining} left</span>
      <button
        type="button"
        className="button primary"
        disabled={busy}
        onClick={() => {
          setBusy(true);
          void staySignedIn().finally(() => setBusy(false));
        }}
      >
        Stay signed in
      </button>
    </div>
  );
}
