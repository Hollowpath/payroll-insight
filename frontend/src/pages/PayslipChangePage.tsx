import type { ReactNode } from 'react';
import { ArrowLeftIcon, DocumentTextIcon } from '@heroicons/react/24/outline';
import { Link, useParams } from 'react-router-dom';
import { ApiError, api } from '../api';
import { ErrorState, Loading, TableRegion, useLoad } from '../components';
import { monthNames } from '../months';
import type { PayslipChange, PayslipChangeLine } from '../types';
import { NOT_AVAILABLE, UUID } from './PayslipsPage';
import { ringgit, tidy } from './review/AnswerView';

/** Saved amounts and signed changes keep the server's digits: only "RM" and thousands separators are added, with nothing recomputed. */
const rm = (saved: string | null) => (saved === null ? 'not in this month' : ringgit(saved));

function Row({ line, from, to }: { line: PayslipChangeLine; from: string; to: string }) {
  return (
    <tr>
      <th scope="row">{line.label}</th>
      <td data-label={`Comparison (${from})`}><span className="nowrap">{rm(line.previous)}</span></td>
      <td data-label={`Selected (${to})`}><span className="nowrap">{rm(line.selected)}</span></td>
      <td data-label="Change (selected minus comparison)"><span className="nowrap">{rm(line.change)}</span>{line.changed ? ' (changed)' : ' (no change)'}</td>
    </tr>
  );
}

function Table({ caption, lines, from, to }: { caption: string; lines: PayslipChangeLine[]; from: string; to: string }) {
  return (
    <TableRegion><table className="table table--stacked">
      <caption>{caption}</caption>
      <thead>
        <tr><th scope="col">Component</th><th scope="col">Comparison ({from})</th><th scope="col">Selected ({to})</th><th scope="col">Change (selected minus comparison)</th></tr>
      </thead>
      <tbody>{lines.map((l) => <Row key={l.code} line={l} from={from} to={to} />)}</tbody>
    </table></TableRegion>
  );
}

const BACK_TO_LIST = <p><Link to="/payslips" className="back-link">Back to my payslips</Link></p>;

/** The page title with, beside it, the actions that apply to it. The actions wrap, and each one stays together as a unit, on a narrow screen. */
function PageHead({ children }: { children?: ReactNode }) {
  return (
    <div className="mb-4 flex flex-wrap items-start justify-between gap-x-6 gap-y-3">
      <h1 id="change-h" className="m-0">Why did my net pay change?</h1>
      {children}
    </div>
  );
}

/**
 * The guided question "Why did my net pay change?" for one selected Paid payslip and one other Paid payslip the caller chose.
 * Fixed wording from the saved results, read-only, no AI model. The route component only validates the pair; the loader below is
 * keyed by that pair, so a different pair always starts with fresh state and can never show the previous pair's figures or links.
 * If either id is malformed or identical, or the server refuses, the same neutral message is shown with no figures and no payslip links.
 */
export function PayslipChangePage() {
  const { runId = '', comparisonRunId = '' } = useParams();
  // A malformed id never reaches the API.
  const valid = UUID.test(runId) && UUID.test(comparisonRunId) && runId.toLowerCase() !== comparisonRunId.toLowerCase();
  return (
    <section aria-labelledby="change-h" className="pay-statement">
      {valid ? (
        <ComparisonLoader key={`${runId.toLowerCase()}|${comparisonRunId.toLowerCase()}`} runId={runId} comparisonRunId={comparisonRunId} />
      ) : (
        <>
          <PageHead />
          <p role="alert" className="state state-error">{NOT_AVAILABLE}</p>
          {BACK_TO_LIST}
        </>
      )}
    </section>
  );
}

const actionClass = 'button min-h-11 gap-2 whitespace-nowrap no-underline';

function ComparisonLoader({ runId, comparisonRunId }: { runId: string; comparisonRunId: string }) {
  const { data, error, loading, reload } = useLoad<PayslipChange>(() => api.myPayslipChange(runId, comparisonRunId), [runId, comparisonRunId]);
  const unavailable = error instanceof ApiError && error.status === 404;
  const ready = !loading && !error && data;
  // The labels come from the months the server returned, never from a fixed month, and each link goes to that month's own payslip.
  const [selectedName, comparisonName] = ready ? monthNames(data.selected.wageMonth, data.comparison.wageMonth) : ['', ''];
  return (
    <>
      <PageHead>
        {ready && (
          <nav aria-label="Payslips in this comparison" className="flex flex-wrap gap-3 max-[40rem]:w-full max-[40rem]:flex-col">
            <Link className={`${actionClass} primary`} to={`/payslips?payslip=${encodeURIComponent(data.selected.runId)}`}>
              <ArrowLeftIcon className="size-5 shrink-0" aria-hidden="true" />
              Back to {selectedName} payslip
            </Link>
            <Link className={actionClass} to={`/payslips?payslip=${encodeURIComponent(data.comparison.runId)}`}>
              <DocumentTextIcon className="size-5 shrink-0" aria-hidden="true" />
              View {comparisonName} payslip
            </Link>
          </nav>
        )}
      </PageHead>
      {loading && <Loading />}
      {!loading && unavailable && <p role="alert" className="state state-error">{NOT_AVAILABLE}</p>}
      {!loading && error != null && !unavailable && <ErrorState error={error} onRetry={reload} />}
      {ready && (
        <>
          <p className="muted" role="note">Based on saved payroll figures</p>
          <dl className="details">
            <div><dt>Selected month</dt><dd>{data.selected.wageMonth}</dd></div>
            <div><dt>Comparison month</dt><dd>{data.comparison.wageMonth}</dd></div>
            <div><dt>Net pay change</dt><dd>{rm(data.net.change)} ({data.net.changed ? 'changed' : 'no change'})</dd></div>
          </dl>
          <p>{data.direction}</p>
          <p>{tidy(data.explanation)}</p>
          <Table caption="Earnings and deductions" lines={data.components} from={data.comparison.wageMonth} to={data.selected.wageMonth} />
          <Table caption="Totals and net pay" lines={[...data.totals, data.net]} from={data.comparison.wageMonth} to={data.selected.wageMonth} />
          <p className="muted">{data.source}</p>
        </>
      )}
      {(loading || !data) && BACK_TO_LIST}
    </>
  );
}
