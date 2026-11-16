package com.portfolio.hrpayroll.payroll;

import java.time.Instant;

public final class PayrollSettingsViews {
    private PayrollSettingsViews() {}

    /**
     * The company payroll settings. {@code status} is {@code NOT_CONFIGURED} (with null fields) until an Admin saves
     * them; a missing configuration is never presented as a default.
     */
    public record SettingsView(String status, String employerName, CompanyJurisdiction workJurisdiction,
                               int payrollYear, Long version, Instant updatedAt) {}

    /**
     * The one 2026 s.60D(2) forfeiture-policy declaration (D-68). {@code status} is {@code NOT_DECLARED},
     * {@code DOES_NOT_APPLY} or {@code APPLIES}; the last makes the company unsupported for payroll (a later step).
     */
    public record ForfeiturePolicyView(int policyYear, String status, Boolean applies, Instant declaredAt) {}
}
