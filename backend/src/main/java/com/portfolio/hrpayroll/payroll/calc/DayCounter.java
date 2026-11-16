package com.portfolio.hrpayroll.payroll.calc;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.Collections;
import java.util.Objects;
import java.util.Optional;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * Normal-working-day counts for one wage month (D-72, D-79). Pure and deterministic: no clock, database, Spring context
 * or randomness, and no input is mutated (every input collection is copied on construction).
 *
 * <p>Scheduled normal working days are the Monday-Friday dates inside inclusive employment, excluding every distinct
 * company holiday and the employee's own substitute days. Paid normal working days are the scheduled days minus the
 * approved unpaid working days. Approved annual leave stays in the paid count and is reported separately.
 *
 * <p>Facts dated outside the wage month are ignored, as are holidays and substitute days outside inclusive employment.
 * Contradictory typed facts are refused with {@link IllegalArgumentException}, never normalized: a final date before the
 * join date, a weekend substitute day, a date that is both annual and unpaid leave, a duplicated substitute, annual or
 * unpaid date, a substitute day that is also a company holiday inside the month and inclusive employment (D-66), or an
 * annual-leave or unpaid date inside the month that is not a scheduled normal working day. Duplicate
 * company-holiday rows on one date are the one tolerated duplication and count once.
 */
public final class DayCounter {
    private DayCounter() {}

    /**
     * Typed facts for one employee and one wage month. {@code finalEmploymentDate} is optional (null when none) and, like
     * {@code joinDate}, inclusive. {@code unpaidWorkingDates} must list working dates only: holidays, substitute days and
     * weekends inside an unpaid-leave range are not working dates and are rejected if claimed.
     */
    public record Input(
            YearMonth wageMonth,
            LocalDate joinDate,
            LocalDate finalEmploymentDate,
            Collection<LocalDate> companyHolidays,
            Collection<LocalDate> substituteDates,
            Collection<LocalDate> annualLeaveDates,
            Collection<LocalDate> unpaidWorkingDates) {
        public Input {
            Objects.requireNonNull(wageMonth, "wageMonth");
            Objects.requireNonNull(joinDate, "joinDate");
            if (finalEmploymentDate != null && finalEmploymentDate.isBefore(joinDate)) {
                throw new IllegalArgumentException(
                        "Final employment date " + finalEmploymentDate + " is before the join date " + joinDate);
            }
            companyHolidays = copy(companyHolidays, "companyHolidays", true);
            substituteDates = copy(substituteDates, "substituteDates", false);
            annualLeaveDates = copy(annualLeaveDates, "annualLeaveDates", false);
            unpaidWorkingDates = copy(unpaidWorkingDates, "unpaidWorkingDates", false);
            for (LocalDate d : substituteDates) {
                if (YearMonth.from(d).equals(wageMonth) && !isWeekday(d)) {
                    throw new IllegalArgumentException("Substitute day " + d + " is not a Monday-Friday date");
                }
            }
            for (LocalDate d : annualLeaveDates) {
                if (unpaidWorkingDates.contains(d)) {
                    throw new IllegalArgumentException("Date " + d + " is both annual leave and unpaid leave");
                }
            }
        }
    }

    /**
     * The counts and the exact dates behind them. {@code employmentStart} and {@code employmentEnd} are empty when the
     * employee is not employed on any date of the month.
     */
    public record Result(
            YearMonth wageMonth,
            int calendarDaysInMonth,
            Optional<LocalDate> employmentStart,
            Optional<LocalDate> employmentEnd,
            int employmentCalendarDays,
            SortedSet<LocalDate> holidayDatesExcluded,
            SortedSet<LocalDate> substituteDatesExcluded,
            SortedSet<LocalDate> scheduledWorkingDates,
            SortedSet<LocalDate> annualLeaveDates,
            SortedSet<LocalDate> unpaidWorkingDates,
            SortedSet<LocalDate> paidWorkingDates) {
        public int scheduledNormalWorkingDays() {
            return scheduledWorkingDates.size();
        }

        public int paidNormalWorkingDays() {
            return paidWorkingDates.size();
        }

        public int approvedAnnualLeaveDays() {
            return annualLeaveDates.size();
        }

        public int approvedUnpaidWorkingDays() {
            return unpaidWorkingDates.size();
        }
    }

    public static Result count(Input in) {
        Objects.requireNonNull(in, "input");
        YearMonth month = in.wageMonth();
        LocalDate monthStart = month.atDay(1);
        LocalDate monthEnd = month.atEndOfMonth();
        LocalDate start = in.joinDate().isAfter(monthStart) ? in.joinDate() : monthStart;
        LocalDate end = in.finalEmploymentDate() == null || in.finalEmploymentDate().isAfter(monthEnd)
                ? monthEnd
                : in.finalEmploymentDate();
        boolean employed = !start.isAfter(end);

        TreeSet<LocalDate> holidaysExcluded = new TreeSet<>();
        TreeSet<LocalDate> substitutesExcluded = new TreeSet<>();
        TreeSet<LocalDate> scheduled = new TreeSet<>();
        int employmentDays = 0;
        if (employed) {
            employmentDays = (int) ChronoUnit.DAYS.between(start, end) + 1;
            for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
                if (!isWeekday(d)) {
                    continue;
                }
                boolean holiday = in.companyHolidays().contains(d);
                boolean substitute = in.substituteDates().contains(d);
                if (holiday && substitute) {
                    throw new IllegalArgumentException(
                            "Substitute day " + d + " conflicts with a company holiday on the same date (D-66)");
                }
                if (holiday) {
                    holidaysExcluded.add(d);
                }
                if (substitute) {
                    substitutesExcluded.add(d);
                }
                if (!holiday && !substitute) {
                    scheduled.add(d);
                }
            }
        }

        TreeSet<LocalDate> annual = inMonthScheduled(in.annualLeaveDates(), month, scheduled, "Annual-leave");
        TreeSet<LocalDate> unpaid = inMonthScheduled(in.unpaidWorkingDates(), month, scheduled, "Unpaid-leave");
        TreeSet<LocalDate> paid = new TreeSet<>(scheduled);
        paid.removeAll(unpaid);

        return new Result(
                month,
                month.lengthOfMonth(),
                employed ? Optional.of(start) : Optional.empty(),
                employed ? Optional.of(end) : Optional.empty(),
                employmentDays,
                frozen(holidaysExcluded),
                frozen(substitutesExcluded),
                frozen(scheduled),
                frozen(annual),
                frozen(unpaid),
                frozen(paid));
    }

    /** Dates of {@code claimed} inside the month; each must be a scheduled working day or the whole input is contradictory. */
    private static TreeSet<LocalDate> inMonthScheduled(
            Collection<LocalDate> claimed, YearMonth month, SortedSet<LocalDate> scheduled, String what) {
        TreeSet<LocalDate> out = new TreeSet<>();
        for (LocalDate d : claimed) {
            if (!YearMonth.from(d).equals(month)) {
                continue;
            }
            if (!scheduled.contains(d)) {
                throw new IllegalArgumentException(
                        what + " date " + d + " is not a scheduled normal working day in " + month);
            }
            out.add(d);
        }
        return out;
    }

    private static Collection<LocalDate> copy(Collection<LocalDate> source, String name, boolean tolerateDuplicates) {
        Objects.requireNonNull(source, name);
        TreeSet<LocalDate> out = new TreeSet<>();
        for (LocalDate d : source) {
            Objects.requireNonNull(d, name + " contains a null date");
            if (!out.add(d) && !tolerateDuplicates) {
                throw new IllegalArgumentException(name + " lists " + d + " more than once");
            }
        }
        return frozen(out);
    }

    private static SortedSet<LocalDate> frozen(TreeSet<LocalDate> set) {
        return Collections.unmodifiableSortedSet(set);
    }

    private static boolean isWeekday(LocalDate d) {
        DayOfWeek w = d.getDayOfWeek();
        return w != DayOfWeek.SATURDAY && w != DayOfWeek.SUNDAY;
    }
}
