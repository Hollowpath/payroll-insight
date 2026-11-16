package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.portfolio.hrpayroll.OvertimeTestConfigs.StubMonthGuardConfig;
import com.portfolio.hrpayroll.OvertimeTestConfigs.TestClockConfig;
import java.sql.Connection;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;

/** Step 4 correction: legacy approved leave, employment-date guard, status filter and displacement lock order. */
@Import({TestClockConfig.class, StubMonthGuardConfig.class})
class Step4CorrectionIT extends Step4TestBase {
    static final long CALENDAR_LOCK = 7_201_100_001L;

    // ---- legacy approved leave -----------------------------------------------------------------------------

    UUID legacyLeave(UUID employee, String type, String start, String end, int counted, String status) {
        UUID id = UUID.randomUUID();
        boolean decided = status.equals("APPROVED") || status.equals("REJECTED");
        OWNER_JDBC.update("INSERT INTO leave_request (id, employee_id, leave_type, start_date, end_date, counted_days, reason, status, "
                + "submitted_by, submitted_at, decided_by, decided_at, cancelled_at, version) VALUES (?, ?, ?, ?::date, ?::date, ?, 'x', ?, "
                + "?, now(), ?, ?, ?, 0)", id, employee, type, start, end, counted, status, employee,
                decided ? UUID.randomUUID() : null, decided ? java.time.OffsetDateTime.now() : null,
                status.equals("CANCELLED") ? java.time.OffsetDateTime.now() : null);
        if (counted > 0) {
            OWNER_JDBC.update("INSERT INTO leave_request_month (request_id, month_start, counted_days) VALUES (?, date_trunc('month', ?::date), ?)",
                    id, start, counted);
        }
        return id;
    }

    UUID legacyHoliday(String date, String name) {
        UUID id = UUID.randomUUID();
        OWNER_JDBC.update("INSERT INTO holiday (id, holiday_date, name, holiday_type, version, created_at, updated_at) "
                + "VALUES (?, ?::date, ?, 'UNCLASSIFIED', 0, now(), now())", id, date, name);
        return id;
    }

    void classify(UUID holiday) throws Exception {
        call(post("/api/leave/holidays/" + holiday + "/classify"), admin, Map.of("type", "OPTIONAL_COMPANY_PAID"), 200);
    }

    @Test
    void classifyingLegacyHolidaysCreatesEachMissingEntitlementOnceAndCompletionRepeatsNothing() throws Exception {
        // The state a V7/V8 upgrade leaves: a legacy-complete year, UNCLASSIFIED holidays, approved leave with no entitlements.
        OWNER_JDBC.update("DELETE FROM holiday_calendar_year WHERE calendar_year = 2026");
        OWNER_JDBC.update("INSERT INTO holiday_calendar_year (calendar_year, status, completed_by, completed_at, version, updated_at) "
                + "VALUES (2026, 'COMPLETE', ?, now(), 0, now())", UUID.randomUUID());
        UUID hAnnual = legacyHoliday("2026-08-26", "Legacy A");
        UUID hUnpaid = legacyHoliday("2026-09-02", "Legacy B");
        UUID hRejected = legacyHoliday("2026-09-09", "Legacy C");
        UUID hSaturday = legacyHoliday("2026-09-19", "Legacy D");
        UUID hOutside = legacyHoliday("2026-09-23", "Legacy E");
        UUID annual = legacyLeave(acc.employeeAId(), "ANNUAL", "2026-08-24", "2026-08-28", 4, "APPROVED");
        legacyLeave(acc.employeeBId(), "UNPAID", "2026-08-31", "2026-09-04", 4, "APPROVED");
        legacyLeave(acc.employeeBId(), "ANNUAL", "2026-09-07", "2026-09-11", 4, "REJECTED");
        legacyLeave(acc.employeeBId(), "ANNUAL", "2026-09-14", "2026-09-18", 5, "CANCELLED");
        legacyLeave(acc.employeeAId(), "ANNUAL", "2026-09-14", "2026-09-20", 5, "APPROVED");        // the Saturday is inside
        legacyLeave(acc.officerId(), "ANNUAL", "2026-09-21", "2026-09-25", 4, "APPROVED");
        OWNER_JDBC.update("UPDATE employee SET last_working_day = '2026-09-22' WHERE id = ?", acc.officerId());
        String countsBefore = OWNER_JDBC.queryForList("SELECT id::text || counted_days FROM leave_request ORDER BY id", String.class).toString();

        assertThat(entitlements()).isEmpty();                                   // UNCLASSIFIED rows are never paid holidays
        call(post("/api/leave/calendar-years/2026/reopen"), admin, Map.of("reason", "synthetic"), 200);
        assertThat(entitlements()).isEmpty();

        classify(hAnnual);                                                      // the only one that is due
        assertThat(entitlements()).hasSize(1);
        assertThat(entitlements().get(0).get("leave_request_id")).isEqualTo(annual);
        assertThat(entitlements().get(0).get("employee_id")).isEqualTo(acc.employeeAId());
        assertThat(entitlements().get(0).get("origin_holiday_type")).isEqualTo("OPTIONAL_COMPANY_PAID");
        for (UUID h : List.of(hUnpaid, hRejected, hSaturday, hOutside)) {
            classify(h);                                                        // unpaid, rejected/cancelled, weekend, outside employment
        }
        assertThat(entitlements()).hasSize(1);
        assertThat(audits("SUBSTITUTE_ENTITLEMENT_CREATED")).isEqualTo(1);
        // Counted days never change merely because an already non-working date became typed.
        assertThat(OWNER_JDBC.queryForList("SELECT id::text || counted_days FROM leave_request ORDER BY id", String.class).toString())
                .isEqualTo(countsBefore);
        assertLeaveInvariants();

        completeOk(2026);                                                       // the safety check finds nothing more to do
        call(post("/api/leave/calendar-years/2026/reopen"), admin, Map.of("reason", "again"), 200);
        completeOk(2026);
        assertThat(entitlements()).hasSize(1);
        assertThat(audits("SUBSTITUTE_ENTITLEMENT_CREATED")).isEqualTo(1);
    }

    @Test
    void completionIsAnIdempotentSafetyNetForTypedHolidaysThatNeverWentThroughClassification() throws Exception {
        allocate(acc.employeeAId(), 20);
        call(post("/api/leave/calendar-years/2026/reopen"), admin, Map.of("reason", "synthetic"), 200);
        // Typed (not UNCLASSIFIED) and approved before entitlements existed: neither classification nor an edit touched them.
        OWNER_JDBC.update("INSERT INTO holiday (id, holiday_date, name, holiday_type, version, created_at, updated_at) "
                + "VALUES (?, '2026-09-30', 'Typed earlier', 'OPTIONAL_COMPANY_PAID', 0, now(), now())", UUID.randomUUID());
        UUID leave = legacyLeave(acc.employeeAId(), "ANNUAL", "2026-09-28", "2026-10-02", 4, "APPROVED");
        assertThat(entitlements()).isEmpty();
        completeOk(2026);
        assertThat(entitlements()).hasSize(1);
        assertThat(entitlements().get(0).get("leave_request_id")).isEqualTo(leave);
        assertThat(audits("SUBSTITUTE_ENTITLEMENT_CREATED")).isEqualTo(1);
        call(post("/api/leave/calendar-years/2026/reopen"), admin, Map.of("reason", "again"), 200);
        completeOk(2026);
        assertThat(entitlements()).hasSize(1);
        assertThat(audits("SUBSTITUTE_ENTITLEMENT_CREATED")).isEqualTo(1);
    }

    // ---- employment dates ----------------------------------------------------------------------------------

    Map<String, Object> employeeBody(String name, String identity, String email, long version, String join, String last) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("fullName", name);
        m.put("identityNumber", identity);
        m.put("dateOfBirth", "1992-04-20");
        m.put("loginEmail", email);
        m.put("joinDate", join);
        if (last != null) m.put("lastWorkingDay", last);
        m.put("taxResidency", "RESIDENT");
        m.put("maritalStatus", "SINGLE");
        m.put("dependants", "NONE");
        m.put("version", version);
        return m;
    }

    long employeeVersion(UUID id) {
        return OWNER_JDBC.queryForObject("SELECT version FROM employee WHERE id = ?", Long.class, id);
    }

    int putA(String join, String last) throws Exception {
        return status(put("/api/employees/" + acc.employeeAId()), admin,
                employeeBody("Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid", employeeVersion(acc.employeeAId()), join, last));
    }

    String employeeState(UUID id) {
        return OWNER_JDBC.queryForMap("SELECT * FROM employee WHERE id = ?", id) + "|"
                + OWNER_JDBC.queryForList("SELECT * FROM salary_version WHERE employee_id = ?", id) + "|"
                + OWNER_JDBC.queryForList("SELECT status || coalesce(scheduled_date::text, '-') FROM employee_substitute_holiday", String.class)
                + "|audits=" + count("SELECT count(*) FROM audit_event");
    }

    /** Employee A: approved leave on 24-28 August with two holidays, so two entitlements; one scheduled on 8 September. */
    UUID scheduledOnSep8() throws Exception {
        allocate(acc.employeeAId(), 20);
        holiday(LocalDate.of(2026, 8, 26));
        approveLeave(leaveId(leave(empA, "ANNUAL", L_MON, L_FRI, 201)));
        UUID e = onlyEntitlement();
        schedule(e, LocalDate.of(2026, 9, 8), 200);
        return e;
    }

    @Test
    void aLastWorkingDayEqualToTheScheduledDateIsValidAndOneDayEarlierIsRefusedWithNothingChanged() throws Exception {
        scheduledOnSep8();
        String before = employeeState(acc.employeeAId());
        status(put("/api/employees/" + acc.employeeAId()), admin,
                employeeBody("Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid", employeeVersion(acc.employeeAId()), "2025-03-03", "2026-09-07"));
        JsonNode refused = call(put("/api/employees/" + acc.employeeAId()), admin,
                employeeBody("Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid", employeeVersion(acc.employeeAId()), "2025-03-03", "2026-09-07"), 409);
        assertThat(refused.get("errors").has("lastWorkingDay")).isTrue();
        assertThat(employeeState(acc.employeeAId())).isEqualTo(before);
        assertThat(putA("2025-03-03", "2026-09-08")).isEqualTo(200);                        // equal to the scheduled date
        assertThat(OWNER_JDBC.queryForObject("SELECT last_working_day::text FROM employee WHERE id = ?", String.class, acc.employeeAId()))
                .isEqualTo("2026-09-08");
    }

    @Test
    void aJoinDateEqualToTheScheduledDateIsValidAndOneDayLaterIsRefusedWithNothingChanged() throws Exception {
        // Employee B: approved leave late in the year (so the leave check does not interfere), scheduled on 8 September.
        allocate(acc.employeeBId(), 20);
        OWNER_JDBC.update("INSERT INTO holiday (id, holiday_date, name, holiday_type, version, created_at, updated_at) "
                + "VALUES (?, '2026-12-09', 'Late holiday', 'OPTIONAL_COMPANY_PAID', 0, now(), now())", UUID.randomUUID());
        approveLeave(leaveId(leave(empB, "ANNUAL", LocalDate.of(2026, 12, 7), LocalDate.of(2026, 12, 11), 201)));
        schedule(onlyEntitlement(), LocalDate.of(2026, 9, 8), 200);
        String before = employeeState(acc.employeeBId());
        JsonNode refused = call(put("/api/employees/" + acc.employeeBId()), admin,
                employeeBody("Test Employee B", EMPLOYEE_B_IDENTITY, "b@example.invalid", employeeVersion(acc.employeeBId()), "2026-09-09", null), 409);
        assertThat(refused.get("errors").has("joinDate")).isTrue();
        assertThat(employeeState(acc.employeeBId())).isEqualTo(before);
        call(put("/api/employees/" + acc.employeeBId()), admin,
                employeeBody("Test Employee B", EMPLOYEE_B_IDENTITY, "b@example.invalid", employeeVersion(acc.employeeBId()), "2026-09-08", null), 200);
    }

    @Test
    void schedulingAndAnEmploymentCorrectionRacingNeverCommitAnInvalidState() throws Exception {
        allocate(acc.employeeAId(), 20);
        for (boolean schedulingFirst : new boolean[]{true, false}) {
            OWNER_JDBC.update("DELETE FROM employee_substitute_holiday_event");
            OWNER_JDBC.update("DELETE FROM employee_substitute_holiday");
            OWNER_JDBC.update("DELETE FROM leave_request_month");
            OWNER_JDBC.update("DELETE FROM leave_request");
            OWNER_JDBC.update("DELETE FROM holiday");
            OWNER_JDBC.update("UPDATE employee SET last_working_day = NULL WHERE id = ?", acc.employeeAId());
            holiday(LocalDate.of(2026, 8, 26));
            approveLeave(leaveId(leave(empA, "ANNUAL", L_MON, L_FRI, 201)));
            UUID e = onlyEntitlement();
            ExecutorService pool = Executors.newFixedThreadPool(2);
            int scheduleStatus, putStatus;
            try (Connection holder = OWNER_JDBC.getDataSource().getConnection()) {
                holder.setAutoCommit(false);
                try (var st = holder.createStatement()) {
                    st.execute("SELECT id FROM employee WHERE id = '" + acc.employeeAId() + "' FOR UPDATE");
                }
                long version = employeeVersion(acc.employeeAId());
                java.util.concurrent.Callable<Integer> scheduling = () -> status(post("/api/substitute-holidays/" + e + "/schedule"),
                        admin, Map.of("scheduledDate", "2026-09-08"));
                java.util.concurrent.Callable<Integer> correcting = () -> status(put("/api/employees/" + acc.employeeAId()), admin,
                        employeeBody("Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid", version, "2025-03-03", "2026-09-07"));
                Future<Integer> first = pool.submit(schedulingFirst ? scheduling : correcting);
                Thread.sleep(700);
                Future<Integer> second = pool.submit(schedulingFirst ? correcting : scheduling);
                Thread.sleep(700);
                assertThat(first.isDone() || second.isDone()).as("both wait for the employee row").isFalse();
                holder.commit();
                int a = first.get(20, TimeUnit.SECONDS), b = second.get(20, TimeUnit.SECONDS);
                scheduleStatus = schedulingFirst ? a : b;
                putStatus = schedulingFirst ? b : a;
            } finally {
                pool.shutdownNow();
            }
            if (schedulingFirst) {
                assertThat(scheduleStatus).isEqualTo(200);
                assertThat(putStatus).isEqualTo(409);            // the correction sees the scheduled date and refuses
            } else {
                assertThat(putStatus).isEqualTo(200);
                assertThat(scheduleStatus).isEqualTo(400);       // scheduling sees the new last working day and refuses
            }
            assertThat(count("SELECT count(*) FROM employee_substitute_holiday s JOIN employee e ON e.id = s.employee_id "
                    + "WHERE s.scheduled_date > e.last_working_day OR s.scheduled_date < e.join_date")).isZero();
        }
    }

    // ---- status filter -------------------------------------------------------------------------------------

    @Test
    void theManagementStatusFilterAcceptsOnlyEntitledOrScheduled() throws Exception {
        scheduledOnSep8();
        assertThat(call(get("/api/substitute-holidays?status=SCHEDULED"), admin, null, 200).size()).isEqualTo(1);
        assertThat(call(get("/api/substitute-holidays?status=entitled"), officer, null, 200).size()).isZero();
        assertThat(call(get("/api/substitute-holidays?status="), admin, null, 200).size()).isEqualTo(1);       // blank = no filter
        for (String bad : new String[]{"DONE", "ALL", "PENDING", "x"}) {
            JsonNode r = call(get("/api/substitute-holidays?status=" + bad), admin, null, 400);
            assertThat(r.get("errors").has("status")).as(bad).isTrue();
        }
    }

    // ---- displacement lock order ---------------------------------------------------------------------------

    boolean isLocked(UUID employee) throws Exception {
        try (Connection c = OWNER_JDBC.getDataSource().getConnection()) {
            c.setAutoCommit(false);
            try (var st = c.createStatement()) {
                st.execute("SELECT id FROM employee WHERE id = '" + employee + "' FOR UPDATE NOWAIT");
                return false;
            } catch (java.sql.SQLException ex) {
                return "55P03".equals(ex.getSQLState());
            } finally {
                c.rollback();
            }
        }
    }

    @Test
    void displacementLocksTheCalendarThenTheScheduledEmployeesInAscendingOrder() throws Exception {
        holiday(LocalDate.of(2026, 8, 26));
        for (UUID e : new UUID[]{acc.employeeAId(), acc.employeeBId(), acc.officerId()}) allocate(e, 20);
        approveLeave(leaveId(leave(empA, "ANNUAL", L_MON, L_FRI, 201)));
        approveLeave(leaveId(leave(empB, "ANNUAL", L_MON, L_FRI, 201)));
        call(post("/api/approvals/" + leaveId(leave(officer, "ANNUAL", L_MON, L_FRI, 201)) + "/approve"), admin, null, 200);
        for (Map<String, Object> row : entitlements()) schedule((UUID) row.get("id"), LocalDate.of(2026, 9, 8), 200);
        List<UUID> ids = OWNER_JDBC.queryForList("SELECT id FROM employee WHERE id IN (?, ?, ?) ORDER BY id", UUID.class,
                acc.employeeAId(), acc.employeeBId(), acc.officerId());
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try (Connection holder = OWNER_JDBC.getDataSource().getConnection()) {
            holder.setAutoCommit(false);
            try (var st = holder.createStatement()) {
                st.execute("SELECT id FROM employee WHERE id = '" + ids.get(1) + "' FOR UPDATE");
            }
            Future<Integer> binding = pool.submit(() -> status(post("/api/leave/holidays/binding-federal"), admin,
                    Map.of("date", "2026-09-08", "name", "Synthetic Federal Day", "confirmed", true)));
            for (int i = 0; i < 100 && !isLocked(ids.get(0)); i++) Thread.sleep(100);
            assertThat(isLocked(ids.get(0))).as("the lowest scheduled employee is locked first").isTrue();
            assertThat(isLocked(ids.get(2))).as("the highest is not locked yet").isFalse();
            assertThat(count("SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND granted AND mode = 'ExclusiveLock' "
                    + "AND ((classid::bigint << 32) | objid::bigint) = " + CALENDAR_LOCK)).isEqualTo(1);
            holder.commit();
            assertThat(binding.get(20, TimeUnit.SECONDS)).isEqualTo(201);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("SELECT count(*) FROM employee_substitute_holiday WHERE status = 'ENTITLED'")).isEqualTo(3);
    }
}
