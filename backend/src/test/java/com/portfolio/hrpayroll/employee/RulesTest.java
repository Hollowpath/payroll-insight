package com.portfolio.hrpayroll.employee;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.employee.Declarations.Dependants;
import com.portfolio.hrpayroll.employee.Declarations.MaritalStatus;
import com.portfolio.hrpayroll.employee.Declarations.PayrollSupport;
import com.portfolio.hrpayroll.employee.Declarations.TaxDeclarations;
import com.portfolio.hrpayroll.employee.Declarations.TaxResidency;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class RulesTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 9);

    @Test
    void eighteenthBirthdayIsTheEarliestJoinDate() {
        LocalDate dob = LocalDate.of(2000, 5, 20);
        assertThat(EligibilityRules.validateEmployment(dob, LocalDate.of(2018, 5, 20), null, TODAY)).isEmpty();
        assertThat(EligibilityRules.validateEmployment(dob, LocalDate.of(2018, 5, 19), null, TODAY)).containsKey("joinDate");
    }

    @Test
    void entireSixtiethBirthdayMonthOnwardIsUnsupported() {
        LocalDate dob = LocalDate.of(1965, 6, 30);
        assertThat(EligibilityRules.validateEmployment(dob, LocalDate.of(2025, 5, 31), null, TODAY)).isEmpty();
        assertThat(EligibilityRules.validateEmployment(dob, LocalDate.of(2025, 6, 1), null, TODAY)).containsKey("joinDate");
        assertThat(EligibilityRules.validateEmployment(dob, LocalDate.of(2026, 1, 1), null, TODAY)).containsKey("joinDate");
    }

    @Test
    void lastWorkingDayCannotPrecedeJoinDate() {
        LocalDate dob = LocalDate.of(1990, 1, 1);
        assertThat(EligibilityRules.validateEmployment(dob, LocalDate.of(2025, 3, 3), LocalDate.of(2025, 3, 2), TODAY))
                .containsKey("lastWorkingDay");
        assertThat(EligibilityRules.validateEmployment(dob, LocalDate.of(2025, 3, 3), LocalDate.of(2025, 3, 3), TODAY)).isEmpty();
    }

    @Test
    void identityNumbersNormaliseToTwelveDigitsOrNull() {
        assertThat(EligibilityRules.normalizeIdentityNumber("000000-00-1234")).isEqualTo("000000001234");
        assertThat(EligibilityRules.normalizeIdentityNumber("000000 00 1234")).isEqualTo("000000001234");
        assertThat(EligibilityRules.normalizeIdentityNumber("12345")).isNull();
        assertThat(EligibilityRules.normalizeIdentityNumber("00000000123A")).isNull();
        assertThat(EligibilityRules.normalizeIdentityNumber(null)).isNull();
    }

    @Test
    void maskingKeepsOnlyTheLastFourDigits() {
        assertThat(Masking.identityNumber("000000001234")).isEqualTo("********1234");
        assertThat(Masking.identityNumber(null)).isEqualTo("********");
    }

    @Test
    void notDeclaredIsIncompleteAndNeverTreatedAsNone() {
        var none = Declarations.assess(new TaxDeclarations(null, null, null));
        assertThat(none.status()).isEqualTo(PayrollSupport.INCOMPLETE);
        assertThat(none.reasons()).hasSize(3);
        var partial = Declarations.assess(new TaxDeclarations(TaxResidency.RESIDENT, MaritalStatus.SINGLE, null));
        assertThat(partial.status()).isEqualTo(PayrollSupport.INCOMPLETE);
    }

    @Test
    void onlyResidentSingleNoDependantsIsInsideTheStartingProfile() {
        assertThat(Declarations.assess(new TaxDeclarations(TaxResidency.RESIDENT, MaritalStatus.SINGLE, Dependants.NONE)).status())
                .isEqualTo(PayrollSupport.SUPPORTED);
        assertThat(Declarations.assess(new TaxDeclarations(TaxResidency.NOT_RESIDENT, MaritalStatus.SINGLE, Dependants.NONE)).status())
                .isEqualTo(PayrollSupport.UNSUPPORTED);
        assertThat(Declarations.assess(new TaxDeclarations(TaxResidency.RESIDENT, MaritalStatus.NOT_SINGLE, Dependants.NONE)).status())
                .isEqualTo(PayrollSupport.UNSUPPORTED);
        assertThat(Declarations.assess(new TaxDeclarations(TaxResidency.RESIDENT, MaritalStatus.SINGLE, Dependants.ONE_OR_MORE)).status())
                .isEqualTo(PayrollSupport.UNSUPPORTED);
    }
}
