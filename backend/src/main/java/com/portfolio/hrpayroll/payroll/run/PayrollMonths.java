package com.portfolio.hrpayroll.payroll.run;

import com.portfolio.hrpayroll.payroll.PayrollSettingsService;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.stream.Stream;

/**
 * The payroll months an effective-dated source change touches (plan 5.3): from the month of the effective date (not before
 * January of the payroll year) to December of the payroll year. A change dated after the payroll year touches none.
 */
public final class PayrollMonths {
    private PayrollMonths() {}

    private static final int YEAR = PayrollSettingsService.PAYROLL_YEAR;

    public static List<YearMonth> from(LocalDate effectiveFrom) {
        YearMonth start = YearMonth.from(effectiveFrom);
        if (start.isBefore(YearMonth.of(YEAR, 1))) {
            start = YearMonth.of(YEAR, 1);
        }
        YearMonth first = start;
        return Stream.iterate(first, m -> !m.isAfter(YearMonth.of(YEAR, 12)), m -> m.plusMonths(1)).toList();
    }

    public static List<YearMonth> wholeYear() {
        return from(LocalDate.of(YEAR, 1, 1));
    }
}
