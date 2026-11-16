package com.portfolio.hrpayroll.payroll.calc;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Objects;

/**
 * Exact basic pay for one wage month (D-31-D-34, D-65). Pure: no clock, database or Spring context, and no floating
 * point, {@code MathContext} or intermediate rounding.
 *
 * <p>Basic payable is {@code monthly basic x eligible calendar days / calendar days in month}, computed once as an
 * exact integer ratio in sen and rounded half-up to the sen once. The month's actual 28, 29, 30 or 31 days is the
 * divisor. Eligible calendar days are the calendar dates inside inclusive employment minus only approved unpaid working
 * days, so rest days, holidays and substitute days stay eligible. The displayed reduction is monthly basic minus the
 * rounded payable; it is derived, informational and never rounded or deducted again.
 *
 * <p>A month with no eligible days is {@link Unsupported}, not an ordinary RM0.00 payable (D-52: a zero wage is not a
 * supported payroll line).
 */
public final class BasicPayCalculator {
    /** Larger magnitudes are refused so a hostile exponent cannot make the exact conversion allocate unbounded memory. */
    static final int MAX_INTEGER_DIGITS = 1_000;

    private BasicPayCalculator() {}

    public sealed interface Result permits Payable, Unsupported {
        BigDecimal monthlyBasic();

        int calendarDaysInMonth();

        int eligibleCalendarDays();
    }

    /**
     * A supported result. {@code numeratorSen / denominator} is the exact unrounded payable in sen
     * ({@code monthly sen x eligible days} over the calendar days); the reduced form is available separately.
     */
    public record Payable(
            BigDecimal monthlyBasic,
            int calendarDaysInMonth,
            int eligibleCalendarDays,
            BigInteger numeratorSen,
            BigInteger denominator,
            BigDecimal basicPayable,
            BigDecimal reduction)
            implements Result {
        public BigInteger reducedNumeratorSen() {
            return numeratorSen.divide(numeratorSen.gcd(denominator));
        }

        public BigInteger reducedDenominator() {
            return denominator.divide(numeratorSen.gcd(denominator));
        }
    }

    /** Zero eligible calendar days: explicit, never a silent RM0.00 payable. */
    public record Unsupported(BigDecimal monthlyBasic, int calendarDaysInMonth, int eligibleCalendarDays, String reason)
            implements Result {}

    /** Convenience over the day counts: eligible days are employment calendar days minus approved unpaid working days. */
    public static Result calculate(BigDecimal monthlyBasic, DayCounter.Result days) {
        Objects.requireNonNull(days, "days");
        return calculate(
                monthlyBasic,
                days.calendarDaysInMonth(),
                days.employmentCalendarDays() - days.approvedUnpaidWorkingDays());
    }

    public static Result calculate(BigDecimal monthlyBasic, int calendarDaysInMonth, int eligibleCalendarDays) {
        BigInteger sen = toSen(monthlyBasic);
        if (calendarDaysInMonth < 28 || calendarDaysInMonth > 31) {
            throw new IllegalArgumentException("A calendar month has 28 to 31 days: " + calendarDaysInMonth);
        }
        if (eligibleCalendarDays < 0 || eligibleCalendarDays > calendarDaysInMonth) {
            throw new IllegalArgumentException(
                    "Eligible calendar days " + eligibleCalendarDays + " is outside 0.." + calendarDaysInMonth);
        }
        BigDecimal monthly = new BigDecimal(sen, 2);
        if (eligibleCalendarDays == 0) {
            return new Unsupported(
                    monthly,
                    calendarDaysInMonth,
                    0,
                    "No eligible calendar days: a zero basic wage is an unsupported payroll line");
        }
        BigInteger numerator = sen.multiply(BigInteger.valueOf(eligibleCalendarDays));
        BigInteger denominator = BigInteger.valueOf(calendarDaysInMonth);
        BigInteger[] qr = numerator.divideAndRemainder(denominator);
        BigInteger payableSen = qr[0];
        if (qr[1].shiftLeft(1).compareTo(denominator) >= 0) {
            payableSen = payableSen.add(BigInteger.ONE);
        }
        return new Payable(
                monthly,
                calendarDaysInMonth,
                eligibleCalendarDays,
                numerator,
                denominator,
                new BigDecimal(payableSen, 2),
                new BigDecimal(sen.subtract(payableSen), 2));
    }

    /** Positive and exactly representable in sen. Trailing zeroes and scientific notation are accepted when exact. */
    private static BigInteger toSen(BigDecimal monthlyBasic) {
        Objects.requireNonNull(monthlyBasic, "monthlyBasic");
        if (monthlyBasic.signum() <= 0) {
            throw new IllegalArgumentException("Monthly basic must be positive");
        }
        BigDecimal stripped = monthlyBasic.stripTrailingZeros();
        if (stripped.scale() > 2) {
            throw new IllegalArgumentException("Monthly basic is not an exact sen amount");
        }
        if ((long) stripped.precision() - stripped.scale() > MAX_INTEGER_DIGITS) {
            throw new IllegalArgumentException("Monthly basic is too large");
        }
        return stripped.movePointRight(2).toBigIntegerExact();
    }
}
