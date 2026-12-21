import { useEffect, useState } from 'react';

/**
 * Only one header overlay (the navigation sheet, the notifications) is open at a time. Opening one announces its name; every other
 * overlay listening here closes itself.
 */
const EVENT = 'payroll-insight:overlay';

export function announceOverlay(name: string) {
  window.dispatchEvent(new CustomEvent(EVENT, { detail: name }));
}

export function useCloseOnOtherOverlay(name: string, close: () => void) {
  useEffect(() => {
    const on = (e: Event) => {
      if ((e as CustomEvent<string>).detail !== name) close();
    };
    window.addEventListener(EVENT, on);
    return () => window.removeEventListener(EVENT, on);
  }, [name, close]);
}

/** True while the media query matches. Without matchMedia (a test environment) it is false, so the wide layout is the default. */
export function useMediaQuery(query: string): boolean {
  const read = () => typeof window !== 'undefined' && typeof window.matchMedia === 'function' && window.matchMedia(query).matches;
  const [matches, setMatches] = useState(read);
  useEffect(() => {
    if (typeof window.matchMedia !== 'function') return undefined;
    const mq = window.matchMedia(query);
    const on = () => setMatches(mq.matches);
    on();
    mq.addEventListener('change', on);
    return () => mq.removeEventListener('change', on);
  }, [query]);
  return matches;
}
