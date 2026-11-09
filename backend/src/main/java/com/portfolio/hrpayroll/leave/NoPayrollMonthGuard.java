package com.portfolio.hrpayroll.leave;

import java.time.YearMonth;
import java.util.Collection;
import org.springframework.stereotype.Component;

/** Placeholder until payroll runs exist. Deliberately does nothing; see {@link PayrollMonthGuard}. */
@Component
class NoPayrollMonthGuard implements PayrollMonthGuard {
    @Override
    public void assertMonthsOpen(Collection<YearMonth> months, Change change) {
        // No payroll months can be locked yet.
    }
}
