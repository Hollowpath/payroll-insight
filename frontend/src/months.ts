/**
 * Plain month names for link and button labels. A wage month arrives as "2026-02"; the label is "February", or "February 2026" when the
 * year matters (two months in different years). A value that is not a wage month is returned as it was sent, never guessed.
 */
export function monthName(wageMonth: string, withYear = false): string {
  const match = /^(\d{4})-(0[1-9]|1[0-2])$/.exec(wageMonth);
  if (!match) return wageMonth;
  const name = new Date(Date.UTC(Number(match[1]), Number(match[2]) - 1, 1)).toLocaleString('en-GB', { month: 'long', timeZone: 'UTC' });
  return withYear ? `${name} ${match[1]}` : name;
}

/** Month names for two months, with the year on both only when they fall in different years. */
export function monthNames(a: string, b: string): [string, string] {
  const differ = a.slice(0, 4) !== b.slice(0, 4);
  return [monthName(a, differ), monthName(b, differ)];
}
