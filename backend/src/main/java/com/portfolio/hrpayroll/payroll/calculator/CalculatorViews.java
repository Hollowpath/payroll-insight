package com.portfolio.hrpayroll.payroll.calculator;

import java.util.List;

/** Response shapes (the JSON contract is the TypeScript types in the frontend; nulls are serialized). */
public final class CalculatorViews {
    private CalculatorViews() {}

    public record Defaults(String source, CalculatorScenario scenario, List<Provenance> provenance, List<String> notes) {}

    /** {@code source} is PERSONAL, COMPANY, SYNTHETIC or UNAVAILABLE; {@code field} is a scenario field name. */
    public record Provenance(String field, String label, String source, String note) {}

    public record Line(String key, String label, String amount) {}

    public record Reason(String component, String message) {}

    public record Rule(String scheme, String ruleId) {}

    public record Basis(
            Integer calendarDaysInMonth,
            Integer eligibleCalendarDays,
            Integer scheduledWorkingDays,
            Integer paidWorkingDays,
            Integer annualLeaveDays,
            Integer unpaidWorkingDays,
            Integer overtimeMinutes,
            List<Rule> rules,
            List<String> assumptions) {}

    public record Result(
            String status,
            List<Reason> reasons,
            List<Line> earnings,
            String gross,
            List<Line> deductions,
            String totalDeductions,
            String netPay,
            List<Line> employer,
            String employerContributions,
            String totalEmployerCost,
            Basis basis) {}

    public record Difference(String key, String label, String group, String baseline, String scenario, String change) {}

    public record Comparison(Result baseline, Result scenario, List<Difference> differences) {}

    public record CompareRequest(CalculatorScenario baseline, CalculatorScenario scenario) {}
}
