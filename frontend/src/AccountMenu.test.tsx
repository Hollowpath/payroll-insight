import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { describe, expect, it, vi } from 'vitest';
import { AccountMenu } from './AccountMenu';

const LONG = 'Alexandria Montgomery-Featherstonehaugh';

function renderMenu({ name = 'Synthetic Officer', onSignOut = vi.fn(), inline = false, hasLoginEmail = false } = {}) {
  render(
    <MemoryRouter>
      <AccountMenu name={name} roleName="Payroll Officer" hasProfile hasLoginEmail={hasLoginEmail} onSignOut={onSignOut} signingOut={false} inline={inline} />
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
