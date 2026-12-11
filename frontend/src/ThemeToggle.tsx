import { MoonIcon, SunIcon } from '@heroicons/react/24/outline';
import { useTheme } from './theme';

/** Light/dark switch for the header. The name says what activating it does; the icon shows the theme it switches to. */
export function ThemeToggle() {
  const { theme, toggle } = useTheme();
  const toDark = theme === 'light';
  const Icon = toDark ? MoonIcon : SunIcon;
  return (
    <button type="button" onClick={toggle} aria-label={toDark ? 'Switch to dark mode' : 'Switch to light mode'}
            className="inline-flex size-11 cursor-pointer items-center justify-center rounded-xs border-2 border-ink bg-transparent text-ink hover:bg-wash">
      <Icon className="size-6" aria-hidden="true" />
    </button>
  );
}
