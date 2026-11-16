package com.portfolio.hrpayroll.payroll.source;

import com.portfolio.hrpayroll.overtime.OvertimePayCalculator.ApprovedLine;
import com.portfolio.hrpayroll.payroll.calc.ContributionHistory;
import com.portfolio.hrpayroll.payroll.calc.PcbCalculator;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * Every source fact for one employee and one wage month, as plain typed values with no entity, database or clock
 * reference. The reader builds it; the orchestrator consumes it. Collections are copied and frozen on construction.
 *
 * <p>{@code unclassifiedHolidayDates} are legacy calendar rows with no type (D-60): they are never counted as holidays
 * and never ignored, they make the month unsupported. {@code yearToDate} (Y, K and X for PCB) comes from the immutable
 * Paid prior months and is supplied by the caller; this step reads no payroll run.
 */
public record EmployeeMonthInputs(
        YearMonth month,
        LocalDate dateOfBirth,
        LocalDate joinDate,
        LocalDate lastWorkingDay,
        List<SalaryFact> salaries,
        SortedSet<LocalDate> companyHolidays,
        SortedSet<LocalDate> unclassifiedHolidayDates,
        SortedSet<LocalDate> substituteDates,
        List<LeaveFact> approvedLeave,
        List<ApprovedLine> overtimeLines,
        ContributionHistory act4History,
        ContributionHistory act800History,
        PcbCalculator.Profile taxProfile,
        YearToDate yearToDate) {

    public EmployeeMonthInputs {
        Objects.requireNonNull(month, "month");
        Objects.requireNonNull(dateOfBirth, "dateOfBirth");
        Objects.requireNonNull(joinDate, "joinDate");
        salaries = List.copyOf(salaries);
        companyHolidays = frozen(companyHolidays);
        unclassifiedHolidayDates = frozen(unclassifiedHolidayDates);
        substituteDates = frozen(substituteDates);
        approvedLeave = List.copyOf(approvedLeave);
        overtimeLines = List.copyOf(overtimeLines);
        Objects.requireNonNull(act4History, "act4History");
        Objects.requireNonNull(act800History, "act800History");
        Objects.requireNonNull(taxProfile, "taxProfile");
        Objects.requireNonNull(yearToDate, "yearToDate");
    }

    private static SortedSet<LocalDate> frozen(Collection<LocalDate> in) {
        Objects.requireNonNull(in, "dates");
        return java.util.Collections.unmodifiableSortedSet(new TreeSet<>(in));
    }

    /** A contractual monthly basic salary and the date it takes effect. */
    public record SalaryFact(LocalDate effectiveFrom, BigDecimal monthlyBasic) {
        public SalaryFact {
            Objects.requireNonNull(effectiveFrom, "effectiveFrom");
            Objects.requireNonNull(monthlyBasic, "monthlyBasic");
        }
    }

    public enum LeaveKind { ANNUAL, UNPAID }

    /** An approved leave request, as its inclusive date range; the orchestrator expands it to the dates that count. */
    public record LeaveFact(LeaveKind kind, LocalDate start, LocalDate end) {
        public LeaveFact {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(start, "start");
            Objects.requireNonNull(end, "end");
            if (end.isBefore(start)) {
                throw new IllegalArgumentException("Leave ends before it starts");
            }
        }
    }

    /** Year-to-date Y (gross normal remuneration), K (employee EPF) and X (PCB) before this month, from Paid prior months. */
    public record YearToDate(BigDecimal gross, BigDecimal epf, BigDecimal pcb) {
        public static final YearToDate NONE = new YearToDate(new BigDecimal("0.00"), new BigDecimal("0.00"), new BigDecimal("0.00"));

        public YearToDate {
            Objects.requireNonNull(gross, "gross");
            Objects.requireNonNull(epf, "epf");
            Objects.requireNonNull(pcb, "pcb");
        }
    }
}
