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
                                         List<AmountLine> deductions, String gross, String totalDeductions, String netPay, String sample) {}

    /**
     * "Why did my net pay change?" for two of the caller's own Paid months. {@code change} is selected minus comparison, signed, exact
     * decimal; {@code previous} is the comparison month's saved value and {@code selected} the selected month's (null when a month has none).
     */
    public record NetPayChangeView(MonthRef selected, MonthRef comparison, String direction, String source, String explanation,
                                   List<ChangeLine> components, List<ChangeLine> totals, ChangeLine net, String sample) {}

    public record MonthRef(UUID runId, String wageMonth) {}

    public record ChangeLine(String kind, String code, String label, String previous, String selected, String change, boolean changed) {}

    public record AmountLine(String code, String label, String amount) {}
}
