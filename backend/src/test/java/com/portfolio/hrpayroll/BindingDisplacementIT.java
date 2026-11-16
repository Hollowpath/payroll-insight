package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.portfolio.hrpayroll.OvertimeTestConfigs.StubMonthGuardConfig;
import com.portfolio.hrpayroll.OvertimeTestConfigs.TestClockConfig;
import com.portfolio.hrpayroll.leave.PayrollMonthGuard.Change;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;

/**
 * A binding Federal holiday is always recordable (D-63): it displaces scheduled substitute days and moves statutory
 * replacements in place instead of being refused. Everything is one transaction.
 */
@Import({TestClockConfig.class, StubMonthGuardConfig.class})
class BindingDisplacementIT extends Step4TestBase {
    static final LocalDate SEP8 = LocalDate.of(2026, 9, 8);

    /** Three employees, each with an approved annual leave containing 26 August and a substitute day scheduled on 8 September. */
    void threeScheduled() throws Exception {
        holiday(LocalDate.of(2026, 8, 26));
        for (UUID e : new UUID[]{acc.employeeAId(), acc.employeeBId(), acc.officerId()}) {
            allocate(e, 20);
        }
        approveLeave(leaveId(leave(empA, "ANNUAL", L_MON, L_FRI, 201)));
        approveLeave(leaveId(leave(empB, "ANNUAL", L_MON, L_FRI, 201)));
        call(post("/api/approvals/" + leaveId(leave(officer, "ANNUAL", L_MON, L_FRI, 201)) + "/approve"), admin, null, 200);
        assertThat(entitlements()).hasSize(3);
        for (Map<String, Object> row : entitlements()) {
            schedule((UUID) row.get("id"), SEP8, 200);
        }
    }

    // ---- displacement --------------------------------------------------------------------------------------

    @Test
    void aBindingFederalHolidayDisplacesEveryEmployeesScheduledDayInsteadOfBeingRefused() throws Exception {
        threeScheduled();
        // A stray live overtime entry on the date (as a race could leave) is invalidated too.
        UUID stray = UUID.randomUUID();
        OWNER_JDBC.update("INSERT INTO overtime_entry (id, employee_id, work_date, minutes, reason, status, month_start, "
                + "submitted_by, submitted_at, version) VALUES (?, ?, ?, 60, 'synthetic', 'PENDING', ?, ?, now(), 0)",
                stray, acc.employeeAId(), SEP8, SEP8.withDayOfMonth(1), acc.employeeAId());
        List<Long> versions = OWNER_JDBC.queryForList("SELECT version FROM employee_substitute_holiday ORDER BY id", Long.class);

        JsonNode result = bind(SEP8, "Synthetic Federal Day", 201);
        assertThat(result.get("substitutesDisplaced").asInt()).isEqualTo(3);
        assertThat(result.get("overtimeInvalidated").asInt()).isEqualTo(1);
        for (Map<String, Object> row : entitlements()) {
            assertThat(row.get("status")).isEqualTo("ENTITLED");
            assertThat(row.get("scheduled_date")).isNull();
            assertThat(row.get("scheduled_by")).isNull();
            assertThat(row.get("scheduled_at")).isNull();
            assertThat(row.get("origin_date").toString()).isEqualTo("2026-08-26");          // snapshot untouched
        }
        List<Long> after = OWNER_JDBC.queryForList("SELECT version FROM employee_substitute_holiday ORDER BY id", Long.class);
        for (int i = 0; i < versions.size(); i++) assertThat(after.get(i)).isEqualTo(versions.get(i) + 1);
        // Immutable DISPLACED events: an old date, no new date, the cause; the earlier SCHEDULED events remain.
        var events = OWNER_JDBC.queryForList("SELECT event_type, old_date::text AS o, new_date::text AS n, cause "
                + "FROM employee_substitute_holiday_event WHERE event_type = 'DISPLACED'");
        assertThat(events).hasSize(3);
        for (var ev : events) {
            assertThat(ev.get("o")).isEqualTo(SEP8.toString());
            assertThat(ev.get("n")).isNull();
            assertThat(ev.get("cause")).isEqualTo("BINDING_FEDERAL_HOLIDAY");
        }
        assertThat(count("SELECT count(*) FROM employee_substitute_holiday_event WHERE event_type = 'SCHEDULED'")).isEqualTo(3);
        assertThat(audits("SUBSTITUTE_DISPLACED")).isEqualTo(3);
        assertThat(audits("SUBSTITUTE_RESCHEDULED")).isZero();                            // not an ordinary schedule change
        // Only each affected employee is told, with safe parameters.
        for (String token : List.of(empA, empB, officer)) {
            int displaced = 0;
            for (JsonNode n : call(get("/api/notifications"), token, null, 200).get("notifications")) {
                if (n.get("params").has("displacedBy")) {
                    displaced++;
                    Set<String> keys = new HashSet<>();
                    n.get("params").propertyNames().forEach(keys::add);
                    assertThat(keys).containsExactlyInAnyOrder("originDate", "previousDate", "displacedBy");
                    assertThat(n.get("params").get("previousDate").asText()).isEqualTo(SEP8.toString());
                }
            }
            assertThat(displaced).as("one displacement notice").isEqualTo(1);
        }
        for (JsonNode n : call(get("/api/notifications"), admin, null, 200).get("notifications")) {
            assertThat(n.get("params").has("displacedBy")).isFalse();
        }
        assertThat(guard.callsFor(Change.BINDING_HOLIDAY)).isGreaterThan(0);
        // Nothing live and nothing scheduled remains on the new company holiday.
        assertThat(count("SELECT count(*) FROM employee_substitute_holiday WHERE scheduled_date = ?", SEP8)).isZero();
        assertThat(overtimeStatus(stray)).isEqualTo("INVALIDATED");
        assertThat(count("SELECT count(*) FROM overtime_entry o JOIN holiday h ON h.holiday_date = o.work_date "
                + "WHERE o.status IN ('PENDING','APPROVED')")).isZero();
        // A retry changes nothing more; the entitlement can be scheduled again on an ordinary day.
        String once = worldSnapshot();
        bind(SEP8, "Synthetic Federal Day", 409);
        assertThat(worldSnapshot()).isEqualTo(once);
        schedule((UUID) entitlements().get(0).get("id"), SEP8.plusDays(1), 200);
        schedule((UUID) entitlements().get(1).get("id"), SEP8, 409);                        // the holiday itself is refused
    }

    @Test
    void aFailureAnywhereInTheDisplacementRollsBackTheWholeBindingHoliday() throws Exception {
        threeScheduled();
        String before = worldSnapshot();
        blockNotifications("SUBSTITUTE_SCHEDULED");
        assertThat(status(post("/api/leave/holidays/binding-federal"), admin,
                Map.of("date", SEP8.toString(), "name", "Synthetic Federal Day", "confirmed", true))).isEqualTo(500);
        OWNER_JDBC.execute("ALTER TABLE notification DROP CONSTRAINT ck_test_block_n");
        assertThat(worldSnapshot()).isEqualTo(before);
        for (String action : new String[]{"SUBSTITUTE_DISPLACED", "HOLIDAY_BINDING_ADDED"}) {
            blockAudit(action);
            assertThat(status(post("/api/leave/holidays/binding-federal"), admin,
                    Map.of("date", SEP8.toString(), "name", "Synthetic Federal Day", "confirmed", true))).as(action).isEqualTo(500);
            unblockAudit2();
            assertThat(worldSnapshot()).as(action).isEqualTo(before);
        }
        assertThat(count("SELECT count(*) FROM holiday WHERE holiday_date = ?", SEP8)).isZero();
        assertThat(count("SELECT count(*) FROM employee_substitute_holiday WHERE scheduled_date = ?", SEP8)).isEqualTo(3);
        bind(SEP8, "Synthetic Federal Day", 201);                                      // and it works when nothing fails
    }

    @Test
    void aLockedMonthRefusesTheBindingHolidayAndNothingIsDisplaced() throws Exception {
        threeScheduled();
        guard.lock(YearMonth.of(2026, 9));
        String before = worldSnapshot();
        bind(SEP8, "Synthetic Federal Day", 409);
        assertThat(worldSnapshot()).isEqualTo(before);
        assertThat(count("SELECT count(*) FROM employee_substitute_holiday WHERE scheduled_date = ?", SEP8)).isEqualTo(3);
    }

    @Test
    void anOptionalEventIsStillRefusedWhileAnEmployeeHasThatDateScheduled() throws Exception {
        threeScheduled();
        call(post("/api/leave/calendar-years/2026/reopen"), admin, Map.of("reason", "synthetic"), 200);
        String before = worldSnapshot();
        adopt(SEP8, "Synthetic State Event", 409);
        assertThat(worldSnapshot()).isEqualTo(before);
    }

    // ---- statutory replacements move in place --------------------------------------------------------------

    /** 30 August 2026 is a Sunday holiday; its replacement is Monday 31 August, inside Employee B's approved annual leave. */
    UUID sundayWithReferencedReplacement() throws Exception {
        draftYear(2026);
        call(post("/api/leave/holidays"), admin,
                Map.of("date", "2026-08-30", "name", "Synthetic Sunday Event", "type", "OPTIONAL_COMPANY_PAID"), 201);
        UUID derived = OWNER_JDBC.queryForObject("SELECT id FROM holiday WHERE holiday_type = 'STATUTORY_SUBSTITUTE'", UUID.class);
        assertThat(OWNER_JDBC.queryForObject("SELECT holiday_date::text FROM holiday WHERE id = ?", String.class, derived))
                .isEqualTo("2026-08-31");
        allocate(acc.employeeBId(), 20);
        UUID leave = leaveId(leave(empB, "ANNUAL", LocalDate.of(2026, 8, 31), LocalDate.of(2026, 9, 4), 201));
        assertThat(OWNER_JDBC.queryForObject("SELECT counted_days FROM leave_request WHERE id = ?", Integer.class, leave))
                .isEqualTo(4);
        approveLeave(leave);
        completeYear(2026);                                                     // back to Complete: a binding holiday still works
        assertThat(entitlements()).hasSize(1);
        assertThat(entitlements().get(0).get("origin_holiday_id")).isEqualTo(derived);
        assertThat(entitlements().get(0).get("origin_holiday_type")).isEqualTo("STATUTORY_SUBSTITUTE");
        return derived;
    }

    @Test
    void aBindingHolidayShiftsAReferencedReplacementInPlaceAndDisplacesAScheduleOnTheLandingDate() throws Exception {
        UUID derived = sundayWithReferencedReplacement();
        // Employee A has an approved annual leave with its own entitlement, scheduled on Tuesday 1 September (the landing date).
        holiday(LocalDate.of(2026, 9, 9));
        allocate(acc.employeeAId(), 20);
        approveLeave(leaveId(leave(empA, "ANNUAL", LocalDate.of(2026, 9, 7), LocalDate.of(2026, 9, 11), 201)));
        UUID aEntitlement = (UUID) OWNER_JDBC.queryForMap("SELECT id FROM employee_substitute_holiday WHERE employee_id = ?",
                acc.employeeAId()).get("id");
        LocalDate sep1 = LocalDate.of(2026, 9, 1);
        schedule(aEntitlement, sep1, 200);
        long version = OWNER_JDBC.queryForObject("SELECT version FROM holiday WHERE id = ?", Long.class, derived);
        var snapshot = OWNER_JDBC.queryForMap("SELECT * FROM employee_substitute_holiday WHERE origin_holiday_id = ?", derived);

        // A binding Federal holiday lands on the replacement's Monday: the replacement shifts to Tuesday 1 September.
        JsonNode result = bind(LocalDate.of(2026, 8, 31), "Synthetic Federal Day", 201);
        assertThat(OWNER_JDBC.queryForObject("SELECT holiday_date::text FROM holiday WHERE id = ?", String.class, derived))
                .isEqualTo("2026-09-01");                                        // the SAME row, moved
        assertThat(OWNER_JDBC.queryForObject("SELECT version FROM holiday WHERE id = ?", Long.class, derived)).isEqualTo(version + 1);
        assertThat(OWNER_JDBC.queryForObject("SELECT replacement_reason FROM holiday WHERE id = ?", String.class, derived))
                .isEqualTo("SUNDAY_REST_DAY");
        assertThat(count("SELECT count(*) FROM holiday WHERE holiday_type = 'STATUTORY_SUBSTITUTE'")).isEqualTo(1);
        assertThat(audits("HOLIDAY_REPLACEMENT_MOVED")).isEqualTo(1);
        String movedAudit = OWNER_JDBC.queryForObject("SELECT summary::text FROM audit_event WHERE action = 'HOLIDAY_REPLACEMENT_MOVED'",
                String.class);
        assertThat(movedAudit).contains("2026-08-31").contains("2026-09-01");
        assertThat(audits("HOLIDAY_REPLACEMENT_REMOVED")).isZero();
        // The entitlement is still valid and its snapshot is a historical fact (the old date, not the new one).
        var after = OWNER_JDBC.queryForMap("SELECT * FROM employee_substitute_holiday WHERE id = ?", snapshot.get("id"));
        assertThat(after).isEqualTo(snapshot);
        // The schedule that sat on the landing date was displaced; Employee B's leave now excludes both days.
        assertThat(result.get("substitutesDisplaced").asInt()).isEqualTo(1);
        assertThat(OWNER_JDBC.queryForObject("SELECT status FROM employee_substitute_holiday WHERE id = ?", String.class,
                aEntitlement)).isEqualTo("ENTITLED");
        assertThat(OWNER_JDBC.queryForObject("SELECT counted_days FROM leave_request WHERE employee_id = ? AND leave_type = 'ANNUAL' "
                + "AND start_date = '2026-08-31'", Integer.class, acc.employeeBId())).isEqualTo(3);
        // Two paid holiday days inside the leave: the Federal day gets its own entitlement beside the moved replacement's.
        assertThat(count("SELECT count(*) FROM employee_substitute_holiday WHERE employee_id = ?", acc.employeeBId())).isEqualTo(2);
        assertThat(OWNER_JDBC.queryForObject("SELECT status FROM holiday_calendar_year WHERE calendar_year = 2026", String.class))
                .isEqualTo("COMPLETE");
        assertLeaveInvariants();

        // A second shift (another Federal holiday on 1 September) moves the same row again, two days from its start.
        bind(sep1, "Synthetic Federal Day Two", 201);
        assertThat(OWNER_JDBC.queryForObject("SELECT holiday_date::text FROM holiday WHERE id = ?", String.class, derived))
                .isEqualTo("2026-09-02");
        assertThat(OWNER_JDBC.queryForObject("SELECT version FROM holiday WHERE id = ?", Long.class, derived)).isEqualTo(version + 2);
        assertThat(count("SELECT count(*) FROM employee_substitute_holiday WHERE employee_id = ?", acc.employeeBId())).isEqualTo(3);
        assertThat(OWNER_JDBC.queryForObject("SELECT counted_days FROM leave_request WHERE employee_id = ? AND leave_type = 'ANNUAL' "
                + "AND start_date = '2026-08-31'", Integer.class, acc.employeeBId())).isEqualTo(2);
        assertLeaveInvariants();
        // A retry of the same binding holiday does nothing (no duplicate entitlement or audit).
        long audits = count("SELECT count(*) FROM audit_event");
        bind(sep1, "Synthetic Federal Day Two", 409);
        assertThat(count("SELECT count(*) FROM audit_event")).isEqualTo(audits);
    }

    @Test
    void aShiftedReplacementIsRolledBackWithTheRestWhenAnAuditFails() throws Exception {
        UUID derived = sundayWithReferencedReplacement();
        String before = worldSnapshot();
        String derivedDate = OWNER_JDBC.queryForObject("SELECT holiday_date::text FROM holiday WHERE id = ?", String.class, derived);
        blockAudit("HOLIDAY_REPLACEMENT_MOVED");
        assertThat(status(post("/api/leave/holidays/binding-federal"), admin,
                Map.of("date", "2026-08-31", "name", "Synthetic Federal Day", "confirmed", true))).isEqualTo(500);
        unblockAudit2();
        assertThat(worldSnapshot()).isEqualTo(before);
        assertThat(OWNER_JDBC.queryForObject("SELECT holiday_date::text FROM holiday WHERE id = ?", String.class, derived))
                .isEqualTo(derivedDate);
    }

    @Test
    void anOrdinaryEditStillCannotMoveOrRemoveAReferencedReplacement() throws Exception {
        UUID derived = sundayWithReferencedReplacement();
        call(post("/api/leave/calendar-years/2026/reopen"), admin, Map.of("reason", "synthetic"), 200);
        String before = worldSnapshot();
        // A holiday on the replacement's date would move it (and the live leave covers it): refused, nothing changes.
        call(post("/api/leave/holidays"), admin,
                Map.of("date", "2026-08-31", "name", "Ordinary Monday", "type", "ADDITIONAL_FEDERAL"), 409);
        // Removing the Sunday origin would remove the referenced replacement: refused.
        UUID sunday = OWNER_JDBC.queryForObject("SELECT replaces_holiday_id FROM holiday WHERE id = ?", UUID.class, derived);
        call(delete("/api/leave/holidays/" + sunday), admin, null, 409);
        assertThat(worldSnapshot()).isEqualTo(before);
    }
}
