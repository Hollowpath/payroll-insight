import { Link, useParams } from 'react-router-dom';
import { api, ApiError } from '../api';
import { useAuth } from '../auth';
import { ErrorState, Loading, useLoad } from '../components';
import { monthName } from '../months';
import type { ReviewOptions } from '../types';
import { Investigation } from './review/Investigation';
import './review/review.css';

const MONTH = /^\d{4}-(0[1-9]|1[0-2])$/;

/** AI Payroll Review for Admin and Payroll Officer: a read-only investigation of one run's saved figures. */
export function PayrollReviewPage() {
  const { month = '' } = useParams();
  const { user } = useAuth();
  const valid = MONTH.test(month);
  return (
    <section aria-labelledby="review-h" className="pay-statement review-page">
      <p><Link to={valid ? `/payroll/${month}` : '/payroll'} className="back-link">← {valid ? `Back to ${monthName(month, true)} run` : 'All payroll runs'}</Link></p>
      <h1 id="review-h">AI Payroll Review</h1>
      <p className="muted">Ask why pay changed, who contributed and what the saved evidence shows. Read-only: nothing here changes payroll.</p>
      {valid ? (
        // A different month, person or role starts from nothing: no transcript or context can carry across.
        <Loader key={`${month}|${user?.userId}|${user?.role}`} month={month} />
      ) : (
        <p role="alert" className="state state-error">Choose a month in the form YYYY-MM.</p>
      )}
    </section>
  );
}

function Loader({ month }: { month: string }) {
  const { data, error, loading, reload } = useLoad<ReviewOptions>(() => api.reviewOptions(month), [month]);
  if (loading) return <Loading />;
  if (error instanceof ApiError && (error.status === 400 || error.status === 404)) return <p role="alert" className="state state-error">{error.message}</p>;
  if (error || !data) return <ErrorState error={error} onRetry={reload} />;
  return <Investigation month={month} options={data} />;
}
