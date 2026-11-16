package com.portfolio.hrpayroll.payroll.run;

import com.portfolio.hrpayroll.payroll.run.CanonicalJson.Amount;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read-only: the source facts of plan section 2.1 that the calculators do not consume but a revision must preserve and
 * the freshness fingerprint must cover (identity as printed on the payslip, classification, work jurisdiction, the full
 * tax and contribution declarations, the identifiers behind overtime lines, leave requests with per-month counted days,
 * substitute-day entitlements, the company calendar for the year with types, replacement links and completion record,
 * company settings and the forfeiture policy). Every value is a canonical-JSON-typed tree; nothing is calculated here.
 */
@Service
class PayrollEvidenceReader {
    private final JdbcClient jdbc;

    PayrollEvidenceReader(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static LocalDate date(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, LocalDate.class);
    }

    @Transactional(readOnly = true)
    Map<String, Object> company() {
        return jdbc.sql("select employer_name, work_jurisdiction, payroll_year, version from company_payroll_settings where id = 1")
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("employerName", rs.getString("employer_name"));
                    m.put("workJurisdiction", rs.getString("work_jurisdiction"));
                    m.put("payrollYear", rs.getInt("payroll_year"));
                    m.put("settingsVersion", rs.getLong("version"));
                    return m;
                }).optional().orElse(null);
    }

    @Transactional(readOnly = true)
    Map<String, Object> forfeiturePolicy(int year) {
        return jdbc.sql("select policy_year, applies, declared_at from company_forfeiture_policy where policy_year = :y")
                .param("y", year)
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("policyYear", rs.getInt("policy_year"));
                    m.put("applies", rs.getBoolean("applies"));
                    m.put("declaredAt", instant(rs, "declared_at"));
                    return m;
                }).optional().orElse(null);
    }

    /** Every holiday row of the year with its type and links, plus the calendar-year completion record. */
    @Transactional(readOnly = true)
    Map<String, Object> calendar(int year) {
        List<Object> holidays = jdbc.sql("select id, holiday_date, name, holiday_type, mandatory_kind, replaces_holiday_id, "
                        + "replacement_reason, adopted_at from holiday where holiday_date between :f and :l "
                        + "order by holiday_date, name, id")
                .param("f", LocalDate.of(year, 1, 1)).param("l", LocalDate.of(year, 12, 31))
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("date", date(rs, "holiday_date"));
                    m.put("name", rs.getString("name"));
                    m.put("type", rs.getString("holiday_type"));
                    m.put("mandatoryKind", rs.getString("mandatory_kind"));
                    m.put("replacesHolidayId", rs.getObject("replaces_holiday_id", UUID.class));
                    m.put("replacementReason", rs.getString("replacement_reason"));
                    m.put("adoptedAt", instant(rs, "adopted_at"));
                    return (Object) m;
                }).list();
        Map<String, Object> yearRow = jdbc.sql("select status, jurisdiction, completion_rules_version, notice_declared_at, "
                        + "completed_at, version from holiday_calendar_year where calendar_year = :y")
                .param("y", year)
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("status", rs.getString("status"));
                    m.put("jurisdiction", rs.getString("jurisdiction"));
                    m.put("completionRulesVersion", rs.getObject("completion_rules_version", Integer.class));
                    m.put("noticeDeclaredAt", instant(rs, "notice_declared_at"));
                    m.put("completedAt", instant(rs, "completed_at"));
                    m.put("version", rs.getLong("version"));
                    return m;
                }).optional().orElse(null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("year", year);
        out.put("yearRecord", yearRow);
        out.put("holidays", holidays);
        return out;
    }

    /** The employee-level facts for one wage month; "latest effective on or before month end" as the reader uses. */
    @Transactional(readOnly = true)
    Map<String, Object> employee(UUID employeeId, YearMonth month) {
        LocalDate asOf = month.atEndOfMonth();
        Map<String, Object> m = new LinkedHashMap<>();
        jdbc.sql("select employee_no, full_name, identity_number, date_of_birth, join_date, last_working_day "
                        + "from employee where id = :e").param("e", employeeId)
                .query((rs, n) -> {
                    m.put("employeeNo", rs.getString("employee_no"));
                    m.put("fullName", rs.getString("full_name"));
                    String nric = rs.getString("identity_number");
                    // Only the masked suffix is a payslip field (D-70); the full number is never copied into a revision.
                    m.put("identitySuffix", nric.substring(nric.length() - 4));
                    m.put("dateOfBirth", date(rs, "date_of_birth"));
                    m.put("joinDate", date(rs, "join_date"));
                    m.put("lastWorkingDay", date(rs, "last_working_day"));
                    return null;
                }).optional();
        m.put("classification", jdbc.sql("select effective_from, classification from employee_classification "
                        + "where employee_id = :e and effective_from <= :d order by effective_from desc limit 1")
                .param("e", employeeId).param("d", asOf)
                .query((rs, n) -> {
                    Map<String, Object> c = new LinkedHashMap<>();
                    c.put("effectiveFrom", date(rs, "effective_from"));
                    c.put("classification", rs.getString("classification"));
                    return c;
                }).optional().orElse(null));
        m.put("workJurisdiction", jdbc.sql("select effective_from, jurisdiction from employee_work_jurisdiction "
                        + "where employee_id = :e and effective_from <= :d order by effective_from desc limit 1")
                .param("e", employeeId).param("d", asOf)
                .query((rs, n) -> {
                    Map<String, Object> c = new LinkedHashMap<>();
                    c.put("effectiveFrom", date(rs, "effective_from"));
                    c.put("jurisdiction", rs.getString("jurisdiction"));
                    return c;
                }).optional().orElse(null));
        m.put("taxDeclaration", jdbc.sql("select effective_from, tax_residency, category_1, prior_employer_income, tp1_optional_claims, "
                        + "zakat, disability, dependants, benefits_in_kind, living_accommodation, additional_remuneration, "
                        + "special_tax_regime from employee_tax_declaration where employee_id = :e and effective_from <= :d "
                        + "order by effective_from desc limit 1")
                .param("e", employeeId).param("d", asOf)
                .query((rs, n) -> {
                    Map<String, Object> c = new LinkedHashMap<>();
                    c.put("effectiveFrom", date(rs, "effective_from"));
                    for (String col : List.of("tax_residency", "category_1", "prior_employer_income", "tp1_optional_claims", "zakat",
                            "disability", "dependants", "benefits_in_kind", "living_accommodation", "additional_remuneration",
                            "special_tax_regime")) {
                        c.put(col, rs.getString(col));
                    }
                    return c;
                }).optional().orElse(null));
        Map<String, Object> history = new LinkedHashMap<>();
        for (String act : List.of("ACT_4", "ACT_800")) {
            history.put(act, jdbc.sql("select effective_from, first_contribution_date, no_prior_contribution "
                            + "from employee_contribution_history where employee_id = :e and act = :a and effective_from <= :d "
                            + "order by effective_from desc limit 1")
                    .param("e", employeeId).param("a", act).param("d", asOf)
                    .query((rs, n) -> {
                        Map<String, Object> c = new LinkedHashMap<>();
                        c.put("effectiveFrom", date(rs, "effective_from"));
                        c.put("firstContributionDate", date(rs, "first_contribution_date"));
                        c.put("noPriorContribution", rs.getBoolean("no_prior_contribution"));
                        return c;
                    }).optional().orElse(null));
        }
        m.put("contributionHistory", history);
        LocalDate first = month.atDay(1);
        m.put("overtimeEntries", jdbc.sql("select o.id, o.work_date, o.minutes, "
                        + "(select s.monthly_basic_salary from salary_version s where s.employee_id = o.employee_id "
                        + "and s.effective_from <= o.work_date order by s.effective_from desc limit 1) as salary "
                        + "from overtime_entry o where o.employee_id = :e and o.month_start = :m and o.status = 'APPROVED' "
                        + "order by o.work_date, o.id")
                .param("e", employeeId).param("m", first)
                .query((rs, n) -> {
                    Map<String, Object> c = new LinkedHashMap<>();
                    c.put("id", rs.getObject("id", UUID.class));
                    c.put("workDate", date(rs, "work_date"));
                    c.put("minutes", rs.getInt("minutes"));
                    BigDecimal salary = rs.getBigDecimal("salary");
                    c.put("monthlyBasicOnWorkDate", salary == null ? null : Amount.of(salary.setScale(2)));
                    return (Object) c;
                }).list());
        List<Object> leave = new ArrayList<>();
        jdbc.sql("select id, leave_type, start_date, end_date, counted_days from leave_request where employee_id = :e "
                        + "and status = 'APPROVED' and start_date <= :l and end_date >= :f order by start_date, id")
                .param("e", employeeId).param("f", first).param("l", month.atEndOfMonth())
                .query((rs, n) -> {
                    UUID id = rs.getObject("id", UUID.class);
                    Map<String, Object> c = new LinkedHashMap<>();
                    c.put("id", id);
                    c.put("type", rs.getString("leave_type"));
                    c.put("startDate", date(rs, "start_date"));
                    c.put("endDate", date(rs, "end_date"));
                    c.put("countedDaysTotal", rs.getInt("counted_days"));
                    c.put("countedDaysByMonth", jdbc.sql("select month_start, counted_days from leave_request_month "
                                    + "where request_id = :r order by month_start").param("r", id)
                            .query((r2, k) -> {
                                Map<String, Object> b = new LinkedHashMap<>();
                                b.put("month", date(r2, "month_start"));
                                b.put("countedDays", r2.getInt("counted_days"));
                                return (Object) b;
                            }).list());
                    leave.add(c);
                    return null;
                }).list();
        m.put("approvedLeave", leave);
        m.put("substituteDays", jdbc.sql("select id, origin_holiday_id, origin_date, scheduled_date from employee_substitute_holiday "
                        + "where employee_id = :e and status = 'SCHEDULED' and scheduled_date between :f and :l "
                        + "order by scheduled_date, id")
                .param("e", employeeId).param("f", first).param("l", month.atEndOfMonth())
                .query((rs, n) -> {
                    Map<String, Object> c = new LinkedHashMap<>();
                    c.put("id", rs.getObject("id", UUID.class));
                    c.put("originHolidayId", rs.getObject("origin_holiday_id", UUID.class));
                    c.put("originDate", date(rs, "origin_date"));
                    c.put("scheduledDate", date(rs, "scheduled_date"));
                    return (Object) c;
                }).list());
        return m;
    }
}
