import type { ReactNode } from 'react';

/** The Payroll Insight mark: a rounded square holding three rising bars. Decorative; the wordmark beside it carries the name. */
export function BrandMark({ className = 'brand-mark' }: { className?: string }) {
  return (
    <svg className={className} viewBox="0 0 32 32" aria-hidden="true" focusable="false">
      <rect width="32" height="32" rx="8" fill="var(--accent)" />
      <rect x="7" y="16" width="4.5" height="9" rx="1.2" fill="var(--on-accent)" />
      <rect x="13.75" y="11" width="4.5" height="14" rx="1.2" fill="var(--on-accent)" />
      <rect x="20.5" y="6" width="4.5" height="19" rx="1.2" fill="var(--on-accent)" />
    </svg>
  );
}

/** Mark and wordmark. `as` lets the header render it as a link and the sign-in card as plain text. */
export function Wordmark({ tag }: { tag?: ReactNode }) {
  return (
    <>
      <BrandMark />
      <span className="brand-name"><strong>Payroll</strong> Insight</span>
      {tag}
    </>
  );
}
