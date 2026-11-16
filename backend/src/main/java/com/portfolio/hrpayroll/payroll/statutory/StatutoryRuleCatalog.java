package com.portfolio.hrpayroll.payroll.statutory;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Reads the immutable rule-version rows (V10) and verifies every classpath table against them when the application
 * starts: checksum, declared identity, structure, unique identifiers and non-overlapping periods. A failure aborts
 * startup; there is no partial or fallback mode. The runtime role only reads {@code statutory_rule_versions}.
 */
@Component
public class StatutoryRuleCatalog {
    private final StatutoryRules rules;

    public StatutoryRuleCatalog(JdbcTemplate jdbc) {
        List<RuleVersion> versions = jdbc.query(
                "SELECT rule_id, scheme, table_format, regime, effective_from, effective_to, source_title, source_url,"
                        + " source_document_sha256, resource_path, resource_sha256, review_note"
                        + " FROM statutory_rule_versions ORDER BY scheme, effective_from",
                StatutoryRuleCatalog::map);
        if (versions.isEmpty()) {
            throw new IllegalStateException("statutory_rule_versions is empty: no statutory rule version is available");
        }
        this.rules = StatutoryRuleLoader.load(versions, StatutoryRuleLoader.classpathReader(getClass().getClassLoader()));
    }

    public StatutoryRules rules() {
        return rules;
    }

    private static RuleVersion map(ResultSet rs, int rowNum) throws SQLException {
        return new RuleVersion(
                rs.getString("rule_id"),
                RuleVersion.Scheme.valueOf(rs.getString("scheme")),
                RuleVersion.TableFormat.valueOf(rs.getString("table_format")),
                rs.getString("regime"),
                rs.getObject("effective_from", java.time.LocalDate.class),
                rs.getObject("effective_to", java.time.LocalDate.class),
                rs.getString("source_title"),
                rs.getString("source_url"),
                rs.getString("source_document_sha256"),
                rs.getString("resource_path"),
                rs.getString("resource_sha256"),
                rs.getString("review_note"));
    }
}
