import { useEffect, useRef, useState } from 'react';
import { ChevronDownIcon, UserCircleIcon } from '@heroicons/react/24/outline';
import { Link, useLocation } from 'react-router-dom';

/**
 * The signed-in person's account actions: who is signed in, the profile page (for roles that have one), the login email page (hosted mode)
 * and Sign out.
 *
 * Wide screens: a disclosure button under which the panel opens. It closes on Escape (focus returns to the button), when focus or a click
 * leaves it, and after a navigation. It stays open while signing out, so a failed sign-out can be retried. Narrow screens (`inline`): the account lives inside the navigation sheet,
 * so the same content is shown in place, with no second disclosure to open.
 */
export function AccountMenu({ name, roleName, hasProfile, hasLoginEmail = false, onSignOut, signingOut, inline = false }: {
  name: string;
  roleName: string;
  hasProfile: boolean;
  /** Hosted mode only: the page for changing the login email. */
  hasLoginEmail?: boolean;
  onSignOut: () => void;
  signingOut: boolean;
  /** Show the account in place (inside the narrow navigation sheet) instead of behind a button. */
  inline?: boolean;
}) {
  const [open, setOpen] = useState(false);
  const root = useRef<HTMLDivElement>(null);
  const button = useRef<HTMLButtonElement>(null);
  const { pathname } = useLocation();
  // Closed on a change of page only. An effect would also run on mount, and could undo a click made before it ran.
  const [seenPath, setSeenPath] = useState(pathname);
  if (seenPath !== pathname) {
    setSeenPath(pathname);
    setOpen(false);
  }
  useEffect(() => {
    if (!open) return undefined;
    const outside = (e: MouseEvent) => {
      if (root.current && !root.current.contains(e.target as Node)) setOpen(false);
    };
    document.addEventListener('mousedown', outside);
    return () => document.removeEventListener('mousedown', outside);
  }, [open]);

  const content = (
    <>
      <p className="m-0 mb-3 text-sm text-ink2 [overflow-wrap:anywhere]">
        Signed in as <strong className="text-ink">{name}</strong>
        <span className="block">{roleName}</span>
      </p>
      <div className="flex flex-col gap-2">
        {hasProfile && <Link to="/profile" className="button">My profile</Link>}
        {hasLoginEmail && <Link to="/account/email" className="button">Login email</Link>}
        {/* aria-disabled, not disabled: a disabled button loses focus, which would close the menu and hide this button. */}
        <button type="button" className="button" onClick={signingOut ? undefined : onSignOut} aria-disabled={signingOut}>
          Sign out
        </button>
      </div>
    </>
  );

  if (inline) {
    return <div role="group" aria-label="Account" className="account-inline">{content}</div>;
  }

  return (
    <div
      ref={root}
      className="relative"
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
      <button type="button" ref={button} className="account-button" aria-expanded={open} aria-controls="account-menu" onClick={() => setOpen((o) => !o)}>
        <UserCircleIcon className="size-6 shrink-0" aria-hidden="true" />
        <span className="truncate">{name}</span>
        <span className="visually-hidden">, account menu</span>
        <ChevronDownIcon className={`size-4 shrink-0 transition-transform motion-reduce:transition-none ${open ? 'rotate-180' : ''}`} aria-hidden="true" />
      </button>
      {open && (
        <div id="account-menu" role="group" aria-label="Account" className="panel account-panel">
          {content}
        </div>
      )}
    </div>
  );
}
