package com.portfolio.hrpayroll.leave;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException;
import com.portfolio.hrpayroll.leave.HolidayReplacementRules.Origin;
import com.portfolio.hrpayroll.leave.HolidayReplacementRules.Replacement;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Draft/Complete status of each holiday-calendar year (D-43, D-46) and the D-60 completion record. A year with no
 * stored row is Draft. Only the Admin may Complete or Reopen (enforced by the controller). Both transitions take the
 * exclusive calendar advisory lock, the same one holiday edits take and overtime submissions share, so a status change
 * can never interleave with either, and both write their audit row in the same transaction. Overtime entries are never
 * read or changed here: Reopening leaves them exactly as submitted (D-45).
 *
 * <p>Completing needs the company jurisdiction, no UNCLASSIFIED holiday, exactly one of each of the five mandatory
 * categories, exactly six SELECTED_SIX holidays, the stored D-61 replacement rows and the Admin's explicit notice
 * confirmation; it stores rules version 1, the jurisdiction and the notice actor and time atomically. Reopen clears them.
 * A year that was Complete before D-60 (rules version null) is "legacy-complete": it keeps its status and history, but
 * new overtime submission and approval are blocked until it is reopened, classified and completed again.
 */
@Service
public class CalendarYearService {
    private static final String TARGET = "CALENDAR_YEAR";
    public static final int RULES_VERSION = 1;

    /**
     * The year's status and D-60 record. {@code completionBlockers} lists what stops a Draft year from being Completed;
     * {@code legacyComplete} marks a Complete year that predates the D-60 rules.
     */
    public record CalendarYearView(int year, String status, Instant completedAt, String completedByName,
                                   Integer completionRulesVersion, String jurisdiction, Instant noticeDeclaredAt,
                                   boolean legacyComplete, int unclassifiedCount, List<String> completionBlockers) {}

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final Clock clock;

    private final SubstituteHolidayService substitutes;
    private final PayrollMonthGuard monthGuard;

    public CalendarYearService(JdbcClient jdbc, AuditService audit, Clock clock, SubstituteHolidayService substitutes,
                               PayrollMonthGuard monthGuard) {
        this.monthGuard = monthGuard;
        this.substitutes = substitutes;
        this.jdbc = jdbc;
        this.audit = audit;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public CalendarYearView view(int year) {
        assertYear(year);
        return load(year);
    }

    @Transactional
    public CalendarYearView complete(int year, Boolean noticeConfirmed, Actor actor) {
        assertYear(year);
        if (!Boolean.TRUE.equals(noticeConfirmed)) {
            throw new ValidationFailedException("noticeConfirmed",
                    "Confirm that the annual notice of the selected holidays was displayed at the workplace.");
        }
        lockCalendarExclusive();
        assertPayrollMonthsOpen(year);
        String status = statusOf(year);
        if ("COMPLETE".equals(status)) {
            throw new ConflictException("The " + year + " holiday calendar is already Complete.");
        }
        List<String> blockers = completionBlockers(year);
        if (!blockers.isEmpty()) {
            throw new ConflictException("The " + year + " calendar cannot be completed yet: " + String.join(" ", blockers));
        }
        // Idempotent safety check: legacy approved annual leave gets every entitlement its typed holidays make due.
        substitutes.reconcileApprovedAnnualLeave(year, actor);
        String jurisdiction = companyJurisdiction();
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        int updated = jdbc.sql("update holiday_calendar_year set status = 'COMPLETE', completed_by = :by, completed_at = :t, "
                        + "jurisdiction = :j, notice_declared_by = :by, notice_declared_at = :t, "
                        + "completion_rules_version = :v, version = version + 1, updated_at = :t where calendar_year = :y")
                .param("by", actor.userId()).param("t", now).param("j", jurisdiction).param("v", RULES_VERSION)
                .param("y", year).update();
        if (updated == 0) {
            jdbc.sql("insert into holiday_calendar_year (calendar_year, status, completed_by, completed_at, jurisdiction, "
                            + "notice_declared_by, notice_declared_at, completion_rules_version, version, updated_at) "
                            + "values (:y, 'COMPLETE', :by, :t, :j, :by, :t, :v, 0, :t)")
                    .param("y", year).param("by", actor.userId()).param("t", now).param("j", jurisdiction)
                    .param("v", RULES_VERSION).update();
        }
        Map<String, Object> summary = summary(year, "DRAFT", null);
        summary.put("jurisdiction", jurisdiction);
        summary.put("completionRulesVersion", RULES_VERSION);
        summary.put("noticeConfirmed", true);
        audit.record(actor, "CALENDAR_YEAR_COMPLETED", TARGET, idOf(year), summary);
        return load(year);
    }

    @Transactional
    public CalendarYearView reopen(int year, String reasonInput, Actor actor) {
        assertYear(year);
        String reason = reasonInput == null ? "" : reasonInput.trim();
        Map<String, String> errors = new LinkedHashMap<>();
        if (reason.isEmpty()) {
            errors.put("reason", "A reason is required.");
        } else if (reason.length() > 500) {
            errors.put("reason", "Use at most 500 characters.");
        }
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }
        lockCalendarExclusive();
        assertPayrollMonthsOpen(year);
        if (!"COMPLETE".equals(statusOf(year))) {
            throw new ConflictException("The " + year + " holiday calendar is already Draft.");
        }
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        jdbc.sql("update holiday_calendar_year set status = 'DRAFT', completed_by = null, completed_at = null, "
                        + "jurisdiction = null, notice_declared_by = null, notice_declared_at = null, "
                        + "completion_rules_version = null, version = version + 1, updated_at = :t where calendar_year = :y")
                .param("t", now).param("y", year).update();
        audit.record(actor, "CALENDAR_YEAR_REOPENED", TARGET, idOf(year), summary(year, "COMPLETE", reason));
        return load(year);
    }

    /**
     * Completing or reopening the payroll year's calendar changes an input of every payroll month of that year (plan 5.3,
     * CALENDAR_COMPLETE): a Submitted or Approved month must first return to Draft and a Paid month is never rewritten, so the
     * guard names every month of the year. Other years carry no payroll month.
     */
    private void assertPayrollMonthsOpen(int year) {
        if (year == com.portfolio.hrpayroll.payroll.PayrollSettingsService.PAYROLL_YEAR) {
            monthGuard.assertMonthsOpen(com.portfolio.hrpayroll.payroll.run.PayrollMonths.wholeYear(),
                    PayrollMonthGuard.Change.CALENDAR_COMPLETE);
        }
    }

    /** The status of a year inside a transaction that already holds the calendar lock. No row means DRAFT. */
    public String statusOf(int year) {
        return jdbc.sql("select status from holiday_calendar_year where calendar_year = :y").param("y", year)
                .query(String.class).optional().orElse("DRAFT");
    }

    /**
     * Why new overtime submission and approval are blocked for a year even though it is Complete, or null when they are
     * not: a legacy-complete year (no D-60 rules version) or one that contains an unclassified holiday. Rejection is never
     * blocked. The shared calendar lock must be held by the caller.
     */
    public String overtimeBlockedReason(int year) {
        record Row(String status, Integer rules) {}
        Row row = jdbc.sql("select status, completion_rules_version from holiday_calendar_year where calendar_year = :y")
                .param("y", year).query((rs, n) -> new Row(rs.getString(1), (Integer) rs.getObject(2))).optional()
                .orElse(null);
        if (row == null || !"COMPLETE".equals(row.status())) {
            return null; // a Draft year has its own, existing message
        }
        int unclassified = unclassifiedCount(year);
        if (row.rules() == null || unclassified > 0) {
            return "The " + year + " holiday calendar " + (row.rules() == null
                    ? "was completed before the typed-holiday rules" : "contains unclassified holidays")
                    + ", so new overtime cannot be submitted or approved until the Admin reopens it, classifies every "
                    + "holiday and marks it Complete again. Overtime can still be rejected.";
        }
        return null;
    }

    private CalendarYearView load(int year) {
        record Row(String status, Instant completedAt, String completedBy, Integer rules, String jurisdiction,
                   Instant noticeAt) {}
        Row row = jdbc.sql("select y.status, y.completed_at, u.display_name, y.completion_rules_version, y.jurisdiction, "
                        + "y.notice_declared_at from holiday_calendar_year y "
                        + "left join user_identity u on u.id = y.completed_by where y.calendar_year = :y")
                .param("y", year)
                .query((rs, n) -> new Row(rs.getString(1),
                        rs.getTimestamp(2) == null ? null : rs.getTimestamp(2).toInstant(), rs.getString(3),
                        (Integer) rs.getObject(4), rs.getString(5),
                        rs.getTimestamp(6) == null ? null : rs.getTimestamp(6).toInstant()))
                .optional().orElse(new Row("DRAFT", null, null, null, null, null));
        boolean complete = "COMPLETE".equals(row.status());
        return new CalendarYearView(year, row.status(), row.completedAt(), row.completedBy(), row.rules(),
                row.jurisdiction(), row.noticeAt(), complete && row.rules() == null, unclassifiedCount(year),
                complete ? List.of() : completionBlockers(year));
    }

    private int unclassifiedCount(int year) {
        return jdbc.sql("select count(*) from holiday where holiday_type = 'UNCLASSIFIED' "
                + "and extract(year from holiday_date) = :y").param("y", year).query(Integer.class).single();
    }

    private String companyJurisdiction() {
        return jdbc.sql("select work_jurisdiction from company_payroll_settings where id = 1")
                .query(String.class).optional().orElse(null);
    }

    /** What stops the year from being completed under D-60, in a fixed order. Empty when it can be completed. */
    List<String> completionBlockers(int year) {
        List<String> blockers = new ArrayList<>();
        if (companyJurisdiction() == null) {
            blockers.add("The company jurisdiction is not configured.");
        }
        int unclassified = unclassifiedCount(year);
        if (unclassified > 0) {
            blockers.add(unclassified + " holiday" + (unclassified == 1 ? " is" : "s are") + " unclassified.");
        }
        Map<String, Long> mandatory = jdbc.sql("select mandatory_kind, count(*) from holiday where holiday_type = "
                        + "'MANDATORY' and extract(year from holiday_date) = :y group by mandatory_kind")
                .param("y", year).query((rs, n) -> Map.entry(rs.getString(1), rs.getLong(2))).list().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        for (MandatoryKind kind : MandatoryKind.values()) {
            long n = mandatory.getOrDefault(kind.name(), 0L);
            if (n != 1) {
                blockers.add("Exactly one " + kind.name() + " mandatory holiday is required (found " + n + ").");
            }
        }
        long selected = jdbc.sql("select count(*) from holiday where holiday_type = 'SELECTED_SIX' "
                + "and extract(year from holiday_date) = :y").param("y", year).query(Long.class).single();
        if (selected != 6) {
            blockers.add("Exactly six selected holidays are required (found " + selected + ").");
        }
        if (!replacementsMatch(year)) {
            blockers.add("The statutory replacement days are out of date.");
        }
        return blockers;
    }

    /**
     * True when every derived row relevant to the year equals what the D-61 rules require on the continuous calendar:
     * relevant means the origin is in the year or the replacement lands in it, so a December replacement that lands in
     * January counts for both years.
     */
    private boolean replacementsMatch(int year) {
        List<Origin> origins = jdbc.sql("select id, holiday_date, name, holiday_type from holiday "
                        + "where holiday_type in ('MANDATORY','SELECTED_SIX','ADDITIONAL_FEDERAL','OPTIONAL_COMPANY_PAID') "
                        + "order by holiday_date, id")
                .query((rs, n) -> new Origin(rs.getObject(1, UUID.class),
                        rs.getObject(2, LocalDate.class), rs.getString(3), HolidayType.valueOf(rs.getString(4)))).list();
        Map<UUID, LocalDate> originDate = origins.stream().collect(Collectors.toMap(Origin::id, Origin::date));
        Set<Replacement> expected = HolidayReplacementRules.derive(origins).stream()
                .filter(r -> originDate.get(r.originId()).getYear() == year || r.date().getYear() == year)
                .collect(Collectors.toSet());
        Set<Replacement> stored = jdbc.sql("select d.replaces_holiday_id, d.holiday_date, d.replacement_reason, "
                        + "o.holiday_date from holiday d join holiday o on o.id = d.replaces_holiday_id "
                        + "where d.holiday_type = 'STATUTORY_SUBSTITUTE'")
                .query((rs, n) -> Map.entry(new Replacement(rs.getObject(1, UUID.class), rs.getObject(2, LocalDate.class),
                        HolidayReplacementRules.Reason.valueOf(rs.getString(3))), rs.getObject(4, LocalDate.class)))
                .list().stream()
                .filter(e -> e.getValue().getYear() == year || e.getKey().date().getYear() == year)
                .map(Map.Entry::getKey).collect(Collectors.toSet());
        return expected.equals(stored);
    }

    private void lockCalendarExclusive() {
        jdbc.sql("select count(*) from (select pg_advisory_xact_lock(:k)) s")
                .param("k", HolidayService.CALENDAR_LOCK_KEY).query(Long.class).single();
    }

    private static void assertYear(int year) {
        if (year < 2000 || year > 2100) {
            throw new ValidationFailedException("year", "Enter a year between 2000 and 2100.");
        }
    }

    /** The audit table keys targets by UUID; a calendar year gets a stable one derived from the year. */
    static UUID idOf(int year) {
        return UUID.nameUUIDFromBytes(("calendar-year-" + year).getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, Object> summary(int year, String previous, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("year", year);
        m.put("previousStatus", previous);
        if (reason != null) m.put("reason", reason);
        return m;
    }
}
