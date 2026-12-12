import { describe, expect, it } from 'vitest';
import { monthName, monthNames } from './months';

describe('month names for link labels', () => {
  it('names a wage month, with the year only when asked', () => {
    expect(monthName('2026-02')).toBe('February');
    expect(monthName('2026-12', true)).toBe('December 2026');
  });

  it('adds the year to both only when the two months are in different years', () => {
    expect(monthNames('2026-02', '2026-01')).toEqual(['February', 'January']);
    expect(monthNames('2027-01', '2026-12')).toEqual(['January 2027', 'December 2026']);
  });

  it('returns anything that is not a wage month exactly as given', () => {
    expect(monthName('2026-13')).toBe('2026-13');
    expect(monthName('soon')).toBe('soon');
  });
});
