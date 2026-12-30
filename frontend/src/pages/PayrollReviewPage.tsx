import { useState } from 'react';
import { Link, useParams } from 'react-router-dom';
import { api, ApiError } from '../api';
import { useAuth } from '../auth';
import { ErrorState, Loading, useLoad } from '../components';
import type { ReviewLanguage, ReviewOptions } from '../types';
import { Investigation } from './review/Investigation';
import { PAGE, reviewMonth } from './review/labels';
import './review/review.css';

const MONTH = /^\d{4}-(0[1-9]|1[0-2])$/;

/** AI Payroll Review for Admin and Payroll Officer: a read-only investigation of one run's saved figures. */
export function PayrollReviewPage() {
  const { month = '' } = useParams();
  const { user } = useAuth();
  // A different month, person or role starts from nothing: no transcript, context or language choice can carry across.
  return <ReviewScreen key={`${month}|${user?.userId}|${user?.role}`} month={month} />;
}

function ReviewScreen({ month }: { month: string }) {
  const [language, setLanguage] = useState<ReviewLanguage>('en');
  const w = PAGE[language];
  const valid = MONTH.test(month);
  return (
    <section aria-labelledby="review-h" className="pay-statement review-page" lang={language}>
      <p><Link to={valid ? `/payroll/${month}` : '/payroll'} className="back-link">← {valid ? w.back(reviewMonth(month, language)) : 'All payroll runs'}</Link></p>
      <h1 id="review-h">{w.title}</h1>
      <p className="muted">{w.intro}</p>
      {valid ? (
        <Loader month={month} language={language} onLanguage={setLanguage} />
      ) : (
        <p role="alert" className="state state-error">Choose a month in the form YYYY-MM.</p>
      )}
    </section>
  );
}

/** The states before the options arrive are always in English: the language is chosen on the loaded page. */
function Loader({ month, language, onLanguage }: { month: string; language: ReviewLanguage; onLanguage: (language: ReviewLanguage) => void }) {
  const { data, error, loading, reload } = useLoad<ReviewOptions>(() => api.reviewOptions(month), [month]);
  if (loading) return <Loading />;
  if (error instanceof ApiError && (error.status === 400 || error.status === 404)) return <p role="alert" className="state state-error">{error.message}</p>;
  if (error || !data) return <ErrorState error={error} onRetry={reload} />;
  return <Investigation month={month} options={data} language={language} onLanguage={onLanguage} />;
}
