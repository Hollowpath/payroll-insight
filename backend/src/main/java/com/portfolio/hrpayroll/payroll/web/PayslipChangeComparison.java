package com.portfolio.hrpayroll.payroll.web;

import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.ChangeLine;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.MonthRef;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.NetPayChangeView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.OwnPayslipView;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * "Why did my net pay change?": compares two of the caller's own saved payslip views, selected minus comparison, by component code.
 * Pure and read-only. Every difference is exact decimal arithmetic on the saved strings; nothing is recomputed from current data.
 * The wording states which saved amounts differ and never a cause: the saved results do not record why an amount changed.
 */
final class PayslipChangeComparison {
    static final String DIRECTION = "Changes are the selected payslip minus the comparison payslip.";
    static final String SOURCE = "These figures come from your saved payroll results, not from current employee data.";
    static final String NO_CAUSE = "The saved results do not record why an amount changed, so no cause is given.";

    private static final List<String> EARNING_CODES = List.of("basicPayable", "overtimePay");
    private static final Map<String, String> EARNING_LABELS = Map.of("basicPayable", "Basic pay payable", "overtimePay", "Overtime pay");
    private static final List<String> DEDUCTION_CODES = List.of("epf", "socso", "skbbk", "eis", "pcb");
    private static final Map<String, String> DEDUCTION_LABELS = Map.of("epf", "EPF", "socso", "SOCSO", "skbbk", "SKBBK", "eis", "EIS",
            "pcb", "PCB (monthly tax deduction)");

    private PayslipChangeComparison() {}

    static NetPayChangeView compare(OwnPayslipView selected, OwnPayslipView comparison, String sample) {
        List<ChangeLine> components = new ArrayList<>();
        for (String code : EARNING_CODES) add(components, "EARNING", code, EARNING_LABELS.get(code), comparison.earnings().get(code), selected.earnings().get(code));
        for (String code : DEDUCTION_CODES) add(components, "DEDUCTION", code, DEDUCTION_LABELS.get(code), comparison.deductions().get(code), selected.deductions().get(code));
        List<ChangeLine> totals = new ArrayList<>();
        add(totals, "TOTAL", "gross", "Gross pay", comparison.earnings().get("gross"), selected.earnings().get("gross"));
        add(totals, "TOTAL", "totalDeductions", "Total deductions", comparison.totalDeductions(), selected.totalDeductions());
        ChangeLine net = line("NET", "netPay", "Net pay", comparison.netPay(), selected.netPay());
        return new NetPayChangeView(new MonthRef(selected.runId(), selected.wageMonth()), new MonthRef(comparison.runId(), comparison.wageMonth()),
                DIRECTION, SOURCE, explanation(selected, comparison, components, net), components, totals, net, sample);
    }

    private static void add(List<ChangeLine> out, String kind, String code, String label, Object previous, Object current) {
        if (previous == null && current == null) return;
        out.add(line(kind, code, label, previous == null ? null : String.valueOf(previous), current == null ? null : String.valueOf(current)));
    }

    /** A component absent from one month counts as zero for the difference only; its own value stays null (shown as absent). */
    private static ChangeLine line(String kind, String code, String label, String previous, String current) {
        BigDecimal p = previous == null ? BigDecimal.ZERO : new BigDecimal(previous);
        BigDecimal c = current == null ? BigDecimal.ZERO : new BigDecimal(current);
        BigDecimal diff = c.subtract(p);
        if (diff.scale() < 2) diff = diff.setScale(2);
        return new ChangeLine(kind, code, label, previous, current, signed(diff), diff.signum() != 0);
    }

    static String signed(BigDecimal d) {
        return d.signum() > 0 ? "+" + d.toPlainString() : d.toPlainString();
    }

    private static String explanation(OwnPayslipView sel, OwnPayslipView cmp, List<ChangeLine> components, ChangeLine net) {
        StringBuilder t = new StringBuilder();
        BigDecimal netChange = new BigDecimal(net.change());
        if (netChange.signum() == 0) {
            t.append("Your saved net pay is the same in ").append(sel.wageMonth()).append(" and ").append(cmp.wageMonth())
                    .append(" (RM ").append(net.selected()).append(").");
        } else {
            t.append("Your saved net pay is RM ").append(net.selected()).append(" in ").append(sel.wageMonth()).append(" and RM ")
                    .append(net.previous()).append(" in ").append(cmp.wageMonth()).append(": a change of ").append(net.change()).append(" (")
                    .append(netChange.signum() > 0 ? "higher" : "lower").append(" in the selected month).");
        }
        List<String> changed = new ArrayList<>();
        for (ChangeLine l : components) if (l.changed()) changed.add(l.label() + " " + l.change());
        if (changed.isEmpty()) {
            t.append(" No saved earnings or deduction amount differs between the two months.");
        } else {
            t.append(" These saved amounts differ: ").append(String.join("; ", changed)).append(".");
            if (netChange.signum() == 0) t.append(" They offset each other, so net pay did not change.");
        }
        return t.append(' ').append(NO_CAUSE).toString();
    }
}
