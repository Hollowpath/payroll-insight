import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiError, filenameFrom, idempotent, request, requestBlob, setAccessToken, setUnauthorizedHandler } from './http';
import { saveDownloaded } from './download';

const problem = (status: number, body: unknown) =>
  new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/problem+json' } });

beforeEach(() => setAccessToken(null));
afterEach(() => {
  vi.unstubAllGlobals();
  setUnauthorizedHandler(null);
});

describe('request (JSON)', () => {
  it('sends the bearer token and JSON headers and parses the body', async () => {
    const fetchMock = vi.fn(async () => new Response(JSON.stringify({ ok: true }), { status: 200 }));
    vi.stubGlobal('fetch', fetchMock);
    setAccessToken('t0k');
    await expect(request('/x', { method: 'POST', body: '{}' })).resolves.toEqual({ ok: true });
    const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit];
    const headers = new Headers(init.headers);
    expect(url).toBe('/api/x');
    expect(headers.get('Authorization')).toBe('Bearer t0k');
    expect(headers.get('Accept')).toBe('application/json');
    expect(headers.get('Content-Type')).toBe('application/json');
  });

  it('maps a problem response, a non-JSON error body and a network failure to ApiError', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => problem(409, { title: 'Conflict', detail: 'Not ready.', errors: { month: 'Bad.' } })));
    await expect(request('/x')).rejects.toMatchObject({ status: 409, message: 'Not ready.', fieldErrors: { month: 'Bad.' } });
    vi.stubGlobal('fetch', vi.fn(async () => new Response('<html>gateway</html>', { status: 502 })));
    await expect(request('/x')).rejects.toMatchObject({ status: 502, message: 'The request failed.' });
    vi.stubGlobal('fetch', vi.fn(async () => { throw new TypeError('offline'); }));
    const err = await request('/x').catch((e: unknown) => e);
    expect(err).toBeInstanceOf(ApiError);
    expect(err).toMatchObject({ status: 0, title: 'Network error' });
  });

  it('signals the session handler on 401 only while signed in', async () => {
    const handler = vi.fn();
    setUnauthorizedHandler(handler);
    vi.stubGlobal('fetch', vi.fn(async () => problem(401, { title: 'Unauthorized', detail: 'Expired.' })));
    await expect(request('/x')).rejects.toMatchObject({ status: 401 });
    expect(handler).not.toHaveBeenCalled();
    setAccessToken('t0k');
    await expect(request('/x')).rejects.toMatchObject({ status: 401 });
    expect(handler).toHaveBeenCalledTimes(1);
  });

  it('returns undefined for 204', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response(null, { status: 204 })));
    await expect(request('/x')).resolves.toBeUndefined();
  });

  it('adds a fresh Idempotency-Key per call', () => {
    const a = new Headers(idempotent({ method: 'POST' }).headers).get('Idempotency-Key');
    const b = new Headers(idempotent({ method: 'POST' }).headers).get('Idempotency-Key');
    expect(a).toMatch(/^[0-9a-f-]{36}$/);
    expect(a).not.toBe(b);
  });
});

describe('requestBlob', () => {
  it('returns the bytes, the declared type and the suggested file name, asking for any type', async () => {
    const fetchMock = vi.fn(async () => new Response('a,b\r\n1,2\r\n', {
      status: 200, headers: { 'Content-Type': 'text/csv;charset=UTF-8', 'Content-Disposition': 'attachment; filename="payroll-2026-01.csv"' },
    }));
    vi.stubGlobal('fetch', fetchMock);
    setAccessToken('t0k');
    const file = await requestBlob('/payroll/runs/2026-01/summary.csv');
    expect(await file.blob.text()).toBe('a,b\r\n1,2\r\n');
    expect(file.contentType).toContain('text/csv');
    expect(file.filename).toBe('payroll-2026-01.csv');
    const init = (fetchMock.mock.calls[0] as unknown as [string, RequestInit])[1];
    expect(new Headers(init.headers).get('Accept')).toBe('*/*');
    expect(new Headers(init.headers).get('Authorization')).toBe('Bearer t0k');
  });

  it('turns an error reply into the same ApiError as the JSON path, not a Blob', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => problem(409, { title: 'Conflict', detail: 'The summary is available once the run is Approved or Paid; this run is DRAFT.' })));
    await expect(requestBlob('/payroll/runs/2026-01/summary.csv')).rejects.toMatchObject({ status: 409, message: expect.stringContaining('Approved or Paid') });
    vi.stubGlobal('fetch', vi.fn(async () => { throw new TypeError('offline'); }));
    await expect(requestBlob('/x')).rejects.toMatchObject({ status: 0 });
  });

  it('signals the session handler on a 401 download', async () => {
    const handler = vi.fn();
    setUnauthorizedHandler(handler);
    setAccessToken('t0k');
    vi.stubGlobal('fetch', vi.fn(async () => problem(401, { title: 'Unauthorized', detail: 'Expired.' })));
    await expect(requestBlob('/x')).rejects.toMatchObject({ status: 401 });
    expect(handler).toHaveBeenCalledTimes(1);
  });

  it('copes with a reply that has no Content-Disposition', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response('x', { status: 200 })));
    const file = await requestBlob('/x');
    expect(file.filename).toBeNull();
  });
});

describe('filenameFrom', () => {
  it('keeps only a safe last path segment', () => {
    expect(filenameFrom('attachment; filename="payslip-2026-01.pdf"')).toBe('payslip-2026-01.pdf');
    expect(filenameFrom('attachment; filename=plain.csv')).toBe('plain.csv');
    expect(filenameFrom("attachment; filename*=UTF-8''a%20b.csv")).toBe('a b.csv');
    expect(filenameFrom('attachment; filename="../../etc/passwd"')).toBe('passwd');
    expect(filenameFrom('attachment; filename="..\\..\\evil.exe"')).toBe('evil.exe');
    expect(filenameFrom('attachment; filename=".."')).toBeNull();
    expect(filenameFrom('attachment')).toBeNull();
    expect(filenameFrom(null)).toBeNull();
  });
});

describe('saveDownloaded', () => {
  it('creates, clicks and always releases the object URL, using the server name or the fallback', () => {
    const create = vi.fn(() => 'blob:fake');
    const revoke = vi.fn();
    vi.stubGlobal('URL', Object.assign(URL, { createObjectURL: create, revokeObjectURL: revoke }));
    const names: string[] = [];
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      names.push(this.download);
    });
    saveDownloaded({ blob: new Blob(['x']), contentType: 'text/csv', filename: 'server-name.csv' }, 'fallback.csv');
    saveDownloaded({ blob: new Blob(['x']), contentType: 'text/csv', filename: null }, 'fallback.csv');
    expect(names).toEqual(['server-name.csv', 'fallback.csv']);
    expect(create).toHaveBeenCalledTimes(2);
    expect(revoke).toHaveBeenCalledTimes(2);
    expect(document.querySelector('a[download]')).toBeNull();           // the temporary link is removed
    click.mockRestore();
  });

  it('releases the URL even if the click throws', () => {
    const revoke = vi.fn();
    vi.stubGlobal('URL', Object.assign(URL, { createObjectURL: () => 'blob:fake', revokeObjectURL: revoke }));
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => { throw new Error('blocked'); });
    expect(() => saveDownloaded({ blob: new Blob(['x']), contentType: 'x', filename: null }, 'f.csv')).toThrow('blocked');
    expect(revoke).toHaveBeenCalledTimes(1);
    click.mockRestore();
  });
});
