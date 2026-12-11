import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ThemeToggle } from './ThemeToggle';
import { applySavedTheme } from './theme';

function systemPrefers(dark: boolean) {
  vi.stubGlobal('matchMedia', (q: string) => ({ matches: dark && q.includes('dark'), media: q, addEventListener: () => {}, removeEventListener: () => {} }));
}

describe('light/dark toggle', () => {
  beforeEach(() => { localStorage.clear(); delete document.documentElement.dataset.theme; });
  afterEach(() => vi.unstubAllGlobals());

  it('follows the system theme on a first visit and names the action it will take', () => {
    systemPrefers(true);
    render(<ThemeToggle />);
    expect(screen.getByRole('button', { name: 'Switch to light mode' })).toBeInTheDocument();
    expect(localStorage.getItem('theme')).toBeNull();
  });

  it('switches both ways, saves the choice and applies it on reload', async () => {
    systemPrefers(false);
    const user = userEvent.setup();
    const { unmount } = render(<ThemeToggle />);
    await user.click(screen.getByRole('button', { name: 'Switch to dark mode' }));
    expect(localStorage.getItem('theme')).toBe('dark');
    expect(document.documentElement.dataset.theme).toBe('dark');
    expect(screen.getByRole('button', { name: 'Switch to light mode' })).toBeInTheDocument();
    unmount();
    delete document.documentElement.dataset.theme;
    applySavedTheme();                                   // a reload
    expect(document.documentElement.dataset.theme).toBe('dark');
    render(<ThemeToggle />);
    await user.click(screen.getByRole('button', { name: 'Switch to light mode' }));
    expect(localStorage.getItem('theme')).toBe('light');
    expect(document.documentElement.dataset.theme).toBe('light');
  });

  it('ignores an unusable saved value', () => {
    localStorage.setItem('theme', 'purple');
    systemPrefers(false);
    applySavedTheme();
    expect(document.documentElement.dataset.theme).toBeUndefined();
    render(<ThemeToggle />);
    expect(screen.getByRole('button', { name: 'Switch to dark mode' })).toBeInTheDocument();
  });
});
