import { Wordmark } from './Brand';
import { Fragment, useEffect, useId, useRef, useState, type KeyboardEvent, type ReactNode } from 'react';
import { createPortal } from 'react-dom';
import { ApiError } from './api';
import type { Dependants, MaritalStatus, PayrollSupport, Role, TaxResidency } from './types';

export const roleLabel: Record<Role, string> = {
  ADMIN: 'Admin',
  PAYROLL_OFFICER: 'Payroll Officer',
  EMPLOYEE: 'Employee',
};

export const residencyLabel: Record<TaxResidency, string> = {
  RESIDENT: 'Tax resident',
  NOT_RESIDENT: 'Not a tax resident',
  NOT_DECLARED: 'Not declared',
};
export const maritalLabel: Record<MaritalStatus, string> = {
  SINGLE: 'Single',
  NOT_SINGLE: 'Not single',
  NOT_DECLARED: 'Not declared',
};
export const dependantsLabel: Record<Dependants, string> = {
  NONE: 'No dependants',
  ONE_OR_MORE: 'One or more dependants',
  NOT_DECLARED: 'Not declared',
};

const supportLabel: Record<PayrollSupport, string> = {
  SUPPORTED: 'Within starting tax profile',
  INCOMPLETE: 'Declarations incomplete',
  UNSUPPORTED: 'Outside supported profile',
};

export function SupportBadge({ status }: { status: PayrollSupport }) {
  return <span className={`badge badge-${status.toLowerCase()}`}>{supportLabel[status]}</span>;
}

export const money = (value: number) =>
  new Intl.NumberFormat('en-MY', { style: 'currency', currency: 'MYR' }).format(value);

export function Loading({ label = 'Loading…' }: { label?: string }) {
  return (
    <p role="status" className="state state-loading">
      {label}
    </p>
  );
}

/** `words` is for a screen in another language; an {@link ApiError}'s own message is English and is marked as such there. */
export function ErrorState({ error, onRetry, words }: { error: unknown; onRetry?: () => void; words?: { retry: string; fallback: string } }) {
  const message = error instanceof ApiError ? error.message : words?.fallback ?? 'Something went wrong.';
  return (
    <div role="alert" className="state state-error">
      <p lang={words && error instanceof ApiError ? 'en' : undefined}>{message}</p>
      {onRetry && (
        <button type="button" className="button" onClick={onRetry}>
          {words?.retry ?? 'Try again'}
        </button>
      )}
    </div>
  );
}

export function Empty({ children }: { children: ReactNode }) {
  return <p className="state state-empty">{children}</p>;
}

/** Loads data once (and on demand) and exposes the three states every screen has to handle. */
/**
 * Loads data for the given deps. `loading` is true only while there is nothing to show yet (the first load, or after the deps
 * changed). A {@link reload} with the same deps keeps the current data on screen and sets `refreshing` instead, so a refresh never
 * unmounts the content (and with it any unsaved input or visible message inside it). Each run supersedes the previous one: a slower,
 * older response can never replace a newer one (its effect was cleaned up and its result is dropped).
 */
export function useLoad<T>(loader: () => Promise<T>, deps: unknown[], refreshKey = 0) {
  const [data, setData] = useState<T | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const [tick, setTick] = useState(0);
  const loadedDeps = useRef<unknown[] | null>(null);
  const hasData = useRef(false);

  useEffect(() => {
    let cancelled = false;
    const same = loadedDeps.current !== null && loadedDeps.current.length === deps.length && loadedDeps.current.every((d, i) => Object.is(d, deps[i]));
    loadedDeps.current = deps;
    if (same && hasData.current) {
      setRefreshing(true);            // the same request again, with something already to show: keep it on screen
    } else {
      if (!same) {
        setData(null);
        hasData.current = false;
      }
      setLoading(true);               // new inputs, or nothing to show yet (first load, or a retry after a failure): the page shows its loading state
    }
    setError(null);
    loader()
      .then((result) => {
        if (!cancelled) {
          hasData.current = true;
          setData(result);
        }
      })
      .catch((e: unknown) => {
        if (!cancelled) setError(e);
      })
      .finally(() => {
        if (!cancelled) {
          setLoading(false);
          setRefreshing(false);
        }
      });
    return () => {
      cancelled = true;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [...deps, tick, refreshKey]);

  return { data, error, loading, refreshing, reload: () => setTick((t) => t + 1) };
}

export function Field(props: {
  id: string;
  label: string;
  error?: string;
  hint?: string;
  children: ReactNode;
}) {
  return (
    <div className="field">
      <label htmlFor={props.id}>{props.label}</label>
      {props.children}
      {props.hint && <small id={`${props.id}-hint`}>{props.hint}</small>}
      {props.error && (
        <small id={`${props.id}-error`} role="alert" className="field-error">
          {props.error}
        </small>
      )}
    </div>
  );
}

/** A value with natural break points (after @ and .) so a long email wraps at a boundary, never one letter short of fitting. */
export function BreakableText({ value }: { value: string }) {
  return <>{value.split(/(?<=[@.])/).map((part, i) => <Fragment key={i}>{i > 0 && <wbr />}{part}</Fragment>)}</>;
}

export function DefinitionList({ items, className }: { items: [string, ReactNode][]; className?: string }) {
  return (
    <dl className={className ? `details ${className}` : 'details'}>
      {items.map(([term, value]) => (
        <div key={term}>
          <dt>{term}</dt>
          <dd>{value ?? '—'}</dd>
        </div>
      ))}
    </dl>
  );
}

/** The sign-in, refusal and loading screens: a centred card with the Payroll Insight mark above its heading. */
export function AuthFrame({ children }: { children: ReactNode }) {
  return (
    <main className="auth-page">
      <div className="card narrow">
        <div className="auth-brand" aria-hidden="true"><Wordmark /></div>
        {children}
      </div>
    </main>
  );
}

const FOCUSABLE = 'a[href], button:not(:disabled), input:not(:disabled), select:not(:disabled), textarea:not(:disabled), [tabindex]:not([tabindex="-1"])';

/**
 * A modal dialog. While it is mounted: focus moves into it and Tab / Shift+Tab stay inside it, Escape and a click on the backdrop close it,
 * and when it unmounts focus returns to the control that opened it (when that control is still on the page). The page behind is hidden from
 * assistive technology. Render it only while it is open.
 */
export function Dialog({ title, onClose, children, role = 'dialog', describedBy }: {
  title: string;
  onClose: () => void;
  children: ReactNode;
  role?: 'dialog' | 'alertdialog';
  describedBy?: string;
}) {
  const box = useRef<HTMLDivElement>(null);
  const titleId = useId();
  const close = useRef(onClose);
  close.current = onClose;
  useEffect(() => {
    const opener = document.activeElement as HTMLElement | null;
    const root = box.current;
    const siblings = root?.parentElement?.parentElement ? [...root.parentElement.parentElement.children].filter((n) => n !== root.parentElement) : [];
    siblings.forEach((n) => n.setAttribute('aria-hidden', 'true'));
    // First enabled field or button inside the dialog (a disabled control cannot take focus); the dialog itself when it holds nothing focusable.
    const first = root?.querySelector<HTMLElement>('input:not([type=hidden]):not(:disabled), select:not(:disabled), textarea:not(:disabled)') ?? root?.querySelector<HTMLElement>(FOCUSABLE);
    (first ?? root)?.focus();
    return () => {
      siblings.forEach((n) => n.removeAttribute('aria-hidden'));
      if (opener && document.contains(opener)) opener.focus();
    };
  }, []);
  function onKeyDown(e: KeyboardEvent<HTMLDivElement>) {
    if (e.key === 'Escape') {
      e.stopPropagation();
      close.current();
      return;
    }
    if (e.key !== 'Tab' || !box.current) return;
    const items = [...box.current.querySelectorAll<HTMLElement>(FOCUSABLE)].filter((n) => !n.hidden && n.getAttribute('aria-hidden') !== 'true');
    if (items.length === 0) {
      e.preventDefault();
      return;
    }
    const firstEl = items[0];
    const lastEl = items[items.length - 1];
    if (e.shiftKey && (document.activeElement === firstEl || document.activeElement === box.current)) {
      e.preventDefault();
      lastEl.focus();
    } else if (!e.shiftKey && document.activeElement === lastEl) {
      e.preventDefault();
      firstEl.focus();
    }
  }
  return createPortal(
    <div className="dialog-backdrop" onMouseDown={(e) => { if (e.target === e.currentTarget) close.current(); }}>
      <div ref={box} className="dialog" role={role} aria-modal="true" aria-labelledby={titleId} aria-describedby={describedBy} tabIndex={-1} onKeyDown={onKeyDown}>
        <h2 id={titleId}>{title}</h2>
        {children}
      </div>
    </div>,
    document.body,
  );
}

/**
 * A table that may be wider than its room. It scrolls inside this box, never the page. Only while it really overflows does the box become a
 * keyboard-reachable, named region (arrow keys scroll it) and show a hint plus edge shadows, so a table that fits adds no tab stop and no hint.
 * The name is the table's own (aria-label, aria-labelledby or caption).
 */
export function TableRegion({ children, words }: {
  children: ReactNode;
  words?: { name: string; scrolls: string; hint: string };
}) {
  const box = useRef<HTMLDivElement>(null);
  const hintId = useId();
  const [name, setName] = useState<string | null>(null);   // set only while the table overflows
  useEffect(() => {
    const el = box.current;
    if (!el) return undefined;
    const measure = () => {
      if (el.scrollWidth <= el.clientWidth + 1) { setName(null); return; }
      const table = el.querySelector('table');
      const labelledBy = table?.getAttribute('aria-labelledby');
      const text = table?.getAttribute('aria-label') ?? (labelledBy ? document.getElementById(labelledBy)?.textContent : null) ?? table?.querySelector('caption')?.textContent;
      // a table with no name of its own is named after the heading above it
      const heading = [...document.querySelectorAll('h1, h2, h3')].filter((h) => h.compareDocumentPosition(el) & Node.DOCUMENT_POSITION_FOLLOWING).pop()?.textContent;
      setName(text?.trim() || heading?.trim() || '');
    };
    measure();
    if (typeof ResizeObserver === 'undefined') return undefined;
    const observer = new ResizeObserver(measure);
    observer.observe(el);
    if (el.firstElementChild) observer.observe(el.firstElementChild);
    return () => observer.disconnect();
  }, []);
  const overflowing = name !== null;
  return (
    <div className="table-region" data-overflowing={overflowing || undefined}>
      <div
        ref={box}
        className="table-scroll"
        {...(overflowing ? { role: 'region', 'aria-label': `${name || (words?.name ?? 'Table')}, ${words?.scrolls ?? 'scrolls sideways'}`, 'aria-describedby': hintId, tabIndex: 0 } : {})}
      >
        {children}
      </div>
      {overflowing && <p id={hintId} className="scroll-hint">{words?.hint ?? 'This table is wider than the screen. Scroll sideways, or focus it and use the arrow keys, to see every column.'}</p>}
    </div>
  );
}

/** The colour of a status pill: amber while something awaits a decision, green once it is approved, scheduled or paid, red when refused. */
export function statusTone(status: string): string {
  if (['APPROVED', 'SCHEDULED', 'PAID', 'COMPLETE', 'CURRENT'].includes(status)) return 'badge-supported';
  if (['PENDING', 'ENTITLED', 'DRAFT'].includes(status)) return 'badge-incomplete';
  if (['REJECTED', 'INVALIDATED', 'BLOCKED'].includes(status)) return 'badge-unsupported';
  return '';
}
