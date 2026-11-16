package com.portfolio.hrpayroll.payroll.run;

import com.portfolio.hrpayroll.overtime.OvertimePayCalculator.ApprovedLine;
import com.portfolio.hrpayroll.payroll.calc.BasicPayCalculator;
import com.portfolio.hrpayroll.payroll.calc.DayCounter;
import com.portfolio.hrpayroll.payroll.calc.PcbCalculator;
import com.portfolio.hrpayroll.payroll.calc.StatutoryCalculator;
import com.portfolio.hrpayroll.payroll.run.CanonicalJson.Amount;
import com.portfolio.hrpayroll.payroll.run.CanonicalJson.Exact;
import com.portfolio.hrpayroll.payroll.run.CanonicalJson.Ratio;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthCalculator;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthCalculator.Supported;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs;
import com.portfolio.hrpayroll.payroll.statutory.RuleVersion;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryRules;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Turns calculator results into the canonical payload trees and the normalized component lines (plan section 2.1). Typing
 * is by field class: payable amounts are {@link Amount}, exact intermediates are {@link Exact} or {@link Ratio}, each
 * rounding or truncation step is its own field, and counts are integers. Pure; no database.
 */
final class PayrollPayloadBuilder {
    private PayrollPayloadBuilder() {}

    /** 24,960 = 26 days x 8 hours x 60 minutes x 2 (the 3/2 multiplier): the overtime pay denominator, in sen. */
    static final BigInteger OVERTIME_DENOMINATOR = BigInteger.valueOf(24_960);

    record Line(String code, String side, BigDecimal amount, Map<String, Object> facts) {}

    static Amount amt(BigDecimal v) {
        return Amount.of(v.setScale(2));
    }

    static Map<String, Object> map() {
        return new LinkedHashMap<>();
    }

    static Map<String, Object> ruleEvidence(StatutoryRules rules, YearMonth month) {
        Map<String, Object> out = map();
        out.put("epf", rule(() -> rules.epf(month).version()));
        out.put("act4", rule(() -> rules.act4(month).version()));
        out.put("eis", rule(() -> rules.eis(month).version()));
        out.put("pcb", rule(() -> rules.pcb(month).version()));
        return out;
    }

    private static Map<String, Object> rule(java.util.function.Supplier<RuleVersion> s) {
        try {
            RuleVersion v = s.get();
            Map<String, Object> m = map();
            m.put("ruleId", v.ruleId());
            m.put("scheme", v.scheme());
            m.put("regime", v.regime());
            m.put("effectiveFrom", v.effectiveFrom());
            m.put("effectiveTo", v.effectiveTo());
            m.put("resourcePath", v.resourcePath());
            m.put("resourceSha256", v.resourceSha256());
            return m;
        } catch (StatutoryRules.RuleVersionNotFoundException e) {
            Map<String, Object> m = map();
            m.put("ruleId", null);
            m.put("missing", e.getMessage());
            return m;
        }
    }

    // ---- the result tree

    static Map<String, Object> blocked(UUID employeeId, EmployeeMonthCalculator.Unsupported u) {
        Map<String, Object> m = map();
        m.put("employeeId", employeeId);
        m.put("status", "BLOCKED");
        m.put("reasons", reasons(u));
        return m;
    }

    static List<Object> reasons(EmployeeMonthCalculator.Unsupported u) {
        List<Object> out = new ArrayList<>();
        for (EmployeeMonthCalculator.Reason r : u.reasons()) {
            Map<String, Object> m = map();
            m.put("component", r.component().name());
            m.put("message", r.message());
            out.add(m);
        }
        return out;
    }

    static Map<String, Object> included(UUID employeeId, EmployeeMonthInputs in, Supported s) {
        Map<String, Object> m = map();
        m.put("employeeId", employeeId);
        m.put("status", "INCLUDED");
        m.put("dayCounts", dayCounts(s.dayCounts()));
        m.put("basicPay", basicPay(s.basicPay()));
        m.put("overtime", overtime(in.overtimeLines(), s.overtimePay()));
        m.put("statutory", statutory(s.statutory()));
        m.put("pcb", pcb(s.pcb()));
        m.put("totals", totals(s.totals()));
        return m;
    }

    static Map<String, Object> dayCounts(DayCounter.Result d) {
        Map<String, Object> m = map();
        m.put("calendarDaysInMonth", d.calendarDaysInMonth());
        m.put("employmentStart", d.employmentStart().orElse(null));
        m.put("employmentEnd", d.employmentEnd().orElse(null));
        m.put("employmentCalendarDays", d.employmentCalendarDays());
        m.put("scheduledNormalWorkingDays", d.scheduledNormalWorkingDays());
        m.put("paidNormalWorkingDays", d.paidNormalWorkingDays());
        m.put("approvedAnnualLeaveDays", d.approvedAnnualLeaveDays());
        m.put("approvedUnpaidWorkingDays", d.approvedUnpaidWorkingDays());
        m.put("scheduledDates", List.copyOf(d.scheduledWorkingDates()));
        m.put("paidDates", List.copyOf(d.paidWorkingDates()));
        m.put("annualLeaveDates", List.copyOf(d.annualLeaveDates()));
        m.put("unpaidWorkingDates", List.copyOf(d.unpaidWorkingDates()));
        m.put("holidayDatesExcluded", List.copyOf(d.holidayDatesExcluded()));
        m.put("substituteDatesExcluded", List.copyOf(d.substituteDatesExcluded()));
        return m;
    }

    static Map<String, Object> basicPay(BasicPayCalculator.Payable p) {
        Map<String, Object> m = map();
        m.put("monthlyBasic", amt(p.monthlyBasic()));
        m.put("calendarDaysInMonth", p.calendarDaysInMonth());
        m.put("eligibleCalendarDays", p.eligibleCalendarDays());
        // The exact unrounded payable in sen (reduced), then the single half-up rounding as its own field.
        m.put("unroundedPayableSen", new Ratio(p.numeratorSen(), p.denominator()));
        m.put("basicPayable", amt(p.basicPayable()));
        m.put("derivedReduction", amt(p.reduction()));
        return m;
    }

    static Map<String, Object> overtime(List<ApprovedLine> lines, BigDecimal pay) {
        BigInteger numerator = BigInteger.ZERO;
        int minutes = 0;
        List<Object> items = new ArrayList<>();
        for (ApprovedLine l : lines) {
            BigInteger cents = l.monthlyBasic().movePointRight(2).toBigIntegerExact();
            numerator = numerator.add(cents.multiply(BigInteger.valueOf(3)).multiply(BigInteger.valueOf(l.minutes())));
            minutes += l.minutes();
            Map<String, Object> item = map();
            item.put("workDate", l.workDate());
            item.put("minutes", l.minutes());
            item.put("monthlyBasic", amt(l.monthlyBasic()));
            items.add(item);
        }
        // Rounded up once to the sen (D-37): the stored pay must equal that single ceiling.
        BigInteger[] qr = numerator.divideAndRemainder(OVERTIME_DENOMINATOR);
        BigInteger ceiling = qr[1].signum() == 0 ? qr[0] : qr[0].add(BigInteger.ONE);
        if (!new BigDecimal(ceiling, 2).equals(pay)) {
            throw new IllegalStateException("Overtime pay " + pay + " does not equal the exact ceiling of its numerator");
        }
        Map<String, Object> m = map();
        m.put("lines", items);
        m.put("totalMinutes", minutes);
        m.put("unroundedPaySen", new Ratio(numerator, OVERTIME_DENOMINATOR));
        m.put("pay", amt(pay));
        return m;
    }

    static Map<String, Object> statutory(StatutoryCalculator.Supported s) {
        Map<String, Object> m = map();
        Map<String, Object> wages = map();
        wages.put("epfWage", amt(s.wageBases().epfWage()));
        wages.put("socsoEisWage", amt(s.wageBases().socsoEisWage()));
        m.put("wageBases", wages);
        m.put("epf", epfFacts(s.epf()));
        m.put("socso", socsoFacts(s.socso()));
        m.put("skbbk", skbbkFacts(s.skbbk()));
        m.put("eis", eisFacts(s.eis()));
        return m;
    }

    static Map<String, Object> epfFacts(StatutoryCalculator.Epf e) {
        Map<String, Object> m = map();
        m.put("ruleId", e.ruleId());
        m.put("effectiveFrom", e.effectiveFrom());
        m.put("part", e.part());
        m.put("wage", amt(e.wage()));
        m.put("ceiling", amt(e.ceiling()));
        m.put("row", e.row());
        m.put("over", amt(e.over()));
        m.put("upto", e.upto() == null ? null : amt(e.upto()));
        m.put("employer", amt(e.employer()));
        m.put("employee", amt(e.employee()));
        m.put("total", amt(e.total()));
        return m;
    }

    static Map<String, Object> socsoFacts(StatutoryCalculator.Socso s) {
        Map<String, Object> m = map();
        m.put("ruleId", s.ruleId());
        m.put("effectiveFrom", s.effectiveFrom());
        m.put("regime", s.regime());
        m.put("phase", s.phase());
        m.put("category", s.category());
        m.put("wage", amt(s.wage()));
        m.put("ceiling", amt(s.ceiling()));
        m.put("ceilingApplied", s.ceilingApplied());
        m.put("row", s.row());
        m.put("over", amt(s.over()));
        m.put("upto", s.upto() == null ? null : amt(s.upto()));
        m.put("employer", amt(s.employer()));
        m.put("employeeInvalidity", amt(s.employee()));
        return m;
    }

    static Map<String, Object> skbbkFacts(StatutoryCalculator.Skbbk k) {
        Map<String, Object> m = map();
        m.put("applicable", k.applicable());
        m.put("ruleId", k.ruleId());
        m.put("phase", k.phase());
        m.put("row", k.row());
        m.put("employee", amt(k.employee()));
        return m;
    }

    static Map<String, Object> eisFacts(StatutoryCalculator.Eis eis) {
        Map<String, Object> m = map();
        if (eis instanceof StatutoryCalculator.EisApplicable a) {
            m.put("exempt", false);
            m.put("ruleId", a.ruleId());
            m.put("effectiveFrom", a.effectiveFrom());
            m.put("wage", amt(a.wage()));
            m.put("ceiling", amt(a.ceiling()));
            m.put("ceilingApplied", a.ceilingApplied());
            m.put("row", a.row());
            m.put("over", amt(a.over()));
            m.put("upto", a.upto() == null ? null : amt(a.upto()));
            m.put("employer", amt(a.employer()));
            m.put("employee", amt(a.employee()));
        } else {
            StatutoryCalculator.EisExempt x = (StatutoryCalculator.EisExempt) eis;
            m.put("exempt", true);
            m.put("ruleId", x.ruleId());
            m.put("effectiveFrom", x.effectiveFrom());
            m.put("reason", x.reason());
        }
        return m;
    }

    static Map<String, Object> pcb(PcbCalculator.Supported p) {
        Map<String, Object> m = map();
        m.put("ruleId", p.ruleId());
        m.put("effectiveFrom", p.effectiveFrom());
        m.put("specificationId", p.specificationId());
        m.put("category", p.category());
        m.put("individualDeduction", amt(p.individualDeduction()));
        m.put("epfQualifyingLimit", amt(p.epfQualifyingLimit()));
        Map<String, Object> in = map();
        in.put("accumulatedGross", amt(p.facts().accumulatedGross()));
        in.put("accumulatedEpf", amt(p.facts().accumulatedEpf()));
        in.put("accumulatedPcb", amt(p.facts().accumulatedPcb()));
        in.put("currentGross", amt(p.facts().currentGross()));
        in.put("currentEpf", amt(p.facts().currentEpf()));
        m.put("inputs", in);
        m.put("remainingMonths", p.remainingMonths());
        m.put("k1Used", amt(p.k1Used()));
        m.put("k2", new Exact(p.k2()));
        m.put("p", new Exact(p.p()));
        if (p.band() == null) {
            m.put("band", null);
        } else {
            Map<String, Object> b = map();
            b.put("row", p.band().row());
            b.put("over", amt(p.band().over()));
            b.put("upto", p.band().upto() == null ? null : amt(p.band().upto()));
            b.put("m", amt(p.band().m()));
            b.put("rate", new Exact(p.band().rate()));
            b.put("b", amt(p.band().bCategory1And3()));
            m.put("band", b);
        }
        m.put("annualTax", new Exact(p.annualTax()));
        m.put("monthlyNumerator", new Exact(p.monthlyNumerator()));
        m.put("monthlyDivisor", p.monthlyDivisor());
        m.put("monthlyTruncated", new Exact(p.monthlyTruncated()));
        m.put("belowThreshold", p.belowThreshold());
        m.put("pcb", amt(p.pcb()));
        return m;
    }

    static Map<String, Object> totals(EmployeeMonthCalculator.Totals t) {
        Map<String, Object> m = map();
        m.put("basicPayable", amt(t.basicPayable()));
        m.put("overtimePay", amt(t.overtimePay()));
        m.put("gross", amt(t.gross()));
        Map<String, Object> d = map();
        d.put("epf", amt(t.employeeEpf()));
        d.put("socso", amt(t.employeeSocso()));
        d.put("skbbk", amt(t.employeeSkbbk()));
        d.put("eis", amt(t.employeeEis()));
        d.put("eisExempt", t.eisExempt());
        d.put("pcb", amt(t.employeePcb()));
        m.put("employeeDeductions", d);
        m.put("totalDeductions", amt(t.totalDeductions()));
        m.put("netPay", amt(t.netPay()));
        Map<String, Object> e = map();
        e.put("epf", amt(t.employerEpf()));
        e.put("socso", amt(t.employerSocso()));
        e.put("eis", amt(t.employerEis()));
        m.put("employerContributions", e);
        m.put("employerTotal", amt(t.employerTotal()));
        return m;
    }

    // ---- component lines

    static List<Line> lines(EmployeeMonthInputs in, Supported s) {
        List<Line> out = new ArrayList<>();
        EmployeeMonthCalculator.Totals t = s.totals();
        out.add(new Line("BASIC_PAYABLE", "EARNING", t.basicPayable(), basicPay(s.basicPay())));
        out.add(new Line("OVERTIME_PAY", "EARNING", t.overtimePay(), overtime(in.overtimeLines(), s.overtimePay())));
        Map<String, Object> epf = epfFacts(s.statutory().epf());
        out.add(new Line("EPF", "EMPLOYEE", t.employeeEpf(), epf));
        out.add(new Line("EPF", "EMPLOYER", t.employerEpf(), epf));
        Map<String, Object> socso = socsoFacts(s.statutory().socso());
        out.add(new Line("SOCSO", "EMPLOYEE", t.employeeSocso(), socso));
        out.add(new Line("SOCSO", "EMPLOYER", t.employerSocso(), socso));
        out.add(new Line("SKBBK", "EMPLOYEE", t.employeeSkbbk(), skbbkFacts(s.statutory().skbbk())));
        Map<String, Object> eis = eisFacts(s.statutory().eis());
        out.add(new Line("EIS", "EMPLOYEE", t.employeeEis(), eis));
        out.add(new Line("EIS", "EMPLOYER", t.employerEis(), eis));
        out.add(new Line("PCB", "EMPLOYEE", t.employeePcb(), pcb(s.pcb())));
        return out;
    }
}
