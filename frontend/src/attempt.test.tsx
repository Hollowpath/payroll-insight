import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ATTEMPT_COOKIE, newAttempt } from './attempt';
import { AuthProvider, useAuth } from './auth';
import { browser } from './navigation';

const markers = () => document.cookie.split('; ').filter((c) => c.startsWith(`${ATTEMPT_COOKIE}=`)).map((c) => c.split('=')[1]);

function Probe() {
  const { status, notice, startHostedSignIn, signOutOfProvider } = useAuth();
  return (
    <>
      <p>{status}</p>
      <p>{notice}</p>
      <button type="button" onClick={startHostedSignIn}>go</button>
      <button type="button" onClick={signOutOfProvider}>provider out</button>
    </>
  );
}

function open() {
  vi.stubGlobal('fetch', vi.fn(async (url: string) => new Response(
    url.endsWith('/auth/mode') ? JSON.stringify({ mode: 'hosted' }) : '{}',
    { status: url.endsWith('/auth/mode') ? 200 : 401, headers: { 'Content-Type': 'application/json' } })));
  render(<MemoryRouter><AuthProvider><Probe /></AuthProvider></MemoryRouter>);
}

afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  document.cookie = `${ATTEMPT_COOKIE}=; Path=/; Max-Age=0; Secure`;
});

describe('the sign-in marker', () => {
  it('is a new 256-bit value on every call, written with the exact attributes', () => {
    const set = vi.spyOn(document, 'cookie', 'set');
    const first = newAttempt();
    const second = newAttempt();
    expect(first).toMatch(/^[A-Za-z0-9_-]{43}$/);
    expect(second).not.toBe(first);
    expect(markers()).toEqual([second]);
    expect(set).toHaveBeenLastCalledWith(`${ATTEMPT_COOKIE}=${second}; Path=/; Max-Age=86400; SameSite=Strict; Secure`);
  });

  it('is written on the click only, before navigating, and the URL names the value written', async () => {
    const seenAtNavigation: string[][] = [];
    const go = vi.spyOn(browser, 'go').mockImplementation(() => { seenAtNavigation.push(markers()); });
    open();
    await screen.findByText('hosted');
    expect(markers()).toEqual([]);                                   // loading the app writes none
    await userEvent.click(screen.getByRole('button', { name: 'go' }));
    const [written] = markers();
    expect(go).toHaveBeenCalledExactlyOnceWith(`/api/auth/hosted/login?attempt=${written}`);
    expect(seenAtNavigation).toEqual([[written]]);
    await userEvent.click(screen.getByRole('button', { name: 'go' }));
    expect(markers()).not.toEqual([written]);
  });

  it('does not navigate, and says why, when the browser does not keep the cookie', async () => {
    const go = vi.spyOn(browser, 'go').mockImplementation(() => undefined);
    vi.spyOn(document, 'cookie', 'set').mockImplementation(() => undefined);
    open();
    await screen.findByText('hosted');
    await userEvent.click(screen.getByRole('button', { name: 'go' }));
    expect(go).not.toHaveBeenCalled();
    expect(screen.getByText(/did not keep a cookie/)).toBeInTheDocument();
  });

  it('leaves a pending provider sign-out to finish when the click is blocked', async () => {
    const go = vi.spyOn(browser, 'go').mockImplementation(() => undefined);
    vi.spyOn(document, 'cookie', 'set').mockImplementation(() => undefined);
    let answer: (r: Response) => void = () => undefined;
    const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
    open();
    vi.stubGlobal('fetch', vi.fn(async (url: string) => (url.includes('provider-logout')
      ? new Promise<Response>((resolve) => { answer = resolve; })
      : url.endsWith('/auth/mode') ? json({ mode: 'hosted' }) : json({}, 401))));
    await screen.findByText('hosted');
    await userEvent.click(screen.getByRole('button', { name: 'provider out' }));
    await userEvent.click(screen.getByRole('button', { name: 'go' }));
    answer(json({ logoutUrl: 'https://provider.example.invalid/logout' }));
    await vi.waitFor(() => expect(go).toHaveBeenCalledExactlyOnceWith('https://provider.example.invalid/logout'));
  });

  it('is refused when an older value survives the write', () => {
    newAttempt();
    vi.spyOn(document, 'cookie', 'set').mockImplementation(() => undefined);
    expect(newAttempt()).toBeNull();
  });
});
