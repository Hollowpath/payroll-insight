package com.portfolio.hrpayroll.payroll.source;

import com.portfolio.hrpayroll.overtime.OvertimePayCalculator;
import com.portfolio.hrpayroll.payroll.calc.BasicPayCalculator;
import com.portfolio.hrpayroll.payroll.calc.DayCounter;
import com.portfolio.hrpayroll.payroll.calc.PcbCalculator;
import com.portfolio.hrpayroll.payroll.calc.StatutoryCalculator;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.LeaveFact;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.LeaveKind;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.SalaryFact;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryRules;
import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;

/**
 * The pure calculation pipeline for one employee and one wage month: day counts, basic payable, overtime, statutory
 * contributions and PCB (plan section 4, steps 3-11), from {@link EmployeeMonthInputs} and the validated rule set. No
 * database, clock, persistence or lifecycle. Totals (D-54) are exact sums and one exact subtraction of the published
 * component amounts, with no further rounding.
 *
 * <p>Nothing unsupported is turned into zero. A component that cannot be calculated puts its reasons in the result, a
 * component that depends on it is reported as not computed, and the month's result is {@link Unsupported}. A source
 * fact the calculators cannot interpret (an unclassified holiday, a missing or mid-month-changing salary) is reported
 * the same way, and contradictory typed facts rejected by a calculator are reported rather than normalized.
 */
public final class EmployeeMonthCalculator {
    private EmployeeMonthCalculator() {}

    public enum Component { SOURCE, DAY_COUNT, BASIC_PAY, OVERTIME, STATUTORY, PCB }

    public record Reason(Component component, String message) {}

    public sealed interface Result permits Supported, Unsupported {
        YearMonth month();
    }

    public record Unsupported(YearMonth month, List<Reason> reasons) implements Result {
        public Unsupported {
            reasons = List.copyOf(reasons);
        }
    }

    /** Every component result of a fully supported month (D-49 facts are inside each). */
    public record Supported(
            YearMonth month,
            DayCounter.Result dayCounts,
            BasicPayCalculator.Payable basicPay,
            BigDecimal overtimePay,
            StatutoryCalculator.Supported statutory,
            PcbCalculator.Supported pcb,
            Totals totals)
            implements Result {}

    /**
     * Gross, itemized employee deductions, total deductions, net pay and itemized employer contributions (D-54, D-70).
     * An explicit EIS exemption contributes no EIS amount ({@code eisExempt} says so); an unsupported or uncomputed
     * component never reaches this record because the month is then {@link Unsupported}. The employer pays no SKBBK, so
     * {@code employerTotal} is the employer EPF, SOCSO and EIS only (the examples' "total statutory cost").
     */
    public record Totals(
            BigDecimal basicPayable,
            BigDecimal overtimePay,
            BigDecimal gross,
            BigDecimal employeeEpf,
            BigDecimal employeeSocso,
            BigDecimal employeeSkbbk,
            BigDecimal employeeEis,
            BigDecimal employeePcb,
            boolean eisExempt,
            BigDecimal totalDeductions,
            BigDecimal netPay,
            BigDecimal employerEpf,
            BigDecimal employerSocso,
            BigDecimal employerEis,
            BigDecimal employerTotal) {}

    static Totals totals(BigDecimal basic, BigDecimal overtime, StatutoryCalculator.Supported st, PcbCalculator.Supported pcb) {
        BigDecimal zero = new BigDecimal("0.00");
        boolean exempt = st.eis() instanceof StatutoryCalculator.EisExempt;
        BigDecimal eisEmployee = exempt ? zero : ((StatutoryCalculator.EisApplicable) st.eis()).employee();
        BigDecimal eisEmployer = exempt ? zero : ((StatutoryCalculator.EisApplicable) st.eis()).employer();
        BigDecimal gross = basic.add(overtime);
        BigDecimal deductions = st.epf().employee().add(st.socso().employee()).add(st.skbbk().employee()).add(eisEmployee)
                .add(pcb.pcb());
        BigDecimal employerTotal = st.epf().employer().add(st.socso().employer()).add(eisEmployer);
        return new Totals(basic, overtime, gross, st.epf().employee(), st.socso().employee(), st.skbbk().employee(), eisEmployee,
                pcb.pcb(), exempt, deductions, gross.subtract(deductions), st.epf().employer(), st.socso().employer(),
                eisEmployer, employerTotal);
    }

    public static Result calculate(StatutoryRules rules, EmployeeMonthInputs in) {
        Objects.requireNonNull(rules, "rules");
        Objects.requireNonNull(in, "inputs");
        List<Reason> reasons = new ArrayList<>();
        YearMonth month = in.month();

        if (!in.unclassifiedHolidayDates().isEmpty()) {
            reasons.add(new Reason(Component.SOURCE, "Calendar entries " + in.unclassifiedHolidayDates()
                    + " are unclassified (D-60): the month's working days cannot be determined"));
        }
        BigDecimal salary = salary(in, reasons);

        DayCounter.Result days = null;
        try {
            days = DayCounter.count(dayInput(in));
        } catch (IllegalArgumentException e) {
            reasons.add(new Reason(Component.DAY_COUNT, "Contradictory source facts: " + e.getMessage()));
        }

        BasicPayCalculator.Payable basic = null;
        if (days != null && salary != null) {
            BasicPayCalculator.Result r = BasicPayCalculator.calculate(salary, days);
            if (r instanceof BasicPayCalculator.Payable p) {
                basic = p;
            } else {
                reasons.add(new Reason(Component.BASIC_PAY, ((BasicPayCalculator.Unsupported) r).reason()));
            }
        }

        BigDecimal overtime = null;
        try {
            overtime = OvertimePayCalculator.monthlyPay(month, in.overtimeLines());
        } catch (IllegalArgumentException e) {
            reasons.add(new Reason(Component.OVERTIME, e.getMessage()));
        }

        StatutoryCalculator.Supported statutory = null;
        if (basic != null && overtime != null) {
            try {
                StatutoryCalculator.Result r = StatutoryCalculator.calculate(rules, new StatutoryCalculator.Facts(month,
                        in.dateOfBirth(), in.joinDate(), basic.basicPayable(), overtime, in.act4History(), in.act800History()));
                if (r instanceof StatutoryCalculator.Supported s) {
                    statutory = s;
                } else {
                    ((StatutoryCalculator.Unsupported) r).reasons().forEach(m -> reasons.add(new Reason(Component.STATUTORY, m)));
                }
            } catch (IllegalArgumentException e) {
                reasons.add(new Reason(Component.STATUTORY, "Contradictory source facts: " + e.getMessage()));
            }
        } else if (basic == null || overtime == null) {
            reasons.add(new Reason(Component.STATUTORY, "Not computed: it needs the basic payable and the overtime pay"));
        }

        PcbCalculator.Supported pcb = null;
        if (statutory != null) {
            try {
                EmployeeMonthInputs.YearToDate ytd = in.yearToDate();
                PcbCalculator.Result r = PcbCalculator.calculate(rules, new PcbCalculator.Facts(month, in.taxProfile(), ytd.gross(),
                        ytd.epf(), ytd.pcb(), basic.basicPayable().add(overtime), statutory.epf().employee()));
                if (r instanceof PcbCalculator.Supported s) {
                    pcb = s;
                } else {
                    ((PcbCalculator.Unsupported) r).reasons().forEach(m -> reasons.add(new Reason(Component.PCB, m)));
                }
            } catch (IllegalArgumentException e) {
                reasons.add(new Reason(Component.PCB, "Contradictory source facts: " + e.getMessage()));
            }
        } else {
            reasons.add(new Reason(Component.PCB, "Not computed: it needs the employee EPF contribution from the statutory contributions"));
        }

        if (!reasons.isEmpty()) {
            return new Unsupported(month, reasons);
        }
        return new Supported(month, days, basic, overtime, statutory, pcb, totals(basic.basicPayable(), overtime, statutory, pcb));
    }

    /** The salary in effect on the first day of employment in the month; a change inside the month is not defined. */
    private static BigDecimal salary(EmployeeMonthInputs in, List<Reason> reasons) {
        YearMonth month = in.month();
        LocalDate start = in.joinDate().isAfter(month.atDay(1)) ? in.joinDate() : month.atDay(1);
        LocalDate end = in.lastWorkingDay() == null || in.lastWorkingDay().isAfter(month.atEndOfMonth())
                ? month.atEndOfMonth() : in.lastWorkingDay();
        SalaryFact current = null;
        for (SalaryFact s : in.salaries()) {
            if (!s.effectiveFrom().isAfter(start) && (current == null || s.effectiveFrom().isAfter(current.effectiveFrom()))) {
                current = s;
            }
        }
        if (current == null) {
            reasons.add(new Reason(Component.SOURCE, "No monthly basic salary is in effect on " + start));
            return null;
        }
        for (SalaryFact s : in.salaries()) {
            if (s.effectiveFrom().isAfter(start) && !s.effectiveFrom().isAfter(end)) {
                reasons.add(new Reason(Component.SOURCE, "The monthly basic salary changes on " + s.effectiveFrom()
                        + " inside the wage month: not defined by the payroll rules"));
                return null;
            }
        }
        return current.monthlyBasic();
    }

    /**
     * Expands each approved leave request to the dates that count (D-65, D-79): Monday-Friday dates of the wage month that
     * are neither a company holiday nor the employee's substitute day. Employment bounds are checked by the day counter.
     */
    private static DayCounter.Input dayInput(EmployeeMonthInputs in) {
        YearMonth month = in.month();
        TreeSet<LocalDate> annual = new TreeSet<>(), unpaid = new TreeSet<>();
        for (LeaveFact leave : in.approvedLeave()) {
            LocalDate from = leave.start().isAfter(month.atDay(1)) ? leave.start() : month.atDay(1);
            LocalDate to = leave.end().isBefore(month.atEndOfMonth()) ? leave.end() : month.atEndOfMonth();
            for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
                DayOfWeek w = d.getDayOfWeek();
                if (w == DayOfWeek.SATURDAY || w == DayOfWeek.SUNDAY || in.companyHolidays().contains(d) || in.substituteDates().contains(d)) {
                    continue;
                }
                (leave.kind() == LeaveKind.ANNUAL ? annual : unpaid).add(d);
            }
        }
        return new DayCounter.Input(month, in.joinDate(), in.lastWorkingDay(), in.companyHolidays(), in.substituteDates(), annual, unpaid);
    }
}
