package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.hrpayroll.overtime.OvertimePayCalculator;
import com.portfolio.hrpayroll.overtime.OvertimePayCalculator.ApprovedLine;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.SortedMap;
import org.junit.jupiter.api.Test;

/** The exact overtime arithmetic (D-36, D-37), with no database. Fixtures are the verified OT examples. */
class OvertimePayCalculatorTest {
    static final YearMonth AUG = YearMonth.of(2026, 8);
    static final LocalDate MON = LocalDate.of(2026, 8, 10);

    static ApprovedLine line(String salary, int minutes) {
        return new ApprovedLine(MON, minutes, new BigDecimal(salary));
    }

    static BigDecimal pay(ApprovedLine... lines) {
        return OvertimePayCalculator.monthlyPay(AUG, List.of(lines));
    }

    static BigDecimal rm(String amount) {
        return new BigDecimal(amount); // scale matters: results are always whole sen at scale 2
    }

    // ---- the verified fixtures -----------------------------------------------------------------------------

    @Test
    void ot1AnEligibleFullMonthEmployeeIsPaidRm37Point50() {
        assertThat(pay(line("2600.00", 120))).isEqualTo(rm("37.50"));          // 2600 / 26 / 8 x 1.5 x 2 h, exact
    }

    @Test
    void ot2bExactlyRm4000IsRoundedUpToRm57Point70() {
        assertThat(pay(line("4000.00", 120))).isEqualTo(rm("57.70"));          // exact 57.6923...: up, not nearest
    }

    @Test
    void ot3AnIncompleteMonthEmployeeOnTheFullContractualBasicIsRm67Point07() {
        assertThat(pay(line("3100.00", 180))).isEqualTo(rm("67.07"));          // exact 67.0673...
    }

    @Test
    void theReachableMaximumOf92HoursOnRm2600IsRm1725() {
        assertThat(pay(line("2600.00", 5_520))).isEqualTo(rm("1725.00"));      // 92 x 18.75, exact
        // The statutory 104 hours would be RM1,950.00 (not reachable through the API, but the arithmetic is exact).
        assertThat(pay(line("2600.00", 6_240))).isEqualTo(rm("1950.00"));
    }

    @Test
    void anEmptyMonthIsExactlyRm0Point00() {
        BigDecimal zero = OvertimePayCalculator.monthlyPay(AUG, List.of());
        assertThat(zero).isEqualTo(rm("0.00"));
        assertThat(zero.scale()).isEqualTo(2);
        assertThat(OvertimePayCalculator.payByMonth(List.of())).isEmpty();
    }

    // ---- sum once, round once, upward ----------------------------------------------------------------------

    @Test
    void theMonthIsSummedExactlyAndRoundedOnceSoItDiffersFromRoundingEachLine() {
        ApprovedLine one = line("3100.00", 1);       // exact 37.26 sen: each line alone rounds up to 38 sen
        BigDecimal summedThenRounded = pay(one, one, one);                                  // exact 111.78 sen -> 112
        BigDecimal roundedEachLine = pay(one).add(pay(one)).add(pay(one));                  // 3 x 38 = 114
        assertThat(summedThenRounded).isEqualTo(rm("1.12"));
        assertThat(roundedEachLine).isEqualTo(rm("1.14"));
        assertThat(summedThenRounded).isNotEqualByComparingTo(roundedEachLine);
        // The order of lines never matters.
        List<ApprovedLine> mixed = new ArrayList<>(List.of(line("3100.00", 7), line("2600.00", 45), line("4000.00", 3)));
        BigDecimal expected = OvertimePayCalculator.monthlyPay(AUG, mixed);
        Collections.reverse(mixed);
        assertThat(OvertimePayCalculator.monthlyPay(AUG, mixed)).isEqualTo(expected);
    }

    @Test
    void roundingIsAlwaysUpwardToTheNextSenAndNeverToNearest() {
        // 119 minutes on RM2,600: exact 37.1875 -> 37.19 (nearest would also give 37.19; the next two do not).
        assertThat(pay(line("2600.00", 119))).isEqualTo(rm("37.19"));
        // A fraction just above a whole sen goes up: RM0.01 for 8,320 minutes is exactly 1 sen, one minute more is 2 sen.
        assertThat(pay(line("0.01", 8_320))).isEqualTo(rm("0.01"));
        assertThat(pay(line("0.01", 8_321))).isEqualTo(rm("0.02"));
        // The smallest possible line is never rounded down to nothing.
        assertThat(pay(line("0.01", 1))).isEqualTo(rm("0.01"));
        // Exactly on a sen boundary stays put (37.50 is exact, not bumped to 37.51).
        assertThat(pay(line("2600.00", 120))).isEqualTo(rm("37.50"));
    }

    @Test
    void eachLineIsValuedAtItsOwnSuppliedSalaryNeverAnAverageOrTheFirstRate() {
        BigDecimal mixed = pay(line("2600.00", 120), line("3100.00", 180));    // exact 104.5673 -> 104.57
        assertThat(mixed).isEqualTo(rm("104.57"));
        assertThat(pay(line("2600.00", 300))).isEqualTo(rm("93.75"));          // all minutes at the first rate
        assertThat(pay(line("3100.00", 300))).isEqualTo(rm("111.78"));         // all minutes at the second rate
        assertThat(mixed).isNotEqualByComparingTo(rm("93.75")).isNotEqualByComparingTo(rm("111.78"));
    }

    // ---- invalid inputs are refused, never normalized ------------------------------------------------------

    @Test
    void nonpositiveMinutesAreRefused() {
        for (int bad : new int[]{0, -1, -60, Integer.MIN_VALUE}) {
            assertThatThrownBy(() -> line("2600.00", bad)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("minutes");
        }
        line("2600.00", 1);
        line("2600.00", Integer.MAX_VALUE);
    }

    @Test
    void nonpositiveSalariesAreRefused() {
        for (String bad : new String[]{"0", "0.00", "-0.01", "-2600.00"}) {
            assertThatThrownBy(() -> line(bad, 60)).as(bad).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("positive");
        }
        line("0.01", 60);
    }

    @Test
    void aSalaryWithMoreThanTwoDecimalPlacesIsRefusedButTrailingZerosAndExponentsAreFine() {
        for (String bad : new String[]{"3100.001", "0.001", "3100.1000001", "1E-3", "2600.005"}) {
            assertThatThrownBy(() -> line(bad, 60)).as(bad).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("decimal places");
        }
        // Equal values written with spare zeros or an exponent are the same salary and are accepted.
        for (String ok : new String[]{"3100.10", "3100.100", "3100.1000", "3100.1", "3100", "3.1E+3"}) {
            assertThat(pay(line(ok, 60))).as(ok).isEqualTo(pay(new ApprovedLine(MON, 60, new BigDecimal(ok).setScale(2, RoundingMode.UNNECESSARY))));
        }
    }

    @Test
    void nullsAndLinesFromAnotherMonthAreRefused() {
        assertThatThrownBy(() -> new ApprovedLine(null, 60, new BigDecimal("2600.00"))).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ApprovedLine(MON, 60, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> OvertimePayCalculator.monthlyPay(AUG, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> OvertimePayCalculator.monthlyPay(null, List.of())).isInstanceOf(NullPointerException.class);
        List<ApprovedLine> withNull = new ArrayList<>();
        withNull.add(null);
        assertThatThrownBy(() -> OvertimePayCalculator.monthlyPay(AUG, withNull)).isInstanceOf(NullPointerException.class);
        ApprovedLine september = new ApprovedLine(LocalDate.of(2026, 9, 1), 60, new BigDecimal("2600.00"));
        assertThatThrownBy(() -> OvertimePayCalculator.monthlyPay(AUG, List.of(line("2600.00", 60), september)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("2026-09");
    }

    // ---- the monthly grouping seam -------------------------------------------------------------------------

    @Test
    void payByMonthGroupsByCalendarMonthAndPricesEachMonthAloneInOrder() {
        List<ApprovedLine> lines = List.of(
                new ApprovedLine(LocalDate.of(2026, 9, 1), 60, new BigDecimal("2600.00")),
                new ApprovedLine(LocalDate.of(2026, 8, 31), 120, new BigDecimal("2600.00")),
                new ApprovedLine(LocalDate.of(2026, 8, 3), 120, new BigDecimal("2600.00")),
                new ApprovedLine(LocalDate.of(2026, 12, 31), 1, new BigDecimal("3100.00")),
                new ApprovedLine(LocalDate.of(2027, 1, 1), 1, new BigDecimal("3100.00")));
        SortedMap<YearMonth, BigDecimal> byMonth = OvertimePayCalculator.payByMonth(lines);
        assertThat(byMonth.keySet()).containsExactly(YearMonth.of(2026, 8), YearMonth.of(2026, 9),
                YearMonth.of(2026, 12), YearMonth.of(2027, 1));
        assertThat(byMonth.get(YearMonth.of(2026, 8))).isEqualTo(rm("75.00"));    // two lines summed: 4 hours exact
        assertThat(byMonth.get(YearMonth.of(2026, 9))).isEqualTo(rm("18.75"));
        assertThat(byMonth.get(YearMonth.of(2026, 12))).isEqualTo(rm("0.38"));    // a year end does not bleed into January
        assertThat(byMonth.get(YearMonth.of(2027, 1))).isEqualTo(rm("0.38"));     // one minute on RM3,100 is 37.26 sen: 38
        assertThat(byMonth).doesNotContainKey(YearMonth.of(2026, 10));
    }

    // ---- independent oracle, overflow ---------------------------------------------------------------------

    /** Straight BigDecimal arithmetic: sum the exact ringgit values, divide once, round up once. */
    private static BigDecimal oracle(List<ApprovedLine> lines) {
        BigDecimal sum = BigDecimal.ZERO;
        for (ApprovedLine l : lines) {
            sum = sum.add(l.monthlyBasic().multiply(BigDecimal.valueOf(3L)).multiply(BigDecimal.valueOf(l.minutes())));
        }
        return sum.divide(new BigDecimal(24_960), 2, RoundingMode.CEILING);
    }

    @Test
    void randomMonthsAgreeWithAnIndependentBigDecimalOracle() {
        Random random = new Random(20_261_109L);
        for (int i = 0; i < 3_000; i++) {
            int n = 1 + random.nextInt(8);
            List<ApprovedLine> lines = new ArrayList<>();
            for (int j = 0; j < n; j++) {
                lines.add(new ApprovedLine(LocalDate.of(2026, 8, 3 + random.nextInt(5)), 1 + random.nextInt(5_520),
                        BigDecimal.valueOf(1 + random.nextInt(1_000_000), 2)));
            }
            assertThat(OvertimePayCalculator.monthlyPay(AUG, lines)).as("case %s: %s", i, lines).isEqualTo(oracle(lines));
        }
    }

    @Test
    void noNumberOfLinesOrMinutesOverflows() {
        ApprovedLine huge = new ApprovedLine(MON, Integer.MAX_VALUE, new BigDecimal("999999.99"));
        List<ApprovedLine> lines = Collections.nCopies(100_000, huge);
        // The exact numerator is 99,999,999 x 3 x 2,147,483,647 x 100,000, about 6.4e22: far beyond a long.
        java.math.BigInteger numerator = java.math.BigInteger.valueOf(99_999_999L).multiply(java.math.BigInteger.valueOf(3))
                .multiply(java.math.BigInteger.valueOf(Integer.MAX_VALUE)).multiply(java.math.BigInteger.valueOf(100_000));
        assertThat(numerator.bitLength()).isGreaterThan(63);
        assertThat(OvertimePayCalculator.monthlyPay(AUG, lines)).isEqualTo(oracle(lines));
    }
}
