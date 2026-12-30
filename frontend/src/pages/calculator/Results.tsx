import { DefinitionList, TableRegion } from '../../components';
import { monthName } from '../../months';
import type { CalculatorComparison, CalculatorDifference, CalculatorResult } from '../../types';
import { UNAVAILABLE, changeText, direction, rm } from './format';

/** The headline: the scenario's take-home pay beside the baseline's, with the server's signed difference. */
export function TakeHome({ comparison, month, synthetic }: { comparison: CalculatorComparison; month: string; synthetic: boolean }) {
  const { baseline, scenario, differences } = comparison;
  const net = differences.find((d) => d.key === 'netPay');
  const change = net?.change ?? null;
  return (
    <div className="figure-hero">
      <div>
        <span className="label">Estimated take-home pay, {monthName(month, true)}{synthetic ? ' (synthetic scenario)' : ''}</span>
        <span className="value">{scenario.netPay === null ? 'Not calculated' : rm(scenario.netPay)}</span>
      </div>
      <div>
        <span className="label">{synthetic ? 'Synthetic baseline' : 'Baseline'}</span>
        <span className="value sm">{baseline.netPay === null ? 'Not calculated' : rm(baseline.netPay)}</span>
      </div>
      <div>
        <span className="label">Difference (scenario minus baseline)</span>
        <span className={`value sm calc-change calc-change-${direction(change)}`}>{changeText(change)}</span>
      </div>
    </div>
  );
}

function Reasons({ title, result }: { title: string; result: CalculatorResult }) {
  return (
    <div className="state state-error" role="group" aria-label={title}>
      <p><strong>{title}</strong></p>
      <ul>
        {result.reasons.map((r, i) => <li key={i}><strong>{r.component}:</strong> {r.message}</li>)}
      </ul>
      <p>No amounts are shown for a calculation that is not supported. Change the inputs named above, or reset to the baseline.</p>
    </div>
  );
}

const GROUPS: [CalculatorDifference['group'], string][] = [
  ['TOTAL', 'Totals and employer cost'],
  ['EARNING', 'Earnings'],
  ['DEDUCTION', 'Employee deductions'],
  ['EMPLOYER', 'Employer contributions'],
];

function Differences({ caption, rows }: { caption: string; rows: CalculatorDifference[] }) {
  return (
    <TableRegion>
      <table className="table table--stacked">
        <caption>{caption}</caption>
        <thead>
          <tr><th scope="col">Component</th><th scope="col" className="num">Baseline</th><th scope="col" className="num">Scenario</th><th scope="col" className="num">Change</th></tr>
        </thead>
        <tbody>
          {rows.map((d) => (
            <tr key={d.key} className={d.key === 'netPay' ? 'row-net' : undefined}>
              <th scope="row">{d.label}</th>
              <td className="num" data-label="Baseline">{rm(d.baseline)}</td>
              <td className="num" data-label="Scenario">{rm(d.scenario)}</td>
              <td className="num" data-label="Change"><span className={`calc-change calc-change-${direction(d.change)}`}>{changeText(d.change)}</span></td>
            </tr>
          ))}
        </tbody>
      </table>
    </TableRegion>
  );
}

function Basis({ result }: { result: CalculatorResult }) {
  const b = result.basis;
  const count = (n: number | null) => (n === null ? UNAVAILABLE : String(n));
  return (
    <>
      <h3>Basis of the scenario</h3>
      <DefinitionList items={[
        ['Calendar days in month', count(b.calendarDaysInMonth)],
        ['Eligible calendar days', count(b.eligibleCalendarDays)],
        ['Scheduled working days', count(b.scheduledWorkingDays)],
        ['Paid working days', count(b.paidWorkingDays)],
        ['Annual leave days', count(b.annualLeaveDays)],
        ['Unpaid working days', count(b.unpaidWorkingDays)],
        ['Overtime minutes', count(b.overtimeMinutes)],
      ]} />
      {b.assumptions.length > 0 && (
        <>
          <h4>Assumptions</h4>
          <ul>{b.assumptions.map((a) => <li key={a}>{a}</li>)}</ul>
        </>
      )}
      {b.rules.length > 0 && (
        <details>
          <summary>Statutory rules applied</summary>
          <ul>{b.rules.map((r) => <li key={`${r.scheme}-${r.ruleId}`}>{r.scheme}: {r.ruleId}</li>)}</ul>
        </details>
      )}
    </>
  );
}

export function Breakdown({ comparison }: { comparison: CalculatorComparison }) {
  const { baseline, scenario, differences } = comparison;
  return (
    <>
      {scenario.status === 'UNSUPPORTED' && <Reasons title="This scenario cannot be calculated" result={scenario} />}
      {baseline.status === 'UNSUPPORTED' && <Reasons title="The baseline cannot be calculated" result={baseline} />}
      {(scenario.status === 'SUPPORTED' || baseline.status === 'SUPPORTED') && GROUPS.map(([group, caption]) => {
        const rows = differences.filter((d) => d.group === group);
        return rows.length === 0 ? null : <Differences key={group} caption={caption} rows={rows} />;
      })}
      <Basis result={scenario} />
    </>
  );
}
