package com.portfolio.hrpayroll.payroll.source;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.hrpayroll.overtime.OvertimePayCalculator.ApprovedLine;
import com.portfolio.hrpayroll.payroll.calc.ContributionHistory;
import com.portfolio.hrpayroll.payroll.calc.PcbCalculator;
import com.portfolio.hrpayroll.payroll.calc.StatutoryCalculator.EisApplicable;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthCalculator.Component;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthCalculator.Result;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthCalculator.Supported;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthCalculator.Unsupported;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.LeaveFact;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.LeaveKind;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.SalaryFact;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.YearToDate;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryRules;
import com.portfolio.hrpayroll.payroll.statutory.TestRules;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * One employee-month through every calculator. WE-01..WE-05 are asserted as typed literals from the reviewed worked
 * examples, including the production totals and net pay; no expected value comes from the code under test.
 */
class EmployeeMonthCalculatorTest {
    static final StatutoryRules RULES = TestRules.rules();
    static final LocalDate DOB = LocalDate.of(1990, 1, 1);
    static final LocalDate JOINED = LocalDate.of(2020, 1, 1);

    static BigDecimal m(String s) {
        return new BigDecimal(s);
    }

    static LocalDate d(int y, int mo, int day) {
        return LocalDate.of(y, mo, day);
    }

    /** A builder with the supported defaults; every test changes only what it is about. */
    static final class B {
        YearMonth month = YearMonth.of(2026, 1);
        LocalDate dob = DOB, join = JOINED, last = null;
        List<SalaryFact> salaries = new ArrayList<>(List.of(new SalaryFact(JOINED, m("2600.00"))));
        Set<LocalDate> holidays = Set.of(), unclassified = Set.of(), subs = Set.of();
        List<LeaveFact> leave = List.of();
        List<ApprovedLine> overtime = List.of();
        ContributionHistory a4 = ContributionHistory.unknown(), a800 = ContributionHistory.unknown();
        PcbCalculator.Profile profile = PcbCalculator.Profile.supported();
        YearToDate ytd = YearToDate.NONE;

        B month(int y, int mo) { month = YearMonth.of(y, mo); return this; }
        B salary(String s) { salaries = new ArrayList<>(List.of(new SalaryFact(JOINED, m(s)))); return this; }
        B ytd(String y, String k, String x) { ytd = new YearToDate(m(y), m(k), m(x)); return this; }

        EmployeeMonthInputs build() {
            return new EmployeeMonthInputs(month, dob, join, last, salaries, new java.util.TreeSet<>(holidays),
                    new java.util.TreeSet<>(unclassified), new java.util.TreeSet<>(subs), leave, overtime, a4, a800, profile, ytd);
        }

        Result run() {
            return EmployeeMonthCalculator.calculate(RULES, build());
        }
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
        assertThat(actual).isEqualByComparingTo(expected);
    }

    /** Asserts the production totals against the example's published figures (typed literals). */
    static void totals(Supported s, String gross, String deductions, String net, String employerTotal) {
        EmployeeMonthCalculator.Totals t = s.totals();
        eq(t.gross(), gross);
        eq(t.totalDeductions(), deductions);
        eq(t.netPay(), net);
        eq(t.employerTotal(), employerTotal);
        assertThat(t.eisExempt()).isFalse();
    }

    // ---- WE-01 .. WE-05

    @Test
    void we01JanuaryLowPay() {
        Supported s = ok(new B().run());
        eq(s.basicPay().basicPayable(), "2600.00");
        eq(s.overtimePay(), "0.00");
        eq(s.statutory().epf().employee(), "286.00");
        eq(s.statutory().socso().employee(), "12.75");
        eq(((EisApplicable) s.statutory().eis()).employee(), "5.10");
        eq(s.statutory().skbbk().employee(), "0.00");
        eq(s.pcb().pcb(), "0.00");
        // Employer side: 338.00 / 44.65 / 5.10, total 387.75; no employer SKBBK.
        eq(s.statutory().epf().employer(), "338.00");
        eq(s.statutory().socso().employer(), "44.65");
        eq(((EisApplicable) s.statutory().eis()).employer(), "5.10");
        totals(s, "2600.00", "303.85", "2296.15", "387.75");
        eq(s.totals().employeeEpf(), "286.00");
        eq(s.totals().employeeSocso(), "12.75");
        eq(s.totals().employeeEis(), "5.10");
        eq(s.totals().employeeSkbbk(), "0.00");
        eq(s.totals().employeePcb(), "0.00");
        eq(s.totals().employerEpf(), "338.00");
        eq(s.totals().employerSocso(), "44.65");
        eq(s.totals().employerEis(), "5.10");
        assertThat(s.dayCounts().scheduledNormalWorkingDays()).isEqualTo(22);
        eq(s.pcb().p(), "18768.00");
    }

    @Test
    void we02ApprovedOvertimeIsOutsideEpfButInsideSocsoEisAndPcb() {
        B b = new B();
        // Two approved normal-day overtime hours on Monday 12 January 2026 against RM2,600: 2,600 / 26 / 8 x 1.5 x 2 = 37.50.
        b.overtime = List.of(new ApprovedLine(d(2026, 1, 12), 120, m("2600.00")));
        Supported s = ok(b.run());
        eq(s.overtimePay(), "37.50");
        eq(s.statutory().wageBases().epfWage(), "2600.00");
        eq(s.statutory().wageBases().socsoEisWage(), "2637.50");
        eq(s.statutory().epf().employee(), "286.00");
        eq(s.statutory().socso().employee(), "13.25");
        eq(((EisApplicable) s.statutory().eis()).employee(), "5.30");
        eq(s.pcb().pcb(), "0.00");
        eq(s.pcb().p(), "19218.00"); // overtime is normal remuneration: 18,768 + 37.50 x 12
        eq(s.statutory().epf().employer(), "338.00");
        eq(s.statutory().socso().employer(), "46.35");
        eq(((EisApplicable) s.statutory().eis()).employer(), "5.30");
        totals(s, "2637.50", "304.55", "2332.95", "389.65");
        eq(s.totals().basicPayable(), "2600.00");
        eq(s.totals().overtimePay(), "37.50");
    }

    @Test
    void we03JuneAddsSkbbkWithoutASalaryChange() {
        // January-May each gross 2,600.00, EPF 286, PCB zero: Y 13,000.00, K 1,430.00, X 0.
        Supported s = ok(new B().month(2026, 6).ytd("13000.00", "1430.00", "0.00").run());
        eq(s.statutory().skbbk().employee(), "19.15");
        assertThat(s.statutory().skbbk().applicable()).isTrue();
        eq(s.statutory().epf().employee(), "286.00");
        eq(s.statutory().socso().employee(), "12.75");
        eq(((EisApplicable) s.statutory().eis()).employee(), "5.10");
        eq(s.pcb().pcb(), "0.00");
        eq(s.statutory().epf().employer(), "338.00");
        eq(s.statutory().socso().employer(), "44.65");
        eq(((EisApplicable) s.statutory().eis()).employer(), "5.10");
        totals(s, "2600.00", "323.00", "2277.00", "387.75");
        eq(s.totals().employeeSkbbk(), "19.15");
        // The five months before it have no SKBBK.
        for (int month = 1; month <= 5; month++) {
            assertThat(ok(new B().month(2026, month).ytd("0.00", "0.00", "0.00").run()).statutory().skbbk().applicable()).isFalse();
        }
    }

    @Test
    void we04PositivePcb() {
        Supported s = ok(new B().salary("5500.00").run());
        eq(s.statutory().epf().employee(), "605.00");
        eq(s.statutory().epf().employer(), "660.00");
        eq(s.statutory().socso().employee(), "27.25");
        eq(s.statutory().socso().employer(), "95.35");
        eq(((EisApplicable) s.statutory().eis()).employee(), "10.90");
        eq(((EisApplicable) s.statutory().eis()).employer(), "10.90");
        eq(s.statutory().skbbk().employee(), "0.00");
        eq(s.pcb().k2(), "308.63");
        eq(s.pcb().p(), "53000.07");
        eq(s.pcb().pcb(), "152.50");
        totals(s, "5500.00", "795.65", "4704.35", "766.25");
        eq(s.totals().employeePcb(), "152.50");
        eq(s.totals().employerEpf(), "660.00");
        eq(s.totals().employerSocso(), "95.35");
        eq(s.totals().employerEis(), "10.90");
    }

    @Test
    void we05DecemberLowPayHasNoPositivePcbAndNoDivisionByZero() {
        // January-November each gross 2,600.00 with EPF 286 and PCB zero: Y 28,600.00, K 3,146.00, X 0.
        Supported s = ok(new B().month(2026, 12).ytd("28600.00", "3146.00", "0.00").run());
        assertThat(s.pcb().remainingMonths()).isZero();
        eq(s.pcb().p(), "18768.00");
        eq(s.pcb().pcb(), "0.00");
        eq(s.statutory().epf().employee(), "286.00");
        eq(s.statutory().socso().employee(), "12.75");
        eq(((EisApplicable) s.statutory().eis()).employee(), "5.10");
        eq(s.statutory().skbbk().employee(), "19.15");
        totals(s, "2600.00", "323.00", "2277.00", "387.75");
    }

    @Test
    void anExplicitEisExemptionContributesNoEisAndUnsupportedMonthsHaveNoTotals() {
        // 57 on joining with no prior Act 800 contribution (EIS exempt) and no prior Act 4 contribution (second category),
        // June 2026, RM2,600: EPF 286.00 / 338.00, no invalidity share, SKBBK 19.15 (Part IV row 30), employer 31.90.
        B b = new B().month(2026, 6).ytd("0.00", "0.00", "0.00");
        b.dob = d(1969, 4, 1);
        b.join = d(2026, 4, 1);
        b.a4 = ContributionHistory.noPrior();
        b.a800 = ContributionHistory.noPrior();
        Supported s = ok(b.run());
        EmployeeMonthCalculator.Totals t = s.totals();
        assertThat(t.eisExempt()).isTrue();
        eq(t.employeeEis(), "0.00");
        eq(t.employerEis(), "0.00");
        eq(t.employeeSocso(), "0.00");
        eq(t.employeeSkbbk(), "19.15");
        eq(t.totalDeductions(), "305.15");
        eq(t.netPay(), "2294.85");
        eq(t.employerSocso(), "31.90");
        eq(t.employerTotal(), "369.90");
        // An unsupported month is an Unsupported result with no totals, never a month of zeros.
        B bad = new B();
        bad.unclassified = Set.of(d(2026, 1, 20));
        assertThat(no(bad.run()).reasons()).isNotEmpty();
    }

    // ---- the pipeline wiring: leave expansion, proration, holidays, substitutes

    @Test
    void unpaidLeaveSpanningAHolidayAndAWeekendReducesPayOnlyOnWorkingDays() {
        // HX-5: unpaid Tue 25 Aug - Wed 2 Sep 2026 around National Day (Mon 31 Aug); monthly 3,100.00.
        B aug = new B().month(2026, 8).salary("3100.00");
        aug.holidays = Set.of(d(2026, 8, 31));
        aug.leave = List.of(new LeaveFact(LeaveKind.UNPAID, d(2026, 8, 25), d(2026, 9, 2)));
        Supported a = ok(aug.run());
        assertThat(a.dayCounts().approvedUnpaidWorkingDays()).isEqualTo(4);
        assertThat(a.dayCounts().scheduledNormalWorkingDays()).isEqualTo(20);
        assertThat(a.dayCounts().paidNormalWorkingDays()).isEqualTo(16);
        eq(a.basicPay().basicPayable(), "2700.00");
        B sep = new B().month(2026, 9).salary("3100.00");
        sep.holidays = Set.of(d(2026, 9, 16));
        sep.leave = aug.leave;
        Supported s = ok(sep.run());
        assertThat(s.dayCounts().approvedUnpaidWorkingDays()).isEqualTo(2);
        eq(s.basicPay().basicPayable(), "2893.33");
    }

    @Test
    void joinerIsProratedAndCarriedThroughTheStatutoryLine() {
        // WE-P01 / SC-15: monthly 3,100.00, joins Sunday 16 August 2026: basic payable 1,600.00.
        B b = new B().month(2026, 8).salary("3100.00");
        b.join = d(2026, 8, 16);
        b.dob = d(1995, 1, 1);
        b.holidays = Set.of(d(2026, 8, 31));
        Supported s = ok(b.run());
        eq(s.basicPay().basicPayable(), "1600.00");
        assertThat(s.dayCounts().scheduledNormalWorkingDays()).isEqualTo(10);
        eq(s.statutory().epf().employer(), "208.00");
        eq(s.statutory().epf().employee(), "176.00");
        eq(s.statutory().socso().employer(), "27.15");
        eq(s.statutory().socso().employee(), "7.75");
        eq(s.statutory().skbbk().employee(), "11.65");
        eq(((EisApplicable) s.statutory().eis()).employee(), "3.10");
    }

    @Test
    void annualLeaveStaysPaidAndHolidaysAndSubstituteDaysAreNotCharged() {
        // PS-14 employee A, September 2026: annual leave Mon 31 Aug - Fri 4 Sep; holiday 16 Sep; own substitute day 7 Sep.
        B b = new B().month(2026, 9).salary("3100.00");
        b.holidays = Set.of(d(2026, 8, 31), d(2026, 9, 16));
        b.subs = Set.of(d(2026, 9, 7));
        b.leave = List.of(new LeaveFact(LeaveKind.ANNUAL, d(2026, 8, 31), d(2026, 9, 4)));
        Supported s = ok(b.run());
        assertThat(s.dayCounts().scheduledNormalWorkingDays()).isEqualTo(20);
        assertThat(s.dayCounts().paidNormalWorkingDays()).isEqualTo(20);
        assertThat(s.dayCounts().approvedAnnualLeaveDays()).isEqualTo(4);
        eq(s.basicPay().basicPayable(), "3100.00");
        // August: the 31 August holiday is not charged to annual leave.
        B aug = new B().month(2026, 8).salary("3100.00");
        aug.holidays = Set.of(d(2026, 8, 31));
        aug.leave = b.leave;
        assertThat(ok(aug.run()).dayCounts().approvedAnnualLeaveDays()).isZero();
        // A substitute day inside approved leave is not a leave day.
        B overlap = new B().month(2026, 9).salary("3100.00");
        overlap.subs = Set.of(d(2026, 9, 2));
        overlap.leave = List.of(new LeaveFact(LeaveKind.UNPAID, d(2026, 9, 1), d(2026, 9, 3)));
        assertThat(ok(overlap.run()).dayCounts().unpaidWorkingDates()).containsExactly(d(2026, 9, 1), d(2026, 9, 3));
    }

    // ---- unsupported results are preserved, never zero

    @Test
    void anUnclassifiedHolidayMakesTheMonthUnsupportedNotAnOrdinaryWorkingDay() {
        B b = new B();
        b.unclassified = Set.of(d(2026, 1, 20));
        Unsupported u = no(b.run());
        assertThat(u.reasons()).anyMatch(r -> r.component() == Component.SOURCE && r.message().contains("unclassified"));
    }

    @Test
    void missingOrMidMonthChangingSalaryIsUnsupported() {
        B none = new B();
        none.salaries = new ArrayList<>(List.of(new SalaryFact(d(2026, 2, 1), m("2600.00"))));
        Unsupported u = no(none.run());
        assertThat(u.reasons()).anyMatch(r -> r.component() == Component.SOURCE && r.message().contains("No monthly basic salary"));
        assertThat(u.reasons()).anyMatch(r -> r.component() == Component.STATUTORY && r.message().startsWith("Not computed"));
        assertThat(u.reasons()).anyMatch(r -> r.component() == Component.PCB && r.message().startsWith("Not computed"));
        B change = new B();
        change.salaries = new ArrayList<>(List.of(new SalaryFact(JOINED, m("2600.00")), new SalaryFact(d(2026, 1, 15), m("3000.00"))));
        assertThat(no(change.run()).reasons()).anyMatch(r -> r.message().contains("changes on 2026-01-15"));
        // A change after the leaver's final day does not affect the month.
        change.last = d(2026, 1, 10);
        ok(change.run());
    }

    @Test
    void zeroEligibleDaysAreUnsupportedAndBlockTheLaterComponents() {
        B b = new B().month(2026, 8);
        b.join = d(2026, 9, 1); // joins after the wage month
        Unsupported u = no(b.run());
        assertThat(u.reasons()).extracting(EmployeeMonthCalculator.Reason::component)
                .contains(Component.BASIC_PAY, Component.STATUTORY, Component.PCB);
        // Nothing is presented as a zero payable or a zero contribution.
        assertThat(u.reasons()).anyMatch(r -> r.component() == Component.BASIC_PAY && r.message().contains("No eligible calendar days"));
    }

    @Test
    void ageSixtyAndUnknownHistoryAreUnsupportedStatutoryReasonsAndPcbIsNotGuessed() {
        B sixty = new B().month(2026, 8);
        sixty.dob = d(1966, 8, 15); // the month of the 60th birthday
        Unsupported u = no(sixty.run());
        assertThat(u.reasons()).anyMatch(r -> r.component() == Component.STATUTORY && r.message().contains("D-26"));
        assertThat(u.reasons()).anyMatch(r -> r.component() == Component.PCB && r.message().startsWith("Not computed"));
        B fiftyFive = new B().month(2026, 6);
        fiftyFive.dob = d(1971, 4, 1);
        fiftyFive.join = d(2026, 4, 1); // 55 on joining and no declared Act 4 history
        assertThat(no(fiftyFive.run()).reasons()).anyMatch(r -> r.component() == Component.STATUTORY && r.message().contains("Act 4"));
        fiftyFive.a4 = ContributionHistory.noPrior();
        fiftyFive.ytd("0", "0", "0");
        ok(fiftyFive.run());
    }

    @Test
    void anUndeclaredTaxProfileLeavesPcbUnsupportedWhileTheStatutoryLineIsStillComputed() {
        B b = new B();
        b.profile = new PcbCalculator.Profile(PcbCalculator.Residency.NOT_DECLARED, PcbCalculator.Marital.SINGLE,
                PcbCalculator.Dependants.NONE, true);
        Unsupported u = no(b.run());
        assertThat(u.reasons()).extracting(EmployeeMonthCalculator.Reason::component).containsOnly(Component.PCB);
        // A month with no PCB rule version (2027) is likewise reported, with no 2026 fallback.
        B y2027 = new B().month(2027, 1);
        assertThat(no(y2027.run()).reasons()).anyMatch(r -> r.component() == Component.PCB && r.message().contains("No PCB rule version"));
    }

    @Test
    void contradictoryLeaveFactsAreReportedNotNormalized() {
        B b = new B().month(2026, 8);
        b.leave = List.of(new LeaveFact(LeaveKind.ANNUAL, d(2026, 8, 17), d(2026, 8, 18)),
                new LeaveFact(LeaveKind.UNPAID, d(2026, 8, 18), d(2026, 8, 19)));
        Unsupported u = no(b.run());
        assertThat(u.reasons()).anyMatch(r -> r.component() == Component.DAY_COUNT && r.message().contains("both annual leave and unpaid leave"));
        // Leave before the join date inside the month is outside employment: contradictory, not silently ignored.
        B before = new B().month(2026, 8);
        before.join = d(2026, 8, 20);
        before.leave = List.of(new LeaveFact(LeaveKind.UNPAID, d(2026, 8, 17), d(2026, 8, 18)));
        assertThat(no(before.run()).reasons()).anyMatch(r -> r.component() == Component.DAY_COUNT);
        // Overtime dated outside the wage month is refused by the overtime calculator and reported.
        B ot = new B();
        ot.overtime = List.of(new ApprovedLine(d(2026, 2, 2), 60, m("2600.00")));
        assertThat(no(ot.run()).reasons()).anyMatch(r -> r.component() == Component.OVERTIME);
        // YTD inconsistent with the PCB rule (K above the qualifying limit) is reported.
        B ytd = new B().month(2026, 6).ytd("30000.00", "4500.00", "0.00");
        assertThat(no(ytd.run()).reasons()).anyMatch(r -> r.component() == Component.PCB && r.message().contains("Contradictory"));
    }

    @Test
    void inputsAreImmutableDefensiveCopies() {
        List<SalaryFact> salaries = new ArrayList<>(List.of(new SalaryFact(JOINED, m("2600.00"))));
        java.util.TreeSet<LocalDate> holidays = new java.util.TreeSet<>(Set.of(d(2026, 1, 1)));
        EmployeeMonthInputs in = new EmployeeMonthInputs(YearMonth.of(2026, 1), DOB, JOINED, null, salaries, holidays,
                new java.util.TreeSet<>(), new java.util.TreeSet<>(), List.of(), List.of(), ContributionHistory.unknown(),
                ContributionHistory.unknown(), PcbCalculator.Profile.supported(), YearToDate.NONE);
        salaries.clear();
        holidays.clear();
        assertThat(in.salaries()).hasSize(1);
        assertThat(in.companyHolidays()).containsExactly(d(2026, 1, 1));
        assertThatThrownBy(() -> in.companyHolidays().add(d(2026, 1, 2))).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> in.salaries().clear()).isInstanceOf(UnsupportedOperationException.class);
        // Calculating twice gives equal results (pure and deterministic).
        assertThat(EmployeeMonthCalculator.calculate(RULES, in)).isEqualTo(EmployeeMonthCalculator.calculate(RULES, in));
        assertThatThrownBy(() -> EmployeeMonthCalculator.calculate(null, in)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new LeaveFact(LeaveKind.UNPAID, d(2026, 1, 5), d(2026, 1, 4))).isInstanceOf(IllegalArgumentException.class);
    }
}
