import { describe, expect, it } from 'vitest';
import { plainText } from './plainText';

describe('plainText', () => {
  it('drops internal decision codes from displayed server wording', () => {
    expect(plainText('closed before the run was Paid (D-81, D-84).')).toBe('closed before the run was Paid.');
    expect(plainText('The calendar is not complete under the D-60 rules for the company.')).toBe('The calendar is not complete under the payroll rules for the company.');
    expect(plainText('D-69: the year must be Draft')).toBe('the year must be Draft');
    expect(plainText('Tax residency is not declared (D-24)')).toBe('Tax residency is not declared');
    expect(plainText('No code here')).toBe('No code here');
    expect(plainText('uses D-99 somewhere')).toBe('uses a payroll rule somewhere');
  });
});
