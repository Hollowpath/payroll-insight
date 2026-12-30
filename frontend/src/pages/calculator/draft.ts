import type { CalculatorScenario } from '../../types';

/** The editable form of a scenario: the server's shape, with overtime minutes kept as typed text. */
export type Draft = Omit<CalculatorScenario, 'overtime'> & { overtime: { workDate: string; minutes: string }[] };

export const toDraft = (s: CalculatorScenario): Draft => ({
  ...s,
  overtime: s.overtime.map((line) => ({ workDate: line.workDate, minutes: String(line.minutes) })),
});

const amount = (text: string) => text.replace(/[,\s]/g, '');

export const toScenario = (d: Draft): CalculatorScenario => ({
  ...d,
  lastWorkingDay: d.lastWorkingDay || null,
  salaries: d.salaries.map((s) => ({ effectiveFrom: s.effectiveFrom, monthlyBasic: amount(s.monthlyBasic) })),
  overtime: d.overtime.map((line) => ({ workDate: line.workDate, minutes: Number(line.minutes) })),
  yearToDate: { gross: amount(d.yearToDate.gross), epf: amount(d.yearToDate.epf), pcb: amount(d.yearToDate.pcb) },
});

/** The row the main "Basic salary" input edits: the one that takes effect last. */
export function currentSalaryIndex(salaries: Draft['salaries']): number {
  return salaries.reduce((best, s, i) => (s.effectiveFrom >= salaries[best].effectiveFrom ? i : best), 0);
}

/**
 * Inputs that are still blank, in words. Only emptiness is checked here: every rule about what a value may be belongs to the server.
 */
export function missingInputs(d: Draft): string[] {
  const missing: string[] = [];
  const need = (value: string | null, what: string) => {
    if (!value?.trim()) missing.push(what);
  };
  if (d.salaries.length === 0) missing.push('a basic salary');
  d.salaries.forEach((s, i) => {
    need(s.monthlyBasic, `basic salary (salary entry ${i + 1})`);
    need(s.effectiveFrom, `effective date (salary entry ${i + 1})`);
  });
  d.classifications.forEach((c, i) => need(c.effectiveFrom, `effective date (classification ${i + 1})`));
  need(d.dateOfBirth, 'date of birth');
  need(d.joinDate, 'join date');
  d.overtime.forEach((line, i) => {
    need(line.workDate, `work date (overtime line ${i + 1})`);
    if (!/^\d{1,6}$/.test(line.minutes.trim())) missing.push(`whole minutes (overtime line ${i + 1})`);
  });
  d.leave.forEach((l, i) => {
    need(l.start, `first day (leave entry ${i + 1})`);
    need(l.end, `last day (leave entry ${i + 1})`);
  });
  [['company holiday', d.companyHolidays], ['unclassified holiday', d.unclassifiedHolidayDates], ['substitute day', d.substituteDates]].forEach(
    ([what, dates]) => (dates as string[]).forEach((date, i) => need(date, `date (${what as string} ${i + 1})`)),
  );
  if (d.act4History.type === 'FIRST_ON') need(d.act4History.date, 'Act 4 first contribution date');
  if (d.act800History.type === 'FIRST_ON') need(d.act800History.date, 'Act 800 first contribution date');
  need(d.yearToDate.gross, 'year-to-date gross pay');
  need(d.yearToDate.epf, 'year-to-date EPF');
  need(d.yearToDate.pcb, 'year-to-date PCB');
  return missing;
}

/** Every input path on the form, so that a server error for a path with no input of its own is still shown. */
export function fieldPaths(d: Draft): Set<string> {
  const paths = [
    'month', 'dateOfBirth', 'joinDate', 'lastWorkingDay', 'act4History.type', 'act800History.type',
    'tax.residency', 'tax.marital', 'tax.dependants', 'tax.noOtherItems', 'yearToDate.gross', 'yearToDate.epf', 'yearToDate.pcb',
  ];
  d.salaries.forEach((_, i) => paths.push(`salaries[${i}].monthlyBasic`, `salaries[${i}].effectiveFrom`));
  d.classifications.forEach((_, i) => paths.push(`classifications[${i}].effectiveFrom`, `classifications[${i}].classification`));
  d.overtime.forEach((_, i) => paths.push(`overtime[${i}].workDate`, `overtime[${i}].minutes`));
  d.leave.forEach((_, i) => paths.push(`leave[${i}].kind`, `leave[${i}].start`, `leave[${i}].end`));
  (['companyHolidays', 'unclassifiedHolidayDates', 'substituteDates'] as const).forEach((key) => d[key].forEach((_, i) => paths.push(`${key}[${i}]`)));
  if (d.act4History.type === 'FIRST_ON') paths.push('act4History.date');
  if (d.act800History.type === 'FIRST_ON') paths.push('act800History.date');
  return new Set(paths);
}
