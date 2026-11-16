package com.portfolio.hrpayroll.payroll.calc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.hrpayroll.payroll.calc.StatutoryCalculator.Category;
import com.portfolio.hrpayroll.payroll.calc.StatutoryCalculator.EisApplicable;
import com.portfolio.hrpayroll.payroll.calc.StatutoryCalculator.EisExempt;
import com.portfolio.hrpayroll.payroll.calc.StatutoryCalculator.Facts;
import com.portfolio.hrpayroll.payroll.calc.StatutoryCalculator.Regime;
import com.portfolio.hrpayroll.payroll.calc.StatutoryCalculator.Result;
import com.portfolio.hrpayroll.payroll.calc.StatutoryCalculator.Supported;
import com.portfolio.hrpayroll.payroll.calc.StatutoryCalculator.Unsupported;
import com.portfolio.hrpayroll.payroll.statutory.RuleVersion;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryRules;
import com.portfolio.hrpayroll.payroll.statutory.TestRules;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * EPF, SOCSO, EIS and SKBBK against the reviewed fixtures (SC-01..SC-19, WE-B01, WE-B02, WE-03, PS-05). Every expected
 * value is a typed literal from the planning record or the official tables; none is produced by the code under test.
 */
class StatutoryCalculatorTest {
    static final StatutoryRules RULES = TestRules.rules();
    static final YearMonth JUN = YearMonth.of(2026, 6); // SKBBK era
    static final YearMonth JAN = YearMonth.of(2026, 1); // pre-SKBBK
    static final LocalDate DOB = LocalDate.of(1990, 1, 1);
    static final LocalDate JOINED = LocalDate.of(2020, 1, 1);
    static final ContributionHistory UNKNOWN = ContributionHistory.unknown();

    static BigDecimal m(String s) {
        return new BigDecimal(s);
    }

    static Result calc(YearMonth month, String basic, String overtime) {
        return StatutoryCalculator.calculate(RULES, new Facts(month, DOB, JOINED, m(basic), m(overtime), UNKNOWN, UNKNOWN));
    }

    static Result calc(YearMonth month, String basic, String overtime, String dob, String join, ContributionHistory a4,
                       ContributionHistory a800) {
        return StatutoryCalculator.calculate(RULES, new Facts(month, LocalDate.parse(dob), LocalDate.parse(join), m(basic), m(overtime), a4, a800));
    }

    static Supported ok(Result r) {
        assertThat(r).as(r.toString()).isInstanceOf(Supported.class);
        return (Supported) r;
    }

    static Unsupported no(Result r) {
        assertThat(r).as(r.toString()).isInstanceOf(Unsupported.class);
        return (Unsupported) r;
    }

    static void eq(BigDecimal actual, String expected) {
        assertThat(actual).isEqualTo(m(expected));
    }

    /** Employer/employee EPF, SOCSO row/employer/employee, SKBBK, EIS each side, for one month. */
    static void line(YearMonth month, String basic, String ot, String epfEr, String epfEe, int row, String socsoEr,
                     String socsoEe, String skbbk, String eisEach) {
        Supported s = ok(calc(month, basic, ot));
        eq(s.epf().employer(), epfEr);
        eq(s.epf().employee(), epfEe);
        assertThat(s.socso().row()).isEqualTo(row);
        eq(s.socso().employer(), socsoEr);
        eq(s.socso().employee(), socsoEe);
        boolean skbbkEra = !month.isBefore(JUN);
        eq(s.skbbk().employee(), skbbkEra ? skbbk : "0.00");
        assertThat(s.skbbk().applicable()).isEqualTo(skbbkEra);
        EisApplicable e = (EisApplicable) s.eis();
        eq(e.employer(), eisEach);
        eq(e.employee(), eisEach);
        assertThat(e.row()).isEqualTo(row);
    }

    /** A fixture shown in both wage-month regimes: only the employee SKBBK differs. */
    static void bothRegimes(String basic, String ot, String epfEr, String epfEe, int row, String socsoEr, String socsoEe,
                            String skbbk, String eisEach) {
        line(JUN, basic, ot, epfEr, epfEe, row, socsoEr, socsoEe, skbbk, eisEach);
        line(JAN, basic, ot, epfEr, epfEe, row, socsoEr, socsoEe, skbbk, eisEach);
    }

    // ---- SC-01 .. SC-04

    @Test
    void sc01OrdinaryFullMonth() {
        bothRegimes("3000.00", "0.00", "390.00", "330.00", 34, "51.65", "14.75", "22.15", "5.90");
    }

    @Test
    void sc02OrdinaryFullMonthWe01Basic() {
        bothRegimes("2600.00", "0.00", "338.00", "286.00", 30, "44.65", "12.75", "19.15", "5.10");
    }

    @Test
    void sc03ReducedBasicFromUnpaidLeave() {
        bothRegimes("2900.00", "0.00", "377.00", "319.00", 33, "49.85", "14.25", "21.35", "5.70");
        bothRegimes("3100.00", "0.00", "403.00", "341.00", 35, "53.35", "15.25", "22.85", "6.10");
    }

    @Test
    void sc04OvertimeIsExcludedFromEpfButIncludedForSocsoAndEis() {
        // Basic 2,600.00 + 37.50 overtime: EPF wage 2,600.00 (338/286); SOCSO/EIS wage 2,637.50 (row 31).
        for (YearMonth month : List.of(JUN, JAN)) {
            Supported s = ok(calc(month, "2600.00", "37.50"));
            eq(s.wageBases().epfWage(), "2600.00");
            eq(s.wageBases().socsoEisWage(), "2637.50");
            eq(s.epf().wage(), "2600.00");
            eq(s.epf().employer(), "338.00");
            eq(s.epf().employee(), "286.00");
            eq(s.socso().wage(), "2637.50");
            assertThat(s.socso().row()).isEqualTo(31);
            eq(s.socso().employer(), "46.35");
            eq(s.socso().employee(), "13.25");
            eq(s.skbbk().employee(), month == JUN ? "19.85" : "0.00");
            EisApplicable e = (EisApplicable) s.eis();
            eq(e.wage(), "2637.50");
            eq(e.employee(), "5.30");
        }
        // Had overtime been included for EPF the 2,620.01-2,640.00 band (344/291) would apply; it must not.
        assertThat(ok(calc(JUN, "2600.00", "37.50")).epf().employer()).isNotEqualByComparingTo("344.00");
        // One sen of overtime moves SOCSO/EIS into row 31 while EPF stays at 338/286.
        Supported s = ok(calc(JUN, "2600.00", "0.01"));
        assertThat(s.socso().row()).isEqualTo(31);
        eq(s.epf().employer(), "338.00");
        eq(s.epf().employee(), "286.00");
        assertThat(ok(calc(JUN, "2600.00", "0.00")).socso().row()).isEqualTo(30);
    }

    // ---- SC-05 .. SC-08b (EPF boundaries)

    @Test
    void sc05To08EpfBoundaries() {
        String[][] rows = {
            // wage, employer, employee, over, upto
            {"3240.00", "422.00", "357.00", "3220.00", "3240.00"},
            {"3240.01", "424.00", "359.00", "3240.00", "3260.00"},
            {"4999.99", "650.00", "550.00", "4980.00", "5000.00"},
            {"5000.00", "650.00", "550.00", "4980.00", "5000.00"}, // last 13% wage
            {"5000.01", "612.00", "561.00", "5000.00", "5100.00"}, // employer drops to 12%
            {"5100.00", "612.00", "561.00", "5000.00", "5100.00"},
            {"5100.01", "624.00", "572.00", "5100.00", "5200.00"},
            {"19900.01", "2400.00", "2200.00", "19900.00", "20000.00"},
            {"20000.00", "2400.00", "2200.00", "19900.00", "20000.00"},
        };
        for (String[] r : rows) {
            Supported s = ok(calc(JUN, r[0], "0.00"));
            eq(s.epf().employer(), r[1]);
            eq(s.epf().employee(), r[2]);
            eq(s.epf().over(), r[3]);
            eq(s.epf().upto(), r[4]);
            eq(s.epf().total(), String.valueOf(new BigDecimal(r[1]).add(new BigDecimal(r[2]))));
        }
        // 1,200 total at the RM5,000 edge and 1,173 one sen above: the employer rate edge, 13% then 12%.
        eq(ok(calc(JUN, "5000.00", "0")).epf().total(), "1200.00");
        eq(ok(calc(JUN, "5000.01", "0")).epf().total(), "1173.00");
    }

    @Test
    void sc08AndSc08bAboveRm20000IsAnUnsupportedBoundaryNotARoundingRule() {
        for (String wage : List.of("20000.01", "21250.00")) {
            Unsupported u = no(calc(JUN, wage, "0.00"));
            assertThat(u.reasons()).anyMatch(s -> s.contains("RM20,000") && s.contains("D-52"));
        }
        // Overtime does not push the EPF wage over RM20,000 (it is excluded), though it raises the SOCSO/EIS wage.
        Supported s = ok(calc(JUN, "20000.00", "500.00"));
        eq(s.epf().employer(), "2400.00");
        eq(s.socso().wage(), "20500.00");
        assertThat(s.socso().ceilingApplied()).isTrue();
    }

    // ---- SC-09 .. SC-14 (SOCSO and EIS boundaries, both regimes)

    @Test
    void sc09To14SocsoAndEisBoundaries() {
        Object[][] rows = {
            // wage, row, employer, employee invalidity, SKBBK, EIS each side
            {"2500.00", 29, "42.85", "12.25", "18.35", "4.90"},
            {"2500.01", 30, "44.65", "12.75", "19.15", "5.10"},
            {"2600.00", 30, "44.65", "12.75", "19.15", "5.10"},
            {"2600.01", 31, "46.35", "13.25", "19.85", "5.30"},
            {"4000.00", 44, "69.15", "19.75", "29.65", "7.90"},
            {"4000.01", 45, "70.85", "20.25", "30.35", "8.10"},
            {"5000.00", 54, "86.65", "24.75", "37.15", "9.90"},
            {"5000.01", 55, "88.35", "25.25", "37.85", "10.10"},
            {"5899.99", 63, "102.35", "29.25", "43.85", "11.70"},
            {"5900.00", 63, "102.35", "29.25", "43.85", "11.70"},
            {"5900.01", 64, "104.15", "29.75", "44.65", "11.90"},
            {"6000.00", 64, "104.15", "29.75", "44.65", "11.90"},
            {"6000.01", 65, "104.15", "29.75", "44.65", "11.90"},
            {"6500.00", 65, "104.15", "29.75", "44.65", "11.90"},
            {"10000.00", 65, "104.15", "29.75", "44.65", "11.90"},
        };
        for (Object[] r : rows) {
            for (YearMonth month : List.of(JUN, JAN)) {
                Supported s = ok(calc(month, (String) r[0], "0.00"));
                assertThat(s.socso().row()).as(r[0] + " row").isEqualTo(r[1]);
                eq(s.socso().employer(), (String) r[2]);
                eq(s.socso().employee(), (String) r[3]);
                eq(s.skbbk().employee(), month == JUN ? (String) r[4] : "0.00");
                eq(((EisApplicable) s.eis()).employee(), (String) r[5]);
                eq(((EisApplicable) s.eis()).employer(), (String) r[5]);
            }
        }
    }

    @Test
    void ceilingIsRecordedAndOnlyAppliedAboveRm6000() {
        Supported at = ok(calc(JUN, "6000.00", "0.00"));
        assertThat(at.socso().ceilingApplied()).isFalse();
        assertThat(((EisApplicable) at.eis()).ceilingApplied()).isFalse();
        Supported above = ok(calc(JUN, "6000.01", "0.00"));
        assertThat(above.socso().ceilingApplied()).isTrue();
        assertThat(((EisApplicable) above.eis()).ceilingApplied()).isTrue();
        eq(above.socso().ceiling(), "6000.00");
        eq(above.epf().ceiling(), "20000.00");
        assertThat(above.socso().upto()).isNull();
        // Overtime lifts only the SOCSO/EIS wage past the ceiling.
        Supported ot = ok(calc(JUN, "5900.00", "100.01"));
        assertThat(ot.socso().ceilingApplied()).isTrue();
        assertThat(ot.epf().upto()).isEqualByComparingTo("5900.00");
    }

    // ---- SC-15 .. SC-17 (joiner, leaver, unpaid-leave wage bases)

    @Test
    void sc15And16MidMonthJoinerAndLeaverUseTheFullTableRowForTheWagesPayable() {
        bothRegimes("1600.00", "0.00", "208.00", "176.00", 20, "27.15", "7.75", "11.65", "3.10");
        // One sen above: SOCSO/EIS row 21, EPF band 1,600.00-1,620.00 (211/179 from the published table).
        bothRegimes("1600.01", "0.00", "211.00", "179.00", 21, "28.85", "8.25", "12.35", "3.30");
    }

    @Test
    void sc17JoinerWithUnpaidDayJanuaryAndJuneVariant() {
        // January 2026 (pre-SKBBK): employee 165 + 7.25 + 2.90 = 175.15 with no SKBBK.
        Supported jan = ok(calc(JAN, "1500.00", "0.00"));
        eq(jan.epf().employer(), "195.00");
        eq(jan.epf().employee(), "165.00");
        eq(jan.socso().employer(), "25.35");
        eq(jan.socso().employee(), "7.25");
        eq(jan.skbbk().employee(), "0.00");
        assertThat(jan.skbbk().applicable()).isFalse();
        eq(((EisApplicable) jan.eis()).employee(), "2.90");
        // Same wage in a June-or-later month adds the Part I row 19 SKBBK of 10.85.
        eq(ok(calc(JUN, "1500.00", "0.00")).skbbk().employee(), "10.85");
        // 1,500.01: EPF 198/168; SOCSO row 20 27.15/7.75; EIS 3.10; SKBBK 11.65.
        bothRegimes("1500.01", "0.00", "198.00", "168.00", 20, "27.15", "7.75", "11.65", "3.10");
    }

    // ---- SC-18 (age 59 versus 60 or over)

    @Test
    void sc18Age59IsSupportedAndTheWhole60thBirthdayMonthOnwardIsNot() {
        // Born 15 Aug 1966: 59 until 14 Aug 2026; the 60th birthday month is August 2026.
        String dob = "1966-08-15";
        Supported age59 = ok(calc(YearMonth.of(2026, 7), "2900.00", "0.00", dob, "2020-01-01", UNKNOWN, UNKNOWN));
        eq(age59.epf().employer(), "377.00");
        eq(age59.epf().employee(), "319.00");
        eq(age59.socso().employer(), "49.85");
        eq(age59.skbbk().employee(), "21.35");
        eq(((EisApplicable) age59.eis()).employee(), "5.70");
        for (YearMonth m : List.of(YearMonth.of(2026, 8), YearMonth.of(2026, 9), YearMonth.of(2027, 1))) {
            Unsupported u = no(calc(m, "2900.00", "0.00", dob, "2020-01-01", UNKNOWN, UNKNOWN));
            assertThat(u.reasons()).anyMatch(r -> r.contains("D-26"));
        }
        // Born on the 1st and on the last day of the month: the month of the birthday is unsupported either way.
        no(calc(YearMonth.of(2026, 8), "2900.00", "0.00", "1966-08-01", "2020-01-01", UNKNOWN, UNKNOWN));
        no(calc(YearMonth.of(2026, 8), "2900.00", "0.00", "1966-08-31", "2020-01-01", UNKNOWN, UNKNOWN));
        ok(calc(YearMonth.of(2026, 7), "2900.00", "0.00", "1966-08-01", "2020-01-01", UNKNOWN, UNKNOWN));
    }

    // ---- SC-19 (published table versus raw percentages)

    @Test
    void sc19TheTableDiffersFromRawPercentages() {
        // KWSP Example 1.1: wage 3,250.00; table 424 + 359 = 783; KWSP's "incorrect" percentages give 423 + 358 = 781.
        Supported s = ok(calc(JUN, "3250.00", "0.00"));
        eq(s.epf().employer(), "424.00");
        eq(s.epf().employee(), "359.00");
        eq(s.epf().total(), "783.00");
        assertThat(s.epf().employer()).isNotEqualByComparingTo(ceil(m("3250.00").multiply(m("0.13"))));
        assertThat(s.epf().employee()).isNotEqualByComparingTo(ceil(m("3250.00").multiply(m("0.11"))));
        // KWSP Example 1.2: wage 6,710.80; table 816 + 748 = 1,564; percentages 805.30 + 738.19 = 1,543.49.
        Supported b = ok(calc(JUN, "6710.80", "0.00"));
        eq(b.epf().employer(), "816.00");
        eq(b.epf().employee(), "748.00");
        eq(b.epf().total(), "1564.00");
        assertThat(m("6710.80").multiply(m("0.12"))).isEqualByComparingTo("805.296");
        // Wage 3,240.01: exact percentages 421.2013 + 356.4011 = 777.6024 (778 rounded up) against the table's 783.
        assertThat(m("3240.01").multiply(m("0.13"))).isEqualByComparingTo("421.2013");
        assertThat(m("3240.01").multiply(m("0.11"))).isEqualByComparingTo("356.4011");
        eq(ok(calc(JUN, "3240.01", "0.00")).epf().total(), "783.00");
        // SOCSO/EIS at 2,637.50: percentages 46.15625 / 13.1875 / 19.78125 / 5.275 against the table's 46.35 / 13.25 / 19.85 / 5.30.
        Supported c = ok(calc(JUN, "2637.50", "0.00"));
        eq(c.socso().employer(), "46.35");
        eq(c.socso().employee(), "13.25");
        eq(c.skbbk().employee(), "19.85");
        eq(((EisApplicable) c.eis()).employee(), "5.30");
        assertThat(m("2637.50").multiply(m("0.0175"))).isEqualByComparingTo("46.15625");
        assertThat(m("2637.50").multiply(m("0.002"))).isEqualByComparingTo("5.275");
    }

    static BigDecimal ceil(BigDecimal v) {
        return v.setScale(0, java.math.RoundingMode.CEILING).setScale(2);
    }

    // ---- WE-B01, WE-B02, WE-03, PS-05

    @Test
    void weB01EpfBoundaryProvesRawPercentagesAreInsufficient() {
        Supported a = ok(calc(JUN, "3240.00", "0.00"));
        eq(a.epf().employee(), "357.00");
        eq(a.epf().employer(), "422.00");
        Supported b = ok(calc(JUN, "3240.01", "0.00"));
        eq(b.epf().employee(), "359.00");
        eq(b.epf().employer(), "424.00");
    }

    @Test
    void weB02EisBoundariesAndCeiling() {
        eq(((EisApplicable) ok(calc(JUN, "2600.00", "0")).eis()).employee(), "5.10");
        eq(((EisApplicable) ok(calc(JUN, "2600.00", "0")).eis()).employer(), "5.10");
        eq(((EisApplicable) ok(calc(JUN, "2600.01", "0")).eis()).employee(), "5.30");
        eq(((EisApplicable) ok(calc(JUN, "2600.01", "0")).eis()).employer(), "5.30");
        eq(((EisApplicable) ok(calc(JUN, "6000.01", "0")).eis()).employee(), "11.90");
        eq(((EisApplicable) ok(calc(JUN, "9000.00", "0")).eis()).employer(), "11.90");
    }

    @Test
    void we03EffectiveDateChangeWithoutASalaryChange() {
        // Jan-May 2026: EPF 286.00, SOCSO 12.75, EIS 5.10, no SKBBK. June onward adds SKBBK 19.15. Employer: 338.00 / 44.65 / 5.10.
        for (int month = 1; month <= 12; month++) {
            Supported s = ok(calc(YearMonth.of(2026, month), "2600.00", "0.00"));
            eq(s.epf().employee(), "286.00");
            eq(s.socso().employee(), "12.75");
            eq(((EisApplicable) s.eis()).employee(), "5.10");
            eq(s.epf().employer(), "338.00");
            eq(s.socso().employer(), "44.65");
            eq(((EisApplicable) s.eis()).employer(), "5.10");
            if (month <= 5) {
                assertThat(s.skbbk().applicable()).isFalse();
                eq(s.skbbk().employee(), "0.00");
                assertThat(s.socso().regime()).isEqualTo(Regime.PRE_SKBBK);
                assertThat(s.socso().ruleId()).isEqualTo("ACT4_PRE_SKBBK_2024_10");
                assertThat(s.socso().phase()).isNull();
            } else {
                assertThat(s.skbbk().applicable()).isTrue();
                eq(s.skbbk().employee(), "19.15");
                assertThat(s.socso().regime()).isEqualTo(Regime.SKBBK_FIRST_PHASE);
                assertThat(s.socso().ruleId()).isEqualTo("ACT4_A1788_FIRST_PHASE_2026_06");
                assertThat(s.socso().phase()).isEqualTo("FIRST");
                assertThat(s.skbbk().phase()).isEqualTo("FIRST");
            }
        }
    }

    @Test
    void ps05JuneSkbbkLine() {
        // 2,600.00 in June 2026: EPF 286.00, SOCSO 12.75, EIS 5.10, SKBBK 19.15 (employee side sums to the published 323.00).
        Supported s = ok(calc(JUN, "2600.00", "0.00"));
        eq(s.epf().employee(), "286.00");
        eq(s.socso().employee(), "12.75");
        eq(((EisApplicable) s.eis()).employee(), "5.10");
        eq(s.skbbk().employee(), "19.15");
        eq(s.epf().employee().add(s.socso().employee()).add(((EisApplicable) s.eis()).employee()).add(s.skbbk().employee()), "323.00");
        // Informational employer side: EPF 338.00, SOCSO 44.65, EIS 5.10, and no employer SKBBK.
        eq(s.epf().employer(), "338.00");
        eq(s.socso().employer(), "44.65");
    }

    // ---- NIL band, rows 1, SKBBK RM500 boundary

    @Test
    void positiveWageInTheNilBandHasZeroEpfButIsSupported() {
        for (String wage : List.of("0.01", "10.00")) {
            Supported s = ok(calc(JUN, wage, "0.00"));
            assertThat(s.epf().row()).isEqualTo(1);
            eq(s.epf().employer(), "0.00");
            eq(s.epf().employee(), "0.00");
            eq(s.epf().total(), "0.00");
            // The same wage still has a first SOCSO/EIS band: first category Part I row 1 (employer 0.10 + 0.30, employee 0.10, SKBBK 0.20).
            assertThat(s.socso().row()).isEqualTo(1);
            eq(s.socso().employer(), "0.40");
            eq(s.socso().employee(), "0.10");
            eq(s.skbbk().employee(), "0.20");
            eq(((EisApplicable) s.eis()).employee(), "0.05");
        }
        Supported next = ok(calc(JUN, "10.01", "0.00"));
        assertThat(next.epf().row()).isEqualTo(2);
        eq(next.epf().employer(), "3.00");
    }

    @Test
    void skbbkRm500BoundaryUsesTheRowsPublishedForLowWages() {
        // Rows 9 and 10 meet at RM500: 400.01-500.00 SKBBK 3.35, 500.01-600.00 SKBBK 4.15 (A1788 Part I).
        eq(ok(calc(JUN, "500.00", "0.00")).skbbk().employee(), "3.35");
        eq(ok(calc(JUN, "500.01", "0.00")).skbbk().employee(), "4.15");
        assertThat(ok(calc(JUN, "500.00", "0.00")).socso().row()).isEqualTo(9);
        assertThat(ok(calc(JUN, "500.01", "0.00")).socso().row()).isEqualTo(10);
        eq(ok(calc(JUN, "30.00", "0.00")).skbbk().employee(), "0.20");
        eq(ok(calc(JUN, "30.01", "0.00")).skbbk().employee(), "0.30");
    }

    // ---- zero and unknown inputs

    @Test
    void zeroContributionWagesAreUnsupported() {
        Unsupported both = no(calc(JUN, "0.00", "0.00"));
        assertThat(both.reasons()).hasSize(2).allMatch(r -> r.contains("zero") && r.contains("D-52"));
        // Overtime cannot stand in for a zero EPF wage.
        Unsupported epfOnly = no(calc(JUN, "0.00", "100.00"));
        assertThat(epfOnly.reasons()).hasSize(1).first().asString().contains("EPF");
    }

    @Test
    void wageMonthsWithoutARuleVersionAreUnsupportedNotGuessed() {
        assertThat(no(calc(YearMonth.of(2025, 9), "3000.00", "0.00")).reasons()).anyMatch(r -> r.contains("EPF"));
        assertThat(no(calc(YearMonth.of(2024, 9), "3000.00", "0.00")).reasons()).anyMatch(r -> r.contains("SOCSO"))
                .anyMatch(r -> r.contains("EIS"));
        // After the First Phase there is no seeded Second Phase: unsupported, never reusing the First Phase amounts.
        assertThat(no(calc(YearMonth.of(2028, 6), "3000.00", "0.00")).reasons()).anyMatch(r -> r.contains("SOCSO"));
        ok(calc(YearMonth.of(2028, 5), "3000.00", "0.00"));
    }

    @Test
    void aSuccessorEpfVersionIsUsedFromItsStartMonthAndTheHistoricalOneBefore() {
        // Test-only successor (same table, distinct identity) appended from January 2027 without touching the original row.
        StatutoryRules.Epf historical = RULES.epf(JAN);
        RuleVersion v = TestRules.version("EPF_SUCCESSOR", RuleVersion.Scheme.EPF, RuleVersion.TableFormat.EPF_PART_A,
                TestRules.EPF, TestRules.sha(TestRules.EPF), LocalDate.of(2027, 1, 1), null);
        List<StatutoryRules.Loaded> all = List.of(historical, new StatutoryRules.Epf(v, historical.bands()),
                RULES.act4(JAN), RULES.act4(JUN), RULES.eis(JAN));
        StatutoryRules withSuccessor = StatutoryRules.of(all);
        Facts dec2026 = new Facts(YearMonth.of(2026, 12), DOB, JOINED, m("2600.00"), m("0.00"), UNKNOWN, UNKNOWN);
        assertThat(((Supported) StatutoryCalculator.calculate(withSuccessor, dec2026)).epf().ruleId())
                .isEqualTo("EPF_THIRD_SCHEDULE_PART_A_2025_10");
        Facts jan2027 = new Facts(YearMonth.of(2027, 1), DOB, JOINED, m("2600.00"), m("0.00"), UNKNOWN, UNKNOWN);
        assertThat(((Supported) StatutoryCalculator.calculate(withSuccessor, jan2027)).epf().ruleId()).isEqualTo("EPF_SUCCESSOR");
        // Without a successor the seeded open-ended EPF version stays in force for later months.
        assertThat(((Supported) StatutoryCalculator.calculate(RULES, jan2027)).epf().ruleId())
                .isEqualTo("EPF_THIRD_SCHEDULE_PART_A_2025_10");
    }

    // ---- SOCSO categories and EIS exemption (D-53); ages 55 and 57

    static final LocalDate T = LocalDate.of(2026, 4, 1);

    @Test
    void youngerThan55OnJoiningIsFirstCategoryWhateverTheHistory() {
        // Born 2 Apr 1971: turns 55 the day after joining on 1 Apr 2026.
        for (ContributionHistory h : List.of(UNKNOWN, ContributionHistory.noPrior(), ContributionHistory.firstOn(LocalDate.of(2026, 4, 1)))) {
            Supported s = ok(calc(JUN, "2900.00", "0.00", "1971-04-02", "2026-04-01", h, h));
            assertThat(s.socso().category()).isEqualTo(Category.FIRST);
            eq(s.socso().employer(), "49.85");
            eq(s.socso().employee(), "14.25");
        }
    }

    @Test
    void age55OnJoiningDependsOnDeclaredActHistory() {
        // Born 1 Apr 1971: exactly 55 on the join date 1 Apr 2026.
        String dob = "1971-04-01", join = "2026-04-01";
        Unsupported unknown = no(calc(JUN, "2900.00", "0.00", dob, join, UNKNOWN, UNKNOWN));
        assertThat(unknown.reasons()).hasSize(1).first().asString().contains("Act 4").contains("D-53");
        // No prior Act 4 contribution: second category (first contribution at 55 or later).
        Supported none = ok(calc(JUN, "2900.00", "0.00", dob, join, ContributionHistory.noPrior(), UNKNOWN));
        assertThat(none.socso().category()).isEqualTo(Category.SECOND);
        eq(none.socso().employer(), "35.60"); // Part IV row 33, employer employment injury
        eq(none.socso().employee(), "0.00"); // no invalidity share in the second category
        eq(none.skbbk().employee(), "21.35"); // Part IV row 33, employee non-employment injury
        // First contribution before the 55th birthday: first category.
        Supported before = ok(calc(JUN, "2900.00", "0.00", dob, join, ContributionHistory.firstOn(LocalDate.of(2025, 3, 31)), UNKNOWN));
        assertThat(before.socso().category()).isEqualTo(Category.FIRST);
        // First contribution on the 55th birthday itself is "reached 55": second category.
        Supported onDay = ok(calc(JUN, "2900.00", "0.00", dob, join, ContributionHistory.firstOn(LocalDate.of(2026, 4, 1)), UNKNOWN));
        assertThat(onDay.socso().category()).isEqualTo(Category.SECOND);
        // The day before the birthday is still first category.
        assertThat(ok(calc(JUN, "2900.00", "0.00", dob, join, ContributionHistory.firstOn(LocalDate.of(1971 + 55, 3, 31)), UNKNOWN))
                .socso().category()).isEqualTo(Category.FIRST);
        // EIS still applies at 55 whatever the Act 800 history (exemption starts at 57).
        assertThat(none.eis()).isInstanceOf(EisApplicable.class);
    }

    @Test
    void secondCategoryBeforeJuneIsEmployerOnly() {
        Supported s = ok(calc(JAN, "2900.00", "0.00", "1970-04-01", "2025-12-01", ContributionHistory.noPrior(), UNKNOWN));
        assertThat(s.socso().category()).isEqualTo(Category.SECOND);
        assertThat(s.socso().regime()).isEqualTo(Regime.PRE_SKBBK);
        eq(s.socso().employer(), "35.60"); // circular second-category employer, row 33
        eq(s.socso().employee(), "0.00");
        eq(s.skbbk().employee(), "0.00");
        assertThat(s.skbbk().applicable()).isFalse();
    }

    @Test
    void eisExemptionAt57DependsOnActHistory() {
        String dob = "1969-04-01", join = "2026-04-01"; // exactly 57 on joining
        Unsupported unknown = no(calc(JUN, "2900.00", "0.00", dob, join, ContributionHistory.noPrior(), UNKNOWN));
        assertThat(unknown.reasons()).hasSize(1).first().asString().contains("Act 800");
        Supported exempt = ok(calc(JUN, "2900.00", "0.00", dob, join, ContributionHistory.noPrior(), ContributionHistory.noPrior()));
        assertThat(exempt.eis()).isInstanceOf(EisExempt.class);
        assertThat(((EisExempt) exempt.eis()).reason()).contains("57");
        // First contribution on or after the 57th birthday: exempt; before it: EIS applies.
        assertThat(ok(calc(JUN, "2900.00", "0.00", dob, join, ContributionHistory.noPrior(), ContributionHistory.firstOn(LocalDate.of(2026, 4, 1)))).eis())
                .isInstanceOf(EisExempt.class);
        Supported applies = ok(calc(JUN, "2900.00", "0.00", dob, join, ContributionHistory.noPrior(), ContributionHistory.firstOn(LocalDate.of(2026, 3, 31))));
        eq(((EisApplicable) applies.eis()).employee(), "5.70");
        // 56 on joining (turns 57 the next day): EIS applies and no history is needed.
        Supported younger = ok(calc(JUN, "2900.00", "0.00", "1969-04-02", join, ContributionHistory.noPrior(), UNKNOWN));
        assertThat(younger.eis()).isInstanceOf(EisApplicable.class);
        // An exempt employee's SOCSO, SKBBK and EPF lines are unaffected.
        eq(exempt.epf().employee(), "319.00");
    }

    @Test
    void employeeWhoReachedAgesAfterJoiningKeepsTheJoiningCategory() {
        // Joined at 50, now 58 (still below 60): first category and EIS apply without any history.
        Supported s = ok(calc(JUN, "2900.00", "0.00", "1968-06-01", "2018-06-01", UNKNOWN, UNKNOWN));
        assertThat(s.socso().category()).isEqualTo(Category.FIRST);
        assertThat(s.eis()).isInstanceOf(EisApplicable.class);
    }

    @Test
    void under18OnJoiningIsOutsideTheSupportedPopulation() {
        Unsupported u = no(calc(JUN, "2900.00", "0.00", "2010-01-01", "2026-01-01", UNKNOWN, UNKNOWN));
        assertThat(u.reasons()).anyMatch(r -> r.contains("18"));
        ok(calc(JUN, "2900.00", "0.00", "2008-01-01", "2026-01-01", UNKNOWN, UNKNOWN));
    }

    @Test
    void severalReasonsAreAllReported() {
        Unsupported u = no(calc(YearMonth.of(2026, 9), "0.00", "0.00", "1966-08-15", "2020-01-01", UNKNOWN, UNKNOWN));
        assertThat(u.reasons()).hasSize(3);
        assertThatThrownBy(() -> u.reasons().add("x")).isInstanceOf(UnsupportedOperationException.class);
    }

    // ---- D-49 reproducibility facts and immutability

    @Test
    void everySupportedResultCarriesTheReproducibilityFacts() {
        Supported s = ok(calc(JUN, "2600.00", "37.50"));
        assertThat(s.wageMonth()).isEqualTo(JUN);
        assertThat(s.epf().ruleId()).isEqualTo("EPF_THIRD_SCHEDULE_PART_A_2025_10");
        assertThat(s.epf().effectiveFrom()).isEqualTo(LocalDate.of(2025, 10, 1));
        assertThat(s.epf().part()).isEqualTo("A");
        assertThat(s.epf().row()).isEqualTo(131); // 2,580.00-2,600.00 is the 131st published band
        eq(s.epf().ceiling(), "20000.00");
        eq(s.epf().over(), "2580.00");
        eq(s.epf().upto(), "2600.00");
        assertThat(s.socso().ruleId()).isEqualTo("ACT4_A1788_FIRST_PHASE_2026_06");
        assertThat(s.socso().effectiveFrom()).isEqualTo(LocalDate.of(2026, 6, 1));
        assertThat(s.socso().regime()).isEqualTo(Regime.SKBBK_FIRST_PHASE);
        assertThat(s.socso().phase()).isEqualTo("FIRST");
        assertThat(s.socso().category()).isEqualTo(Category.FIRST);
        eq(s.socso().ceiling(), "6000.00");
        eq(s.socso().over(), "2600.00");
        eq(s.socso().upto(), "2700.00");
        assertThat(s.skbbk().ruleId()).isEqualTo("ACT4_A1788_FIRST_PHASE_2026_06");
        assertThat(s.skbbk().row()).isEqualTo(31);
        EisApplicable e = (EisApplicable) s.eis();
        assertThat(e.ruleId()).isEqualTo("EIS_ACT800_SECOND_SCHEDULE_2024_10");
        assertThat(e.effectiveFrom()).isEqualTo(LocalDate.of(2024, 10, 1));
        eq(e.ceiling(), "6000.00");
        assertThat(e.row()).isEqualTo(31);
        for (BigDecimal v : List.of(s.epf().employer(), s.epf().employee(), s.socso().employer(), s.socso().employee(),
                s.skbbk().employee(), e.employer(), e.employee(), s.wageBases().epfWage(), s.wageBases().socsoEisWage())) {
            assertThat(v.scale()).isEqualTo(2);
        }
    }

    @Test
    void invalidFactsAreRefused() {
        assertThatThrownBy(() -> new Facts(JUN, DOB, JOINED, m("100.005"), m("0"), UNKNOWN, UNKNOWN)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Facts(JUN, DOB, JOINED, m("-1"), m("0"), UNKNOWN, UNKNOWN)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Facts(JUN, DOB, JOINED, m("1"), m("-0.01"), UNKNOWN, UNKNOWN)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Facts(JUN, JOINED, JOINED, m("1"), m("0"), UNKNOWN, UNKNOWN)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Facts(JUN, DOB, LocalDate.of(2026, 7, 1), m("1"), m("0"), UNKNOWN, UNKNOWN)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Facts(null, DOB, JOINED, m("1"), m("0"), UNKNOWN, UNKNOWN)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Facts(JUN, DOB, JOINED, m("1"), m("0"), null, UNKNOWN)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> WageBases.of(null, m("0"))).isInstanceOf(NullPointerException.class);
        // Trailing zeroes and scientific notation that are exact sen are accepted and normalized to scale 2.
        assertThat(WageBases.of(m("3.0E+3"), m("37.500")).socsoEisWage()).isEqualTo(m("3037.50"));
    }

    @Test
    void wageBasesFollowD50() {
        WageBases b = WageBases.of(m("2600.00"), m("37.50"));
        eq(b.epfWage(), "2600.00");
        eq(b.socsoEisWage(), "2637.50");
        WageBases noOt = WageBases.of(m("1500.00"), m("0.00"));
        eq(noOt.epfWage(), "1500.00");
        eq(noOt.socsoEisWage(), "1500.00");
    }
}
