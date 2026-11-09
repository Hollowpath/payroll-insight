package com.portfolio.hrpayroll.employee;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.ArrayList;
import java.util.List;

/**
 * Tax-profile declarations. These only record what was declared. They are NOT a tax calculation and NOT a payroll
 * eligibility ruling: the supported starting profile (resident, single, no dependants) is an owner decision, and the
 * further inputs needed to make PCB/MTD supportable are still unresolved (see planning decisions D-7, D-24).
 * NOT_DECLARED is never treated as "none".
 */
public final class Declarations {
    private Declarations() {}

    public enum TaxResidency { RESIDENT, NOT_RESIDENT, NOT_DECLARED }

    public enum MaritalStatus { SINGLE, NOT_SINGLE, NOT_DECLARED }

    public enum Dependants { NONE, ONE_OR_MORE, NOT_DECLARED }

    @Schema(description = "Whether the declared tax profile falls inside the starting supported profile. "
            + "UNSUPPORTED and INCOMPLETE profiles must block payroll in a later phase; this is a flag, not a ruling.")
    public enum PayrollSupport { SUPPORTED, UNSUPPORTED, INCOMPLETE }

    public record TaxDeclarations(TaxResidency taxResidency, MaritalStatus maritalStatus, Dependants dependants) {
        public TaxDeclarations {
            taxResidency = taxResidency == null ? TaxResidency.NOT_DECLARED : taxResidency;
            maritalStatus = maritalStatus == null ? MaritalStatus.NOT_DECLARED : maritalStatus;
            dependants = dependants == null ? Dependants.NOT_DECLARED : dependants;
        }
    }

    public record SupportAssessment(PayrollSupport status, List<String> reasons) {}

    public static SupportAssessment assess(TaxDeclarations d) {
        List<String> missing = new ArrayList<>();
        if (d.taxResidency() == TaxResidency.NOT_DECLARED) missing.add("Tax residency is not declared");
        if (d.maritalStatus() == MaritalStatus.NOT_DECLARED) missing.add("Marital status is not declared");
        if (d.dependants() == Dependants.NOT_DECLARED) missing.add("Dependants are not declared");
        if (!missing.isEmpty()) {
            return new SupportAssessment(PayrollSupport.INCOMPLETE, missing);
        }
        List<String> outside = new ArrayList<>();
        if (d.taxResidency() != TaxResidency.RESIDENT) outside.add("Not a tax resident: outside the supported profile");
        if (d.maritalStatus() != MaritalStatus.SINGLE) outside.add("Not single: outside the supported profile");
        if (d.dependants() != Dependants.NONE) outside.add("Has dependants: outside the supported profile");
        if (!outside.isEmpty()) {
            return new SupportAssessment(PayrollSupport.UNSUPPORTED, outside);
        }
        return new SupportAssessment(PayrollSupport.SUPPORTED, List.of());
    }
}
