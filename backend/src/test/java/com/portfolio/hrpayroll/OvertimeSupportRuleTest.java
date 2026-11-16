package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.employee.OccupationalClassification;
import com.portfolio.hrpayroll.overtime.OvertimeSupportRule;
import com.portfolio.hrpayroll.overtime.OvertimeSupportRule.Dated;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Pure boundary tests for the effective-date lookup and the support rule (no database). */
class OvertimeSupportRuleTest {
    private static Dated<String> d(String date, String value) {
        return new Dated<>(LocalDate.parse(date), value);
    }

    @Test
    void lookupUsesTheLatestValueOnOrBeforeTheDate() {
        // Deliberately out of order: lookup must not depend on insertion order.
        List<Dated<String>> history = List.of(d("2026-06-01", "C"), d("2026-01-01", "A"), d("2026-03-01", "B"));
        assertThat(OvertimeSupportRule.effective(history, LocalDate.parse("2025-12-31"))).isNull();
        assertThat(OvertimeSupportRule.effective(history, LocalDate.parse("2026-01-01"))).isEqualTo("A"); // on the date
        assertThat(OvertimeSupportRule.effective(history, LocalDate.parse("2026-02-28"))).isEqualTo("A");
        assertThat(OvertimeSupportRule.effective(history, LocalDate.parse("2026-03-01"))).isEqualTo("B");
        assertThat(OvertimeSupportRule.effective(history, LocalDate.parse("2026-05-31"))).isEqualTo("B");
        assertThat(OvertimeSupportRule.effective(history, LocalDate.parse("2026-06-01"))).isEqualTo("C");
        assertThat(OvertimeSupportRule.effective(history, LocalDate.parse("2099-01-01"))).isEqualTo("C");
    }

    @Test
    void emptyHistoryAndFutureOnlyHistoryHaveNoEffectiveValue() {
        assertThat(OvertimeSupportRule.effective(List.<Dated<String>>of(), LocalDate.parse("2026-01-01"))).isNull();
        assertThat(OvertimeSupportRule.effective(List.of(d("2027-01-01", "X")), LocalDate.parse("2026-12-31"))).isNull();
    }

    @Test
    void onlyAStandardNonManualEmployeeAtOrBelowTheThresholdIsSupported() {
        OccupationalClassification standard = OccupationalClassification.STANDARD_NON_MANUAL;
        assertThat(OvertimeSupportRule.supported(standard, new BigDecimal("4000.00"))).isTrue();      // exactly the threshold
        assertThat(OvertimeSupportRule.supported(standard, new BigDecimal("4000"))).isTrue();          // scale does not matter
        assertThat(OvertimeSupportRule.supported(standard, new BigDecimal("3999.99"))).isTrue();
        assertThat(OvertimeSupportRule.supported(standard, new BigDecimal("4000.01"))).isFalse();      // above it
        assertThat(OvertimeSupportRule.supported(standard, null)).isFalse();                           // no salary on that date
        assertThat(OvertimeSupportRule.supported(null, new BigDecimal("3000.00"))).isFalse();          // not declared
        for (OccupationalClassification c : OccupationalClassification.values()) {
            if (c != standard) {
                assertThat(OvertimeSupportRule.supported(c, new BigDecimal("3000.00"))).as(c.name()).isFalse();
            }
        }
    }
}
