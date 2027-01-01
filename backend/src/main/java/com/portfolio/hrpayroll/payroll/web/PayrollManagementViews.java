package com.portfolio.hrpayroll.payroll.web;

import com.portfolio.hrpayroll.payroll.run.PayrollRunViews.Totals;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** Response shapes for the payroll management views (Admin and Payroll Officer) and the Employee's own Paid-only API. */
public final class PayrollManagementViews {
    private PayrollManagementViews() {}

    /**
     * One run. {@code displayedRevisionNo} is the approved revision when there is one, else the current one. The totals are
     * whole-run sums of the displayed revision's INCLUDED employees.
     */
    public record RunSummary(UUID id, String wageMonth, String status, LocalDate intendedPaymentDate, Integer displayedRevisionNo,
                             long includedEmployees, long blockedEmployees, Totals totals, Instant submittedAt, Instant approvedAt,
                             Instant paidAt, LocalDate actualPaymentDate, boolean registerOverdue, boolean hasActiveRegisterRecord,
                             String blockedReason, boolean csvAvailable) {}

    public record RunListView(List<RunSummary> runs) {}

    /** A BLOCKED employee has a reason code and no amount. */
    public record EmployeeLine(UUID employeeId, String employeeNo, String fullName, String status, String blockedReasonCode,
                               BigDecimal gross, BigDecimal totalDeductions, BigDecimal netPay, BigDecimal employerTotal) {}

    public record RunDetailView(RunSummary run, List<EmployeeLine> employees) {}

    public record ComponentView(String code, String side, BigDecimal amount, JsonNode facts) {}

    /**
     * One employee of one run. {@code employeeNo}, {@code fullName} and {@code identitySuffix} are the immutable snapshot
     * values of the displayed revision (what the payslip and the register print); they never change when the live employee
     * record does. {@code currentIdentityNumber} is a separate, explicitly current-profile field read from the live employee
     * record: the Admin gets the full number (D-20), the Officer a masked one. {@code result} is the calculated result
     * exactly as the revision stored it, and {@code components} are the normalized lines.
     */
    public record EmployeeBreakdownView(UUID runId, String wageMonth, String runStatus, int revisionNo, UUID employeeId, String employeeNo,
                                        String fullName, String identitySuffix, String currentIdentityNumber, Map<String, Object> result,
                                        List<ComponentView> components) {}

    /** The Employee's own list: Paid months only; {@code documentStatus} is PENDING until the PDF is issued, then READY. */
    public record OwnPayslipSummary(UUID runId, String wageMonth, LocalDate actualPaymentDate, BigDecimal gross, BigDecimal totalDeductions,
                                    BigDecimal netPay, String documentStatus) {}

    public record OwnPayslipList(List<OwnPayslipSummary> payslips) {}

    /**
     * The Employee's own Paid month (D-70): employer, identity as printed, the day counts and proration, earnings, every
     * deduction, net pay and the informational employer section. Rule identifiers and calculation intermediates stay in the
     * internal snapshot (D-75).
     */
    public record OwnPayslipView(UUID runId, String wageMonth, LocalDate actualPaymentDate, String employerName, String employeeNo,
                                 String fullName, String identitySuffix, Map<String, Object> dayCounts, Map<String, Object> earnings,
                                 Map<String, Object> deductions, String totalDeductions, String netPay,
                                 Map<String, Object> employerContributionsInformational) {}

    /**
     * The guided "Explain my pay" answer for one of the caller's own Paid months. Only what the explanation needs: no identity, employer
     * section, day counts or intermediates. Every amount is the saved decimal string, exactly as the approved revision stored it.
     * {@code earnings} and {@code deductions} are the saved lines in display order; {@code sample} is the fixed no-model label.
     */
    public record PayslipExplanationView(UUID runId, String wageMonth, String status, String explanation, List<AmountLine> earnings,
                                         List<AmountLine> deductions, String gross, String totalDeductions, String netPay, String sample,
                                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                                         List<ExplanationStatement> statements,
                                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                                         String jobState,
                                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                                         List<ExplanationStatement> insights,
                                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
                                         List<String> changes) {
        /** Without the "what changed" sentences; {@link #withChanges} adds them. */
        public PayslipExplanationView(UUID runId, String wageMonth, String status, String explanation, List<AmountLine> earnings,
                                      List<AmountLine> deductions, String gross, String totalDeductions, String netPay, String sample,
                                      List<ExplanationStatement> statements, String jobState, List<ExplanationStatement> insights) {
            this(runId, wageMonth, status, explanation, earnings, deductions, gross, totalDeductions, netPay, sample, statements, jobState,
                    insights, null);
        }

        public PayslipExplanationView withChanges(List<String> list) {
            return new PayslipExplanationView(runId, wageMonth, status, explanation, earnings, deductions, gross, totalDeductions, netPay, sample,
                    statements, jobState, insights, list);
        }

        /** The saved breakdown: exactly the default answer, with no provider output (the {@code statements} field is absent from the JSON). */
        public PayslipExplanationView(UUID runId, String wageMonth, String status, String explanation, List<AmountLine> earnings,
                                      List<AmountLine> deductions, String gross, String totalDeductions, String netPay, String sample) {
            this(runId, wageMonth, status, explanation, earnings, deductions, gross, totalDeductions, netPay, sample, null, null, null);
        }

        /** The 12-component form used before {@code insights} existed: no insights. */
        public PayslipExplanationView(UUID runId, String wageMonth, String status, String explanation, List<AmountLine> earnings,
                                      List<AmountLine> deductions, String gross, String totalDeductions, String netPay, String sample,
                                      List<ExplanationStatement> statements, String jobState) {
            this(runId, wageMonth, status, explanation, earnings, deductions, gross, totalDeductions, netPay, sample, statements, jobState, null);
        }

        public PayslipExplanationView withJobState(String state) {
            return new PayslipExplanationView(runId, wageMonth, status, explanation, earnings, deductions, gross, totalDeductions, netPay, sample,
                    statements, state, insights, changes);
        }

        /** The deterministic statements the server wrote from the saved result (see {@link PayslipInsights}); never provider output. */
        public PayslipExplanationView withInsights(List<ExplanationStatement> list) {
            return new PayslipExplanationView(runId, wageMonth, status, explanation, earnings, deductions, gross, totalDeductions, netPay, sample,
                    statements, jobState, list == null || list.isEmpty() ? null : List.copyOf(list), changes);
        }
    }

    /** One accepted statement: its approved type, the sentence the server rendered, and the authorized evidence it cites. */
    public record ExplanationStatement(String type, String text, List<EvidenceRef> evidence) {}

    /**
     * A cited saved figure: the approved evidence id, its fixed label, the exact saved value and a link the server resolved from the authorized
     * payslip. {@code unit} says what the value is and is never guessed from it: MYR (an amount of money), DAYS, MINUTES or COUNT.
     */
    public record EvidenceRef(String id, String label, String amount, String link, String unit) {
        /** A money figure (every reference made before units existed). */
        public EvidenceRef(String id, String label, String amount, String link) {
            this(id, label, amount, link, "MYR");
        }
    }

    /**
     * "Why did my net pay change?" for two of the caller's own Paid months. {@code change} is selected minus comparison, signed, exact
     * decimal; {@code previous} is the comparison month's saved value and {@code selected} the selected month's (null when a month has none).
     */
    public record NetPayChangeView(MonthRef selected, MonthRef comparison, String direction, String source, String explanation,
                                   List<ChangeLine> components, List<ChangeLine> totals, ChangeLine net, String sample) {}

    public record MonthRef(UUID runId, String wageMonth) {}

    public record ChangeLine(String kind, String code, String label, String previous, String selected, String change, boolean changed) {}

    public record AmountLine(String code, String label, String amount) {}

    /** One side of a company comparison: the month, the run status and the displayed revision (approved when there is one, else current). */
    public record RunSide(String wageMonth, String status, Integer revisionNo, boolean paid, boolean hasSavedRevision) {}

    /** An exact amount pair; {@code change} (selected minus comparison, signed) is null whenever either amount is unavailable. */
    public record AmountChange(String previous, String selected, String change) {}

    /**
     * One employee matched by employee id across the two displayed revisions. {@code presence}: BOTH, ADDED (only in the selected month) or
     * REMOVED (only in the comparison month). {@code outcome}: COMPARED, ADDED, REMOVED or BLOCKED (a blocked result on either side: no
     * amount, no change). A side's status is null when the employee is not in that run, INCLUDED or BLOCKED otherwise.
     */
    public record EmployeeChange(UUID employeeId, String employeeNo, String fullName, String presence, String outcome, String comparisonStatus,
                                 String selectedStatus, String comparisonBlockedReason, String selectedBlockedReason, AmountChange gross,
                                 AmountChange totalDeductions, AmountChange netPay, boolean changed) {}

    /**
     * "What changed in this month's company payroll?" (Admin and Payroll Officer). When either run has no saved revision, {@code comparable}
     * is false, {@code missing} says what is missing, and there are no figures or employee rows: nothing is estimated.
     */
    public record CompanyChangeView(RunSide selected, RunSide comparison, String direction, String source, String sample, boolean comparable,
                                    List<String> warnings, List<String> missing, String explanation, AmountChange gross,
                                    AmountChange totalDeductions, AmountChange netPay, List<EmployeeChange> employees) {}
}
