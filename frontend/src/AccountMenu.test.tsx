import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { createRoot } from 'react-dom/client';
import { describe, expect, it, vi } from 'vitest';
import { AccountMenu } from './AccountMenu';

const LONG = 'Alexandria Montgomery-Featherstonehaugh';

function renderMenu({ name = 'Synthetic Officer', onSignOut = vi.fn(), inline = false, hasLoginEmail = false, signingOut = false } = {}) {
  render(
    <MemoryRouter>
      <AccountMenu name={name} roleName="Payroll Officer" hasProfile hasLoginEmail={hasLoginEmail} onSignOut={onSignOut} signingOut={signingOut} inline={inline} />
    </MemoryRouter>,
  );
  return userEvent.setup();
}

const accountButton = () => screen.getByRole('button', { name: /account menu/ });
const openPanel = async (user: ReturnType<typeof userEvent.setup>) => {
  await user.click(accountButton());
  return screen.getByRole('group', { name: 'Account' });
};

describe('AccountMenu: the account button', () => {
  it('keeps the full name in the button\'s accessible name and in the opened panel', async () => {
    const user = renderMenu({ name: LONG });
    expect(screen.getByRole('button', { name: `${LONG}, account menu` })).toBeInTheDocument();
    const panel = await openPanel(user);
    expect(panel).toHaveTextContent(LONG);
    expect(panel).toHaveTextContent('Payroll Officer');
  });

  it('exposes its state: aria-expanded follows the panel, and the panel is a floating panel, not part of the page layout', async () => {
    const user = renderMenu();
    expect(accountButton()).toHaveAttribute('aria-expanded', 'false');
    const panel = await openPanel(user);
    expect(accountButton()).toHaveAttribute('aria-expanded', 'true');
    expect(panel).toHaveClass('panel');
  });
});

describe('AccountMenu: actions, Escape and focus', () => {
  it('offers My profile and Sign out, signs out on request, and closes on Escape with focus back on the button', async () => {
    const onSignOut = vi.fn();
    const user = renderMenu({ onSignOut });
    const button = accountButton();
    await user.click(button);
    expect(screen.getByRole('link', { name: 'My profile' })).toHaveAttribute('href', '/profile');
    screen.getByRole('link', { name: 'My profile' }).focus();
    await user.keyboard('{Escape}');
    expect(screen.queryByRole('group', { name: 'Account' })).not.toBeInTheDocument();
    expect(button).toHaveFocus();
    await user.click(button);
    screen.getByRole('button', { name: 'Sign out' }).focus();
    await user.keyboard('{Escape}');
    expect(screen.queryByRole('group', { name: 'Account' })).not.toBeInTheDocument();
    expect(button).toHaveFocus();
    await user.click(button);
    await user.click(screen.getByRole('button', { name: 'Sign out' }));
    expect(onSignOut).toHaveBeenCalledOnce();
  });

  it('closes on a click outside and when focus leaves it', async () => {
    const user = renderMenu();
    await openPanel(user);
    await user.click(document.body);
    expect(screen.queryByRole('group', { name: 'Account' })).not.toBeInTheDocument();
    await openPanel(user);
    await user.tab(); // My profile
    await user.tab(); // Sign out
    await user.tab(); // leaves the menu
    expect(screen.queryByRole('group', { name: 'Account' })).not.toBeInTheDocument();
  });

  it('offers the login email page in hosted mode only', async () => {
    const user = renderMenu({ hasLoginEmail: true });
    await openPanel(user);
    expect(screen.getByRole('link', { name: 'Login email' })).toHaveAttribute('href', '/account/email');
  });
});

describe('AccountMenu: inline, inside the narrow navigation sheet', () => {
  it('shows who is signed in with My profile and Sign out in place, without a second button to open', async () => {
    const onSignOut = vi.fn();
    const user = renderMenu({ inline: true, onSignOut });
    expect(screen.queryByRole('button', { name: /account menu/ })).not.toBeInTheDocument();
    const group = screen.getByRole('group', { name: 'Account' });
    expect(group).toHaveTextContent('Synthetic Officer');
    expect(screen.getByRole('link', { name: 'My profile' })).toHaveAttribute('href', '/profile');
    await user.click(screen.getByRole('button', { name: 'Sign out' }));
    expect(onSignOut).toHaveBeenCalledOnce();
  });
});

describe('AccountMenu: opening and signing out', () => {
  it('keeps a click that arrives as soon as the button appears, before the first effects have run', async () => {
    const actGlobal = globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean };
    const before = actGlobal.IS_REACT_ACT_ENVIRONMENT;
    actGlobal.IS_REACT_ACT_ENVIRONMENT = false;
    const host = document.body.appendChild(document.createElement('div'));
    const root = createRoot(host);
    try {
      const clicked = new Promise<void>((done) => {
        const seen = new MutationObserver(() => {
          const button = host.querySelector<HTMLButtonElement>('.account-button');
          if (!button) return;
          seen.disconnect();
          button.click();
          done();
        });
        seen.observe(host, { childList: true, subtree: true });
      });
      root.render(
        <MemoryRouter>
          <AccountMenu name="Synthetic Officer" roleName="Payroll Officer" hasProfile onSignOut={vi.fn()} signingOut={false} />
        </MemoryRouter>,
      );
      await clicked;
      await new Promise((r) => setTimeout(r, 50));
      expect(host.querySelector('.account-button')).toHaveAttribute('aria-expanded', 'true');
    } finally {
      root.unmount();
      host.remove();
      actGlobal.IS_REACT_ACT_ENVIRONMENT = before;
    }
  });

  // A disabled button loses focus in real browsers, which closes the menu and hides Sign out. jsdom does not do that, so assert the cause.
  it('while signing out, keeps the button focusable, marks it unavailable and ignores further clicks', async () => {
    const onSignOut = vi.fn();
    const user = renderMenu({ onSignOut, signingOut: true });
    await openPanel(user);
    const signOut = screen.getByRole('button', { name: 'Sign out' });
    expect(signOut).not.toHaveAttribute('disabled');
    expect(signOut).toHaveAttribute('aria-disabled', 'true');
    await user.click(signOut);
    expect(onSignOut).not.toHaveBeenCalled();
  });
});
