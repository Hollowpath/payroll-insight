import { fireEvent, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AccountMenu } from './AccountMenu';

// jsdom has no layout, so the placement is tested with stand-ins for the button's rectangle, the panel's size and the viewport's size.
const LONG = 'Alexandria Montgomery-Featherstonehaugh';
const saved = {
  offsetWidth: Object.getOwnPropertyDescriptor(HTMLElement.prototype, 'offsetWidth'),
  offsetHeight: Object.getOwnPropertyDescriptor(HTMLElement.prototype, 'offsetHeight'),
  clientWidth: Object.getOwnPropertyDescriptor(document.documentElement, 'clientWidth'),
  clientHeight: Object.getOwnPropertyDescriptor(document.documentElement, 'clientHeight'),
};

type Layout = { narrow?: boolean; left?: number; top?: number; bottom?: number; viewportW?: number; viewportH?: number; panelH?: number };
let rect = { left: 0, right: 0, top: 0, bottom: 0, width: 0, height: 0, x: 0, y: 0, toJSON() {} };

function setLayout({ narrow = true, left = 300, top = 20, bottom = 60, viewportW = 390, viewportH = 640, panelH = 188 }: Layout = {}) {
  Object.defineProperty(window, 'matchMedia', {
    configurable: true,
    value: (q: string) => ({ matches: narrow && q.includes('56rem'), media: q, addEventListener() {}, removeEventListener() {} }),
  });
  moveButton(left, top, bottom);
  vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(() => rect);
  Object.defineProperty(HTMLElement.prototype, 'offsetWidth', { configurable: true, get: () => 256 });
  Object.defineProperty(HTMLElement.prototype, 'offsetHeight', { configurable: true, get: () => panelH });
  Object.defineProperty(document.documentElement, 'clientWidth', { configurable: true, value: viewportW });
  Object.defineProperty(document.documentElement, 'clientHeight', { configurable: true, value: viewportH });
}

function moveButton(left: number, top: number, bottom: number) {
  rect = { left, right: left + 200, top, bottom, width: 200, height: bottom - top, x: left, y: top, toJSON() {} };
}

function renderMenu({ name = 'Synthetic Officer', onSignOut = vi.fn() } = {}) {
  render(
    <MemoryRouter>
      <AccountMenu name={name} roleName="Payroll Officer" hasProfile onSignOut={onSignOut} signingOut={false} />
    </MemoryRouter>,
  );
  return userEvent.setup();
}

const accountButton = () => screen.getByRole('button', { name: /account menu/ });
const openPanel = async (user: ReturnType<typeof userEvent.setup>) => {
  await user.click(accountButton());
  return screen.getByRole('group', { name: 'Account' });
};

afterEach(() => {
  vi.restoreAllMocks();
  delete (window as unknown as { matchMedia?: unknown }).matchMedia;
  for (const [key, target] of [['offsetWidth', HTMLElement.prototype], ['offsetHeight', HTMLElement.prototype], ['clientWidth', document.documentElement], ['clientHeight', document.documentElement]] as const) {
    const original = saved[key];
    if (original) Object.defineProperty(target, key, original);
    else delete (target as unknown as Record<string, unknown>)[key];
  }
});

describe('AccountMenu: opening the panel does not move the name button', () => {
  it('leaves the wrapper exactly as it was closed (no full-width row), and the panel floats instead of joining the layout', async () => {
    setLayout();
    const user = renderMenu();
    const wrapper = accountButton().parentElement as HTMLElement;
    const closedClass = wrapper.className;
    const panel = await openPanel(user);
    expect(wrapper.className).toBe(closedClass);
    expect(wrapper.className).not.toMatch(/basis-full|w-full/);
    expect(panel.className).toMatch(/max-\[56rem\]:fixed/);
    expect(panel.className).not.toMatch(/max-\[56rem\]:static|max-\[56rem\]:w-full/);
  });

  it('on a narrow screen the wrapper and the button can shrink to the room left on the row, so a long name truncates instead of wrapping', () => {
    setLayout();
    renderMenu({ name: LONG });
    const wrapper = accountButton().parentElement as HTMLElement;
    expect(wrapper.className).toMatch(/max-\[56rem\]:min-w-0/);
    expect(wrapper.className).toMatch(/max-\[56rem\]:flex-1/);
    expect(wrapper.className).toMatch(/max-\[56rem\]:basis-0/);
    expect(accountButton().className).toMatch(/max-\[56rem\]:max-w-full/);
    expect(accountButton().className).toMatch(/min-h-11/);                  // the tap target is unchanged
    expect(screen.getByText(LONG, { selector: 'span' }).className).toMatch(/\btruncate\b/);
  });

  it('keeps the full name in the button\'s accessible name and in the opened panel', async () => {
    setLayout();
    const user = renderMenu({ name: LONG });
    expect(screen.getByRole('button', { name: `${LONG}, account menu` })).toBeInTheDocument();
    const panel = await openPanel(user);
    expect(panel).toHaveTextContent(`Signed in as ${LONG}`);
  });
});

describe('AccountMenu: placement of the panel on a narrow screen', () => {
  it('opens under the button when it fits, and keeps the panel 8px inside the right edge', async () => {
    setLayout({ left: 300, top: 20, bottom: 60, viewportH: 640 });      // 256 wide at x=300 in a 390 viewport would reach 556
    const panel = await openPanel(renderMenu());
    expect(panel.style.top).toBe('68px');                               // the button's bottom (60) plus 8
    expect(panel.style.bottom).toBe('');
    expect(panel.style.left).toBe('126px');                             // 390 - 8 - 256
    expect(panel.style.maxHeight).toBe('564px');                        // 640 - 60 - 2 * 8
  });

  it('keeps the panel 8px inside the left edge, and aligned with the button when there is room', async () => {
    setLayout({ left: 2 });
    expect((await openPanel(renderMenu())).style.left).toBe('8px');
  });

  it('aligns the panel with the button when there is room', async () => {
    setLayout({ left: 60 });
    expect((await openPanel(renderMenu())).style.left).toBe('60px');
  });

  it('caps the panel to the room below instead of forcing a minimum height, so it scrolls inside a short viewport', async () => {
    setLayout({ top: 56, bottom: 100, viewportH: 200, panelH: 188 });   // 84px below, 40px above: the panel needs 188
    const panel = await openPanel(renderMenu());
    expect(panel.style.top).toBe('108px');
    expect(panel.style.maxHeight).toBe('84px');                         // below the old 120px floor, and inside the viewport
    expect(panel.className).toMatch(/\boverflow-y-auto\b/);
  });

  it('opens above the button when the panel does not fit below and there is more room above', async () => {
    setLayout({ top: 220, bottom: 260, viewportH: 300, panelH: 188 });  // 24px below, 204px above
    const panel = await openPanel(renderMenu());
    expect(panel.style.top).toBe('auto');
    expect(panel.style.bottom).toBe('88px');                            // 300 - 220 + 8
    expect(panel.style.maxHeight).toBe('204px');                        // 220 - 2 * 8
  });

  it('stays below when the panel fits there, even if there is more room above', async () => {
    setLayout({ top: 300, bottom: 340, viewportH: 640, panelH: 188 });  // 284px below, 284px above, and the panel fits below
    const panel = await openPanel(renderMenu());
    expect(panel.style.top).toBe('348px');
    expect(panel.style.bottom).toBe('');
  });

  it('never sets a negative height', async () => {
    setLayout({ top: 10, bottom: 50, viewportH: 40, panelH: 188 });     // no room on either side
    expect((await openPanel(renderMenu())).style.maxHeight).toBe('0px');
  });

  it('follows the button when the page scrolls, but does not re-place the panel when the panel itself scrolls', async () => {
    setLayout({ top: 20, bottom: 60 });
    const panel = await openPanel(renderMenu());
    expect(panel.style.top).toBe('68px');
    moveButton(300, 0, 40);                                            // the page scrolled: the button moved up
    fireEvent.scroll(panel);                                           // the panel's own scrolling: ignored (re-placing it would reset its scroll)
    expect(panel.style.top).toBe('68px');
    fireEvent.scroll(document);                                        // anything else scrolling: the panel follows the button
    expect(panel.style.top).toBe('48px');
  });

  it('on a wide screen, sets no inline position (CSS anchors the panel under the button)', async () => {
    setLayout({ narrow: false });
    const panel = await openPanel(renderMenu());
    expect(panel.style.top).toBe('');
    expect(panel.style.left).toBe('');
    expect(panel.style.maxHeight).toBe('');
  });
});

describe('AccountMenu: both actions are visible the moment the panel opens, even in a short window', () => {
  it('pins My profile and Sign out below the identity text, which is the part that shrinks and scrolls', async () => {
    setLayout({ top: 56, bottom: 100, viewportH: 260 });                // the 640x260 landscape case: 144px of room
    const panel = await openPanel(renderMenu({ name: LONG }));
    expect(panel.className).toMatch(/\bflex\b/);
    expect(panel.className).toMatch(/\bflex-col\b/);
    const identity = panel.querySelector('p') as HTMLElement;
    expect(identity.className).toMatch(/\bmin-h-0\b/);
    expect(identity.className).toMatch(/\bshrink\b/);
    expect(identity.className).toMatch(/\boverflow-y-auto\b/);
    expect(identity).toHaveTextContent(LONG);                           // the full name stays available
    const actions = screen.getByRole('link', { name: 'My profile' }).parentElement as HTMLElement;
    expect(actions.className).toMatch(/\bshrink-0\b/);                  // never squeezed out by the identity text
    expect(actions).toContainElement(screen.getByRole('button', { name: 'Sign out' }));
  });

  it('puts the two actions side by side in a short window, each taking half the width', async () => {
    setLayout();
    await openPanel(renderMenu());
    const link = screen.getByRole('link', { name: 'My profile' });
    const actions = link.parentElement as HTMLElement;
    expect(actions.className).toMatch(/\[@media\(max-height:30rem\)\]:flex-row/);
    expect(link.className).toMatch(/\[@media\(max-height:30rem\)\]:flex-1/);
    expect(screen.getByRole('button', { name: 'Sign out' }).className).toMatch(/\[@media\(max-height:30rem\)\]:flex-1/);
  });

  it('keeps the trigger where it was: opening changes neither its classes nor the wrapper\'s', async () => {
    setLayout();
    const user = renderMenu({ name: LONG });
    const closed = [accountButton().className, (accountButton().parentElement as HTMLElement).className];
    await openPanel(user);
    expect([accountButton().className, (accountButton().parentElement as HTMLElement).className]).toEqual(closed);
  });
});

describe('AccountMenu: the actions and Escape are unchanged', () => {
  it('offers My profile and Sign out, signs out on request, and closes on Escape with focus back on the button', async () => {
    setLayout();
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
});
