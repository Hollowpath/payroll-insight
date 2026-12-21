import { render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { useState } from 'react';
import { Dialog } from './components';
import { admin, employee, loginAs, mockApi, signIn, start } from './test-harness';

/** The header on a narrow screen: the matchMedia stand-in reports every `(width < Nrem)` query as matching. */
function narrow() {
  Object.defineProperty(window, 'matchMedia', {
    configurable: true,
    value: (q: string) => ({ matches: q.startsWith('(width <'), media: q, addEventListener() {}, removeEventListener() {} }),
  });
}
afterEach(() => {
  delete (window as unknown as { matchMedia?: unknown }).matchMedia;
});

const notice = { id: 'n1', eventType: 'PAYSLIP_AVAILABLE', params: { wageMonth: '2026-01' }, linkPath: '/payslips', createdAt: '2026-02-01T00:00:00Z', readAt: null };
const base = (user: typeof admin) => ({
  'POST /api/auth/login': loginAs(user),
  'GET /api/notifications': () => ({ status: 200, body: { unreadCount: 1, notifications: [notice] } }),
  'GET /api/employees': () => ({ status: 200, body: { items: [], page: 0, size: 20, totalElements: 0, totalPages: 0 } }),
  'GET /api/approvals': () => ({ status: 200, body: { items: [], pendingCount: 0 } }),
  'GET /api/leave/my/balance': () => ({ status: 404, body: {} }),
  'GET /api/leave/my/requests': () => ({ status: 200, body: [] }),
  'GET /api/leave/my/substitute-holidays': () => ({ status: 200, body: [] }),
});

describe('the header on a narrow screen', () => {
  it('puts the account inside the navigation sheet, closes it on Escape, and shows no second account button', async () => {
    narrow();
    mockApi(base(employee));
    const user = start('/leave');
    await signIn(user);
    const menu = await screen.findByRole('button', { name: 'Menu' });
    expect(screen.queryByRole('button', { name: /account menu/ })).not.toBeInTheDocument();
    await user.click(menu);
    const nav = screen.getByRole('navigation', { name: 'Main' });
    expect(menu).toHaveAttribute('aria-expanded', 'true');
    expect(within(nav.parentElement as HTMLElement).getByRole('group', { name: 'Account' })).toHaveTextContent('Synthetic Employee');
    await user.keyboard('{Escape}');
    expect(menu).toHaveAttribute('aria-expanded', 'false');
    expect(menu).toHaveFocus();
  });

  it('closes the menu on a click outside the header', async () => {
    narrow();
    mockApi(base(employee));
    const user = start('/leave');
    await signIn(user);
    const menu = await screen.findByRole('button', { name: 'Menu' });
    await user.click(menu);
    await user.click(screen.getByRole('main'));
    expect(menu).toHaveAttribute('aria-expanded', 'false');
  });

  it('keeps one header overlay open at a time: opening the menu closes the notifications and the other way round', async () => {
    narrow();
    mockApi(base(admin));
    const user = start('/employees');
    await signIn(user);
    const bell = await screen.findByRole('button', { name: /Notifications/ });
    const menu = screen.getByRole('button', { name: 'Menu' });
    await user.click(bell);
    expect(await screen.findByRole('region', { name: 'Notifications' })).toBeInTheDocument();
    await user.click(menu);
    expect(screen.queryByRole('region', { name: 'Notifications' })).not.toBeInTheDocument();
    expect(menu).toHaveAttribute('aria-expanded', 'true');
    await user.click(bell);
    expect(menu).toHaveAttribute('aria-expanded', 'false');
    expect(await screen.findByRole('region', { name: 'Notifications' })).toBeInTheDocument();
  });
});

describe('the notifications panel', () => {
  it('closes on Escape with focus back on the bell, on a click outside, and after a navigation', async () => {
    mockApi(base(admin));
    const user = start('/employees');
    await signIn(user);
    const bell = await screen.findByRole('button', { name: /Notifications/ });
    await user.click(bell);
    await screen.findByRole('region', { name: 'Notifications' });
    await user.keyboard('{Escape}');
    expect(screen.queryByRole('region', { name: 'Notifications' })).not.toBeInTheDocument();
    expect(bell).toHaveFocus();
    await user.click(bell);
    await screen.findByRole('region', { name: 'Notifications' });
    await user.click(screen.getByRole('main'));
    expect(screen.queryByRole('region', { name: 'Notifications' })).not.toBeInTheDocument();
    await user.click(bell);
    await user.click(await screen.findByRole('link', { name: 'Payroll' }));
    expect(screen.queryByRole('region', { name: 'Notifications' })).not.toBeInTheDocument();
  });
});

function Harness({ onClose }: { onClose?: () => void }) {
  const [open, setOpen] = useState(false);
  return (
    <div>
      <main><button onClick={() => setOpen(true)}>Open dialog</button></main>
      {open && (
        <Dialog title="Confirm it" onClose={() => { setOpen(false); onClose?.(); }}>
          <input aria-label="First field" />
          <button>Last action</button>
        </Dialog>
      )}
    </div>
  );
}

describe('Dialog', () => {
  it('moves focus in, keeps Tab inside, hides the page behind it, closes on Escape and returns focus to the opener', async () => {
    const user = userEvent.setup();
    const onClose = vi.fn();
    render(<Harness onClose={onClose} />);
    const opener = screen.getByRole('button', { name: 'Open dialog' });
    await user.click(opener);
    const dialog = screen.getByRole('dialog', { name: 'Confirm it' });
    expect(dialog).toHaveAttribute('aria-modal', 'true');
    expect(within(dialog).getByLabelText('First field')).toHaveFocus();
    await user.tab();
    expect(within(dialog).getByRole('button', { name: 'Last action' })).toHaveFocus();
    await user.tab();
    expect(within(dialog).getByLabelText('First field')).toHaveFocus(); // wraps, never reaches the page
    await user.tab({ shift: true });
    expect(within(dialog).getByRole('button', { name: 'Last action' })).toHaveFocus(); // wraps backwards
    expect(screen.queryByRole('button', { name: 'Open dialog', hidden: false })).not.toBeInTheDocument(); // page is aria-hidden
    await user.keyboard('{Escape}');
    expect(onClose).toHaveBeenCalledOnce();
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    expect(opener).toHaveFocus();
    expect(screen.getByRole('button', { name: 'Open dialog' })).toBeVisible();
  });

  it('closes on a click on the backdrop but not on a click inside', async () => {
    const user = userEvent.setup();
    render(<Harness />);
    await user.click(screen.getByRole('button', { name: 'Open dialog' }));
    await user.click(screen.getByRole('dialog'));
    expect(screen.getByRole('dialog')).toBeInTheDocument();
    await user.click(screen.getByRole('dialog').parentElement as HTMLElement);
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  });
});
