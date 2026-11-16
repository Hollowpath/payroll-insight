package com.portfolio.hrpayroll.payroll.run;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** Response shapes for the payroll lifecycle endpoints. Only Admin and Payroll Officer receive them. */
public final class PayrollLifecycleViews {
    private PayrollLifecycleViews() {}

    /** One readiness check. {@code employees} lists the employees a failing check is about (empty for run-level checks). */
    public record Check(String code, boolean ok, String message, List<UUID> employees) {}

    public record ReadinessView(String month, boolean ready, String runStatus, Instant submissionOpensAt,
                                Instant windowClosesAt, LocalDate registerDeadline, List<Check> checks) {}

    public record DeclarationView(String kind, String role, UUID revisionId, Instant declaredAt) {}

    public record ReasonRequest(String reason) {}

    public record ApproveRequest(Integer reviewedRevisionNo) {}

    public record PaymentRequest(LocalDate actualPaymentDate, String reference) {}
}
