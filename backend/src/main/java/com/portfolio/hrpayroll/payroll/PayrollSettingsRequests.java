package com.portfolio.hrpayroll.payroll;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public final class PayrollSettingsRequests {
    private PayrollSettingsRequests() {}

    /** {@code version} is absent when the settings are first created and must equal the current version afterwards. */
    public record SaveSettingsRequest(
            @NotBlank @Size(max = 150) String employerName,
            @NotNull CompanyJurisdiction workJurisdiction,
            Long version) {}

    public record DeclareForfeiturePolicyRequest(@NotNull Boolean applies) {}
}
