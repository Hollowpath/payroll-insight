import { useLayoutEffect, useRef, type ReactNode } from 'react';
import { Field } from '../../components';
import type { CalculatorHistory } from '../../types';
import { currentSalaryIndex, type Draft } from './draft';

type Errors = Record<string, string>;
type Change = (next: Draft) => void;
interface Props {
  draft: Draft;
  errors: Errors;
  onChange: Change;
}

export const inputId = (path: string) => `calc-${path.replace(/[^A-Za-z0-9]+/g, '-')}`;

/** One labelled control. The server's message for this path is shown beside it and announced with it. */
function Control({ path, label, errors, hint, children }: {
  path: string;
  label: string;
  errors: Errors;
  hint?: string;
  children: (attrs: { id: string; 'aria-invalid'?: true; 'aria-describedby'?: string }) => ReactNode;
}) {
  const id = inputId(path);
  const error = errors[path];
  const describedBy = [hint ? `${id}-hint` : '', error ? `${id}-error` : ''].filter(Boolean).join(' ');
  return (
    <Field id={id} label={label} error={error} hint={hint}>
      {children({ id, 'aria-invalid': error ? true : undefined, 'aria-describedby': describedBy || undefined })}
    </Field>
  );
}

function Text({ path, label, errors, value, onValue, type = 'text', inputMode, hint }: {
  path: string;
  label: string;
  errors: Errors;
  value: string;
  onValue: (value: string) => void;
  type?: 'text' | 'date';
  inputMode?: 'decimal' | 'numeric';
  hint?: string;
}) {
  return (
    <Control path={path} label={label} errors={errors} hint={hint}>
      {(attrs) => <input {...attrs} type={type} inputMode={inputMode} autoComplete="off" value={value} onChange={(e) => onValue(e.target.value)} />}
    </Control>
  );
}

function Choice({ path, label, errors, value, options, onValue }: {
  path: string;
  label: string;
  errors: Errors;
  value: string;
  options: [string, string][];
  onValue: (value: string) => void;
}) {
  return (
    <Control path={path} label={label} errors={errors}>
      {(attrs) => (
        <select {...attrs} value={value} onChange={(e) => onValue(e.target.value)}>
          {options.map(([v, text]) => <option key={v} value={v}>{text}</option>)}
        </select>
      )}
    </Control>
  );
}

const CLASSIFICATIONS: [string, string][] = [['STANDARD_NON_MANUAL', 'Standard non-manual'], ['MANUAL_LABOUR', 'Manual labour'],
  ['VEHICLE_OPERATOR', 'Vehicle operator'], ['MANUAL_LABOUR_SUPERVISOR', 'Manual-labour supervisor'], ['DOMESTIC_EMPLOYEE', 'Domestic employee']];

const replaceAt = <T,>(list: T[], i: number, item: T) => list.map((x, j) => (j === i ? item : x));
const removeAt = <T,>(list: T[], i: number) => list.filter((_, j) => j !== i);

function AddButton({ children, onClick }: { children: ReactNode; onClick: () => void }) {
  return <button type="button" className="button calc-add" onClick={onClick}>{children}</button>;
}
function RemoveButton({ what, onClick }: { what: string; onClick: () => void }) {
  return <button type="button" className="link-button" onClick={onClick}>Remove {what}</button>;
}

/** Where a new overtime or leave line starts: the month's first weekday that is not a holiday of the scenario. */
function firstWorkingDay(draft: Draft): string {
  for (let day = 1; day <= 28; day++) {
    const date = `${draft.month}-${String(day).padStart(2, '0')}`;
    const weekday = new Date(`${date}T00:00:00Z`).getUTCDay();
    if (weekday !== 0 && weekday !== 6 && !draft.companyHolidays.includes(date)) return date;
  }
  return `${draft.month}-01`;
}

/** The inputs most scenarios change: basic salary, overtime and leave. */
export function MainInputs({ draft, errors, onChange }: Props) {
  const current = currentSalaryIndex(draft.salaries);
  const salary = draft.salaries[current];
  return (
    <>
      {salary && (
        <Text path={`salaries[${current}].monthlyBasic`} label="Monthly basic salary (RM)" errors={errors} inputMode="decimal"
          hint={`In effect from ${salary.effectiveFrom || 'a date you choose under More inputs'}.`} value={salary.monthlyBasic}
          onValue={(monthlyBasic) => onChange({ ...draft, salaries: replaceAt(draft.salaries, current, { ...salary, monthlyBasic }) })} />
      )}

      <h3>Overtime</h3>
      {draft.overtime.length === 0 && <p className="muted">No overtime in this scenario.</p>}
      {draft.overtime.map((line, i) => (
        <fieldset key={i} className="calc-row">
          <legend>Overtime line {i + 1}</legend>
          <Text path={`overtime[${i}].workDate`} label="Work date" type="date" errors={errors} value={line.workDate}
            onValue={(workDate) => onChange({ ...draft, overtime: replaceAt(draft.overtime, i, { ...line, workDate }) })} />
          <Text path={`overtime[${i}].minutes`} label="Minutes" inputMode="numeric" errors={errors} value={line.minutes}
            onValue={(minutes) => onChange({ ...draft, overtime: replaceAt(draft.overtime, i, { ...line, minutes }) })} />
          <RemoveButton what={`overtime line ${i + 1}`} onClick={() => onChange({ ...draft, overtime: removeAt(draft.overtime, i) })} />
        </fieldset>
      ))}
      <AddButton onClick={() => onChange({ ...draft, overtime: [...draft.overtime, { workDate: firstWorkingDay(draft), minutes: '60' }] })}>Add overtime</AddButton>

      <h3>Leave</h3>
      {draft.leave.length === 0 && <p className="muted">No leave in this scenario.</p>}
      {draft.leave.map((leave, i) => {
        const set = (patch: Partial<typeof leave>) => onChange({ ...draft, leave: replaceAt(draft.leave, i, { ...leave, ...patch }) });
        return (
          <fieldset key={i} className="calc-row">
            <legend>Leave entry {i + 1}</legend>
            <Choice path={`leave[${i}].kind`} label="Leave type" errors={errors} value={leave.kind}
              options={[['UNPAID', 'Unpaid leave'], ['ANNUAL', 'Annual leave (paid)']]} onValue={(kind) => set({ kind: kind as 'ANNUAL' | 'UNPAID' })} />
            <Text path={`leave[${i}].start`} label="First day" type="date" errors={errors} value={leave.start} onValue={(start) => set({ start })} />
            <Text path={`leave[${i}].end`} label="Last day" type="date" errors={errors} value={leave.end} onValue={(end) => set({ end })} />
            <RemoveButton what={`leave entry ${i + 1}`} onClick={() => onChange({ ...draft, leave: removeAt(draft.leave, i) })} />
          </fieldset>
        );
      })}
      <AddButton onClick={() => onChange({ ...draft, leave: [...draft.leave, { kind: 'UNPAID', start: firstWorkingDay(draft), end: firstWorkingDay(draft) }] })}>Add unpaid leave</AddButton>
    </>
  );
}

/** A collapsed group of less common inputs. It opens itself when one of its inputs has an error. */
function Group({ title, paths, errors, shownAbove, children }: { title: string; paths: string[]; errors: Errors; shownAbove?: string; children: ReactNode }) {
  const box = useRef<HTMLDetailsElement>(null);
  const failing = Object.keys(errors).some((key) => key !== shownAbove && paths.some((p) => key.startsWith(p)));
  // Before paint, so the errors never appear with their group still closed.
  useLayoutEffect(() => {
    if (failing && box.current) box.current.open = true;
  }, [failing, errors]);
  return (
    <details ref={box} className="calc-group">
      <summary>{title}{failing ? ' (needs attention)' : ''}</summary>
      {children}
    </details>
  );
}

function DateList({ name, title, item, draft, errors, onChange }: Props & {
  name: 'companyHolidays' | 'unclassifiedHolidayDates' | 'substituteDates';
  title: string;
  item: string;
}) {
  const dates = draft[name];
  return (
    <fieldset>
      <legend>{title}</legend>
      {dates.length === 0 && <p className="muted">None.</p>}
      {dates.map((date, i) => (
        <div key={i} className="calc-date">
          <Text path={`${name}[${i}]`} label={`${item} ${i + 1}`} type="date" errors={errors} value={date}
            onValue={(v) => onChange({ ...draft, [name]: replaceAt(dates, i, v) })} />
          <RemoveButton what={`${item.toLowerCase()} ${i + 1}`} onClick={() => onChange({ ...draft, [name]: removeAt(dates, i) })} />
        </div>
      ))}
      <AddButton onClick={() => onChange({ ...draft, [name]: [...dates, ''] })}>Add {item.toLowerCase()}</AddButton>
    </fieldset>
  );
}

function History({ name, label, draft, errors, onChange }: Props & { name: 'act4History' | 'act800History'; label: string }) {
  const history = draft[name];
  return (
    <>
      <Choice path={`${name}.type`} label={label} errors={errors} value={history.type}
        options={[['UNKNOWN', 'Unknown (not declared)'], ['NO_PRIOR', 'No contribution before this employment'], ['FIRST_ON', 'First contribution on a date']]}
        onValue={(type) => onChange({ ...draft, [name]: { type: type as CalculatorHistory['type'], date: type === 'FIRST_ON' ? history.date : null } })} />
      {history.type === 'FIRST_ON' && (
        <Text path={`${name}.date`} label={`${label}: first contribution date`} type="date" errors={errors} value={history.date ?? ''}
          onValue={(date) => onChange({ ...draft, [name]: { type: history.type, date } })} />
      )}
    </>
  );
}

export function AdvancedInputs({ draft, errors, onChange }: Props) {
  const current = currentSalaryIndex(draft.salaries);
  const tax = (patch: Partial<Draft['tax']>) => onChange({ ...draft, tax: { ...draft.tax, ...patch } });
  const ytd = (patch: Partial<Draft['yearToDate']>) => onChange({ ...draft, yearToDate: { ...draft.yearToDate, ...patch } });
  return (
    <>
      <h3>More inputs</h3>
      <Group title="Employment and salary dates" paths={['dateOfBirth', 'joinDate', 'lastWorkingDay', 'classifications', 'salaries']} errors={errors}
        shownAbove={`salaries[${currentSalaryIndex(draft.salaries)}].monthlyBasic`}>
        <Text path="dateOfBirth" label="Date of birth" type="date" errors={errors} value={draft.dateOfBirth} onValue={(dateOfBirth) => onChange({ ...draft, dateOfBirth })} />
        <Text path="joinDate" label="Join date" type="date" errors={errors} value={draft.joinDate} onValue={(joinDate) => onChange({ ...draft, joinDate })} />
        <Text path="lastWorkingDay" label="Last working day (optional)" type="date" errors={errors} value={draft.lastWorkingDay ?? ''}
          onValue={(v) => onChange({ ...draft, lastWorkingDay: v || null })} />
        {draft.classifications.length === 0 && <p className="muted">No occupational classification declared, so overtime cannot be calculated.</p>}
        {draft.classifications.map((entry, i) => {
          const set = (patch: Partial<typeof entry>) => onChange({ ...draft, classifications: replaceAt(draft.classifications, i, { ...entry, ...patch }) });
          return (
            <fieldset key={i}>
              <legend>Classification entry {i + 1}</legend>
              <Text path={`classifications[${i}].effectiveFrom`} label="Classification effective from" type="date" errors={errors} value={entry.effectiveFrom}
                onValue={(effectiveFrom) => set({ effectiveFrom })} />
              <Choice path={`classifications[${i}].classification`} label="Occupational classification" errors={errors} value={entry.classification}
                options={CLASSIFICATIONS} onValue={(classification) => set({ classification })} />
              <RemoveButton what={`classification entry ${i + 1}`} onClick={() => onChange({ ...draft, classifications: removeAt(draft.classifications, i) })} />
            </fieldset>
          );
        })}
        <AddButton onClick={() => onChange({ ...draft, classifications: [...draft.classifications,
          { effectiveFrom: draft.classifications.length === 0 ? draft.joinDate : `${draft.month}-15`, classification: 'STANDARD_NON_MANUAL' }] })}>
          {draft.classifications.length === 0 ? 'Add classification' : 'Add classification change'}
        </AddButton>
        {draft.salaries.map((salary, i) => {
          const set = (patch: Partial<typeof salary>) => onChange({ ...draft, salaries: replaceAt(draft.salaries, i, { ...salary, ...patch }) });
          return (
            <fieldset key={i}>
              <legend>Salary entry {i + 1}{i === current ? ' (main basic salary)' : ''}</legend>
              <Text path={`salaries[${i}].effectiveFrom`} label="Effective from" type="date" errors={errors} value={salary.effectiveFrom} onValue={(effectiveFrom) => set({ effectiveFrom })} />
              {i !== current && (
                <>
                  <Text path={`salaries[${i}].monthlyBasic`} label="Basic salary (RM)" inputMode="decimal" errors={errors} value={salary.monthlyBasic} onValue={(monthlyBasic) => set({ monthlyBasic })} />
                  <RemoveButton what={`salary entry ${i + 1}`} onClick={() => onChange({ ...draft, salaries: removeAt(draft.salaries, i) })} />
                </>
              )}
            </fieldset>
          );
        })}
        <AddButton onClick={() => onChange({ ...draft, salaries: [...draft.salaries, { effectiveFrom: `${draft.month}-15`, monthlyBasic: draft.salaries[current]?.monthlyBasic ?? '' }] })}>
          Add salary change
        </AddButton>
      </Group>
      <Group title="Working calendar" paths={['companyHolidays', 'unclassifiedHolidayDates', 'substituteDates']} errors={errors}>
        <DateList name="companyHolidays" title="Company holidays" item="Holiday" draft={draft} errors={errors} onChange={onChange} />
        <DateList name="substituteDates" title="Substitute days" item="Substitute day" draft={draft} errors={errors} onChange={onChange} />
        <DateList name="unclassifiedHolidayDates" title="Unclassified holidays (make the month unsupported)" item="Unclassified holiday" draft={draft} errors={errors} onChange={onChange} />
      </Group>
      <Group title="Contribution history" paths={['act4History', 'act800History']} errors={errors}>
        <History name="act4History" label="Act 4 (SOCSO) history" draft={draft} errors={errors} onChange={onChange} />
        <History name="act800History" label="Act 800 (EIS) history" draft={draft} errors={errors} onChange={onChange} />
      </Group>
      <Group title="Tax profile and year to date" paths={['tax', 'yearToDate']} errors={errors}>
        <Choice path="tax.residency" label="Tax residency" errors={errors} value={draft.tax.residency}
          options={[['RESIDENT', 'Tax resident'], ['NOT_RESIDENT', 'Not a tax resident'], ['NOT_DECLARED', 'Not declared']]} onValue={(residency) => tax({ residency })} />
        <Choice path="tax.marital" label="Marital status" errors={errors} value={draft.tax.marital}
          options={[['SINGLE', 'Single'], ['NOT_SINGLE', 'Not single'], ['NOT_DECLARED', 'Not declared']]} onValue={(marital) => tax({ marital })} />
        <Choice path="tax.dependants" label="Dependants" errors={errors} value={draft.tax.dependants}
          options={[['NONE', 'No dependants'], ['ONE_OR_MORE', 'One or more dependants'], ['NOT_DECLARED', 'Not declared']]} onValue={(dependants) => tax({ dependants })} />
        <label htmlFor={inputId('tax.noOtherItems')}>
          <input id={inputId('tax.noOtherItems')} type="checkbox" checked={draft.tax.noOtherItems} aria-describedby={errors['tax.noOtherItems'] ? `${inputId('tax.noOtherItems')}-error` : undefined}
            onChange={(e) => tax({ noOtherItems: e.target.checked })} />
          No other tax items (prior employer income, optional claims, zakat, benefits and the like)
        </label>
        {errors['tax.noOtherItems'] && <small id={`${inputId('tax.noOtherItems')}-error`} role="alert" className="field-error">{errors['tax.noOtherItems']}</small>}
        <Text path="yearToDate.gross" label="Year-to-date gross pay (RM)" inputMode="decimal" errors={errors} value={draft.yearToDate.gross} onValue={(gross) => ytd({ gross })} />
        <Text path="yearToDate.epf" label="Year-to-date employee EPF (RM)" inputMode="decimal" errors={errors} value={draft.yearToDate.epf} onValue={(epf) => ytd({ epf })} />
        <Text path="yearToDate.pcb" label="Year-to-date PCB (RM)" inputMode="decimal" errors={errors} value={draft.yearToDate.pcb} onValue={(pcb) => ytd({ pcb })} />
      </Group>
    </>
  );
}
