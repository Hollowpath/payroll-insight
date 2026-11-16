package com.portfolio.hrpayroll.payroll.calc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.hrpayroll.payroll.calc.PcbCalculator.Dependants;
import com.portfolio.hrpayroll.payroll.calc.PcbCalculator.Facts;
import com.portfolio.hrpayroll.payroll.calc.PcbCalculator.Marital;
import com.portfolio.hrpayroll.payroll.calc.PcbCalculator.Profile;
import com.portfolio.hrpayroll.payroll.calc.PcbCalculator.Residency;
import com.portfolio.hrpayroll.payroll.calc.PcbCalculator.Result;
import com.portfolio.hrpayroll.payroll.calc.PcbCalculator.Supported;
import com.portfolio.hrpayroll.payroll.calc.PcbCalculator.Unsupported;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryRules;
import com.portfolio.hrpayroll.payroll.statutory.TestRules;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.YearMonth;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * PCB against PB-01..PB-09, WE-04, WE-05 and PS-06. Expected values are typed literals from the planning record (the
 * independently reviewed recomputation of the LHDN 2026 specification); the randomized test uses a separate integer
 * implementation of the same published formula. Nothing here asks the production calculator for an expected value.
 */
class PcbCalculatorTest {
    static final StatutoryRules RULES = TestRules.rules();

    static BigDecimal m(String s) {
        return new BigDecimal(s);
    }

    static Supported run(int month, String y, String k, String x, String y1, String k1) {
        Result r = PcbCalculator.calculate(RULES, new Facts(YearMonth.of(2026, month), Profile.supported(), m(y), m(k), m(x), m(y1), m(k1)));
        assertThat(r).as(r.toString()).isInstanceOf(Supported.class);
        return (Supported) r;
    }

    static void eq(BigDecimal actual, String expected) {
        assertThat(actual).isEqualByComparingTo(expected);
    }

    // ---- PB-01 .. PB-04

    @Test
    void pb01JanuaryLowPayIsZeroAfterTheThresholdRule() {
        Supported s = run(1, "0", "0", "0", "2600.00", "286");
        assertThat(s.remainingMonths()).isEqualTo(11);
        eq(s.k1Used(), "286.00");
        eq(s.k2(), "286.00"); // lower of 286 and truncate((4,000 - 286) / 11) = 337.63
        eq(s.p(), "18768.00");
        assertThat(s.band().row()).isEqualTo(1);
        eq(s.annualTax(), "-262.32"); // 13,768.00 x 1% - 400
        assertThat(s.monthlyDivisor()).isEqualTo(12);
        eq(s.monthlyTruncated(), "-21.86");
        assertThat(s.belowThreshold()).isTrue();
        eq(s.pcb(), "0.00");
    }

    @Test
    void pb02JanuaryPositivePcb() {
        Supported s = run(1, "0", "0", "0", "5500.00", "605");
        eq(s.k2(), "308.63");
        eq(s.p(), "53000.07");
        assertThat(s.band().row()).isEqualTo(4);
        eq(s.annualTax(), "1830.0077");
        eq(s.monthlyTruncated(), "152.50"); // 152.5006... truncated
        assertThat(s.belowThreshold()).isFalse();
        eq(s.pcb(), "152.50");
    }

    @Test
    void we04AndPs06PositivePcbIs152_50() {
        // WE-04 / PS-06: January 2026, basic payable 5,500.00, employee EPF 605.00, opening inputs zero.
        eq(run(1, "0", "0", "0", "5500.00", "605").pcb(), "152.50");
        eq(run(1, "0", "0", "0", "5500.00", "605").k2(), "308.63");
    }

    @Test
    void pb03SameSalaryInLaterCumulativeMonths() {
        Supported feb = run(2, "5500.00", "605", "152.50", "5500.00", "605");
        assertThat(feb.remainingMonths()).isEqualTo(10);
        eq(feb.k2(), "279.00");
        eq(feb.p(), "53000.00");
        eq(feb.annualTax(), "1830.00");
        eq(feb.pcb(), "152.50");
        Supported mar = run(3, "11000.00", "1210", "305.00", "5500.00", "605");
        eq(mar.k2(), "242.77");
        eq(mar.p(), "53000.07");
        eq(mar.annualTax(), "1830.0077");
        eq(mar.monthlyTruncated(), "152.50"); // (1,830.0077 - 305.00) / 10 = 152.50077
        eq(mar.pcb(), "152.50");
        // July: the annual qualifying limit is reached mid-year (K = 3,630): K1 is capped at 370 and K2 is 0.
        Supported jul = run(7, "33000.00", "3630", "915.00", "5500.00", "605");
        assertThat(jul.remainingMonths()).isEqualTo(5);
        eq(jul.k1Used(), "370.00");
        eq(jul.k2(), "0.00");
        eq(jul.p(), "53000.00");
        eq(jul.pcb(), "152.50");
        // August: K = 4,000, so K1 = K2 = 0.
        Supported aug = run(8, "38500.00", "4000", "1067.50", "5500.00", "605");
        eq(aug.k1Used(), "0.00");
        eq(aug.k2(), "0.00");
        eq(aug.p(), "53000.00");
        eq(aug.pcb(), "152.50");
    }

    @Test
    void pb03EveryMonthJanuaryToDecemberIs152_50() {
        // Accumulate month by month as a later orchestration step would: Y, X from prior months; K by the annual limit.
        BigDecimal y = m("0"), k = m("0"), x = m("0");
        for (int month = 1; month <= 12; month++) {
            Supported s = run(month, y.toPlainString(), k.toPlainString(), x.toPlainString(), "5500.00", "605");
            eq(s.pcb(), "152.50");
            y = y.add(m("5500.00"));
            k = k.add(m("605").min(m("4000").subtract(k)));
            x = x.add(s.pcb());
        }
        eq(x, "1830.00");
    }

    @Test
    void pb04DecemberWithZeroFutureMonths() {
        Supported s = run(12, "60500.00", "4000", "1677.50", "5500.00", "605");
        assertThat(s.remainingMonths()).isZero();
        assertThat(s.monthlyDivisor()).isEqualTo(1);
        eq(s.k1Used(), "0.00"); // K1 = lower of 605 and 4,000 - 4,000
        eq(s.k2(), "0.00"); // not evaluated: no division by zero
        eq(s.p(), "53000.00");
        eq(s.annualTax(), "1830.00");
        eq(s.pcb(), "152.50");
    }

    @Test
    void we05DecemberLowPayHasNoPositivePcbAndNoDivisionByZero() {
        // January-November each gross 2,600.00 with EPF 286: accumulated gross 28,600, EPF 3,146, no PCB paid.
        Supported s = run(12, "28600.00", "3146", "0", "2600.00", "286");
        assertThat(s.remainingMonths()).isZero();
        eq(s.p(), "18768.00");
        assertThat(s.band().row()).isEqualTo(1);
        eq(s.annualTax(), "-262.32");
        assertThat(s.belowThreshold()).isTrue();
        eq(s.pcb(), "0.00");
    }

    // ---- PB-05 .. PB-08

    @Test
    void pb05ProratedJoinerProjectsTheProratedAmount() {
        // January: basic payable 2,838.71 (5,500 x 16/31), EPF 313; Y2 = Y1 so the future months are projected at 2,838.71.
        Supported jan = run(1, "0", "0", "0", "2838.71", "313");
        eq(jan.k2(), "313.00"); // lower of 313 and truncate(3,687 / 11) = 335.18
        eq(jan.p(), "21308.52");
        assertThat(jan.band().row()).isEqualTo(2);
        eq(jan.annualTax(), "-210.7444");
        eq(jan.pcb(), "0.00");
        // February: full 5,500.00 with EPF 605 after a January of 2,838.71 / 313 / PCB 0.00.
        Supported feb = run(2, "2838.71", "313", "0.00", "5500.00", "605");
        eq(feb.k2(), "308.20");
        eq(feb.p(), "50338.71");
        assertThat(feb.band().row()).isEqualTo(4);
        eq(feb.annualTax(), "1537.2581");
        eq(feb.monthlyTruncated(), "139.75");
        eq(feb.pcb(), "139.75");
    }

    @Test
    void pb06LeaverFinalMonthUsesTheSameFormulaWithNoRefund() {
        // 5,500.00 in January and February (PCB 152.50 each), final March payable 2,838.71 (EPF 313).
        Supported mar = run(3, "11000.00", "1210", "305.00", "2838.71", "313");
        eq(mar.k2(), "275.22");
        eq(mar.p(), "26387.12");
        assertThat(mar.band().row()).isEqualTo(2);
        eq(mar.annualTax(), "-58.3864");
        eq(mar.monthlyTruncated(), "-36.33"); // (-58.3864 - 305.00) / 10 = -36.33864 truncated
        assertThat(mar.belowThreshold()).isTrue();
        eq(mar.pcb(), "0.00"); // nothing deducted and nothing refunded
    }

    @Test
    void pb07UnpaidLeaveReduction() {
        Supported s = run(1, "0", "0", "0", "5145.16", "572");
        eq(s.k2(), "311.63");
        eq(s.p(), "48741.99");
        assertThat(s.band().row()).isEqualTo(3);
        eq(s.annualTax(), "1424.5194");
        eq(s.monthlyTruncated(), "118.70"); // 118.70995 truncated, not rounded
        eq(s.pcb(), "118.70");
    }

    @Test
    void pb08OvertimeIsNormalRemunerationButNotInTheEpfShare() {
        // Basic 4,000.00 plus 57.70 overtime: Y1 = 4,057.70; K1 is the EPF on the basic only (440).
        Supported s = run(1, "0", "0", "0", "4057.70", "440");
        eq(s.k1Used(), "440.00");
        eq(s.k2(), "323.63");
        eq(s.p(), "35692.47");
        assertThat(s.band().row()).isEqualTo(3);
        eq(s.annualTax(), "641.5482");
        eq(s.monthlyTruncated(), "53.46"); // 53.46235 truncated
        eq(s.pcb(), "53.50"); // rounded up to the next five sen
    }

    // ---- PB-09 (truncate, test against RM10, then round up) and the specification's five-sen examples

    @Test
    void pb09ThresholdIsTestedOnTheTruncatedUnroundedValue() {
        // December of PB-04 with X lowered; annual tax 1,830.00 and one month left.
        String[][] rows = {
            {"1820.04", "9.96", "0.00"},
            {"1820.01", "9.99", "0.00"},
            {"1820.00", "10.00", "10.00"},
            {"1819.99", "10.01", "10.05"},
            {"1819.96", "10.04", "10.05"},
            {"1819.94", "10.06", "10.10"},
        };
        for (String[] r : rows) {
            Supported s = run(12, "60500.00", "4000", r[0], "5500.00", "605");
            eq(s.annualTax(), "1830.00");
            eq(s.monthlyTruncated(), r[1]);
            eq(s.pcb(), r[2]);
            assertThat(s.belowThreshold()).as(r[0]).isEqualTo(r[2].equals("0.00"));
        }
        // 9.91-9.95 are below RM10 under either reading.
        eq(run(12, "60500.00", "4000", "1820.09", "5500.00", "605").pcb(), "0.00");
    }

    @Test
    void fiveSenRoundsUpAsInTheSpecificationExamples() {
        eq(run(12, "60500.00", "4000", "1542.98", "5500.00", "605").pcb(), "287.05"); // 287.02 -> 287.05
        eq(run(12, "60500.00", "4000", "1677.94", "5500.00", "605").pcb(), "152.10"); // 152.06 -> 152.10
        eq(run(12, "60500.00", "4000", "1677.96", "5500.00", "605").pcb(), "152.05"); // 152.04 -> 152.05
    }

    // ---- Table 1 boundaries (December, K = Y = 4,000 so P = Y1 - 9,000 exactly)

    @Test
    void table1RowsAndBoundaries() {
        Object[][] cases = {
            // P, expected row (0 = none), expected annual tax
            {"5000.00", 0, "0"},
            {"5000.01", 1, "-399.9999"},
            {"20000.00", 1, "-250.0000"},
            {"20000.01", 2, "-249.9997"},
            {"35000.00", 2, "200.0000"},
            {"35000.01", 3, "600.0006"},
            {"50000.00", 3, "1500.0000"},
            {"50000.01", 4, "1500.0011"},
            {"70000.00", 4, "3700.0000"},
            {"70000.01", 5, "3700.0019"},
            {"100000.00", 5, "9400.0000"},
            {"100000.01", 6, "9400.0025"},
            {"400000.00", 6, "84400.0000"},
            {"400000.01", 7, "84400.0026"},
            {"600000.00", 7, "136400.0000"},
            {"600000.01", 8, "136400.0028"},
            {"2000000.00", 8, "528400.0000"},
            {"2000000.01", 9, "528400.0030"},
        };
        for (Object[] c : cases) {
            BigDecimal y1 = m((String) c[0]).add(m("9000.00"));
            Supported s = run(12, "4000.00", "4000", "0", y1.toPlainString(), "0");
            eq(s.p(), (String) c[0]);
            if ((int) c[1] == 0) {
                assertThat(s.band()).isNull();
            } else {
                assertThat(s.band().row()).as(c[0].toString()).isEqualTo(c[1]);
            }
            eq(s.annualTax(), (String) c[2]);
        }
        // Below the first row: no tax, and a negative P is below RM10.
        Supported negative = run(12, "4000.00", "4000", "0", "100.00", "0");
        eq(negative.p(), "-8900.00");
        assertThat(negative.band()).isNull();
        eq(negative.pcb(), "0.00");
        // Large positive PCB on the top rate: (3,000,000 - 2,000,000) x 30% + 528,400 = 828,400 in the final month.
        eq(run(12, "4000.00", "4000", "0", "3009000.00", "0").pcb(), "828400.00");
    }

    @Test
    void accumulatedPcbIsDeductedAndNeverRefunded() {
        // X above the annual tax gives a negative month, which deducts nothing.
        Supported s = run(12, "60500.00", "4000", "2000.00", "5500.00", "605");
        eq(s.monthlyTruncated(), "-170.00");
        eq(s.pcb(), "0.00");
    }

    // ---- Facts D-49

    @Test
    void theResultCarriesTheReproducibilityFacts() {
        Supported s = run(1, "0", "0", "0", "5500.00", "605");
        assertThat(s.specificationId()).isEqualTo("LHDN_MTD_COMPUTERIZED_2026_NORMAL_REMUNERATION");
        assertThat(s.ruleId()).isEqualTo("PCB_MTD_2026_TABLE_1");
        assertThat(s.effectiveFrom()).isEqualTo(java.time.LocalDate.of(2026, 1, 1));
        assertThat(s.category()).isEqualTo(1);
        eq(s.individualDeduction(), "9000.00");
        eq(s.epfQualifyingLimit(), "4000.00");
        assertThat(s.band().m()).isEqualByComparingTo("50000.00");
        assertThat(s.band().rate()).isEqualByComparingTo("0.11");
        assertThat(s.band().bCategory1And3()).isEqualByComparingTo("1500.00");
        eq(s.monthlyNumerator(), "1830.0077");
        assertThat(s.monthlyDivisor()).isEqualTo(12);
        assertThat(s.facts().currentGross()).isEqualByComparingTo("5500.00");
        assertThat(s.wageMonth()).isEqualTo(YearMonth.of(2026, 1));
        assertThat(s.pcb().scale()).isEqualTo(2);
        assertThat(RULES.pcb(YearMonth.of(2026, 1)).bands()).hasSize(9);
        assertThat(RULES.pcb(YearMonth.of(2026, 12)).version().ruleId()).isEqualTo("PCB_MTD_2026_TABLE_1");
    }

    // ---- the versioned PCB rule

    @Test
    void aMissingPcbVersionIsUnsupportedWithNoFallback() {
        BigDecimal z = m("0");
        for (YearMonth month : List.of(YearMonth.of(2025, 12), YearMonth.of(2027, 1), YearMonth.of(2030, 6))) {
            Result r = PcbCalculator.calculate(RULES, new Facts(month, Profile.supported(), z, z, z, m("5500"), m("605")));
            assertThat(r).isInstanceOf(Unsupported.class);
            assertThat(((Unsupported) r).reasons()).anyMatch(x -> x.contains("PCB") && x.contains("no rule version"));
        }
        // The 2026 version has an explicit end, so a later year is a gap and the 2026 table is never reused.
        assertThat(RULES.pcb(YearMonth.of(2026, 12)).version().effectiveTo()).isEqualTo(java.time.LocalDate.of(2026, 12, 31));
        // A missing profile and a missing version are both reported.
        Unsupported both = (Unsupported) PcbCalculator.calculate(RULES, new Facts(YearMonth.of(2027, 1),
                new Profile(Residency.NOT_DECLARED, Marital.SINGLE, Dependants.NONE, true), z, z, z, m("5500"), m("605")));
        assertThat(both.reasons()).hasSize(2);
    }

    @Test
    void theParametersAndTableComeFromTheVersionedResource() {
        StatutoryRules.Pcb rule = RULES.pcb(YearMonth.of(2026, 1));
        assertThat(rule.parameters().individualDeduction()).isEqualByComparingTo("9000.00");
        assertThat(rule.parameters().epfQualifyingLimit()).isEqualByComparingTo("4000.00");
        assertThat(rule.parameters().threshold()).isEqualByComparingTo("10.00");
        assertThat(rule.parameters().roundingIncrement()).isEqualByComparingTo("0.05");
        assertThat(rule.parameters().category()).isEqualTo(1);
        String[][] table = {
            {"5000.00", "20000.00", "5000.00", "0.01", "-400.00", "-800.00"},
            {"20000.00", "35000.00", "20000.00", "0.03", "-250.00", "-650.00"},
            {"35000.00", "50000.00", "35000.00", "0.06", "600.00", "600.00"},
            {"50000.00", "70000.00", "50000.00", "0.11", "1500.00", "1500.00"},
            {"70000.00", "100000.00", "70000.00", "0.19", "3700.00", "3700.00"},
            {"100000.00", "400000.00", "100000.00", "0.25", "9400.00", "9400.00"},
            {"400000.00", "600000.00", "400000.00", "0.26", "84400.00", "84400.00"},
            {"600000.00", "2000000.00", "600000.00", "0.28", "136400.00", "136400.00"},
            {"2000000.00", null, "2000000.00", "0.30", "528400.00", "528400.00"},
        };
        for (int i = 0; i < 9; i++) {
            var b = rule.bands().get(i);
            assertThat(b.row()).isEqualTo(i + 1);
            assertThat(b.over()).isEqualByComparingTo(table[i][0]);
            if (table[i][1] == null) {
                assertThat(b.upto()).isNull();
            } else {
                assertThat(b.upto()).isEqualByComparingTo(table[i][1]);
            }
            assertThat(b.m()).isEqualByComparingTo(table[i][2]);
            assertThat(b.rate()).isEqualByComparingTo(table[i][3]);
            assertThat(b.bCategory1And3()).isEqualByComparingTo(table[i][4]);
            assertThat(b.bCategory2()).isEqualByComparingTo(table[i][5]);
        }
    }

    // ---- Unsupported and invalid input

    @Test
    void unsupportedProfilesAndYearsAreNeverGuessed() {
        BigDecimal z = m("0");
        Result y2027 = PcbCalculator.calculate(RULES, new Facts(YearMonth.of(2027, 1), Profile.supported(), z, z, z, m("5500"), m("605")));
        assertThat(((Unsupported) y2027).reasons()).anyMatch(r -> r.contains("No PCB rule version covers wage month 2027-01"));
        assertThat(PcbCalculator.calculate(RULES, new Facts(YearMonth.of(2025, 12), Profile.supported(), z, z, z, m("5500"), m("605"))))
                .isInstanceOf(Unsupported.class);
        for (Profile p : List.of(
                new Profile(Residency.NOT_RESIDENT, Marital.SINGLE, Dependants.NONE, true),
                new Profile(Residency.RESIDENT, Marital.NOT_SINGLE, Dependants.NONE, true),
                new Profile(Residency.RESIDENT, Marital.SINGLE, Dependants.ONE_OR_MORE, true),
                new Profile(Residency.NOT_DECLARED, Marital.SINGLE, Dependants.NONE, true),
                new Profile(Residency.RESIDENT, Marital.NOT_DECLARED, Dependants.NONE, true),
                new Profile(Residency.RESIDENT, Marital.SINGLE, Dependants.NOT_DECLARED, true),
                new Profile(Residency.RESIDENT, Marital.SINGLE, Dependants.NONE, false))) {
            Result r = PcbCalculator.calculate(RULES, new Facts(YearMonth.of(2026, 1), p, z, z, z, m("5500"), m("605")));
            assertThat(r).as(p.toString()).isInstanceOf(Unsupported.class);
            assertThat(((Unsupported) r).reasons()).isNotEmpty();
        }
        // Zero normal remuneration is unsupported, not RM0.00.
        assertThat(PcbCalculator.calculate(RULES, new Facts(YearMonth.of(2026, 1), Profile.supported(), z, z, z, z, z)))
                .isInstanceOf(Unsupported.class);
        // Reasons accumulate and are immutable.
        Unsupported many = (Unsupported) PcbCalculator.calculate(RULES, new Facts(YearMonth.of(2027, 1),
                new Profile(Residency.NOT_RESIDENT, Marital.NOT_DECLARED, Dependants.ONE_OR_MORE, false), z, z, z, z, z));
        assertThat(many.reasons()).hasSizeGreaterThanOrEqualTo(5);
        assertThatThrownBy(() -> many.reasons().add("x")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void contradictoryOrInexactInputsAreRefused() {
        YearMonth jan = YearMonth.of(2026, 1);
        Profile p = Profile.supported();
        BigDecimal z = m("0");
        assertThatThrownBy(() -> new Facts(jan, p, m("-1"), z, z, m("1"), z)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Facts(jan, p, z, z, z, m("100.005"), z)).isInstanceOf(IllegalArgumentException.class);
        // K above the RM4,000 limit (a parameter of the rule resource) is contradictory input, refused when the rule is applied.
        Facts overLimit = new Facts(jan, p, m("10000"), m("4000.01"), z, m("1"), z);
        assertThatThrownBy(() -> PcbCalculator.calculate(RULES, overLimit)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Facts(jan, p, m("100"), m("101"), z, m("1"), z)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Facts(jan, p, z, z, z, m("100"), m("101"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Facts(null, p, z, z, z, m("1"), z)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Facts(jan, null, z, z, z, m("1"), z)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Facts(jan, p, null, z, z, m("1"), z)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> PcbCalculator.calculate(RULES, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> PcbCalculator.calculate(null, new Facts(jan, p, z, z, z, m("1"), z))).isInstanceOf(NullPointerException.class);
        // Trailing zeroes and scientific notation that are exact sen are accepted.
        assertThat(new Facts(jan, p, m("0.0"), m("0E+2"), m("0"), m("5.5E+3"), m("605.000")).currentGross()).isEqualByComparingTo("5500.00");
    }

    // ---- randomized, against an independent integer implementation of the published formula

    /** Everything in sen; the annual tax in units of 0.0001 (a sen times a percentage). Written separately from the production code. */
    static String oracle(int month, long ySen, long kSen, long xSen, long y1Sen, long k1Sen) {
        long limit = 400_000;
        int n = 12 - month;
        long k1 = Math.min(k1Sen, limit - kSen);
        long k2 = n == 0 ? 0 : Math.min(k1, Math.floorDiv(limit - kSen - k1, n));
        long p = (ySen - kSen) + (y1Sen - k1) + (y1Sen - k2) * n - 900_000;
        long[][] t = { // over, M, rate percent, B (all in sen); the last row has no upper limit
            {500_000, 500_000, 1, -40_000}, {2_000_000, 2_000_000, 3, -25_000}, {3_500_000, 3_500_000, 6, 60_000},
            {5_000_000, 5_000_000, 11, 150_000}, {7_000_000, 7_000_000, 19, 370_000}, {10_000_000, 10_000_000, 25, 940_000},
            {40_000_000, 40_000_000, 26, 8_440_000}, {60_000_000, 60_000_000, 28, 13_640_000},
            {200_000_000, 200_000_000, 30, 52_840_000}};
        long annual4 = 0; // 1e-4 RM
        for (int i = t.length - 1; i >= 0; i--) {
            if (p > t[i][0]) { // t[i][0] is the row's lower limit (and M)
                annual4 = (p - t[i][1]) * t[i][2] + t[i][3] * 100;
                break;
            }
        }
        long num4 = annual4 - xSen * 100;
        long cents = Math.floorDiv(Math.floorDiv(num4, n + 1), 100); // truncation of a possibly negative value only matters below RM10
        if (num4 < 0 || cents < 1000) {
            return "0.00";
        }
        long up = ((cents + 4) / 5) * 5;
        return BigDecimal.valueOf(up, 2).toPlainString();
    }

    @Test
    void randomizedAgainstAnIndependentIntegerOracle() {
        long seed = 55_58L;
        Random rnd = new Random(seed);
        for (int i = 0; i < 20_000; i++) {
            int month = 1 + rnd.nextInt(12);
            long y1 = 10_000 + rnd.nextInt(2_500_000); // RM100 to RM25,100
            long k1 = Math.min(y1, (long) (y1 * (rnd.nextInt(20)) / 100.0) / 100 * 100);
            long y = rnd.nextInt(4) == 0 ? 0 : (long) (month - 1) * (10_000 + rnd.nextInt(3_000_000));
            long k = Math.min(Math.min(y, 400_000), rnd.nextInt(450_000));
            long x = rnd.nextInt(6) == 0 ? 0 : rnd.nextInt(2_000_000);
            Supported s = run(month, BigDecimal.valueOf(y, 2).toPlainString(), BigDecimal.valueOf(k, 2).toPlainString(),
                    BigDecimal.valueOf(x, 2).toPlainString(), BigDecimal.valueOf(y1, 2).toPlainString(), BigDecimal.valueOf(k1, 2).toPlainString());
            String ctx = "seed " + seed + " i " + i + " m" + month + " y" + y + " k" + k + " x" + x + " y1" + y1 + " k1" + k1;
            assertThat(s.pcb().toPlainString()).as(ctx).isEqualTo(oracle(month, y, k, x, y1, k1));
        }
    }

    @Test
    void theBigIntegerPathIsNotNeededButHugeButValidAmountsStayExact() {
        // A very large normal remuneration stays exact (no overflow, no floating point).
        BigInteger big = BigInteger.TEN.pow(15);
        Supported s = run(12, "4000.00", "4000", "0", new BigDecimal(big, 2).add(m("9000.00")).toPlainString(), "0");
        eq(s.p(), new BigDecimal(big, 2).toPlainString());
        assertThat(s.band().row()).isEqualTo(9);
    }
}
