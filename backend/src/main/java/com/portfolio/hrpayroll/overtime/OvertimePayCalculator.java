package com.portfolio.hrpayroll.overtime;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Collection;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * Exact normal-day overtime pay (D-36, D-37). Pure functions: no state, no database, no clock, and nothing here is
 * exposed through any API in this phase.
 *
 * <p>One approved line is worth {@code monthly basic ÷ 26 ÷ 8 × 1.5 × minutes ÷ 60}, which is exactly
 * {@code basic cents × 3 × minutes ÷ 24,960} cents: dividing by 26 days, 8 hours and 60 minutes is dividing by 12,480,
 * and the multiplier 1.5 is 3 ÷ 2, so the denominator is 12,480 × 2 = 24,960. A month's lines are summed as an exact
 * integer numerator over that single denominator, and the total is rounded <strong>once</strong>, upward to the next
 * whole sen, so the payment is never below the statutory minimum and no rounding happens per line. Everything is
 * {@link BigInteger}, so no number of lines or minutes can overflow.
 */
public final class OvertimePayCalculator {
    /** 26 × 8 × 60 × 2: the divisors of the ordinary rate, the hour and the minute, times the 2 in the 3/2 multiplier. */
    static final BigInteger DENOMINATOR = BigInteger.valueOf(24_960);
    private static final BigInteger THREE = BigInteger.valueOf(3);

    private OvertimePayCalculator() {}

    /**
     * One approved overtime entry valued at the contractual monthly basic effective on its work date. Invalid values are
     * refused, never normalized: minutes must be positive and the salary positive with at most two decimal places.
     */
    public record ApprovedLine(LocalDate workDate, int minutes, BigDecimal monthlyBasic) {
        public ApprovedLine {
            Objects.requireNonNull(workDate, "workDate");
            Objects.requireNonNull(monthlyBasic, "monthlyBasic");
            if (minutes <= 0) {
                throw new IllegalArgumentException("Overtime minutes must be positive: " + minutes);
            }
            if (monthlyBasic.signum() <= 0) {
                throw new IllegalArgumentException("The monthly basic salary must be positive: " + monthlyBasic);
            }
            if (monthlyBasic.stripTrailingZeros().scale() > 2) {
                throw new IllegalArgumentException("The monthly basic salary has more than two decimal places: " + monthlyBasic);
            }
        }

        /** The salary in whole sen: exact because the constructor guarantees at most two decimal places. */
        BigInteger salaryCents() {
            return monthlyBasic.movePointRight(2).toBigIntegerExact();
        }

        BigInteger numerator() {
            return salaryCents().multiply(THREE).multiply(BigInteger.valueOf(minutes));
        }
    }

    /**
     * The overtime pay for one employee and calendar month: every line valued at its own supplied salary, summed exactly,
     * rounded up once to the sen. An empty month is RM0.00. A line dated outside {@code month} is refused.
     */
    public static BigDecimal monthlyPay(YearMonth month, Collection<ApprovedLine> lines) {
        Objects.requireNonNull(month, "month");
        Objects.requireNonNull(lines, "lines");
        BigInteger numerator = BigInteger.ZERO;
        for (ApprovedLine line : lines) {
            Objects.requireNonNull(line, "line");
            if (!YearMonth.from(line.workDate()).equals(month)) {
                throw new IllegalArgumentException("Line dated " + line.workDate() + " does not belong to " + month);
            }
            numerator = numerator.add(line.numerator());
        }
        return new BigDecimal(ceilingDivide(numerator, DENOMINATOR), 2);
    }

    /**
     * The grouping seam for the future payroll phase: splits an employee's approved lines by the calendar month of their
     * work date and prices each month with {@link #monthlyPay}. Months with no lines are absent; the result is ordered.
     */
    public static SortedMap<YearMonth, BigDecimal> payByMonth(Collection<ApprovedLine> lines) {
        Objects.requireNonNull(lines, "lines");
        SortedMap<YearMonth, java.util.List<ApprovedLine>> byMonth = new TreeMap<>();
        for (ApprovedLine line : lines) {
            Objects.requireNonNull(line, "line");
            byMonth.computeIfAbsent(YearMonth.from(line.workDate()), m -> new java.util.ArrayList<>()).add(line);
        }
        SortedMap<YearMonth, BigDecimal> pay = new TreeMap<>();
        byMonth.forEach((month, monthLines) -> pay.put(month, monthlyPay(month, monthLines)));
        return pay;
    }

    /** Ceiling of a non-negative numerator over a positive denominator. */
    private static BigInteger ceilingDivide(BigInteger numerator, BigInteger denominator) {
        BigInteger[] qr = numerator.divideAndRemainder(denominator);
        return qr[1].signum() == 0 ? qr[0] : qr[0].add(BigInteger.ONE);
    }
}
