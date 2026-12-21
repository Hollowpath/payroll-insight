import { describe, expect, it } from 'vitest';
import { statusTone } from './components';

describe('statusTone', () => {
  it('is amber while something waits, green when done and red when refused; neutral otherwise', () => {
    expect(statusTone('PENDING')).toBe('badge-incomplete');
    expect(statusTone('ENTITLED')).toBe('badge-incomplete');
    expect(statusTone('APPROVED')).toBe('badge-supported');
    expect(statusTone('SCHEDULED')).toBe('badge-supported');
    expect(statusTone('REJECTED')).toBe('badge-unsupported');
    expect(statusTone('CANCELLED')).toBe('');
  });
});
