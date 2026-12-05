package com.portfolio.hrpayroll.payroll.web;

import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.AmountChange;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.CompanyChangeView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.EmployeeChange;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.EmployeeLine;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.RunDetailView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.RunSide;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * "What changed in this month's company payroll?": compares two runs as {@code PayrollManagementService.detail} displays them (selected
 * minus comparison). Pure and read-only. Differences are exact decimals on the saved amounts. A blocked or absent employee amount stays
 * unavailable: it is never treated as zero, so no change is invented. The wording says which saved amounts differ, never why.
 */
final class RunChangeComparison {
    static final String DIRECTION = "Changes are the selected month minus the comparison month.";
    static final String SOURCE = "These figures come from the saved revision each run page displays (the approved one when there is one, else the current one), "
            + "not from current employee data. Company figures count included employees only.";

    private RunChangeComparison() {}

    static CompanyChangeView compare(RunDetailView selected, RunDetailView comparison, String sample) {
        RunSide s = side(selected), c = side(comparison);
        List<String> warnings = new ArrayList<>();
        for (RunSide x : List.of(s, c)) {
            if (!x.paid()) warnings.add(x.wageMonth() + " is " + x.status() + ", not Paid: its figures may change.");
        }
        List<String> missing = new ArrayList<>();
        for (RunSide x : List.of(s, c)) {
            if (!x.hasSavedRevision()) {
                missing.add(x.wageMonth() + " has a run (" + x.status() + ") but no saved revision yet, so there are no saved figures for it. "
                        + "Nothing is estimated; compare again once it has been calculated.");
            }
        }
        if (!missing.isEmpty()) {
            return new CompanyChangeView(s, c, DIRECTION, SOURCE, sample, false, warnings, missing,
                    "No comparison is shown because a saved revision is missing.", null, null, null, List.of());
        }
        AmountChange gross = amount(selected.run().totals().gross(), comparison.run().totals().gross());
        AmountChange ded = amount(selected.run().totals().totalDeductions(), comparison.run().totals().totalDeductions());
        AmountChange net = amount(selected.run().totals().netPay(), comparison.run().totals().netPay());
        List<EmployeeChange> rows = employees(selected, comparison);
        return new CompanyChangeView(s, c, DIRECTION, SOURCE, sample, true, warnings, List.of(),
                explanation(s, c, gross, ded, net, rows), gross, ded, net, rows);
    }

    private static RunSide side(RunDetailView d) {
        return new RunSide(d.run().wageMonth(), d.run().status(), d.run().displayedRevisionNo(), "PAID".equals(d.run().status()),
                d.run().displayedRevisionNo() != null);
    }

    static AmountChange amount(BigDecimal selected, BigDecimal previous) {
        String change = null;
        if (selected != null && previous != null) {
            BigDecimal d = selected.subtract(previous);
            if (d.scale() < 2) d = d.setScale(2);
            change = PayslipChangeComparison.signed(d);
        }
        return new AmountChange(previous == null ? null : previous.toPlainString(), selected == null ? null : selected.toPlainString(), change);
    }

    private static boolean differs(AmountChange a) {
        return a.change() != null && new BigDecimal(a.change()).signum() != 0;
    }

    private static List<EmployeeChange> employees(RunDetailView selected, RunDetailView comparison) {
        Map<UUID, EmployeeLine> sel = new LinkedHashMap<>(), cmp = new LinkedHashMap<>();
        for (EmployeeLine l : selected.employees()) sel.put(l.employeeId(), l);
        for (EmployeeLine l : comparison.employees()) cmp.put(l.employeeId(), l);
        Map<UUID, Boolean> ids = new LinkedHashMap<>();
        sel.keySet().forEach(id -> ids.put(id, true));
        cmp.keySet().forEach(id -> ids.put(id, true));
        List<EmployeeChange> out = new ArrayList<>();
        for (UUID id : ids.keySet()) {
            EmployeeLine a = sel.get(id), b = cmp.get(id);
            EmployeeLine who = a != null ? a : b;
            String presence = a != null && b != null ? "BOTH" : a != null ? "ADDED" : "REMOVED";
            boolean blocked = (a != null && "BLOCKED".equals(a.status())) || (b != null && "BLOCKED".equals(b.status()));
            String outcome = !presence.equals("BOTH") ? presence : blocked ? "BLOCKED" : "COMPARED";
            // A blocked or absent side contributes no amount at all, so the change is unavailable (null), never a difference from zero.
            AmountChange g = amount(a == null ? null : a.gross(), b == null ? null : b.gross());
            AmountChange d = amount(a == null ? null : a.totalDeductions(), b == null ? null : b.totalDeductions());
            AmountChange n = amount(a == null ? null : a.netPay(), b == null ? null : b.netPay());
            boolean changed = !outcome.equals("COMPARED") || differs(g) || differs(d) || differs(n);
            out.add(new EmployeeChange(id, who.employeeNo(), who.fullName(), presence, outcome, b == null ? null : b.status(), a == null ? null : a.status(),
                    b == null ? null : b.blockedReasonCode(), a == null ? null : a.blockedReasonCode(), g, d, n, changed));
        }
        out.sort(Comparator.comparing(EmployeeChange::employeeNo));
        return out;
    }

    private static String explanation(RunSide s, RunSide c, AmountChange gross, AmountChange ded, AmountChange net, List<EmployeeChange> rows) {
        StringBuilder t = new StringBuilder();
        t.append("Saved company net pay is RM ").append(net.selected()).append(" in ").append(s.wageMonth()).append(" (revision ").append(s.revisionNo())
                .append(") and RM ").append(net.previous()).append(" in ").append(c.wageMonth()).append(" (revision ").append(c.revisionNo()).append("): ")
                .append(differs(net) ? "a change of " + net.change() + "." : "no change.");
        t.append(" Gross pay changed by ").append(gross.change()).append(" and total deductions by ").append(ded.change()).append(".");
        long added = rows.stream().filter(r -> r.outcome().equals("ADDED")).count();
        long removed = rows.stream().filter(r -> r.outcome().equals("REMOVED")).count();
        long blocked = rows.stream().filter(r -> r.outcome().equals("BLOCKED")).count();
        long changed = rows.stream().filter(r -> r.outcome().equals("COMPARED") && r.changed()).count();
        t.append(' ').append(changed).append(changed == 1 ? " employee has" : " employees have").append(" different saved amounts; ")
                .append(added).append(" appear only in ").append(s.wageMonth()).append(", ").append(removed).append(" only in ").append(c.wageMonth())
                .append(", and ").append(blocked).append(blocked == 1 ? " has" : " have").append(" a blocked result, so no change is available for ")
                .append(blocked == 1 ? "it" : "them").append('.');
        return t.append(' ').append(PayslipChangeComparison.NO_CAUSE).toString();
    }
}
