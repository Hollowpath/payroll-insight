import { PAYROLL_YEAR } from './PayrollPage';

/** These screens open on the calendar year, which may not be the payroll year: say which year is being edited and offer the other. */
export function YearNotice({ year, onChange }: { year: number; onChange: (year: number) => void }) {
  if (year === PAYROLL_YEAR) return null;
  return (
    <p className="warning">
      You are viewing {year}. Payroll is run for {PAYROLL_YEAR}.{' '}
      <button type="button" className="link-button" onClick={() => onChange(PAYROLL_YEAR)}>Show {PAYROLL_YEAR}</button>
    </p>
  );
}
