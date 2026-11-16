package com.portfolio.hrpayroll.payroll.run;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** Response shapes for the Draft payroll endpoints. Only Admin and Payroll Officer ever receive them. */
public final class PayrollRunViews {
    private PayrollRunViews() {}

    public record RunView(UUID id, String wageMonth, String status, LocalDate intendedPaymentDate, Integer currentRevisionNo,
                          long version) {}

    /**
     * What a prepare or calculate call returns and what an idempotency record stores: the run and the revision it created,
     * with its checksum, and no per-employee amount.
     */
    public record RunActionView(RunView run, Integer revisionNo, String payloadChecksum) {}

    /** Whole-run totals of the INCLUDED employees of one revision (never per employee). */
    public record Totals(BigDecimal gross, BigDecimal totalDeductions, BigDecimal netPay, BigDecimal employerTotal) {}

    public record RevisionView(UUID id, int revisionNo, Instant createdAt, String sourceFingerprint, int calculationVersion,
                               int canonicalSchemaVersion, String payloadChecksum, Instant supersededAt, boolean current,
                               int includedEmployees, int blockedEmployees, Totals totals) {}

    public record RevisionsView(RunView run, List<RevisionView> revisions) {}

    public record FieldChange(String field, String a, String b) {}

    /** change is SAME, CHANGED, ADDED (only in b) or REMOVED (only in a). */
    public record EmployeeComparison(UUID employeeId, String employeeNo, String change, List<FieldChange> changes) {}

    public record ComparisonView(RevisionView a, RevisionView b, boolean sameSourceFingerprint, boolean samePayloadChecksum,
                                 List<EmployeeComparison> employees) {}
}
