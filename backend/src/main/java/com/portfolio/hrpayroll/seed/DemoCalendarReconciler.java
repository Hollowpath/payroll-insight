package com.portfolio.hrpayroll.seed;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.leave.HolidayReplacementRules;
import com.portfolio.hrpayroll.leave.HolidayService;
import com.portfolio.hrpayroll.leave.HolidayType;
import com.portfolio.hrpayroll.seed.PayrollFixtureSeeder.Evidence;
import com.portfolio.hrpayroll.seed.PayrollFixtureSeeder.Result;
import com.portfolio.hrpayroll.seed.PayrollFixtureSeeder.Step;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Guarded reconciliation of the demonstration calendar, for the database named exactly {@code hrpayroll_demo} only. The first
 * fixture dataset seeded Thaipusam (and its derived Monday replacement), which the owner's approved calendar does not contain.
 * This removes exactly that pair, and only when every 2026 holiday row in the database is accounted for:
 * <ul>
 *   <li>the year is not Complete;</li>
 *   <li>each non-derived row is one of the approved rows with its approved type and kind, or the obsolete Thaipusam row with
 *       its exact old values and its fixture audit provenance;</li>
 *   <li>the stored derived rows equal exactly the replacements the existing rules derive for the origins present (each expected
 *       one present once, with the expected origin, date, reason, name and type, in its original fixture state; none missing,
 *       extra or modified), and the obsolete Thaipusam replacement has its exact old values and provenance.</li>
 * </ul>
 * Anything else (an owner's own holiday, a changed value, missing provenance, a Complete year) refuses the whole run with
 * nothing changed. {@link #plan()} only reads; {@link #apply} uses the normal {@link HolidayService#delete} (which also removes
 * the derived replacement and audits it) and records one {@code DEMO_CALENDAR_RECONCILED} audit row.
 */
@Component
@Profile("local")
public class DemoCalendarReconciler {
    static final Actor DEMO = Actor.system("PAYROLL_DEMO_PLAN");
    static final LocalDate OBSOLETE_DATE = LocalDate.of(2026, 2, 1);
    static final String OBSOLETE_NAME = "Thaipusam";
    static final LocalDate OBSOLETE_REPLACEMENT_DATE = LocalDate.of(2026, 2, 2);
    static final String OBSOLETE_REPLACEMENT_NAME = "Thaipusam (replacement)";

    public record Removal(UUID originId, long version, LocalDate date, String name, UUID derivedId) {}

    public record Plan(List<Removal> removals) {
        public boolean isEmpty() {
            return removals.isEmpty();
        }
    }

    private record Row(UUID id, LocalDate date, String name, String type, String kind, UUID replaces, String reason, long version) {}

    private final DemoDatabaseGuard guard;
    private final JdbcClient jdbc;
    private final HolidayService holidays;
    private final AuditService audit;
    private final TransactionTemplate tx;

    public DemoCalendarReconciler(DemoDatabaseGuard guard, JdbcClient jdbc, HolidayService holidays, AuditService audit, PlatformTransactionManager txManager) {
        this.guard = guard;
        this.jdbc = jdbc;
        this.holidays = holidays;
        this.audit = audit;
        this.tx = new TransactionTemplate(txManager);
    }

    private static IllegalStateException refuse(String why) {
        return new IllegalStateException("The demo calendar reconciliation refused: " + why + ". Nothing was changed.");
    }

    /** Read-only: validates every 2026 holiday row and returns what must be removed (nothing if already reconciled). */
    public Plan plan() {
        guard.requireDemoDatabase();
        List<Row> rows = jdbc.sql("select id, holiday_date, name, holiday_type, mandatory_kind, replaces_holiday_id, replacement_reason, version "
                        + "from holiday where holiday_date between date '2026-01-01' and date '2026-12-31' order by holiday_date, id")
                .query((rs, n) -> new Row(rs.getObject(1, UUID.class), rs.getObject(2, LocalDate.class), rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getObject(6, UUID.class), rs.getString(7), rs.getLong(8))).list();
        Map<String, Evidence> approved = new LinkedHashMap<>();
        for (Evidence e : PayrollFixtureSeeder.HOLIDAYS) approved.put(e.date() + "|" + e.name(), e);

        Row obsolete = null;
        List<UUID> approvedOrigins = new ArrayList<>();
        for (Row r : rows) {
            if ("STATUTORY_SUBSTITUTE".equals(r.type())) continue;
            Evidence e = approved.get(r.date() + "|" + r.name());
            if (e != null) {
                if (!e.type().name().equals(r.type()) || !java.util.Objects.equals(e.kind() == null ? null : e.kind().name(), r.kind())) {
                    throw refuse("the holiday on " + r.date() + " has values that differ from the approved calendar");
                }
                approvedOrigins.add(r.id());
            } else if (r.date().equals(OBSOLETE_DATE) && r.name().equals(OBSOLETE_NAME)) {
                obsolete = r;
            } else {
                throw refuse("an unexpected holiday exists on " + r.date());
            }
        }
        Row obsoleteDerived = requireExactReplacements(rows, obsolete);
        if (obsolete == null) {
            if (obsoleteDerived != null) throw refuse("a replacement day exists without its holiday");
            return new Plan(List.of());
        }
        // The obsolete pair is removed only if it is provably the old fixture's own, with its exact values.
        if (!"SELECTED_SIX".equals(obsolete.type()) || obsolete.kind() != null || obsolete.version() != 0) {
            throw refuse("the Thaipusam row is not in its original fixture state");
        }
        if (obsoleteDerived == null || !obsoleteDerived.date().equals(OBSOLETE_REPLACEMENT_DATE) || !OBSOLETE_REPLACEMENT_NAME.equals(obsoleteDerived.name())
                || !"SUNDAY_REST_DAY".equals(obsoleteDerived.reason()) || obsoleteDerived.version() != 0) {
            throw refuse("the Thaipusam replacement day is missing or not in its original fixture state");
        }
        if (!fixtureAudit("HOLIDAY_ADDED", obsolete.id(), obsolete.date(), "name", OBSOLETE_NAME)
                || !fixtureAudit("HOLIDAY_REPLACEMENT_ADDED", obsoleteDerived.id(), obsoleteDerived.date(), "name", OBSOLETE_REPLACEMENT_NAME)
                || count("select count(*) from audit_event where action = 'FIXTURE_HOLIDAY_SEEDED' and actor_label = 'PAYROLL_FIXTURE_SEED' and target_id = ?",
                        UUID.nameUUIDFromBytes(("payroll-fixture:holiday-" + OBSOLETE_DATE).getBytes(StandardCharsets.UTF_8))) == 0) {
            throw refuse("the Thaipusam rows lack the old fixture's audit provenance");
        }
        if (count("select count(*) from holiday_calendar_year where calendar_year = 2026 and (status = 'COMPLETE' or notice_declared_at is not null)") > 0) {
            throw refuse("the 2026 calendar is not Draft");
        }
        return new Plan(List.of(new Removal(obsolete.id(), obsolete.version(), obsolete.date(), obsolete.name(), obsoleteDerived.id())));
    }

    /**
     * Derives the complete replacement set the existing rules require for the origins that are present, and demands exact
     * equality with the stored derived rows: each expected replacement present once, with the expected origin, date, reason,
     * name, type and no kind, and in its original fixture state (a version equal to the number of fixture-made moves, with the
     * fixture's own creation audit). A missing, extra or modified derived row refuses. Returns the obsolete Thaipusam
     * replacement if there is one (it is validated further by the caller), else null.
     */
    private Row requireExactReplacements(List<Row> rows, Row obsolete) {
        List<HolidayReplacementRules.Origin> origins = new ArrayList<>();
        Map<UUID, Row> originRows = new LinkedHashMap<>();
        for (Row r : rows) {
            if ("STATUTORY_SUBSTITUTE".equals(r.type())) continue;
            origins.add(new HolidayReplacementRules.Origin(r.id(), r.date(), r.name(), HolidayType.valueOf(r.type())));
            originRows.put(r.id(), r);
        }
        Map<UUID, HolidayReplacementRules.Replacement> expected = new LinkedHashMap<>();
        for (HolidayReplacementRules.Replacement e : HolidayReplacementRules.derive(origins)) expected.put(e.originId(), e);

        Map<UUID, List<Row>> stored = new LinkedHashMap<>();
        for (Row r : jdbc.sql("select d.id, d.holiday_date, d.name, d.holiday_type, d.mandatory_kind, d.replaces_holiday_id, d.replacement_reason, d.version "
                        + "from holiday d left join holiday o on o.id = d.replaces_holiday_id where d.holiday_type = 'STATUTORY_SUBSTITUTE' "
                        + "and (d.holiday_date between date '2026-01-01' and date '2026-12-31' or o.holiday_date between date '2026-01-01' and date '2026-12-31') "
                        + "order by d.holiday_date, d.id")
                .query((rs, n) -> new Row(rs.getObject(1, UUID.class), rs.getObject(2, LocalDate.class), rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getObject(6, UUID.class), rs.getString(7), rs.getLong(8))).list()) {
            if (r.replaces() == null || !originRows.containsKey(r.replaces())) {
                throw refuse("an unexpected replacement day exists on " + r.date());
            }
            stored.computeIfAbsent(r.replaces(), k -> new ArrayList<>()).add(r);
        }
        for (var entry : stored.entrySet()) {
            if (!expected.containsKey(entry.getKey())) {
                throw refuse("an extra replacement day exists on " + entry.getValue().get(0).date() + " (the rules require none for that holiday)");
            }
            if (entry.getValue().size() > 1) {
                throw refuse("more than one replacement day exists for the holiday on " + originRows.get(entry.getKey()).date());
            }
        }
        for (var entry : expected.entrySet()) {
            Row origin = originRows.get(entry.getKey());
            HolidayReplacementRules.Replacement want = entry.getValue();
            List<Row> have = stored.get(entry.getKey());
            if (have == null) {
                throw refuse("the replacement day " + want.date() + " the rules require for " + origin.date() + " is missing");
            }
            Row r = have.get(0);
            if (!r.date().equals(want.date()) || !want.reason().name().equals(r.reason()) || !(origin.name() + " (replacement)").equals(r.name())
                    || !"STATUTORY_SUBSTITUTE".equals(r.type()) || r.kind() != null) {
                throw refuse("the replacement day for " + origin.date() + " differs from what the rules require");
            }
            long moves = count("select count(*) from audit_event where action = 'HOLIDAY_REPLACEMENT_MOVED' and actor_label = 'PAYROLL_FIXTURE_SEED' and target_type = 'HOLIDAY' and target_id = ?", r.id());
            boolean created = count("select count(*) from audit_event where action = 'HOLIDAY_REPLACEMENT_ADDED' and actor_label = 'PAYROLL_FIXTURE_SEED' and target_type = 'HOLIDAY' and target_id = ?", r.id()) == 1;
            if (!created || r.version() != moves) {
                throw refuse("the replacement day for " + origin.date() + " is not in its original fixture state");
            }
        }
        if (obsolete == null) return null;
        List<Row> derived = stored.get(obsolete.id());
        return derived == null ? null : derived.get(0);
    }

    private boolean fixtureAudit(String action, UUID target, LocalDate date, String key, String value) {
        return count("select count(*) from audit_event where action = ? and actor_label = 'PAYROLL_FIXTURE_SEED' and target_type = 'HOLIDAY' and target_id = ? "
                + "and summary->>'date' = ? and summary->>? = ?", action, target, date.toString(), key, value) > 0;
    }

    private long count(String sql, Object... args) {
        var q = jdbc.sql(sql);
        for (Object a : args) q = q.param(a);
        return q.query(Long.class).single();
    }

    /** Removes the planned rows through the normal holiday service, in one transaction with one audit row. */
    public Step apply(Plan plan) {
        if (plan.isEmpty()) {
            return new Step("calendar reconciliation", Result.PRESENT, "nothing to reconcile");
        }
        tx.executeWithoutResult((st) -> {
            List<String> removed = new ArrayList<>();
            for (Removal r : plan.removals()) {
                holidays.delete(r.originId(), r.version(), DEMO);
                removed.add(r.date() + " " + r.name());
            }
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("removed", removed);
            summary.put("reason", "the owner-approved synthetic-demo 2026 calendar does not include Thaipusam; its derived replacement day was removed with it");
            summary.put("source", "planning/PAYROLL_CALENDAR_2026_PROPOSAL.md (owner decision 2026-11-16)");
            audit.record(DEMO, "DEMO_CALENDAR_RECONCILED", "HOLIDAY",
                    UUID.nameUUIDFromBytes("payroll-demo:calendar-reconciliation-2026".getBytes(StandardCharsets.UTF_8)), summary);
        });
        return new Step("calendar reconciliation", Result.CREATED,
                "removed the obsolete Thaipusam holiday and its derived replacement day (fixture-owned, proven by audit provenance)");
    }
}
