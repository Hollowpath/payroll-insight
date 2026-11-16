package com.portfolio.hrpayroll.payroll;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException;
import com.portfolio.hrpayroll.leave.HolidayService;
import com.portfolio.hrpayroll.payroll.PayrollSettingsRequests.SaveSettingsRequest;
import com.portfolio.hrpayroll.payroll.PayrollSettingsViews.ForfeiturePolicyView;
import com.portfolio.hrpayroll.payroll.PayrollSettingsViews.SettingsView;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Company payroll settings (employer name and the one work jurisdiction, D-59) and the one immutable 2026 s.60D(2)
 * forfeiture-policy declaration (D-68). Authorization is enforced by the controller.
 *
 * <p>Locking: a settings write takes the exclusive calendar advisory lock first (company configuration and the calendar
 * share one lock order, see the payroll plan, section 5.1) and then the settings row. Changing the employer name or the
 * jurisdiction is refused (409, nothing changed) while any calendar year completed under the D-60 rules exists; the
 * Admin reopens that year first. Refusing the change once a payroll run exists is deferred: the payroll tables do not
 * exist yet. The audit row is written in the same transaction, so an audit failure rolls the change back.
 */
@Service
public class PayrollSettingsService {
    public static final int PAYROLL_YEAR = 2026;
    static final UUID SETTINGS_TARGET = UUID.nameUUIDFromBytes("company-payroll-settings".getBytes(StandardCharsets.UTF_8));
    static final UUID POLICY_TARGET = UUID.nameUUIDFromBytes(
            ("company-forfeiture-policy-" + PAYROLL_YEAR).getBytes(StandardCharsets.UTF_8));
    private static final String TARGET_TYPE = "COMPANY";

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final Clock clock;
    private final com.portfolio.hrpayroll.leave.PayrollMonthGuard monthGuard;

    public PayrollSettingsService(JdbcClient jdbc, AuditService audit, Clock clock,
                                  com.portfolio.hrpayroll.leave.PayrollMonthGuard monthGuard) {
        this.monthGuard = monthGuard;
        this.jdbc = jdbc;
        this.audit = audit;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public SettingsView settings() {
        return load().orElse(new SettingsView("NOT_CONFIGURED", null, null, PAYROLL_YEAR, null, null));
    }

    @Transactional
    public SettingsView save(SaveSettingsRequest r, Actor actor) {
        String employer = r.employerName() == null ? "" : r.employerName().trim();
        Map<String, String> errors = new LinkedHashMap<>();
        if (employer.isEmpty()) {
            errors.put("employerName", "An employer name is required.");
        } else if (employer.length() > 150) {
            errors.put("employerName", "Use at most 150 characters.");
        }
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }
        // 1. exclusive calendar lock (company configuration and calendar writes are serialized), 2. the settings row.
        jdbc.sql("select count(*) from (select pg_advisory_xact_lock(:k)) s")
                .param("k", HolidayService.CALENDAR_LOCK_KEY).query(Long.class).single();
        Optional<Row> current = jdbc.sql("select employer_name, work_jurisdiction, version from company_payroll_settings "
                        + "where id = 1 for update")
                .query((rs, n) -> new Row(rs.getString(1), rs.getString(2), rs.getLong(3))).optional();
        Instant now = Instant.now(clock);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("employerName", employer);
        summary.put("workJurisdiction", r.workJurisdiction().name());
        if (current.isEmpty()) {
            if (r.version() != null) {
                throw new ConflictException("The settings do not exist yet. Save them without a version.",
                        Map.of("version", "Omit the version when creating the settings."));
            }
            try {
                jdbc.sql("insert into company_payroll_settings (id, employer_name, work_jurisdiction, payroll_year, "
                                + "version, created_at, updated_at, updated_by) "
                                + "values (1, :n, :j, :y, 0, :t, :t, :u)")
                        .param("n", employer).param("j", r.workJurisdiction().name()).param("y", PAYROLL_YEAR)
                        .param("t", Timestamp.from(now)).param("u", actor.userId(), Types.OTHER).update();
            } catch (DataIntegrityViolationException e) {
                throw new ConflictException("The settings were created by someone else. Refresh and try again.");
            }
            summary.put("created", true);
        } else {
            Row row = current.get();
            if (r.version() == null || r.version() != row.version()) {
                throw new ConflictException("The settings changed since you loaded them. Refresh and try again.",
                        Map.of("version", "The settings changed. Refresh."));
            }
            boolean changes = !employer.equals(row.employerName()) || !r.workJurisdiction().name().equals(row.jurisdiction());
            if (changes && jdbc.sql("select count(*) from holiday_calendar_year where completion_rules_version is not null")
                    .query(Long.class).single() > 0) {
                throw new ConflictException("The employer name and the company jurisdiction cannot be changed while a "
                        + "holiday calendar completed under the D-60 rules exists. Reopen that calendar year first.");
            }
            if (changes) {
                // The payroll month guard (plan 5.3), after the calendar lock and the settings row lock: the employer name and
                // the jurisdiction are inputs of every month, so a Submitted, Approved or Paid month refuses the change.
                monthGuard.assertMonthsOpen(com.portfolio.hrpayroll.payroll.run.PayrollMonths.wholeYear(),
                        com.portfolio.hrpayroll.leave.PayrollMonthGuard.Change.SETTINGS_CHANGE);
            }
            jdbc.sql("update company_payroll_settings set employer_name = :n, work_jurisdiction = :j, "
                            + "version = version + 1, updated_at = :t, updated_by = :u where id = 1")
                    .param("n", employer).param("j", r.workJurisdiction().name())
                    .param("t", Timestamp.from(now)).param("u", actor.userId(), Types.OTHER).update();
            summary.put("created", false);
            summary.put("previousEmployerName", row.employerName());
            summary.put("previousWorkJurisdiction", row.jurisdiction());
        }
        audit.record(actor, "PAYROLL_SETTINGS_SAVED", TARGET_TYPE, SETTINGS_TARGET, summary);
        return load().orElseThrow();
    }

    @Transactional(readOnly = true)
    public ForfeiturePolicyView forfeiturePolicy() {
        return jdbc.sql("select applies, declared_at from company_forfeiture_policy where policy_year = :y")
                .param("y", PAYROLL_YEAR)
                .query((rs, n) -> policyView(rs.getBoolean(1), rs.getTimestamp(2).toInstant())).optional()
                .orElse(new ForfeiturePolicyView(PAYROLL_YEAR, "NOT_DECLARED", null, null));
    }

    /** One immutable declaration per year: a second one (same or opposite value) is a conflict (D-68). */
    @Transactional
    public ForfeiturePolicyView declareForfeiturePolicy(boolean applies, Actor actor) {
        Instant now = Instant.now(clock);
        try {
            jdbc.sql("insert into company_forfeiture_policy (policy_year, applies, declared_by, declared_at) "
                            + "values (:y, :a, :u, :t)")
                    .param("y", PAYROLL_YEAR).param("a", applies).param("u", actor.userId(), Types.OTHER)
                    .param("t", Timestamp.from(now)).update();
        } catch (DataIntegrityViolationException e) {
            throw new ConflictException("The " + PAYROLL_YEAR + " forfeiture policy is already declared and cannot be "
                    + "changed.");
        }
        audit.record(actor, "FORFEITURE_POLICY_DECLARED", TARGET_TYPE, POLICY_TARGET,
                Map.of("policyYear", PAYROLL_YEAR, "applies", applies));
        return policyView(applies, now);
    }

    private static ForfeiturePolicyView policyView(boolean applies, Instant declaredAt) {
        return new ForfeiturePolicyView(PAYROLL_YEAR, applies ? "APPLIES" : "DOES_NOT_APPLY", applies, declaredAt);
    }

    private Optional<SettingsView> load() {
        return jdbc.sql("select employer_name, work_jurisdiction, payroll_year, version, updated_at "
                        + "from company_payroll_settings where id = 1")
                .query((rs, n) -> new SettingsView("CONFIGURED", rs.getString(1),
                        CompanyJurisdiction.valueOf(rs.getString(2)), rs.getInt(3), rs.getLong(4),
                        rs.getTimestamp(5).toInstant())).optional();
    }

    private record Row(String employerName, String jurisdiction, long version) {}
}
