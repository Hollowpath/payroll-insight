package com.portfolio.hrpayroll.payroll.calc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.hrpayroll.payroll.calc.BasicPayCalculator.Payable;
import com.portfolio.hrpayroll.payroll.calc.BasicPayCalculator.Result;
import com.portfolio.hrpayroll.payroll.calc.BasicPayCalculator.Unsupported;
import com.portfolio.hrpayroll.payroll.calc.DayCounter.Input;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Collection;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** D-31-D-34 / D-65 basic pay. Expected values are the published WE-P, PR and HX figures, typed by hand. */
class BasicPayCalculatorTest {
    static final YearMonth AUG = YearMonth.of(2026, 8);
    static final YearMonth SEP = YearMonth.of(2026, 9);
    static final LocalDate EARLY = LocalDate.of(2020, 1, 1);
    static final LocalDate NATIONAL_DAY = LocalDate.of(2026, 8, 31);

    static LocalDate d(int y, int m, int day) {
        return LocalDate.of(y, m, day);
    }

    static List<LocalDate> aug(int... days) {
        return java.util.Arrays.stream(days).mapToObj(n -> d(2026, 8, n)).toList();
    }

    /** Full pipeline: typed facts to day counts to basic pay. */
    static Result pay(String salary, YearMonth month, LocalDate join, LocalDate last, Collection<LocalDate> holidays, Collection<LocalDate> unpaid) {
        DayCounter.Result days = DayCounter.count(new Input(month, join, last, holidays, List.of(), List.of(), unpaid));
        return BasicPayCalculator.calculate(new BigDecimal(salary), days);
    }

    static Payable payable(Result r) {
        assertThat(r).isInstanceOf(Payable.class);
        return (Payable) r;
    }

    static void expect(Result r, String payable, String reduction, int eligible, int divisor) {
        Payable p = payable(r);
        assertThat(p.basicPayable()).isEqualTo(new BigDecimal(payable));
        assertThat(p.reduction()).isEqualTo(new BigDecimal(reduction));
        assertThat(p.eligibleCalendarDays()).isEqualTo(eligible);
        assertThat(p.calendarDaysInMonth()).isEqualTo(divisor);
        assertThat(p.basicPayable().scale()).isEqualTo(2);
        assertThat(p.basicPayable().add(p.reduction())).isEqualTo(p.monthlyBasic());
    }

    // ---- published fixtures

    @Test
    void weP01JoinerSunday16Aug() {
        expect(pay("3100", AUG, d(2026, 8, 16), null, List.of(NATIONAL_DAY), List.of()), "1600.00", "1500.00", 16, 31);
    }

    @Test
    void weP02TwoSeparateUnpaidWorkingDays() {
        Result r = pay("3100", AUG, EARLY, null, List.of(NATIONAL_DAY), aug(5, 20));
        expect(r, "2900.00", "200.00", 29, 31);
        // Counted once: the 200.00 is derived, so payable plus reduction is the monthly rate and nothing is deducted twice.
        assertThat(payable(r).basicPayable().add(payable(r).reduction())).isEqualTo(new BigDecimal("3100.00"));
    }

    @Test
    void weP03LeaverSunday16Aug() {
        expect(pay("3100", AUG, EARLY, d(2026, 8, 16), List.of(NATIONAL_DAY), List.of()), "1600.00", "1500.00", 16, 31);
    }

    @Test
    void weP04FebruaryJoiner() {
        expect(pay("2800", YearMonth.of(2026, 2), d(2026, 2, 15), null, List.of(), List.of()), "1400.00", "1400.00", 14, 28);
    }

    @Test
    void weP05CombinedJoinerAndUnpaidLeave() {
        expect(pay("3100", YearMonth.of(2026, 1), d(2026, 1, 16), null, List.of(), List.of(d(2026, 1, 20))), "1500.00", "1600.00", 15, 31);
    }

    @Test
    void weP06CrossMonthLeaveJanuaryAndFebruary() {
        List<LocalDate> unpaid = List.of(d(2026, 1, 30), d(2026, 2, 2));
        Result jan = pay("3100", YearMonth.of(2026, 1), EARLY, null, List.of(), unpaid);
        Result feb = pay("3100", YearMonth.of(2026, 2), EARLY, null, List.of(), unpaid);
        expect(jan, "3000.00", "100.00", 30, 31);
        expect(feb, "2989.29", "110.71", 27, 28);
        // PR-5: the total reduction is 210.71, not recomputed per day.
        assertThat(payable(jan).reduction().add(payable(feb).reduction())).isEqualTo(new BigDecimal("210.71"));
        // 3100 x 27 / 28 = 2989.285714...: the exact ratio is kept, reduced to lowest terms.
        assertThat(payable(feb).numeratorSen()).isEqualTo(BigInteger.valueOf(310_000L * 27));
        assertThat(payable(feb).denominator()).isEqualTo(BigInteger.valueOf(28));
        assertThat(payable(feb).reducedDenominator()).isEqualTo(BigInteger.valueOf(7));
        assertThat(payable(feb).reducedNumeratorSen()).isEqualTo(BigInteger.valueOf(2_092_500));
    }

    @Test
    void pr1To5() {
        expect(pay("3100", AUG, EARLY, null, List.of(NATIONAL_DAY), List.of()), "3100.00", "0.00", 31, 31); // PR-1
        expect(pay("3100", AUG, d(2026, 8, 17), null, List.of(NATIONAL_DAY), List.of()), "1500.00", "1600.00", 15, 31); // PR-2
        expect(pay("3100", SEP, EARLY, d(2026, 9, 25), List.of(), List.of()), "2583.33", "516.67", 25, 30); // PR-3
        expect(pay("3100", AUG, EARLY, null, List.of(NATIONAL_DAY), aug(17, 18)), "2900.00", "200.00", 29, 31); // PR-4
        // PR-5 is weP06CrossMonthLeaveJanuaryAndFebruary.
    }

    @Test
    void hx5HolidayInsideUnpaidLeave() {
        List<LocalDate> unpaid = List.of(d(2026, 8, 25), d(2026, 8, 26), d(2026, 8, 27), d(2026, 8, 28), d(2026, 9, 1), d(2026, 9, 2));
        expect(pay("3100", AUG, EARLY, null, List.of(NATIONAL_DAY), unpaid), "2700.00", "400.00", 27, 31);
        expect(pay("3100", SEP, EARLY, null, List.of(), unpaid), "2893.33", "206.67", 28, 30);
    }

    @Test
    void hx6JoinerAndLeavers() {
        expect(pay("3100", AUG, d(2026, 8, 26), null, List.of(NATIONAL_DAY), List.of()), "600.00", "2500.00", 6, 31);
        expect(pay("3100", AUG, EARLY, d(2026, 8, 28), List.of(NATIONAL_DAY), List.of()), "2800.00", "300.00", 28, 31);
        expect(pay("3100", AUG, EARLY, d(2026, 9, 1), List.of(NATIONAL_DAY), List.of()), "3100.00", "0.00", 31, 31);
        expect(pay("3100", SEP, EARLY, d(2026, 9, 1), List.of(), List.of()), "103.33", "2996.67", 1, 30);
    }

    @Test
    void hx8Boundaries() {
        // (a) join on the holiday: one eligible calendar day even though there is no scheduled working day.
        expect(pay("3100", AUG, NATIONAL_DAY, null, List.of(NATIONAL_DAY), List.of()), "100.00", "3000.00", 1, 31);
        // (b) join Tue 1 Sep: nothing in August, explicit and not an ordinary RM0.00; September in full.
        assertThat(pay("3100", AUG, d(2026, 9, 1), null, List.of(NATIONAL_DAY), List.of())).isInstanceOf(Unsupported.class);
        expect(pay("3100", SEP, d(2026, 9, 1), null, List.of(), List.of()), "3100.00", "0.00", 30, 30);
        // (c) final day on the holiday.
        expect(pay("3100", AUG, EARLY, NATIONAL_DAY, List.of(NATIONAL_DAY), List.of()), "3100.00", "0.00", 31, 31);
        // (d) final day Fri 28 Aug.
        expect(pay("3100", AUG, EARLY, d(2026, 8, 28), List.of(NATIONAL_DAY), List.of()), "2800.00", "300.00", 28, 31);
    }

    // ---- month lengths, boundaries, rounding

    @Test
    void divisorIsTheActualMonthLength() {
        // 1000.00 for one eligible day: 100000 sen over 28, 29, 30, 31.
        expect(BasicPayCalculator.calculate(new BigDecimal("1000"), 28, 1), "35.71", "964.29", 1, 28);
        expect(BasicPayCalculator.calculate(new BigDecimal("1000"), 29, 1), "34.48", "965.52", 1, 29);
        expect(BasicPayCalculator.calculate(new BigDecimal("1000"), 30, 1), "33.33", "966.67", 1, 30);
        expect(BasicPayCalculator.calculate(new BigDecimal("1000"), 31, 1), "32.26", "967.74", 1, 31);
        // Real calendar months give a full month at the monthly rate.
        for (YearMonth m : List.of(YearMonth.of(2026, 2), YearMonth.of(2028, 2), YearMonth.of(2026, 4), YearMonth.of(2026, 1))) {
            expect(pay("1234.56", m, EARLY, null, List.of(), List.of()), "1234.56", "0.00", m.lengthOfMonth(), m.lengthOfMonth());
        }
    }

    @Test
    void sameDayJoinAndFinal() {
        expect(pay("3100", AUG, d(2026, 8, 3), d(2026, 8, 3), List.of(), List.of()), "100.00", "3000.00", 1, 31);
    }

    @Test
    void exactAndHalfSenRounding() {
        // Exact: no remainder.
        Payable exact = payable(BasicPayCalculator.calculate(new BigDecimal("3100"), 31, 15));
        assertThat(exact.basicPayable()).isEqualTo(new BigDecimal("1500.00"));
        assertThat(exact.numeratorSen().mod(exact.denominator())).isZero();
        // Exactly half a sen: 10.01 x 14 / 28 = 5.005 -> half-up 5.01 (floor and half-even would give 5.00).
        Payable half = payable(BasicPayCalculator.calculate(new BigDecimal("10.01"), 28, 14));
        assertThat(half.basicPayable()).isEqualTo(new BigDecimal("5.01"));
        assertThat(half.reduction()).isEqualTo(new BigDecimal("5.00"));
        assertThat(half.reducedNumeratorSen()).isEqualTo(BigInteger.valueOf(1001));
        assertThat(half.reducedDenominator()).isEqualTo(BigInteger.valueOf(2));
        // Half a sen at another even divisor: 10.01 x 15 / 30 = 5.005 -> 5.01.
        assertThat(payable(BasicPayCalculator.calculate(new BigDecimal("10.01"), 30, 15)).basicPayable()).isEqualTo(new BigDecimal("5.01"));
        // Fraction .14 of a sen rounds down; fraction .71 rounds up (floor would give 0.35).
        assertThat(payable(BasicPayCalculator.calculate(new BigDecimal("10.00"), 28, 3)).basicPayable()).isEqualTo(new BigDecimal("1.07"));
        assertThat(payable(BasicPayCalculator.calculate(new BigDecimal("10.00"), 28, 1)).basicPayable()).isEqualTo(new BigDecimal("0.36"));
        // 200 sen / 28 = 7.14 sen.
        assertThat(payable(BasicPayCalculator.calculate(new BigDecimal("2"), 28, 1)).basicPayable()).isEqualTo(new BigDecimal("0.07"));
        assertThat(payable(BasicPayCalculator.calculate(new BigDecimal("0.01"), 31, 31)).basicPayable()).isEqualTo(new BigDecimal("0.01"));
    }

    @Test
    void roundingIsOnceOnTheWholeProductNotPerDay() {
        // 100.00 / 31 = 3.2258...; 30 days = 96.7742 -> 96.77 once.
        assertThat(payable(BasicPayCalculator.calculate(new BigDecimal("100"), 31, 30)).basicPayable()).isEqualTo(new BigDecimal("96.77"));
        // A per-day-rounded method would give 30 x 3.23 = 96.90.
    }

    // ---- salary validity

    @Test
    void acceptsTrailingZeroesAndScientificNotationWhenExact() {
        for (String s : List.of("3100", "3100.0", "3100.00", "3100.0000000", "3.1E+3", "31E2", "0.31E4", "3100.00E0")) {
            Payable p = payable(BasicPayCalculator.calculate(new BigDecimal(s), 31, 31));
            assertThat(p.basicPayable()).as(s).isEqualTo(new BigDecimal("3100.00"));
            assertThat(p.monthlyBasic()).as(s).isEqualTo(new BigDecimal("3100.00"));
        }
        assertThat(payable(BasicPayCalculator.calculate(new BigDecimal("1.0E-2"), 30, 30)).basicPayable()).isEqualTo(new BigDecimal("0.01"));
    }

    @Test
    void rejectsInvalidSalaries() {
        for (String s : List.of("0", "0.00", "-1", "-3100.00", "3100.001", "0.005", "1E-3", "1E-999999999", "1E+999999999", "1E+1001")) {
            assertThatThrownBy(() -> BasicPayCalculator.calculate(new BigDecimal(s), 31, 31)).as(s).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> BasicPayCalculator.calculate(null, 31, 31)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> BasicPayCalculator.calculate(new BigDecimal("1"), (DayCounter.Result) null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void rejectsImpossibleDayCounts() {
        for (int days : new int[] {0, 27, 32, -1}) {
            assertThatThrownBy(() -> BasicPayCalculator.calculate(new BigDecimal("1"), days, 1)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> BasicPayCalculator.calculate(new BigDecimal("1"), 30, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BasicPayCalculator.calculate(new BigDecimal("1"), 30, 31)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void zeroEligibleDaysIsExplicitlyUnsupported() {
        Result none = BasicPayCalculator.calculate(new BigDecimal("3100"), 31, 0);
        assertThat(none).isInstanceOf(Unsupported.class);
        Unsupported u = (Unsupported) none;
        assertThat(u.eligibleCalendarDays()).isZero();
        assertThat(u.monthlyBasic()).isEqualTo(new BigDecimal("3100.00"));
        assertThat(u.reason()).isNotBlank();
        // Not employed in the month (join after the month) and a whole month of unpaid working days at 1 day employed.
        assertThat(pay("3100", AUG, d(2026, 9, 1), null, List.of(), List.of())).isInstanceOf(Unsupported.class);
        assertThat(pay("3100", AUG, d(2026, 8, 3), d(2026, 8, 3), List.of(), aug(3))).isInstanceOf(Unsupported.class);
        assertThat(pay("3100", AUG, EARLY, d(2026, 7, 31), List.of(), List.of())).isInstanceOf(Unsupported.class);
    }

    @Test
    void veryLargeSalariesStayExact() {
        BigInteger huge = BigInteger.TEN.pow(60).add(BigInteger.valueOf(12_345)); // sen
        BigDecimal salary = new BigDecimal(huge, 2);
        Payable p = payable(BasicPayCalculator.calculate(salary, 29, 17));
        BigDecimal expected = salary.multiply(BigDecimal.valueOf(17)).divide(BigDecimal.valueOf(29), 2, RoundingMode.HALF_UP);
        assertThat(p.basicPayable()).isEqualTo(expected);
        assertThat(p.numeratorSen()).isEqualTo(huge.multiply(BigInteger.valueOf(17)));
        assertThat(p.basicPayable().add(p.reduction())).isEqualTo(salary);
        // A 1,000-digit salary with scientific notation is still accepted.
        Payable big = payable(BasicPayCalculator.calculate(new BigDecimal("9E+999"), 31, 31));
        assertThat(big.basicPayable().unscaledValue()).isEqualTo(BigInteger.valueOf(9).multiply(BigInteger.TEN.pow(1001)));
    }

    // ---- randomized, against BigDecimal exact division (a different algorithm from the BigInteger remainder test)

    @Test
    void randomizedAgainstAnExactDecimalOracle() {
        long seed = 31_34L;
        Random rnd = new Random(seed);
        for (int i = 0; i < 20_000; i++) {
            long sen = 1 + (long) (rnd.nextDouble() * rnd.nextDouble() * 5_000_000_000L);
            int days = 28 + rnd.nextInt(4);
            int eligible = 1 + rnd.nextInt(days);
            BigDecimal salary = new BigDecimal(BigInteger.valueOf(sen), 2);
            Payable p = payable(BasicPayCalculator.calculate(salary, days, eligible));
            BigDecimal expected = salary.multiply(BigDecimal.valueOf(eligible)).divide(BigDecimal.valueOf(days), 2, RoundingMode.HALF_UP);
            String ctx = "seed " + seed + " iteration " + i + " sen " + sen + " " + eligible + "/" + days;
            assertThat(p.basicPayable()).as(ctx).isEqualTo(expected);
            assertThat(p.reduction()).as(ctx).isEqualTo(salary.subtract(expected));
            assertThat(p.reducedNumeratorSen().multiply(p.denominator())).as(ctx).isEqualTo(p.numeratorSen().multiply(p.reducedDenominator()));
        }
    }
}
