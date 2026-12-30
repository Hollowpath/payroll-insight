package com.portfolio.hrpayroll.payroll.calculator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException;
import com.portfolio.hrpayroll.overtime.OvertimePayCalculator.ApprovedLine;
import com.portfolio.hrpayroll.payroll.calc.ContributionHistory;
import com.portfolio.hrpayroll.payroll.calc.PcbCalculator;
import com.portfolio.hrpayroll.payroll.calculator.CalculatorViews.Comparison;
import com.portfolio.hrpayroll.payroll.calculator.CalculatorViews.Difference;
import com.portfolio.hrpayroll.payroll.calculator.CalculatorViews.Result;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthCalculator;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.LeaveFact;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.LeaveKind;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.SalaryFact;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.YearToDate;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryRuleCatalog;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryRules;
import com.portfolio.hrpayroll.payroll.statutory.TestRules;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/** The simulation without a database: parity with the engine, boundaries, validation and comparison. */
class CalculatorCompareTest {
    static final StatutoryRules RULES = TestRules.rules();
    static final CalculatorService SERVICE = service();

    static CalculatorService service() {
        StatutoryRuleCatalog catalog = mock(StatutoryRuleCatalog.class);
        when(catalog.rules()).thenReturn(RULES);
        return new CalculatorService(null, null, null, catalog);
    }

    /** A supported January 2026 scenario; each test changes only what it is about. */
    static final class S {
        String month = "2026-01", dob = "1992-04-20", join = "2025-03-03", last = null, classification = "STANDARD_NON_MANUAL";
        List<CalculatorScenario.Salary> salaries = List.of(new CalculatorScenario.Salary("2025-03-03", "4000.00"));
        CalculatorScenario.Classification laterClassification;
        List<String> holidays = List.of(), unclassified = List.of(), subs = List.of();
        List<CalculatorScenario.Leave> leave = List.of();
        List<CalculatorScenario.Overtime> overtime = List.of();
        CalculatorScenario.History act4 = new CalculatorScenario.History("NO_PRIOR", null);
        CalculatorScenario.History act800 = new CalculatorScenario.History("NO_PRIOR", null);
        CalculatorScenario.Tax tax = new CalculatorScenario.Tax("RESIDENT", "SINGLE", "NONE", true);
        CalculatorScenario.YearToDateInput ytd = new CalculatorScenario.YearToDateInput("0.00", "0.00", "0.00");

        S month(String m) { month = m; return this; }
        S salary(String amount) { salaries = List.of(new CalculatorScenario.Salary("2025-03-03", amount)); return this; }
        S salaries(String... dateAndAmount) {
            List<CalculatorScenario.Salary> out = new ArrayList<>();
            for (int i = 0; i < dateAndAmount.length; i += 2) {
                out.add(new CalculatorScenario.Salary(dateAndAmount[i], dateAndAmount[i + 1]));
            }
            salaries = out;
            return this;
        }
        S leave(String kind, String from, String to) { leave = List.of(new CalculatorScenario.Leave(kind, from, to)); return this; }
        S overtime(String date, String minutes) {
            overtime = List.of(new CalculatorScenario.Overtime(date, new BigDecimal(minutes)));
            return this;
        }

        CalculatorScenario build() {
            List<CalculatorScenario.Classification> declared = new ArrayList<>();
            if (classification != null) declared.add(new CalculatorScenario.Classification(join, classification));
            if (laterClassification != null) declared.add(laterClassification);
            return new CalculatorScenario(month, dob, join, last, salaries, declared, holidays, unclassified, subs,
                    leave, overtime, act4, act800, tax, ytd);
        }
    }

    @Test
    void overtimeEligibilityFollowsTheClassificationOnEachWorkDate() {
        S changed = new S().overtime("2026-01-14", "90");
        changed.laterClassification = new CalculatorScenario.Classification("2026-01-19", "MANUAL_LABOUR");
        // Before the change the month is the same as one with no change at all.
        assertThat(run(changed).netPay()).isEqualTo(run(new S().overtime("2026-01-14", "90")).netPay()).isNotNull();
        changed.overtime("2026-01-19", "90");
        assertThat(run(changed).status()).isEqualTo("UNSUPPORTED");
        assertThat(run(changed).reasons().toString()).contains("2026-01-19");
    }

    static Result run(S s) {
        return SERVICE.compare(s.build(), s.build()).scenario();
    }

    static Result ok(S s) {
        Result r = run(s);
        assertThat(r.status()).as(r.reasons().toString()).isEqualTo("SUPPORTED");
        return r;
    }

    static Result no(S s, String component, String text) {
        Result r = run(s);
        assertThat(r.status()).isEqualTo("UNSUPPORTED");
        assertThat(r.gross()).isNull();
        assertThat(r.netPay()).isNull();
        assertThat(r.totalDeductions()).isNull();
        assertThat(r.employerContributions()).isNull();
        assertThat(r.totalEmployerCost()).isNull();
        assertThat(r.earnings()).isEmpty();
        assertThat(r.deductions()).isEmpty();
        assertThat(r.employer()).isEmpty();
        assertThat(r.reasons()).anySatisfy(x -> {
            assertThat(x.component()).isEqualTo(component);
            assertThat(x.message()).containsIgnoringCase(text);
        });
        assertThat(r.reasons()).allSatisfy(x -> assertThat(x.message()).doesNotContain("D-").doesNotContain("Not computed"));
        return r;
    }

    static Map<String, String> invalid(CalculatorScenario a, CalculatorScenario b) {
        ValidationFailedException e = catchThrowableOfType(ValidationFailedException.class, () -> SERVICE.compare(a, b));
        assertThat(e).isNotNull();
        return e.fieldErrors();
    }

    static Map<String, String> invalid(S s) {
        return invalid(new S().month(s.month == null ? "2026-01" : s.month).build(), s.build());
    }

    static String amount(Result r, String key) {
        return r.deductions().stream().filter(l -> l.key().equals(key)).findFirst().orElseThrow().amount();
    }

    static Difference diff(Comparison c, String key) {
        return c.differences().stream().filter(d -> d.key().equals(key)).findFirst().orElseThrow();
    }

    // ---- known figures and parity

    @Test
    void reproducesTheReviewedJanuaryFigures() {
        Result r = ok(new S());
        assertThat(r.gross()).isEqualTo("4000.00");
        assertThat(amount(r, "epf")).isEqualTo("440.00");
        assertThat(amount(r, "socso")).isEqualTo("19.75");
        assertThat(amount(r, "eis")).isEqualTo("7.90");
        assertThat(amount(r, "pcb")).isEqualTo("50.00");
        assertThat(amount(r, "skbbk")).isEqualTo("0.00");
        assertThat(r.totalDeductions()).isEqualTo("517.65");
        assertThat(r.netPay()).isEqualTo("3482.35");
        assertThat(r.employerContributions()).isEqualTo("597.05");
        assertThat(r.totalEmployerCost()).isEqualTo("4597.05");
        assertThat(r.basis().calendarDaysInMonth()).isEqualTo(31);
        assertThat(r.basis().assumptions()).first().asString().contains("estimate").contains("not official payroll");
    }

    @Test
    void everyMonthAndSeveralSalariesMatchADirectEngineCall() {
        for (int m = 1; m <= 12; m++) {
            for (String salary : List.of("1700.00", "2600.55", "4000.00", "8000.00", "20000.00")) {
                YearMonth month = YearMonth.of(2026, m);
                LocalDate joined = LocalDate.of(2025, 3, 3);
                var direct = (EmployeeMonthCalculator.Supported) EmployeeMonthCalculator.calculate(RULES,
                        new EmployeeMonthInputs(month, LocalDate.of(1992, 4, 20), joined, null,
                                List.of(new SalaryFact(joined, new BigDecimal(salary))), new TreeSet<>(), new TreeSet<>(),
                                new TreeSet<>(), List.of(), List.of(), ContributionHistory.noPrior(),
                                ContributionHistory.noPrior(), PcbCalculator.Profile.supported(), YearToDate.NONE));
                Result r = ok(new S().month(month.toString()).salary(salary));
                var t = direct.totals();
                assertThat(new BigDecimal(r.gross())).isEqualByComparingTo(t.gross());
                assertThat(new BigDecimal(r.netPay())).isEqualByComparingTo(t.netPay());
                assertThat(new BigDecimal(r.totalDeductions())).isEqualByComparingTo(t.totalDeductions());
                assertThat(new BigDecimal(r.employerContributions())).isEqualByComparingTo(t.employerTotal());
                assertThat(new BigDecimal(amount(r, "pcb"))).isEqualByComparingTo(t.employeePcb());
                assertThat(new BigDecimal(amount(r, "skbbk"))).isEqualByComparingTo(t.employeeSkbbk());
            }
        }
    }

    @Test
    void overtimeAndUnpaidLeaveMatchADirectEngineCall() {
        LocalDate joined = LocalDate.of(2025, 3, 3);
        var direct = (EmployeeMonthCalculator.Supported) EmployeeMonthCalculator.calculate(RULES, new EmployeeMonthInputs(
                YearMonth.of(2026, 7), LocalDate.of(1992, 4, 20), joined, null,
                List.of(new SalaryFact(joined, new BigDecimal("4000.00"))), new TreeSet<>(), new TreeSet<>(), new TreeSet<>(),
                List.of(new LeaveFact(LeaveKind.UNPAID, LocalDate.of(2026, 7, 6), LocalDate.of(2026, 7, 7))),
                List.of(new ApprovedLine(LocalDate.of(2026, 7, 9), 90, new BigDecimal("4000.00"))),
                ContributionHistory.noPrior(), ContributionHistory.noPrior(), PcbCalculator.Profile.supported(),
                YearToDate.NONE));
        Result r = ok(new S().month("2026-07").leave("UNPAID", "2026-07-06", "2026-07-07").overtime("2026-07-09", "90"));
        assertThat(new BigDecimal(r.netPay())).isEqualByComparingTo(direct.totals().netPay());
        assertThat(new BigDecimal(r.gross())).isEqualByComparingTo(direct.totals().gross());
        assertThat(r.earnings()).extracting(CalculatorViews.Line::amount).containsExactly(
                direct.totals().basicPayable().toPlainString(), direct.totals().overtimePay().toPlainString());
        assertThat(r.basis().unpaidWorkingDays()).isEqualTo(2);
        assertThat(r.basis().eligibleCalendarDays()).isEqualTo(29);
        assertThat(r.basis().overtimeMinutes()).isEqualTo(90);
    }

    @Test
    void skbbkStartsWithJuneWages() {
        Result may = ok(new S().month("2026-05")), june = ok(new S().month("2026-06"));
        assertThat(amount(may, "skbbk")).isEqualTo("0.00");
        assertThat(may.basis().rules()).extracting(CalculatorViews.Rule::scheme).containsExactly("EPF", "SOCSO", "EIS", "PCB");
        assertThat(new BigDecimal(amount(june, "skbbk"))).isPositive();
        assertThat(june.basis().rules()).extracting(CalculatorViews.Rule::scheme)
                .containsExactly("EPF", "SOCSO", "SKBBK", "EIS", "PCB");
    }

    // ---- employment dates, salaries, calendar and leave

    @Test
    void proratesJoinersAndLeavers() {
        S joiner = new S();
        joiner.join = "2026-01-19";
        joiner.salaries("2026-01-19", "3100.00");
        Result r = ok(joiner);
        assertThat(r.basis().eligibleCalendarDays()).isEqualTo(13);
        assertThat(r.gross()).isEqualTo("1300.00");

        S leaver = new S().salary("3100.00");
        leaver.last = "2026-01-10";
        assertThat(ok(leaver).gross()).isEqualTo("1000.00");

        S before = new S();
        before.join = "2026-02-02";
        before.salaries("2026-02-02", "3100.00");
        no(before, "BASIC_PAY", "no paid days");
        S gone = new S();
        gone.last = "2025-12-31";
        no(gone, "BASIC_PAY", "no paid days");
    }

    @Test
    void salaryChangesApplyFromTheFirstDayButNotMidMonth() {
        assertThat(ok(new S().salaries("2025-03-03", "3000.00", "2026-01-01", "3500.00")).gross()).isEqualTo("3500.00");
        no(new S().salaries("2025-03-03", "3000.00", "2026-01-16", "3500.00"), "SOURCE", "changes on 2026-01-16");
        S none = new S();
        none.salaries = List.of();
        no(none, "SOURCE", "No monthly basic salary");
    }

    @Test
    void holidaysSubstituteDaysAndLeaveChangeTheDayCounts() {
        S s = new S().leave("ANNUAL", "2026-01-05", "2026-01-11");
        s.holidays = List.of("2026-01-06");
        s.subs = List.of("2026-01-07");
        Result r = ok(s);
        assertThat(r.basis().scheduledWorkingDays()).isEqualTo(20);
        assertThat(r.basis().annualLeaveDays()).isEqualTo(3);
        assertThat(r.basis().paidWorkingDays()).isEqualTo(20);
        assertThat(r.gross()).isEqualTo("4000.00");

        S unclassified = new S();
        unclassified.unclassified = List.of("2026-01-08");
        no(unclassified, "SOURCE", "unclassified");
    }

    @Test
    void contradictoryDatesAreFieldErrors() {
        S weekendSub = new S();
        weekendSub.subs = List.of("2026-01-10");
        assertThat(invalid(weekendSub)).containsKey("scenario.substituteDates[0]");
        S clash = new S();
        clash.holidays = List.of("2026-01-06");
        clash.subs = List.of("2026-01-06");
        assertThat(invalid(clash)).containsKey("scenario.substituteDates[0]");
        S overlap = new S();
        overlap.leave = List.of(new CalculatorScenario.Leave("ANNUAL", "2026-01-05", "2026-01-07"),
                new CalculatorScenario.Leave("UNPAID", "2026-01-07", "2026-01-08"));
        assertThat(invalid(overlap)).containsKey("scenario.leave[1].start");
        S outside = new S().leave("UNPAID", "2026-01-12", "2026-01-13");
        outside.join = "2026-01-19";
        assertThat(invalid(outside)).containsKey("scenario.leave[0].start");
        assertThat(invalid(new S().leave("UNPAID", "2026-01-08", "2026-01-07"))).containsKey("scenario.leave[0].end");
    }

    // ---- overtime

    @Test
    void overtimeFollowsThePayrollSupportRules() {
        // 4000 x 3 x 60 / 24960 = 28.846..., rounded up once
        assertThat(ok(new S().overtime("2026-01-08", "60")).earnings().get(1).amount()).isEqualTo("28.85");
        no(new S().salary("4000.01").overtime("2026-01-08", "60"), "OVERTIME", "RM4000.00");
        S manual = new S().overtime("2026-01-08", "60");
        manual.classification = "MANUAL_LABOUR";
        no(manual, "OVERTIME", "standard non-manual");
        manual.classification = null;
        no(manual, "OVERTIME", "classification");
        manual.overtime = List.of();
        ok(manual);
        // the salary on the work date decides eligibility and value
        S raised = new S().salaries("2025-03-03", "4000.00", "2026-01-20", "4500.00").overtime("2026-01-08", "60");
        assertThat(no(raised, "SOURCE", "changes on 2026-01-20").reasons()).noneMatch(x -> x.component().equals("OVERTIME"));
        raised.overtime("2026-01-21", "60");
        no(raised, "OVERTIME", "2026-01-21");
    }

    @Test
    void impossibleOvertimeIsAFieldError() {
        for (String date : List.of("2026-01-10", "2026-02-02", "2025-12-31")) {
            assertThat(invalid(new S().overtime(date, "60"))).as(date).containsKey("scenario.overtime[0].workDate");
        }
        for (String minutes : List.of("0", "-5", "241", "1.5", "1e999999999")) {
            assertThat(invalid(new S().overtime("2026-01-08", minutes))).as(minutes).containsKey("scenario.overtime[0].minutes");
        }
        ok(new S().overtime("2026-01-08", "240"));
        ok(new S().overtime("2026-01-08", "1"));
        S holiday = new S().overtime("2026-01-08", "60");
        holiday.holidays = List.of("2026-01-08");
        assertThat(invalid(holiday)).containsKey("scenario.overtime[0].workDate");
        S sub = new S().overtime("2026-01-08", "60");
        sub.subs = List.of("2026-01-08");
        assertThat(invalid(sub)).containsKey("scenario.overtime[0].workDate");
        S left = new S().overtime("2026-01-08", "60");
        left.last = "2026-01-07";
        assertThat(invalid(left)).containsKey("scenario.overtime[0].workDate");
        S twice = new S();
        twice.overtime = Collections.nCopies(2, new CalculatorScenario.Overtime("2026-01-08", BigDecimal.ONE));
        assertThat(invalid(twice)).containsKey("scenario.overtime[1].workDate");
    }

    // ---- histories, tax, year to date

    @Test
    void contributionHistoriesMatterOnlyWhenTheyDecide() {
        S young = new S();
        young.act4 = young.act800 = new CalculatorScenario.History("UNKNOWN", null);
        ok(young);
        S older = new S();
        older.dob = "1967-01-01"; // 58 on the join date
        older.act4 = older.act800 = new CalculatorScenario.History("UNKNOWN", null);
        no(older, "STATUTORY", "contribution history is unknown");
        older.act4 = older.act800 = new CalculatorScenario.History("NO_PRIOR", null);
        Result second = ok(older);
        assertThat(amount(second, "eis")).isEqualTo("0.00");
        older.act4 = older.act800 = new CalculatorScenario.History("FIRST_ON", "2000-01-01");
        assertThat(new BigDecimal(amount(ok(older), "eis"))).isPositive();
        older.act4 = new CalculatorScenario.History("FIRST_ON", null);
        assertThat(invalid(older)).containsKey("scenario.act4History.date");
        S sixty = new S();
        sixty.dob = "1966-01-31";
        no(sixty, "STATUTORY", "60th birthday");
    }

    @Test
    void taxProfileAndYearToDate() {
        S married = new S();
        married.tax = new CalculatorScenario.Tax("RESIDENT", "NOT_SINGLE", "NONE", true);
        no(married, "PCB", "Not single");
        S undeclared = new S();
        undeclared.tax = new CalculatorScenario.Tax("NOT_DECLARED", "NOT_DECLARED", "NOT_DECLARED", false);
        no(undeclared, "PCB", "not declared");

        S later = new S().month("2026-07").salary("8000.00");
        String without = amount(ok(later), "pcb");
        later.ytd = new CalculatorScenario.YearToDateInput("48000.00", "4000.00", "100.00");
        assertThat(amount(ok(later), "pcb")).isNotEqualTo(without);
        later.ytd = new CalculatorScenario.YearToDateInput("100.00", "100.01", "0.00");
        assertThat(invalid(later)).containsKey("scenario.yearToDate.epf");
        later.ytd = new CalculatorScenario.YearToDateInput("48000.00", "4000.01", "0.00");
        assertThat(invalid(later)).containsKey("scenario.yearToDate.epf");
    }

    // ---- validation

    @Test
    void badMoneyDatesMonthsAndEnumsAreFieldErrorsNeverFailures() {
        for (String money : new String[] {null, "", "0", "0.00", "-1", "+1", "1.001", "1e9", "1e999999999", "12345678901",
                "NaN", "1,000"}) {
            assertThat(invalid(new S().salary(money))).as(money).containsKey("scenario.salaries[0].monthlyBasic");
        }
        no(new S().salary("9999999999.99"), "STATUTORY", "RM20,000");
        for (String date : new String[] {null, "", "2026-02-30", "+999999999-01-01", "0001-01-01", "tomorrow"}) {
            S s = new S();
            s.join = date;
            assertThat(invalid(s)).as(date).containsKey("scenario.joinDate");
        }
        for (String month : new String[] {null, "2025-12", "2027-01", "2026-13", "2026-1", "x"}) {
            S s = new S();
            s.month = month;
            assertThat(invalid(new S().build(), s.build())).as(month).containsKey("scenario.month");
        }
        assertThat(invalid(new S().build(), new S().month("2026-02").build())).containsKey("scenario.month");
        S e = new S();
        e.classification = "BOSS";
        e.tax = new CalculatorScenario.Tax("MARTIAN", "SINGLE", "NONE", null);
        e.act4 = new CalculatorScenario.History(null, null);
        e.join = "1990-01-01";
        e.leave("SICK", "2026-01-05", "2026-01-05");
        assertThat(invalid(e)).containsKeys("scenario.classifications[0].classification", "scenario.tax.residency", "scenario.tax.noOtherItems",
                "scenario.act4History.type", "scenario.joinDate", "scenario.leave[0].kind");
        S left = new S();
        left.last = "2025-01-01";
        assertThat(invalid(left)).containsKey("scenario.lastWorkingDay");
    }

    @Test
    void nullsAndOversizedListsAreRefused() {
        assertThat(invalid(null, null)).containsKeys("baseline", "scenario");
        CalculatorScenario empty = new CalculatorScenario(null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null);
        assertThat(invalid(empty, empty)).containsKeys("scenario.month", "scenario.dateOfBirth", "scenario.tax",
                "scenario.yearToDate", "scenario.act800History.type");
        S nulls = new S();
        nulls.salaries = Collections.singletonList(null);
        nulls.holidays = Collections.singletonList(null);
        nulls.subs = Collections.singletonList(null);
        nulls.leave = Collections.singletonList(null);
        nulls.overtime = Collections.singletonList(null);
        assertThat(invalid(nulls)).containsKeys("scenario.salaries[0]", "scenario.companyHolidays[0]",
                "scenario.substituteDates[0]", "scenario.leave[0]", "scenario.overtime[0]");
        S huge = new S();
        huge.holidays = Collections.nCopies(100_000, "2026-01-01");
        huge.salaries = Collections.nCopies(100_000, new CalculatorScenario.Salary("2025-03-03", "1.00"));
        huge.overtime = Collections.nCopies(100_000, new CalculatorScenario.Overtime("2026-01-08", BigDecimal.ONE));
        assertThat(invalid(huge)).containsKeys("scenario.companyHolidays", "scenario.salaries", "scenario.overtime")
                .hasSizeLessThan(10);
        // a very long leave range is cheap: only the wage month is walked
        ok(new S().leave("ANNUAL", "1900-01-01", "2100-12-31"));
    }

    // ---- comparison

    @Test
    void differencesAreSignedAndCoverEveryLine() {
        Comparison c = SERVICE.compare(new S().salary("3000.00").build(), new S().salary("3500.00").build());
        assertThat(c.differences()).extracting(Difference::key).containsExactly("basicPayable", "overtimePay", "epf",
                "socso", "skbbk", "eis", "pcb", "employerEpf", "employerSocso", "employerEis", "gross", "totalDeductions",
                "netPay", "employerContributions", "totalEmployerCost");
        assertThat(diff(c, "gross").change()).isEqualTo("+500.00");
        assertThat(diff(c, "overtimePay").change()).isEqualTo("0.00");
        assertThat(diff(SERVICE.compare(new S().salary("3500.00").build(), new S().salary("3000.00").build()), "gross")
                .change()).isEqualTo("-500.00");
        Comparison half = SERVICE.compare(new S().build(), new S().salaries().build());
        assertThat(half.baseline().status()).isEqualTo("SUPPORTED");
        assertThat(half.differences()).allSatisfy(d -> {
            assertThat(d.baseline()).isNotNull();
            assertThat(d.scenario()).isNull();
            assertThat(d.change()).isNull();
        });
    }
}
