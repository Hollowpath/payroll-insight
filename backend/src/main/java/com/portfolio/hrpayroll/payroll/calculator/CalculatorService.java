package com.portfolio.hrpayroll.payroll.calculator;

import com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException;
import com.portfolio.hrpayroll.identity.Role;
import com.portfolio.hrpayroll.overtime.OvertimePayCalculator.ApprovedLine;
import com.portfolio.hrpayroll.overtime.OvertimeSupportRule;
import com.portfolio.hrpayroll.overtime.OvertimeSupportRule.Dated;
import com.portfolio.hrpayroll.payroll.calc.ContributionHistory;
import com.portfolio.hrpayroll.payroll.calc.StatutoryCalculator;
import com.portfolio.hrpayroll.payroll.calculator.CalculatorViews.Basis;
import com.portfolio.hrpayroll.payroll.calculator.CalculatorViews.Comparison;
import com.portfolio.hrpayroll.payroll.calculator.CalculatorViews.Defaults;
import com.portfolio.hrpayroll.payroll.calculator.CalculatorViews.Difference;
import com.portfolio.hrpayroll.payroll.calculator.CalculatorViews.Line;
import com.portfolio.hrpayroll.payroll.calculator.CalculatorViews.Provenance;
import com.portfolio.hrpayroll.payroll.calculator.CalculatorViews.Reason;
import com.portfolio.hrpayroll.payroll.calculator.CalculatorViews.Result;
import com.portfolio.hrpayroll.payroll.calculator.CalculatorViews.Rule;
import com.portfolio.hrpayroll.payroll.run.PayrollRunService;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthCalculator;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.SalaryFact;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.YearToDate;
import com.portfolio.hrpayroll.payroll.source.PayrollSourceReader;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryRuleCatalog;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryRules;
import com.portfolio.hrpayroll.security.AppPrincipal;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The read-only payroll simulation. It never writes. Every figure comes from {@link EmployeeMonthCalculator} with the
 * validated statutory rules; this class only maps inputs and results and adds the one eligibility rule that real payroll
 * enforces before the engine ever sees an overtime line ({@link OvertimeSupportRule}).
 */
@Service
public class CalculatorService {
    private static final List<String> ASSUMPTIONS = List.of(
            "This is an estimate for exploring scenarios. It is not official payroll or a payslip, and nothing is saved.",
            "Statutory rates and tables are the application's 2026 rules; contribution rates cannot be edited.",
            "Allowances, bonuses, commissions, claims, other deductions and benefits in kind are not modelled.",
            "Only overtime on normal working days is modelled, not rest days or holidays.",
            "Only the supported profile can be calculated: a Malaysian citizen below 60 with one employer; monthly tax "
                    + "deduction only for a single resident with no dependants and no other tax items.",
            "The year-to-date figures are used as entered.",
            "Overtime eligibility uses the salary and occupational classification in effect on each work date.",
            "Leave balances, leave and overtime approval, calendar completion and payment timing are not checked.");

    private static final Pattern DECISION_REFERENCE = Pattern.compile("\\s*\\((?:blocked earlier by )?D-\\d+(?:, D-\\d+)*\\)");

    private final JdbcClient jdbc;
    private final PayrollSourceReader reader;
    private final PayrollRunService runs;
    private final StatutoryRuleCatalog catalog;

    public CalculatorService(JdbcClient jdbc, PayrollSourceReader reader, PayrollRunService runs, StatutoryRuleCatalog catalog) {
        this.jdbc = jdbc;
        this.reader = reader;
        this.runs = runs;
        this.catalog = catalog;
    }

    // ---- defaults

    /** The starting scenario. Personal facts are only ever read for {@code principal.employeeId()}. */
    @Transactional(readOnly = true)
    public Defaults defaults(AppPrincipal principal, String monthText) {
        Map<String, String> errors = new LinkedHashMap<>();
        YearMonth month = ScenarioParser.month(monthText, "month", errors);
        if (month == null) {
            throw new ValidationFailedException(errors);
        }
        UUID own = principal.employeeId();
        boolean personal = principal.role() != Role.ADMIN && own != null
                && jdbc.sql("select count(*) from salary_version where employee_id = :e").param("e", own)
                        .query(Long.class).single() > 0;
        return personal ? personal(own, month) : synthetic(month);
    }

    private Defaults personal(UUID employeeId, YearMonth month) {
        var paid = runs.paidYearToDate(employeeId, month);
        EmployeeMonthInputs in = reader.read(employeeId, month, paid.value() == null ? YearToDate.NONE : paid.value());
        LocalDate first = month.atDay(1), last = month.atEndOfMonth();

        // The salary in effect when the month starts plus any later one; older history cannot affect this month.
        SalaryFact atStart = in.salaries().stream().filter(s -> !s.effectiveFrom().isAfter(first))
                .reduce((a, b) -> b).orElse(null);
        List<CalculatorScenario.Salary> salaries = in.salaries().stream()
                .filter(s -> s == atStart || s.effectiveFrom().isAfter(first))
                .map(s -> new CalculatorScenario.Salary(s.effectiveFrom().toString(), money(s.monthlyBasic())))
                .toList();
        // As for salaries: the classification in effect when the month starts, plus any later one.
        List<CalculatorScenario.Classification> declared = jdbc.sql("select effective_from, classification "
                        + "from employee_classification where employee_id = :e and effective_from <= :d order by effective_from")
                .param("e", employeeId).param("d", last)
                .query((rs, n) -> new CalculatorScenario.Classification(rs.getObject(1, LocalDate.class).toString(), rs.getString(2)))
                .list();
        String before = first.toString();
        CalculatorScenario.Classification classificationAtStart = declared.stream()
                .filter(c -> c.effectiveFrom().compareTo(before) <= 0).reduce((a, b) -> b).orElse(null);
        List<CalculatorScenario.Classification> classifications = declared.stream()
                .filter(c -> c == classificationAtStart || c.effectiveFrom().compareTo(before) > 0).toList();
        List<CalculatorScenario.Leave> leave = in.approvedLeave().stream()
                .map(l -> new CalculatorScenario.Leave(l.kind().name(),
                        (l.start().isBefore(first) ? first : l.start()).toString(),
                        (l.end().isAfter(last) ? last : l.end()).toString()))
                .toList();
        List<CalculatorScenario.Overtime> overtime = in.overtimeLines().stream()
                .map(o -> new CalculatorScenario.Overtime(o.workDate().toString(), BigDecimal.valueOf(o.minutes())))
                .toList();
        var profile = in.taxProfile();
        YearToDate ytd = in.yearToDate();
        CalculatorScenario scenario = new CalculatorScenario(month.toString(), in.dateOfBirth().toString(),
                in.joinDate().toString(), in.lastWorkingDay() == null ? null : in.lastWorkingDay().toString(), salaries,
                classifications, strings(in.companyHolidays()), strings(in.unclassifiedHolidayDates()),
                strings(in.substituteDates()), leave, overtime, history(in.act4History()), history(in.act800History()),
                new CalculatorScenario.Tax(profile.residency().name(), profile.marital().name(), profile.dependants().name(),
                        profile.outOfProfileItemsDeclaredNone()),
                new CalculatorScenario.YearToDateInput(money(ytd.gross()), money(ytd.epf()), money(ytd.pcb())));

        boolean taxMissing = profile.residency().name().equals("NOT_DECLARED");
        List<Provenance> provenance = new ArrayList<>();
        provenance.add(from("dateOfBirth", "Date of birth", "PERSONAL", null));
        provenance.add(from("joinDate", "Join date", "PERSONAL", null));
        provenance.add(from("lastWorkingDay", "Last working day", "PERSONAL", null));
        provenance.add(from("salaries", "Monthly basic salary", salaries.isEmpty() ? "UNAVAILABLE" : "PERSONAL",
                salaries.isEmpty() ? "No salary is in effect in this month." : null));
        provenance.add(classifications.isEmpty()
                ? from("classifications", "Occupational classification", "UNAVAILABLE",
                        "Not declared, so overtime cannot be calculated.")
                : from("classifications", "Occupational classification", "PERSONAL", null));
        calendarProvenance(provenance);
        provenance.add(from("substituteDates", "Substitute holidays", "PERSONAL", null));
        provenance.add(from("leave", "Approved leave", "PERSONAL", null));
        provenance.add(from("overtime", "Approved overtime", "PERSONAL", null));
        provenance.add(historyProvenance("act4History", "SOCSO contribution history", in.act4History()));
        provenance.add(historyProvenance("act800History", "EIS contribution history", in.act800History()));
        provenance.add(taxMissing
                ? from("tax", "Tax profile", "UNAVAILABLE", "No tax declaration is in effect for this month.")
                : from("tax", "Tax profile", "PERSONAL", null));
        provenance.add(paid.value() == null
                ? from("yearToDate", "Year-to-date pay, EPF and tax", "UNAVAILABLE", paid.unavailable()
                        + ". 0.00 is an assumption, not your real figure; enter your own to change it.")
                : from("yearToDate", "Year-to-date pay, EPF and tax", "PERSONAL", "From paid earlier months of 2026."));

        List<String> notes = new ArrayList<>();
        notes.add("Prefilled from your own records for " + month + ". Changes here are not saved.");
        if (paid.value() == null) {
            notes.add("Year-to-date figures are not available, so 0.00 is assumed. Monthly tax deduction may differ.");
        }
        return new Defaults("PERSONAL", scenario, provenance, notes);
    }

    /** A clearly synthetic person; only the company calendar (not personal data) is read. */
    private Defaults synthetic(YearMonth month) {
        TreeSet<LocalDate> holidays = new TreeSet<>(), unclassified = new TreeSet<>();
        jdbc.sql("select holiday_date, holiday_type from holiday where holiday_date between :f and :l")
                .param("f", month.atDay(1)).param("l", month.atEndOfMonth())
                .query((rs, n) -> {
                    (rs.getString(2).equals("UNCLASSIFIED") ? unclassified : holidays).add(rs.getObject(1, LocalDate.class));
                    return null;
                }).list();
        CalculatorScenario scenario = new CalculatorScenario(month.toString(), "1992-01-15", "2025-01-06", null,
                List.of(new CalculatorScenario.Salary("2025-01-06", "3500.00")),
                List.of(new CalculatorScenario.Classification("2025-01-06", "STANDARD_NON_MANUAL")),
                strings(holidays), strings(unclassified), List.of(), List.of(), List.of(),
                new CalculatorScenario.History("NO_PRIOR", null), new CalculatorScenario.History("NO_PRIOR", null),
                new CalculatorScenario.Tax("RESIDENT", "SINGLE", "NONE", true),
                new CalculatorScenario.YearToDateInput("0.00", "0.00", "0.00"));
        List<Provenance> provenance = new ArrayList<>();
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("dateOfBirth", "Date of birth");
        fields.put("joinDate", "Join date");
        fields.put("lastWorkingDay", "Last working day");
        fields.put("salaries", "Monthly basic salary");
        fields.put("classifications", "Occupational classification");
        fields.put("substituteDates", "Substitute holidays");
        fields.put("leave", "Leave");
        fields.put("overtime", "Overtime");
        fields.put("act4History", "SOCSO contribution history");
        fields.put("act800History", "EIS contribution history");
        fields.put("tax", "Tax profile");
        fields.put("yearToDate", "Year-to-date pay, EPF and tax");
        fields.forEach((field, label) -> provenance.add(from(field, label, "SYNTHETIC",
                field.equals("yearToDate") ? "Assumes nothing was paid earlier in the year." : null)));
        calendarProvenance(provenance);
        return new Defaults("SYNTHETIC", scenario, provenance, List.of(
                "These are made-up example values, not any person's records.",
                "Company holidays are taken from the company calendar."));
    }

    private static void calendarProvenance(List<Provenance> out) {
        out.add(from("companyHolidays", "Company holidays", "COMPANY", null));
        out.add(from("unclassifiedHolidayDates", "Unclassified calendar entries", "COMPANY", null));
    }

    private static Provenance from(String field, String label, String source, String note) {
        return new Provenance(field, label, source, note);
    }

    private static Provenance historyProvenance(String field, String label, ContributionHistory h) {
        return h instanceof ContributionHistory.Unknown
                ? from(field, label, "UNAVAILABLE", "Not declared.")
                : from(field, label, "PERSONAL", null);
    }

    private static CalculatorScenario.History history(ContributionHistory h) {
        return switch (h) {
            case ContributionHistory.Unknown u -> new CalculatorScenario.History("UNKNOWN", null);
            case ContributionHistory.NoPriorContribution n -> new CalculatorScenario.History("NO_PRIOR", null);
            case ContributionHistory.FirstContribution f -> new CalculatorScenario.History("FIRST_ON", f.date().toString());
        };
    }

    private static List<String> strings(java.util.Collection<LocalDate> dates) {
        return dates.stream().map(LocalDate::toString).toList();
    }

    // ---- compare (no database access: only the request and the rules loaded at startup)

    public Comparison compare(CalculatorScenario baseline, CalculatorScenario scenario) {
        StatutoryRules rules = catalog.rules();
        Map<String, String> errors = new LinkedHashMap<>();
        ScenarioParser.Parsed a = ScenarioParser.parse("baseline", baseline, rules, errors);
        ScenarioParser.Parsed b = ScenarioParser.parse("scenario", scenario, rules, errors);
        if (baseline != null && scenario != null && baseline.month() != null && scenario.month() != null
                && !baseline.month().equals(scenario.month())) {
            errors.putIfAbsent("scenario.month", "Both scenarios must be for the same month.");
        }
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }
        Outcome before = calculate(rules, a), after = calculate(rules, b);
        return new Comparison(before.view(), after.view(), differences(before.totals(), after.totals()));
    }

    /** {@code totals} is null when the scenario is unsupported: no amount is offered. */
    private record Outcome(Result view, EmployeeMonthCalculator.Totals totals) {}

    private static Outcome calculate(StatutoryRules rules, ScenarioParser.Parsed p) {
        LinkedHashSet<Reason> reasons = new LinkedHashSet<>();
        List<Dated<BigDecimal>> salaries = p.salaries().stream()
                .map(s -> new Dated<>(s.effectiveFrom(), s.monthlyBasic())).toList();
        List<ApprovedLine> lines = new ArrayList<>();
        int minutes = 0;
        for (ScenarioParser.OvertimeLine o : p.overtime()) {
            minutes += o.minutes();
            BigDecimal salary = OvertimeSupportRule.effective(salaries, o.workDate()); // the salary on the work date
            if (salary == null) {
                reasons.add(new Reason("OVERTIME", "No monthly basic salary is in effect on " + o.workDate()
                        + ", so overtime on that date cannot be valued."));
                continue;
            }
            var classification = OvertimeSupportRule.effective(p.classifications(), o.workDate()); // and the classification
            if (classification == null) {
                reasons.add(new Reason("OVERTIME", "No occupational classification is declared for " + o.workDate()
                        + ", so overtime on that date cannot be valued."));
            } else if (!OvertimeSupportRule.supported(classification, salary)) {
                reasons.add(new Reason("OVERTIME", "Overtime is only supported for standard non-manual employees earning "
                        + "up to RM" + OvertimeSupportRule.SALARY_THRESHOLD.toPlainString() + " a month (" + o.workDate()
                        + ")."));
            }
            lines.add(new ApprovedLine(o.workDate(), o.minutes(), salary));
        }
        EmployeeMonthCalculator.Result result = EmployeeMonthCalculator.calculate(rules, new EmployeeMonthInputs(p.month(),
                p.dateOfBirth(), p.joinDate(), p.lastWorkingDay(), p.salaries(), p.companyHolidays(),
                p.unclassifiedHolidayDates(), p.substituteDates(), p.leave(), lines, p.act4History(), p.act800History(),
                p.taxProfile(), p.yearToDate()));
        if (result instanceof EmployeeMonthCalculator.Unsupported u) {
            // "Not computed" entries only repeat that an earlier step failed.
            u.reasons().stream().filter(r -> !r.message().startsWith("Not computed"))
                    .forEach(r -> reasons.add(new Reason(r.component().name(), plain(r.message()))));
        }
        int days = p.month().lengthOfMonth();
        if (!reasons.isEmpty()) {
            return new Outcome(new Result("UNSUPPORTED", List.copyOf(reasons), List.of(), null, List.of(), null, null,
                    List.of(), null, null,
                    new Basis(days, null, null, null, null, null, minutes, List.of(), ASSUMPTIONS)), null);
        }
        EmployeeMonthCalculator.Supported s = (EmployeeMonthCalculator.Supported) result;
        EmployeeMonthCalculator.Totals t = s.totals();
        StatutoryCalculator.Supported st = s.statutory();
        List<Rule> used = new ArrayList<>();
        used.add(new Rule("EPF", st.epf().ruleId()));
        used.add(new Rule("SOCSO", st.socso().ruleId()));
        if (st.skbbk().applicable()) {
            used.add(new Rule("SKBBK", st.skbbk().ruleId()));
        }
        used.add(new Rule("EIS", st.eis().ruleId()));
        used.add(new Rule("PCB", s.pcb().ruleId()));
        var counts = s.dayCounts();
        Result view = new Result("SUPPORTED", List.of(),
                List.of(line("basicPayable", t.basicPayable()), line("overtimePay", t.overtimePay())), money(t.gross()),
                List.of(line("epf", t.employeeEpf()), line("socso", t.employeeSocso()), line("skbbk", t.employeeSkbbk()),
                        line("eis", t.employeeEis()), line("pcb", t.employeePcb())),
                money(t.totalDeductions()), money(t.netPay()),
                List.of(line("epf", t.employerEpf()), line("socso", t.employerSocso()), line("eis", t.employerEis())),
                money(t.employerTotal()), money(t.gross().add(t.employerTotal())),
                new Basis(days, s.basicPay().eligibleCalendarDays(), counts.scheduledNormalWorkingDays(),
                        counts.paidNormalWorkingDays(), counts.approvedAnnualLeaveDays(), counts.approvedUnpaidWorkingDays(),
                        minutes, used, ASSUMPTIONS));
        return new Outcome(view, t);
    }

    private static String plain(String engineMessage) {
        if (engineMessage.startsWith("No eligible calendar days")) {
            return "There are no paid days in this month (check the join date, last working day and unpaid leave), so no "
                    + "salary can be calculated.";
        }
        return DECISION_REFERENCE.matcher(engineMessage).replaceAll("")
                .replace("Contradictory source facts: ", "These details contradict each other: ");
    }

    private static final Map<String, String> LINE_LABELS = Map.of("basicPayable", "Basic pay", "overtimePay", "Overtime pay",
            "epf", "EPF", "socso", "SOCSO", "skbbk", "SKBBK", "eis", "EIS", "pcb", "Monthly tax deduction (PCB)");

    private static Line line(String key, BigDecimal amount) {
        return new Line(key, LINE_LABELS.get(key), money(amount));
    }

    private record Row(String key, String label, String group,
                       Function<EmployeeMonthCalculator.Totals, BigDecimal> value) {}

    private static final List<Row> ROWS = List.of(
            new Row("basicPayable", "Basic pay", "EARNING", EmployeeMonthCalculator.Totals::basicPayable),
            new Row("overtimePay", "Overtime pay", "EARNING", EmployeeMonthCalculator.Totals::overtimePay),
            new Row("epf", "EPF (employee)", "DEDUCTION", EmployeeMonthCalculator.Totals::employeeEpf),
            new Row("socso", "SOCSO (employee)", "DEDUCTION", EmployeeMonthCalculator.Totals::employeeSocso),
            new Row("skbbk", "SKBBK (employee)", "DEDUCTION", EmployeeMonthCalculator.Totals::employeeSkbbk),
            new Row("eis", "EIS (employee)", "DEDUCTION", EmployeeMonthCalculator.Totals::employeeEis),
            new Row("pcb", "Monthly tax deduction (PCB)", "DEDUCTION", EmployeeMonthCalculator.Totals::employeePcb),
            new Row("employerEpf", "EPF (employer)", "EMPLOYER", EmployeeMonthCalculator.Totals::employerEpf),
            new Row("employerSocso", "SOCSO (employer)", "EMPLOYER", EmployeeMonthCalculator.Totals::employerSocso),
            new Row("employerEis", "EIS (employer)", "EMPLOYER", EmployeeMonthCalculator.Totals::employerEis),
            new Row("gross", "Gross pay", "TOTAL", EmployeeMonthCalculator.Totals::gross),
            new Row("totalDeductions", "Total deductions", "TOTAL", EmployeeMonthCalculator.Totals::totalDeductions),
            new Row("netPay", "Net pay", "TOTAL", EmployeeMonthCalculator.Totals::netPay),
            new Row("employerContributions", "Employer contributions", "TOTAL", EmployeeMonthCalculator.Totals::employerTotal),
            new Row("totalEmployerCost", "Total employer cost", "TOTAL", t -> t.gross().add(t.employerTotal())));

    private static List<Difference> differences(EmployeeMonthCalculator.Totals a, EmployeeMonthCalculator.Totals b) {
        return ROWS.stream().map(row -> {
            BigDecimal before = a == null ? null : row.value().apply(a);
            BigDecimal after = b == null ? null : row.value().apply(b);
            return new Difference(row.key(), row.label(), row.group(), money(before), money(after),
                    before == null || after == null ? null : signed(after.subtract(before)));
        }).toList();
    }

    private static String signed(BigDecimal change) {
        return (change.signum() > 0 ? "+" : "") + money(change);
    }

    /** Every amount here is already exact sen, so setting the scale never rounds. */
    private static String money(BigDecimal amount) {
        return amount == null ? null : amount.setScale(2).toPlainString();
    }
}
