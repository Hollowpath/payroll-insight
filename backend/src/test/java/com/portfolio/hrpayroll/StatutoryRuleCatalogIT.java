package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.portfolio.hrpayroll.payroll.calc.ContributionHistory;
import com.portfolio.hrpayroll.payroll.calc.StatutoryCalculator;
import com.portfolio.hrpayroll.payroll.calc.StatutoryCalculator.Facts;
import com.portfolio.hrpayroll.payroll.calc.StatutoryCalculator.Supported;
import com.portfolio.hrpayroll.payroll.statutory.RuleVersion;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryRuleCatalog;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryRuleLoader;
import com.portfolio.hrpayroll.payroll.statutory.TestRules;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;

/**
 * V10 against PostgreSQL: the seeded reference rows, their agreement with the classpath resources (the application only
 * starts if every checksum and table verifies), immutability, and the read-only runtime role. The table is reference
 * data and is deliberately not part of the test truncation.
 */
class StatutoryRuleCatalogIT extends IntegrationTestBase {
    @Autowired StatutoryRuleCatalog catalog;

    static final String INSERT = "INSERT INTO statutory_rule_versions (rule_id, scheme, table_format, regime, effective_from, "
            + "effective_to, source_title, source_url, source_document_sha256, resource_path, resource_sha256, review_note) "
            + "VALUES (?, ?, ?, 'R', ?::date, ?::date, 't', 'u', NULL, ?, ?, 'n')";

    @Test
    void theFourReviewedVersionsAreSeededAndTheCatalogVerifiedThem() {
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM statutory_rule_versions", Long.class)).isEqualTo(5);
        List<RuleVersion> versions = catalog.rules().versions();
        assertThat(versions).extracting(RuleVersion::ruleId).containsExactlyInAnyOrder(
                "EPF_THIRD_SCHEDULE_PART_A_2025_10", "ACT4_PRE_SKBBK_2024_10", "ACT4_A1788_FIRST_PHASE_2026_06",
                "EIS_ACT800_SECOND_SCHEDULE_2024_10", "PCB_MTD_2026_TABLE_1");
        for (RuleVersion v : versions) {
            assertThat(v.resourceSha256()).isEqualTo(TestRules.sha(v.resourcePath()));
        }
        Map<String, Object> pre = OWNER_JDBC.queryForMap(
                "SELECT effective_from, effective_to FROM statutory_rule_versions WHERE rule_id = 'ACT4_PRE_SKBBK_2024_10'");
        assertThat(pre.get("effective_from").toString()).isEqualTo("2024-10-01");
        assertThat(pre.get("effective_to").toString()).isEqualTo("2026-05-31");
        // The retained source documents' hashes are recorded for the two documents held locally.
        assertThat(OWNER_JDBC.queryForObject("SELECT source_document_sha256 FROM statutory_rule_versions WHERE scheme = 'EPF'", String.class))
                .isEqualTo("c4904e44f0cb15a251a59e4f34c11a1ededa0868b962b2ebd9b81270285358b1");
    }

    @Test
    void theCatalogRulesDriveTheCalculatorEndToEnd() {
        Supported s = (Supported) StatutoryCalculator.calculate(catalog.rules(), new Facts(YearMonth.of(2026, 6),
                LocalDate.of(1990, 1, 1), LocalDate.of(2020, 1, 1), new BigDecimal("2600.00"), new BigDecimal("0.00"),
                ContributionHistory.unknown(), ContributionHistory.unknown()));
        assertThat(s.epf().employee()).isEqualByComparingTo("286.00");
        assertThat(s.skbbk().employee()).isEqualByComparingTo("19.15");
    }

    @Test
    void theRuntimeRoleCanOnlyReadTheReferenceTable() {
        assertThat(OWNER_JDBC.queryForObject("SELECT has_table_privilege('hrpayroll_app', 'statutory_rule_versions', 'SELECT')",
                Boolean.class)).isTrue();
        for (String priv : List.of("INSERT", "UPDATE", "DELETE", "TRUNCATE", "REFERENCES", "TRIGGER")) {
            assertThat(OWNER_JDBC.queryForObject("SELECT has_table_privilege('hrpayroll_app', 'statutory_rule_versions', '"
                    + priv + "')", Boolean.class)).as(priv).isFalse();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM statutory_rule_versions", Long.class)).isEqualTo(5);
        assertThrows(DataAccessException.class, () -> jdbc.execute("UPDATE statutory_rule_versions SET regime = 'X'"));
        assertThrows(DataAccessException.class, () -> jdbc.execute("DELETE FROM statutory_rule_versions"));
    }

    @Test
    void rowsAreImmutableEvenForTheOwnerAndSurviveTheTestReset() {
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.execute("UPDATE statutory_rule_versions SET review_note = 'x'"));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.execute("DELETE FROM statutory_rule_versions"));
        // resetDatabase() ran before this test and the reference rows are still there.
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM statutory_rule_versions", Long.class)).isEqualTo(5);
    }

    @Test
    void constraintsRefuseMalformedMetadata() {
        String sha = "a".repeat(64);
        String p = "statutory/new-table.csv";
        // Duplicate scheme and effective month; mid-month start; period end not a month end; unknown scheme or format;
        // malformed checksum; resource path outside statutory/.
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(INSERT, "EIS_DUP", "EIS", "EIS_ACT800", "2024-10-01", null, p, sha));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(INSERT, "EIS_MID", "EIS", "EIS_ACT800", "2030-01-15", null, p, sha));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(INSERT, "EIS_END", "EIS", "EIS_ACT800", "2030-01-01", "2030-03-30", p, sha));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(INSERT, "X_SCHEME", "XYZ", "EIS_ACT800", "2030-01-01", null, p, sha));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(INSERT, "X_FORMAT", "EIS", "PCB_TABLE", "2030-01-01", null, p, sha));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(INSERT, "X_SHA", "EIS", "EIS_ACT800", "2030-01-01", null, p, "XYZ"));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(INSERT, "X_PATH", "EIS", "EIS_ACT800", "2030-01-01", null, "other/x.csv", sha));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(INSERT, "x_lower", "EIS", "EIS_ACT800", "2030-01-01", null, p, sha));
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM statutory_rule_versions", Long.class)).isEqualTo(5);
    }

    @Test
    void theLoaderRefusesARowWhoseResourceNoLongerMatches() {
        RuleVersion stale = new RuleVersion("EIS_ACT800_SECOND_SCHEDULE_2024_10", RuleVersion.Scheme.EIS,
                RuleVersion.TableFormat.EIS_ACT800, "R", LocalDate.of(2024, 10, 1), null, "t", "u", null,
                "statutory/eis-act800-2024-10.csv", "b".repeat(64), "n");
        assertThrows(RuntimeException.class, () -> StatutoryRuleLoader.load(List.of(stale),
                StatutoryRuleLoader.classpathReader(getClass().getClassLoader())));
    }
}
