package com.portfolio.hrpayroll.payroll.run;

import com.portfolio.hrpayroll.common.CompanyTime;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.Optional;
import java.util.Set;

/**
 * The payroll calendar rules of D-56, D-77, D-81, D-84, D-85 and D-86, as pure functions of the wage month, the company
 * holidays and an instant (no clock, no database). The company zone is Asia/Kuala_Lumpur.
 *
 * <ul>
 *   <li>The final scheduled normal working day is the last Monday-Friday date of the month that is not a company holiday;
 *       an employee's own leave or substitute day never changes it (D-85).</li>
 *   <li>Submission opens at 18:00 on that day (D-86) and is refused before it, including on any earlier date.</li>
 *   <li>The payment window is the wage month itself: it closes at the first instant of the next month (D-56, D-84).</li>
 *   <li>The wage-register deadline is the third day after the wage period (D-77): the 3rd of the next month.</li>
 * </ul>
 */
public final class PayrollCutoff {
    private PayrollCutoff() {}

    public static final ZoneId ZONE = CompanyTime.ZONE;
    public static final LocalTime WORKING_DAY_END = LocalTime.of(18, 0);

    public static Optional<LocalDate> finalScheduledWorkingDay(YearMonth month, Set<LocalDate> companyHolidays) {
        for (LocalDate d = month.atEndOfMonth(); !d.isBefore(month.atDay(1)); d = d.minusDays(1)) {
            DayOfWeek w = d.getDayOfWeek();
            if (w != DayOfWeek.SATURDAY && w != DayOfWeek.SUNDAY && !companyHolidays.contains(d)) {
                return Optional.of(d);
            }
        }
        return Optional.empty();
    }

    /** The first instant submission is permitted, or empty when the month has no scheduled working day at all. */
    public static Optional<Instant> submissionOpensAt(YearMonth month, Set<LocalDate> companyHolidays) {
        return finalScheduledWorkingDay(month, companyHolidays)
                .map(d -> d.atTime(WORKING_DAY_END).atZone(ZONE).toInstant());
    }

    /** The first instant after the wage month: the payment window is closed from here on. */
    public static Instant windowClosesAt(YearMonth month) {
        return month.plusMonths(1).atDay(1).atStartOfDay(ZONE).toInstant();
    }

    public static boolean windowOpen(YearMonth month, Instant now) {
        return now.isBefore(windowClosesAt(month));
    }

    /** True when {@code now} is inside the window and at or after the 18:00 cutoff on the final working day. */
    public static boolean submissionAllowed(YearMonth month, Set<LocalDate> companyHolidays, Instant now) {
        return windowOpen(month, now) && submissionOpensAt(month, companyHolidays).map(t -> !now.isBefore(t)).orElse(false);
    }

    /** The register must be finalized no later than this date (the third day after the wage period). */
    public static LocalDate registerDeadline(YearMonth month) {
        return month.plusMonths(1).atDay(3);
    }

    /** True once the local date is after the register deadline. */
    public static boolean registerOverdue(YearMonth month, Instant now) {
        return now.atZone(ZONE).toLocalDate().isAfter(registerDeadline(month));
    }
}
