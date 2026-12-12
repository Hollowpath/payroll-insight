import { useEffect, useRef, useState } from 'react';
import { ChevronDownIcon, UserCircleIcon } from '@heroicons/react/24/outline';
import { Link, useLocation } from 'react-router-dom';

/**
 * The signed-in person's account actions behind one button: who is signed in, the profile page (for roles that have one) and Sign out.
 * A disclosure, like the narrow-screen Menu: it closes on Escape (focus returns to the button), when focus or a click leaves it, after
 * a navigation, and when Sign out is activated.
 */
export function AccountMenu({ name, roleName, hasProfile, onSignOut, signingOut }: {
  name: string;
  roleName: string;
  hasProfile: boolean;
  onSignOut: () => void;
  signingOut: boolean;
}) {
  const [open, setOpen] = useState(false);
  const root = useRef<HTMLDivElement>(null);
  const button = useRef<HTMLButtonElement>(null);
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

  return (
    <div
      ref={root}
      className={`relative ${open ? 'max-[56rem]:basis-full' : ''}`}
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
        className="inline-flex min-h-11 max-w-[16rem] cursor-pointer items-center gap-2 rounded-xs border-2 border-ink bg-transparent px-3 text-[0.95rem] font-semibold text-ink hover:bg-wash aria-expanded:bg-wash"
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
        <div id="account-menu" role="group" aria-label="Account" className="absolute top-[calc(100%+0.5rem)] right-0 z-30 w-64 max-w-[calc(100vw-2rem)] border-2 border-ink bg-paper p-3 text-left text-ink shadow-(--shadow) max-[56rem]:static max-[56rem]:mt-2 max-[56rem]:w-full max-[56rem]:max-w-none max-[56rem]:shadow-none">
          <p className="m-0 mb-3 text-sm text-ink2">
            Signed in as <strong className="text-ink">{name}</strong>
            <span className="block">{roleName}</span>
          </p>
          <div className="flex flex-col gap-2">
            {hasProfile && <Link to="/profile" className="button min-h-10 justify-start no-underline">My profile</Link>}
            <button type="button" className="button min-h-10 justify-start" onClick={onSignOut} disabled={signingOut}>
              Sign out
            </button>
          </div>
        </div>
      )}
    </div>
  );
}
