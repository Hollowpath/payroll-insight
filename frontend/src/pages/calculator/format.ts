/** Display helpers. Money stays the server's decimal string: nothing here parses it into a number or computes with it. */

export const UNAVAILABLE = 'Not available';

const DECIMAL = /^([+-]?)(\d+)(\.\d+)?$/;

/** "1234567.50" -> "RM 1,234,567.50", "-12.00" -> "-RM 12.00". Anything unexpected is shown as sent. */
export function rm(value: string | null): string {
  if (value === null) return UNAVAILABLE;
  const match = DECIMAL.exec(value);
  if (!match) return value;
  const [, sign, whole, fraction = ''] = match;
  return `${sign}RM ${whole.replace(/\B(?=(\d{3})+(?!\d))/g, ',')}${fraction}`;
}

export type Direction = 'up' | 'down' | 'same' | 'unknown';

/** Read from the server's signed string, never worked out from two amounts. */
export function direction(change: string | null): Direction {
  if (change === null) return 'unknown';
  if (!/[1-9]/.test(change)) return 'same';
  return change.startsWith('-') ? 'down' : 'up';
}

/** The words carry the direction, so the sign is dropped ("-RM 1.00 lower" would say it twice). */
const unsigned = (change: string | null) => change?.replace(/^[+-]/, '') ?? null;

/** The change in words and a symbol, so that colour is never the only cue. */
export function changeText(change: string | null): string {
  switch (direction(change)) {
    case 'up':
      return `▲ ${rm(unsigned(change))} higher`;
    case 'down':
      return `▼ ${rm(unsigned(change))} lower`;
    case 'same':
      return 'No change';
    default:
      return UNAVAILABLE;
  }
}

/** The month the page opens on: today's month while it is 2026, otherwise the nearest month of 2026. */
export function defaultMonth(today: Date): string {
  const year = today.getFullYear();
  if (year < 2026) return '2026-01';
  if (year > 2026) return '2026-12';
  return `2026-${String(today.getMonth() + 1).padStart(2, '0')}`;
}

export const MONTHS = Array.from({ length: 12 }, (_, i) => `2026-${String(i + 1).padStart(2, '0')}`);
