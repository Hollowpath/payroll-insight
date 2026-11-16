import { describe, expect, it } from 'vitest';
import { ApiError } from './http';
import { ActionKey, isUncertain } from './idempotency';

describe('ActionKey', () => {
  it('reuses the key for the same action retried after an uncertain result, and uses a new one after a success', () => {
    const keys = new ActionKey();
    const first = keys.keyFor('approve|2026-01|2');
    keys.failed(new ApiError(0, 'Network error', 'offline'));
    expect(keys.keyFor('approve|2026-01|2')).toBe(first);
    keys.failed(new ApiError(503, 'Unavailable', 'try later'));
    expect(keys.keyFor('approve|2026-01|2')).toBe(first);
    keys.failed(new TypeError('unknown'));
    expect(keys.keyFor('approve|2026-01|2')).toBe(first);
    keys.succeeded();
    expect(keys.keyFor('approve|2026-01|2')).not.toBe(first);
  });

  it('uses a new key after a definite refusal and when the inputs change', () => {
    const keys = new ActionKey();
    const first = keys.keyFor('reopen|2026-01|reason A');
    keys.failed(new ApiError(409, 'Conflict', 'Not allowed.'));
    const second = keys.keyFor('reopen|2026-01|reason A');
    expect(second).not.toBe(first);
    expect(keys.keyFor('reopen|2026-01|reason B')).not.toBe(second);
  });
});

describe('isUncertain', () => {
  it('is true for no reply and server failures only', () => {
    expect(isUncertain(new ApiError(0, 'Network error', ''))).toBe(true);
    expect(isUncertain(new ApiError(500, 'x', ''))).toBe(true);
    expect(isUncertain(new ApiError(502, 'x', ''))).toBe(true);
    expect(isUncertain(new Error('x'))).toBe(true);
    for (const status of [400, 401, 403, 404, 409, 422]) expect(isUncertain(new ApiError(status, 'x', ''))).toBe(false);
  });
});
