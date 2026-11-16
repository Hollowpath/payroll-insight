package com.portfolio.hrpayroll.employee;

import com.portfolio.hrpayroll.employee.Declarations.TaxResidency;
import com.portfolio.hrpayroll.payroll.CompanyJurisdiction;
import com.portfolio.hrpayroll.payroll.ContributionAct;
import com.portfolio.hrpayroll.payroll.TriState;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;

/**
 * Effective-dated payroll declarations (Admin writes). Every declaration is append-only and carries a reason that is
 * stored trimmed. Every tax item must be sent explicitly (NOT_DECLARED is a stated unknown); nothing is defaulted.
 */
public final class EmployeeFactsRequests {
    private EmployeeFactsRequests() {}

    public record DeclareJurisdictionRequest(
            @NotNull CompanyJurisdiction jurisdiction,
            @NotNull LocalDate effectiveFrom,
            @NotBlank @Size(max = 200) String reason) {}

    public record DeclareTaxProfileRequest(
            @NotNull LocalDate effectiveFrom,
            @NotNull TaxResidency taxResidency,
            @NotNull TriState category1,
            @NotNull TriState priorEmployerIncome,
            @NotNull TriState tp1OptionalClaims,
            @NotNull TriState zakat,
            @NotNull TriState disability,
            @NotNull TriState dependants,
            @NotNull TriState benefitsInKind,
            @NotNull TriState livingAccommodation,
            @NotNull TriState additionalRemuneration,
            @NotNull TriState specialTaxRegime,
            @NotBlank @Size(max = 200) String reason) {}

    /** Exactly one of a first-contribution date or the explicit no-prior-contribution state (D-53). */
    public record DeclareContributionHistoryRequest(
            @NotNull ContributionAct act,
            @NotNull LocalDate effectiveFrom,
            LocalDate firstContributionDate,
            @NotNull Boolean noPriorContribution,
            @NotBlank @Size(max = 200) String reason) {}
}
