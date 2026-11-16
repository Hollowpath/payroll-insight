package com.portfolio.hrpayroll.employee;

import com.portfolio.hrpayroll.employee.Declarations.TaxResidency;
import com.portfolio.hrpayroll.payroll.CompanyJurisdiction;
import com.portfolio.hrpayroll.payroll.ContributionAct;
import com.portfolio.hrpayroll.payroll.TriState;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Read views of the effective-dated payroll declarations. None carries an identity number, contact or bank detail.
 * {@code status} is {@code NOT_DECLARED} (null current entry) when nothing is in force today; "not declared" is never
 * presented as a value. {@code history} lists every declaration, newest effective date first, including future ones.
 */
public final class EmployeeFactsViews {
    private EmployeeFactsViews() {}

    public record JurisdictionEntry(UUID id, LocalDate effectiveFrom, CompanyJurisdiction jurisdiction, String reason,
                                    Instant createdAt) {}

    public record JurisdictionView(UUID employeeId, String status, JurisdictionEntry current,
                                   List<JurisdictionEntry> history) {}

    public record TaxProfileEntry(UUID id, LocalDate effectiveFrom, TaxResidency taxResidency, TriState category1,
                                  TriState priorEmployerIncome, TriState tp1OptionalClaims, TriState zakat,
                                  TriState disability, TriState dependants, TriState benefitsInKind,
                                  TriState livingAccommodation, TriState additionalRemuneration,
                                  TriState specialTaxRegime, String reason, Instant createdAt) {}

    public record TaxProfileView(UUID employeeId, String status, TaxProfileEntry current,
                                 List<TaxProfileEntry> history) {}

    public record ContributionEntry(UUID id, LocalDate effectiveFrom, LocalDate firstContributionDate,
                                    boolean noPriorContribution, String reason, Instant createdAt) {}

    /** One scheme (Act 4 or Act 800): its status today, the entry in force and the full history. */
    public record ContributionActView(ContributionAct act, String status, ContributionEntry current,
                                      List<ContributionEntry> history) {}

    /** Both schemes are always present, so a scheme with no declaration is visibly NOT_DECLARED. */
    public record ContributionHistoryView(UUID employeeId, List<ContributionActView> acts) {}
}
