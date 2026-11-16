package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.portfolio.hrpayroll.OvertimeTestConfigs.StubMonthGuardConfig;
import com.portfolio.hrpayroll.OvertimeTestConfigs.TestClockConfig;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;

/**
 * V8 and V9 directly against the database: constraints as the owner, privileges as the restricted runtime role. The
 * application is not involved except for the runtime-role connection.
 */
@Import({TestClockConfig.class, StubMonthGuardConfig.class})
class Step4SchemaIT extends Step4TestBase {
    static final String INSERT_OT = "INSERT INTO overtime_entry (id, employee_id, work_date, minutes, reason, status, month_start, "
            + "submitted_by, submitted_at, decided_by, decided_at, decision_reason, invalidated_by, invalidated_at, "
            + "invalidation_reason, version) VALUES (?, ?, ?, 60, 'synthetic', ?, ?, ?, now(), ?, ?, ?, ?, ?, ?, 0)";

    UUID ot(String status, LocalDate date, boolean decided, String invalidatedReason, boolean invalidatedBy) {
        UUID id = UUID.randomUUID();
        UUID who = UUID.randomUUID();
        OWNER_JDBC.update(INSERT_OT, id, acc.employeeAId(), date, status, date.withDayOfMonth(1), who,
                decided ? who : null, decided ? java.time.OffsetDateTime.now() : null, null,
                invalidatedBy ? who : null, invalidatedBy ? java.time.OffsetDateTime.now() : null, invalidatedReason);
        return id;
    }

    void assertViolates(Runnable r) {
        assertThrows(DataIntegrityViolationException.class, r::run);
    }

    void assertDenied(String sql) {
        DataAccessException e = assertThrows(DataAccessException.class, () -> jdbc.execute(sql), sql);
        Throwable root = org.springframework.core.NestedExceptionUtils.getRootCause(e);
        assertThat(root).as(sql).isInstanceOf(org.postgresql.util.PSQLException.class);
        assertThat(((org.postgresql.util.PSQLException) root).getSQLState()).as(sql).isEqualTo("42501");
    }

    // ---- V9: overtime ----------------------------------------------------------------------------------------

    @Test
    void theInvalidatedShapeNeedsWhoWhenAndATrimmedReasonAndOtherStatusesCarryNone() {
        LocalDate d = LocalDate.of(2026, 8, 10);
        ot("INVALIDATED", d, false, "A holiday was recorded", true);                    // a pending entry, invalidated
        ot("INVALIDATED", d.plusDays(1), true, "A holiday was recorded", true);          // an approved one, history kept
        assertViolates(() -> ot("INVALIDATED", d.plusDays(2), false, null, true));       // no reason
        assertViolates(() -> ot("INVALIDATED", d.plusDays(2), false, "   ", true));      // blank
        assertViolates(() -> ot("INVALIDATED", d.plusDays(2), false, " padded ", true)); // not trimmed
        assertViolates(() -> ot("INVALIDATED", d.plusDays(2), false, "x".repeat(501), true));
        assertViolates(() -> ot("INVALIDATED", d.plusDays(2), false, "ok", false));      // nobody and no time recorded
        assertViolates(() -> ot("PENDING", d.plusDays(2), false, "ok", true));           // only INVALIDATED carries them
        assertViolates(() -> ot("APPROVED", d.plusDays(2), true, "ok", true));
        assertViolates(() -> ot("REJECTED", d.plusDays(2), true, "ok", true));
        assertViolates(() -> OWNER_JDBC.update("INSERT INTO overtime_entry (id, employee_id, work_date, minutes, reason, status, "
                + "month_start, submitted_by, submitted_at, version) VALUES (?, ?, ?, 60, 'x', 'CANCELLED', ?, ?, now(), 0)",
                UUID.randomUUID(), acc.employeeAId(), d.plusDays(3), d.withDayOfMonth(1), UUID.randomUUID()));
        // The previous rules still hold: a rejection still needs its reason.
        assertViolates(() -> OWNER_JDBC.update("INSERT INTO overtime_entry (id, employee_id, work_date, minutes, reason, status, "
                + "month_start, submitted_by, submitted_at, decided_by, decided_at, version) "
                + "VALUES (?, ?, ?, 60, 'x', 'REJECTED', ?, ?, now(), ?, now(), 0)",
                UUID.randomUUID(), acc.employeeAId(), d.plusDays(3), d.withDayOfMonth(1), UUID.randomUUID(), UUID.randomUUID()));
    }

    @Test
    void anInvalidatedEntryReleasesTheLiveDateButAnotherLiveOneStillCannotDuplicate() {
        LocalDate d = LocalDate.of(2026, 8, 10);
        ot("INVALIDATED", d, false, "A holiday was recorded", true);
        UUID live = ot("PENDING", d, false, null, false);                                // the date is free again
        assertThat(live).isNotNull();
        assertViolates(() -> ot("PENDING", d, false, null, false));                      // the live-entry index still holds
        assertThat(count("SELECT coalesce(sum(minutes), 0) FROM overtime_entry WHERE employee_id = ? AND status IN ('PENDING','APPROVED')",
                acc.employeeAId())).isEqualTo(60);
    }

    @Test
    void theRuntimeRoleCanInvalidateButNeverRewriteWhatWasSubmitted() {
        UUID id = ot("PENDING", LocalDate.of(2026, 8, 10), false, null, false);
        for (String sql : new String[]{
                "UPDATE overtime_entry SET minutes = 5", "UPDATE overtime_entry SET work_date = work_date + 1",
                "UPDATE overtime_entry SET reason = 'x'", "UPDATE overtime_entry SET employee_id = employee_id",
                "UPDATE overtime_entry SET submitted_by = submitted_by", "UPDATE overtime_entry SET month_start = month_start",
                "DELETE FROM overtime_entry", "TRUNCATE overtime_entry"}) {
            assertDenied(sql);
        }
        int updated = jdbc.update("UPDATE overtime_entry SET status = 'INVALIDATED', invalidated_by = ?, invalidated_at = now(), "
                + "invalidation_reason = 'A holiday was recorded', version = version + 1 WHERE id = ?", UUID.randomUUID(), id);
        assertThat(updated).isEqualTo(1);
        assertThat(overtimeStatus(id)).isEqualTo("INVALIDATED");
        // Setting the status without the columns is refused by the shape constraint, even for the runtime role.
        UUID other = ot("PENDING", LocalDate.of(2026, 8, 11), false, null, false);
        assertThrows(DataIntegrityViolationException.class,
                () -> jdbc.update("UPDATE overtime_entry SET status = 'INVALIDATED' WHERE id = ?", other));
    }

    // ---- V8: substitute entitlements -------------------------------------------------------------------------

    record Fixture(UUID leave, UUID holiday1, UUID holiday2) {}

    Fixture fixture() {
        UUID leave = UUID.randomUUID();
        OWNER_JDBC.update("INSERT INTO leave_request (id, employee_id, leave_type, start_date, end_date, counted_days, reason, "
                + "status, submitted_by, submitted_at, version) VALUES (?, ?, 'ANNUAL', '2026-08-24', '2026-08-28', 3, 'x', "
                + "'PENDING', ?, now(), 0)", leave, acc.employeeAId(), acc.employeeAId());
        UUID h1 = UUID.randomUUID(), h2 = UUID.randomUUID();
        for (Object[] h : new Object[][]{{h1, "2026-08-26"}, {h2, "2026-08-27"}}) {
            OWNER_JDBC.update("INSERT INTO holiday (id, holiday_date, name, holiday_type, version, created_at, updated_at) "
                    + "VALUES (?, ?::date, 'H', 'OPTIONAL_COMPANY_PAID', 0, now(), now())", h[0], h[1]);
        }
        return new Fixture(leave, h1, h2);
    }

    void entitlement(Fixture f, UUID holiday, String originDate, String type, String status, String scheduled) {
        OWNER_JDBC.update("INSERT INTO employee_substitute_holiday (id, employee_id, leave_request_id, origin_holiday_id, "
                + "origin_date, origin_holiday_type, origin_month_start, status, scheduled_date, scheduled_by, scheduled_at, "
                + "created_at, version) VALUES (?, ?, ?, ?, ?::date, ?, date_trunc('month', ?::date), ?, ?::date, ?, "
                + "CASE WHEN ?::date IS NULL THEN NULL ELSE now() END, now(), 0)",
                UUID.randomUUID(), acc.employeeAId(), f.leave(), holiday, originDate, type, originDate, status, scheduled,
                scheduled == null ? null : UUID.randomUUID(), scheduled);
    }

    @Test
    void theEntitlementShapeSnapshotsAndUniquenessAreEnforcedByTheDatabase() {
        Fixture f = fixture();
        assertViolates(() -> entitlement(f, f.holiday1(), "2026-08-26", "UNCLASSIFIED", "ENTITLED", null));     // never legacy
        assertViolates(() -> entitlement(f, f.holiday1(), "2026-08-22", "OPTIONAL_COMPANY_PAID", "ENTITLED", null)); // Saturday
        assertViolates(() -> entitlement(f, f.holiday1(), "2026-08-26", "OPTIONAL_COMPANY_PAID", "SCHEDULED", null));
        assertViolates(() -> entitlement(f, f.holiday1(), "2026-08-26", "OPTIONAL_COMPANY_PAID", "ENTITLED", "2026-09-08"));
        assertViolates(() -> entitlement(f, f.holiday1(), "2026-08-26", "OPTIONAL_COMPANY_PAID", "SCHEDULED", "2027-01-05"));
        assertViolates(() -> entitlement(f, f.holiday1(), "2026-08-26", "OPTIONAL_COMPANY_PAID", "SCHEDULED", "2026-09-12")); // Saturday
        assertViolates(() -> entitlement(f, f.holiday1(), "2026-08-26", "OPTIONAL_COMPANY_PAID", "SCHEDULED", "2026-08-26")); // = origin
        entitlement(f, f.holiday1(), "2026-08-26", "OPTIONAL_COMPANY_PAID", "SCHEDULED", "2026-09-08");
        assertViolates(() -> entitlement(f, f.holiday1(), "2026-08-26", "OPTIONAL_COMPANY_PAID", "ENTITLED", null));   // per holiday
        assertViolates(() -> entitlement(f, f.holiday2(), "2026-08-27", "OPTIONAL_COMPANY_PAID", "SCHEDULED", "2026-09-08")); // one per day
        // The three honest event shapes: a displacement UNSCHEDULES (old date, no new date, the cause).
        UUID sched = (UUID) entitlements().get(0).get("id");
        String insert = "INSERT INTO employee_substitute_holiday_event (id, substitute_id, employee_id, event_type, old_date, new_date, "
                + "cause, actor_user_id, created_at) VALUES (?, ?, ?, ?, ?::date, ?::date, ?, ?, now())";
        OWNER_JDBC.update(insert, UUID.randomUUID(), sched, acc.employeeAId(), "DISPLACED", "2026-09-08", null,
                "BINDING_FEDERAL_HOLIDAY", UUID.randomUUID());
        assertViolates(() -> OWNER_JDBC.update(insert, UUID.randomUUID(), sched, acc.employeeAId(), "DISPLACED", "2026-09-08",
                "2026-09-09", "BINDING_FEDERAL_HOLIDAY", UUID.randomUUID()));          // not an ordinary move
        assertViolates(() -> OWNER_JDBC.update(insert, UUID.randomUUID(), sched, acc.employeeAId(), "DISPLACED", null, null,
                "BINDING_FEDERAL_HOLIDAY", UUID.randomUUID()));                        // the old date is required
        assertViolates(() -> OWNER_JDBC.update(insert, UUID.randomUUID(), sched, acc.employeeAId(), "DISPLACED", "2026-09-08",
                null, null, UUID.randomUUID()));                                       // and the cause
        assertViolates(() -> OWNER_JDBC.update(insert, UUID.randomUUID(), sched, acc.employeeAId(), "SCHEDULED", null,
                "2026-09-08", "BINDING_FEDERAL_HOLIDAY", UUID.randomUUID()));          // only a displacement has a cause
        assertViolates(() -> OWNER_JDBC.update(insert, UUID.randomUUID(), sched, acc.employeeAId(), "SCHEDULED", null, null,
                null, UUID.randomUUID()));                                             // a schedule needs its date
        entitlement(f, f.holiday2(), "2026-08-27", "OPTIONAL_COMPANY_PAID", "ENTITLED", null);
        // A referenced holiday cannot be deleted, even though the runtime role may otherwise delete holidays.
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("DELETE FROM holiday WHERE id = ?", f.holiday1()));
    }

    @Test
    void theRuntimeRoleChangesOnlyTheScheduleColumnsAndTheHistoryIsAppendOnly() {
        Fixture f = fixture();
        entitlement(f, f.holiday1(), "2026-08-26", "OPTIONAL_COMPANY_PAID", "ENTITLED", null);
        UUID id = (UUID) entitlements().get(0).get("id");
        for (String sql : new String[]{
                "UPDATE employee_substitute_holiday SET origin_date = origin_date", "UPDATE employee_substitute_holiday SET employee_id = employee_id",
                "UPDATE employee_substitute_holiday SET leave_request_id = leave_request_id",
                "UPDATE employee_substitute_holiday SET origin_holiday_type = origin_holiday_type",
                "UPDATE employee_substitute_holiday SET created_at = created_at", "DELETE FROM employee_substitute_holiday",
                "TRUNCATE employee_substitute_holiday", "UPDATE employee_substitute_holiday_event SET new_date = new_date",
                "DELETE FROM employee_substitute_holiday_event", "TRUNCATE employee_substitute_holiday_event"}) {
            assertDenied(sql);
        }
        assertThat(jdbc.update("UPDATE employee_substitute_holiday SET status = 'SCHEDULED', scheduled_date = '2026-09-08', "
                + "scheduled_by = ?, scheduled_at = now(), version = version + 1 WHERE id = ?", UUID.randomUUID(), id)).isEqualTo(1);
        // Events: the runtime role can append (validated), never change.
        assertThat(jdbc.update("INSERT INTO employee_substitute_holiday_event (id, substitute_id, employee_id, event_type, old_date, "
                + "new_date, actor_user_id, created_at) VALUES (?, ?, ?, 'SCHEDULED', NULL, '2026-09-08', ?, now())",
                UUID.randomUUID(), id, acc.employeeAId(), UUID.randomUUID())).isEqualTo(1);
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                "INSERT INTO employee_substitute_holiday_event (id, substitute_id, employee_id, event_type, old_date, new_date, "
                        + "actor_user_id, created_at) VALUES (?, ?, ?, 'RESCHEDULED', NULL, '2026-09-09', ?, now())",
                UUID.randomUUID(), id, acc.employeeAId(), UUID.randomUUID()));
    }
}
