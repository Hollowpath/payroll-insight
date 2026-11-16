package com.portfolio.hrpayroll.leave;

import java.time.YearMonth;
import java.util.Collection;

/**
 * Service boundary for the payroll month locks (D-5, D-11..D-13): leave, calendar and payroll-source changes call this
 * inside their business transaction, after taking their own locks, naming every payroll month they touch.
 *
 * <p>The implementation is {@code payroll.run.PayrollRunMonthGuard}: it takes the month advisory locks in ascending order
 * (so it works before any run row exists), runs the missed-window check and refuses changes to SUBMITTED, APPROVED and
 * PAID months.
 */
public interface PayrollMonthGuard {
    enum Change {
        SUBMIT_LEAVE, CANCEL_LEAVE, APPROVE_LEAVE, CALENDAR_EDIT, SUBMIT_OVERTIME, APPROVE_OVERTIME,
        /** Scheduling or rescheduling a D-66 substitute day; both the old and the new month are named. */
        SCHEDULE_SUBSTITUTE,
        /** Recording a binding additional Federal holiday mid-year (D-63, D-64); leave is recounted, overtime invalidated. */
        BINDING_HOLIDAY,
        /** Adopting an optional State event as a company-paid holiday (D-69); same effects as a binding holiday. */
        ADOPT_OPTIONAL_HOLIDAY,
        /** An effective-dated salary, classification, employment-date, jurisdiction, tax or contribution-history change. */
        SALARY_CHANGE, CLASSIFICATION_CHANGE, EMPLOYMENT_DATES, JURISDICTION_CHANGE, TAX_DECLARATION_CHANGE,
        CONTRIBUTION_HISTORY_CHANGE,
        /** Calendar classification, completion or reopening, and company settings. */
        HOLIDAY_CLASSIFY, CALENDAR_COMPLETE, SETTINGS_CHANGE
    }

    /** Throws a ConflictException naming the locked month when the change is not allowed. */
    void assertMonthsOpen(Collection<YearMonth> months, Change change);
}
