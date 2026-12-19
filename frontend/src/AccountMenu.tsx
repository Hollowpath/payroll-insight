import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import { ChevronDownIcon, UserCircleIcon } from '@heroicons/react/24/outline';
import { Link, useLocation } from 'react-router-dom';

/**
 * The signed-in person's account actions behind one button: who is signed in, the profile page (for roles that have one) and Sign out.
 * A disclosure, like the narrow-screen Menu: it closes on Escape (focus returns to the button), when focus or a click leaves it, after
 * a navigation, and when Sign out is activated.
 *
 * Opening it never changes the layout of the header: the wrapper keeps the size of the name button, so the button stays on the row it is on
 * (beside the theme and notification buttons). On a narrow screen the wrapper takes the room left on that row and the visible name truncates
 * (the full name stays in the button's accessible name and in the panel). Wide screens anchor the panel under the button with CSS. On a narrow
 * screen the header can scroll and would clip an absolutely positioned panel, so the panel is fixed to the viewport, placed under the button
 * (or above it when there is more room there), kept 8px inside every edge and capped to the room it has. The two actions are pinned at the
 * bottom of the panel and, in a short window, sit side by side; the "Signed in as" text above them is what shrinks and scrolls, so My profile
 * and Sign out are visible the moment the panel opens.
 */
export function AccountMenu({ name, roleName, hasProfile, hasLoginEmail = false, onSignOut, signingOut }: {
  name: string;
  roleName: string;
  hasProfile: boolean;
  /** Hosted mode only: the page for changing the login email. */
  hasLoginEmail?: boolean;
  onSignOut: () => void;
  signingOut: boolean;
}) {
  const [open, setOpen] = useState(false);
  const root = useRef<HTMLDivElement>(null);
  const button = useRef<HTMLButtonElement>(null);
  const panel = useRef<HTMLDivElement>(null);
  const { pathname } = useLocation();
  useEffect(() => setOpen(false), [pathname]);
  useEffect(() => {
    if (!open) return undefined;
    const outside = (e: MouseEvent) => {
      if (root.current && !root.current.contains(e.target as Node)) setOpen(false);
    };
    document.addEventListener('mousedown', outside);
    return () => document.removeEventListener('mousedown', outside);
  }, [open]);

  useLayoutEffect(() => {
    if (!open) return undefined;
    const place = () => {
      const p = panel.current;
      const b = button.current;
      if (!p || !b) return;
      const scrolled = p.scrollTop; // clearing the height cap below would otherwise reset the panel's own scroll position
      p.style.top = '';
      p.style.bottom = '';
      p.style.left = '';
      p.style.maxHeight = '';
      // Same breakpoint as the header's narrow layout (Tailwind max-[56rem]). Wide screens: CSS anchors the panel to the button.
      if (typeof window.matchMedia !== 'function' || !window.matchMedia('(width < 56rem)').matches) return;
      const r = b.getBoundingClientRect();
      const edge = document.documentElement;
      const margin = 8;
      // Room below and above the button, after the gap to the button and the margin to the screen edge. The panel opens below unless it does not
      // fit there and there is more room above. Either way it is capped to the room it has, and scrolls inside, so both actions stay reachable
      // (there is no minimum height: a floor larger than the room would push the panel off the screen).
      const below = edge.clientHeight - r.bottom - 2 * margin;
      const above = r.top - 2 * margin;
      const openAbove = p.offsetHeight > below && above > below;
      p.style.maxHeight = `${Math.max(0, openAbove ? above : below)}px`;
      if (openAbove) {
        p.style.top = 'auto';
        p.style.bottom = `${edge.clientHeight - r.top + margin}px`;
      } else {
        p.style.top = `${r.bottom + margin}px`;
      }
      p.style.left = `${Math.max(margin, Math.min(r.left, edge.clientWidth - margin - p.offsetWidth))}px`;
      p.scrollTop = scrolled;
    };
    // The page or the header scrolling moves the button, so the panel follows it. The panel scrolling itself must not re-place it.
    const follow = (e: Event) => {
      if (e.target instanceof Node && panel.current?.contains(e.target)) return;
      place();
    };
    place();
    window.addEventListener('resize', place);
    window.addEventListener('scroll', follow, true);
    return () => {
      window.removeEventListener('resize', place);
      window.removeEventListener('scroll', follow, true);
    };
  }, [open]);

  return (
    <div
      ref={root}
      className="relative max-[56rem]:min-w-0 max-[56rem]:flex-1 max-[56rem]:basis-0"
      onKeyDown={(e) => {
        if (e.key === 'Escape' && open) {
          e.stopPropagation();
          setOpen(false);
          button.current?.focus();
        }
      }}
      onBlur={(e) => {
        if (open && !e.currentTarget.contains(e.relatedTarget as Node | null)) setOpen(false);
      }}
    >
      <button
        type="button"
        ref={button}
        className="inline-flex min-h-11 max-w-[16rem] cursor-pointer max-[56rem]:max-w-full items-center gap-2 rounded-xs border-2 border-ink bg-transparent px-3 text-[0.95rem] font-semibold text-ink hover:bg-wash aria-expanded:bg-wash"
        aria-expanded={open}
        aria-controls="account-menu"
        onClick={() => setOpen((o) => !o)}
      >
        <UserCircleIcon className="size-6 shrink-0" aria-hidden="true" />
        <span className="truncate">{name}</span>
        <span className="visually-hidden">, account menu</span>
        <ChevronDownIcon className={`size-4 shrink-0 transition-transform motion-reduce:transition-none ${open ? 'rotate-180' : ''}`} aria-hidden="true" />
      </button>
      {open && (
        <div ref={panel} id="account-menu" role="group" aria-label="Account" className="absolute top-[calc(100%+0.5rem)] right-0 z-30 flex w-64 flex-col max-w-[calc(100vw-1rem)] overflow-y-auto border-2 border-ink bg-paper p-3 text-left text-ink shadow-(--shadow) max-[56rem]:fixed max-[56rem]:right-auto">
          <p className="m-0 mb-3 min-h-0 shrink overflow-y-auto text-sm text-ink2 [overflow-wrap:anywhere]">
            Signed in as <strong className="text-ink">{name}</strong>
            <span className="block">{roleName}</span>
          </p>
          <div className="flex shrink-0 flex-col gap-2 [@media(max-height:30rem)]:flex-row">
            {hasProfile && <Link to="/profile" className="button min-h-10 justify-start no-underline [@media(max-height:30rem)]:flex-1">My profile</Link>}
            {hasLoginEmail && <Link to="/account/email" className="button min-h-10 justify-start no-underline [@media(max-height:30rem)]:flex-1">Login email</Link>}
            <button type="button" className="button min-h-10 justify-start [@media(max-height:30rem)]:flex-1" onClick={onSignOut} disabled={signingOut}>
              Sign out
            </button>
          </div>
        </div>
      )}
    </div>
  );
}
