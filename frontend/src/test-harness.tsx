import { act, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, useLocation, useNavigate } from 'react-router-dom';
import { expect, vi } from 'vitest';
import { App } from './App';
import { AuthProvider } from './auth';
import type { Me } from './types';

/** Shared arrangement for screen tests: a mocked fetch keyed by "METHOD /path", sign-in, and in-app navigation. */
export type Reply = { status: number; body?: unknown; text?: string; headers?: Record<string, string> };
export type Handler = (init?: RequestInit) => Reply | Promise<Reply>;
export interface Call { key: string; headers: Headers; body: string | null }

export function mockApi(routes: Record<string, Handler>) {
  const calls: Call[] = [];
  const all: Record<string, Handler> = {
    'GET /api/employees': () => ({ status: 200, body: { items: [], page: 0, size: 20, totalElements: 0, totalPages: 0 } }),
    'GET /api/auth/mode': () => ({ status: 200, body: { mode: 'local' } }),
    'GET /api/approvals': () => ({ status: 200, body: { items: [], pendingCount: 0 } }),
    'GET /api/notifications': () => ({ status: 200, body: { unreadCount: 0, notifications: [] } }),
    ...routes,
  };
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(String(input), 'http://localhost');
      const key = `${init?.method ?? 'GET'} ${url.pathname}`;
      calls.push({ key: `${key}${url.search}`, headers: new Headers(init?.headers), body: typeof init?.body === 'string' ? init.body : null });
      const handler = all[key];
      if (!handler) return new Response(JSON.stringify({ title: 'Not found', detail: `no mock for ${key}` }), { status: 404 });
      const reply = await handler(init);
      if (reply.text !== undefined) return new Response(reply.text, { status: reply.status, headers: reply.headers });
      return new Response(reply.status === 204 ? null : JSON.stringify(reply.body), { status: reply.status, headers: { 'Content-Type': 'application/json' } });
    }),
  );
  return calls;
}

export const count = (calls: Call[], key: string) => calls.filter((c) => c.key === key).length;
export const only = (calls: Call[], key: string) => calls.filter((c) => c.key === key);

export const admin: Me = { userId: 'u1', role: 'ADMIN', displayName: 'Synthetic Admin', employeeId: null, employeeNo: null };
export const officer: Me = { userId: 'u2', role: 'PAYROLL_OFFICER', displayName: 'Synthetic Officer', employeeId: 'e1', employeeNo: 'EMP-0001' };
export const employee: Me = { userId: 'u3', role: 'EMPLOYEE', displayName: 'Synthetic Employee', employeeId: 'e2', employeeNo: 'EMP-0002' };
export const loginAs = (user: Me): Handler => () => ({
  status: 200,
  body: { accessToken: 'token-for-test', tokenType: 'Bearer', expiresInSeconds: 900, user },
});

let goTo: (path: string) => void = () => {};
let currentPath = '';
let pendingPath = '/';

function Probe() {
  const navigate = useNavigate();
  goTo = (path) => navigate(path);
  currentPath = useLocation().pathname;
  return null;
}

export const location = () => currentPath;

export function start(path: string) {
  render(
    <MemoryRouter initialEntries={['/login']}>
      <AuthProvider>
        <Probe />
        <App />
      </AuthProvider>
    </MemoryRouter>,
  );
  pendingPath = path;
  return userEvent.setup();
}

export async function open(path: string) {
  await screen.findByRole('navigation', { name: 'Main' });
  await waitFor(() => expect(['/', '/login']).not.toContain(currentPath));
  await act(async () => {
    goTo(path);
  });
}

export async function signIn(user: ReturnType<typeof userEvent.setup>) {
  await user.type(await screen.findByLabelText('Email'), 'someone@example.invalid');
  await user.type(screen.getByLabelText('Password'), 'not-a-real-password');
  await user.click(screen.getByRole('button', { name: 'Sign in' }));
  await open(pendingPath);
}
