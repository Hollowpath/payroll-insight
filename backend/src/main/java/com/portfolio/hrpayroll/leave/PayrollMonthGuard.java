package com.portfolio.hrpayroll.leave;

import java.time.YearMonth;
import java.util.Collection;

/**
 * Service boundary for the future payroll month locks (D-5, D-11..D-13): leave and calendar changes call this inside
 * their business transaction, after taking their own locks, naming every payroll month they touch. A payroll phase
 * will implement it to refuse changes to Submitted/Approved/Paid months (acquiring month locks in ascending order).
 *
 * <p>Phase 2 has no payroll runs, so the only implementation is {@link NoPayrollMonthGuard}, which allows everything.
 * Month-lock protection is therefore NOT implemented yet.
 */
public interface PayrollMonthGuard {
    enum Change { SUBMIT_LEAVE, CANCEL_LEAVE, APPROVE_LEAVE, CALENDAR_EDIT }

    /** Throws a ConflictException naming the locked month when the change is not allowed. */
    void assertMonthsOpen(Collection<YearMonth> months, Change change);
}
