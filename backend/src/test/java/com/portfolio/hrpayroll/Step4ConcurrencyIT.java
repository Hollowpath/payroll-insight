package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.portfolio.hrpayroll.OvertimeTestConfigs.StubMonthGuardConfig;
import com.portfolio.hrpayroll.OvertimeTestConfigs.TestClockConfig;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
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

/** Payroll Step 4: lock order and races around binding holidays, leave approval, overtime and scheduling. */
@Import({TestClockConfig.class, StubMonthGuardConfig.class})
class Step4ConcurrencyIT extends Step4TestBase {
    static final long CALENDAR_LOCK = 7_201_100_001L;

    boolean isLocked(UUID employee) throws Exception {
        try (Connection c = OWNER_JDBC.getDataSource().getConnection()) {
            c.setAutoCommit(false);
            try (var st = c.createStatement()) {
                st.execute("SELECT id FROM employee WHERE id = '" + employee + "' FOR UPDATE NOWAIT");
                return false;
            } catch (SQLException e) {
                return "55P03".equals(e.getSQLState());
            } finally {
                c.rollback();
            }
        }
    }

    void awaitTrue(java.util.concurrent.Callable<Boolean> condition, String what) throws Exception {
        for (int i = 0; i < 100; i++) {
            if (condition.call()) return;
            Thread.sleep(100);
        }
        throw new AssertionError("never became true: " + what);
    }

    // ---- lock order ----------------------------------------------------------------------------------------

    @Test
    void aBindingHolidayTakesTheCalendarLockThenTheEmployeesInAscendingOrderAndEverythingElseQueuesBehindIt() throws Exception {
        allocate(acc.employeeAId(), 20);
        allocate(acc.employeeBId(), 20);
        leave(empA, "ANNUAL", L_MON, L_FRI, 201);
        UUID approveTarget = leaveId(leave(empB, "ANNUAL", L_MON, L_FRI, 201));
        leave(officer, "UNPAID", L_MON, L_FRI, 201);
        List<UUID> ids = OWNER_JDBC.queryForList("SELECT id FROM employee WHERE id IN (?, ?, ?) ORDER BY id", UUID.class,
                acc.employeeAId(), acc.employeeBId(), acc.officerId());
        UUID lowest = ids.get(0), middle = ids.get(1), highest = ids.get(2);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (Connection holder = OWNER_JDBC.getDataSource().getConnection()) {
            holder.setAutoCommit(false);
            try (var st = holder.createStatement()) {              // someone holds the middle employee's row only
                st.execute("SELECT id FROM employee WHERE id = '" + middle + "' FOR UPDATE");
            }
            Future<Integer> binding = pool.submit(() -> status(post("/api/leave/holidays/binding-federal"), admin,
                    Map.of("date", "2026-08-26", "name", "Synthetic Federal Day", "confirmed", true)));
            // The binding already holds the exclusive calendar lock and the LOWEST employee, and waits for the middle one.
            awaitTrue(() -> isLocked(lowest), "the lowest employee is locked first");
            assertThat(isLocked(highest)).as("the highest employee is not locked yet").isFalse();
            assertThat(count("SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND granted AND mode = 'ExclusiveLock' "
                    + "AND ((classid::bigint << 32) | objid::bigint) = " + CALENDAR_LOCK)).isEqualTo(1);
            assertThat(binding.isDone()).isFalse();
            // A leave approval needs the shared calendar lock, so it cannot overtake the binding.
            Future<Integer> approval = pool.submit(() -> status(post("/api/approvals/" + approveTarget + "/approve"), officer, null));
            Thread.sleep(700);
            assertThat(approval.isDone()).as("the approval queues behind the binding holiday").isFalse();
            holder.commit();
            assertThat(binding.get(20, TimeUnit.SECONDS)).isEqualTo(201);
            assertThat(approval.get(20, TimeUnit.SECONDS)).isEqualTo(200);
        } finally {
            pool.shutdownNow();
        }
        // The approval saw the recounted request and the new holiday: exactly one entitlement, four counted days.
        assertThat(entitlements()).hasSize(1);
        assertThat(count("SELECT counted_days FROM leave_request WHERE id = ?", approveTarget)).isEqualTo(4);
        assertLeaveInvariants();
    }

    @Test
    void twoBindingHolidaysAffectingTheSameEmployeesNeverDeadlock() throws Exception {
        allocate(acc.employeeAId(), 20);
        allocate(acc.employeeBId(), 20);
        leave(empA, "ANNUAL", L_MON, L_FRI, 201);
        leave(empB, "ANNUAL", L_MON, L_FRI, 201);
        leave(officer, "UNPAID", L_MON, L_FRI, 201);
        List<Integer> r = concurrently(4, i -> status(post("/api/leave/holidays/binding-federal"), admin,
                Map.of("date", L_MON.plusDays(i).toString(), "name", "Synthetic Federal Day " + i, "confirmed", true)));
        assertThat(r).containsOnly(201);
        assertThat(count("SELECT count(*) FROM leave_request WHERE counted_days = 1")).isEqualTo(3);
        assertLeaveInvariants();
    }

    // ---- holiday adoption against leave approval -----------------------------------------------------------

    @Test
    void aBindingHolidayRacingLeaveApprovalCreatesExactlyOneEntitlementEitherWay() throws Exception {
        for (int round = 0; round < 6; round++) {
            CreatedLogin e = newEmployee(60 + round);
            allocate(e.id(), 20);
            LocalDate monday = LocalDate.of(2026, 9, 7).plusWeeks(round);
            LocalDate holiday = monday.plusDays(2);
            UUID request = leaveId(leave(e.token(), "ANNUAL", monday, monday.plusDays(4), 201));
            List<Integer> r = concurrently(2, i -> i == 0
                    ? status(post("/api/approvals/" + request + "/approve"), officer, null)
                    : status(post("/api/leave/holidays/binding-federal"), admin,
                            Map.of("date", holiday.toString(), "name", "Synthetic Federal Day", "confirmed", true)));
            assertThat(r).as("round %s", round).containsExactly(200, 201);
            assertThat(count("SELECT count(*) FROM employee_substitute_holiday WHERE leave_request_id = ?", request))
                    .as("round %s", round).isEqualTo(1);
            assertThat(count("SELECT counted_days FROM leave_request WHERE id = ?", request)).isEqualTo(4);
            assertThat(OWNER_JDBC.queryForObject("SELECT status FROM leave_request WHERE id = ?", String.class, request))
                    .isEqualTo("APPROVED");
        }
        assertLeaveInvariants();
    }

    // ---- holiday adoption against overtime -----------------------------------------------------------------

    @Test
    void aBindingHolidayRacingOvertimeSubmissionNeverLeavesLiveOvertimeOnAHoliday() throws Exception {
        for (int round = 0; round < 6; round++) {
            CreatedLogin e = newEmployee(70 + round);
            LocalDate date = LocalDate.of(2026, 8, 3).plusDays(round % 5).plusWeeks(round / 5);
            List<Integer> r = concurrently(2, i -> i == 0
                    ? submitStatus(e.token(), date, 60)
                    : status(post("/api/leave/holidays/binding-federal"), admin,
                            Map.of("date", date.toString(), "name", "Synthetic Federal Day " + date, "confirmed", true)));
            assertThat(r.get(1)).as("round %s: %s", round, r).isEqualTo(201);
            assertThat(r.get(0)).as("round %s: %s", round, r).isIn(201, 400);
        }
        assertThat(count("SELECT count(*) FROM overtime_entry o JOIN holiday h ON h.holiday_date = o.work_date "
                + "WHERE o.status IN ('PENDING','APPROVED')")).isZero();
    }

    @Test
    void aBindingHolidayRacingOvertimeApprovalAlwaysEndsInvalidatedNeverApprovedOnAHoliday() throws Exception {
        for (int round = 0; round < 6; round++) {
            CreatedLogin e = newEmployee(80 + round);
            LocalDate date = LocalDate.of(2026, 8, 3).plusDays(round % 5).plusWeeks(round / 5);
            UUID entry = UUID.fromString(submit(e.token(), date, 60, 201).get("id").asText());
            List<Integer> r = concurrently(2, i -> i == 0
                    ? status(post(otApprove(entry)), officer, null)
                    : status(post("/api/leave/holidays/binding-federal"), admin,
                            Map.of("date", date.toString(), "name", "Synthetic Federal Day " + date, "confirmed", true)));
            assertThat(r.get(1)).as("round %s: %s", round, r).isEqualTo(201);
            assertThat(r.get(0)).as("round %s: %s", round, r).isIn(200, 409);
            assertThat(overtimeStatus(entry)).as("round %s", round).isEqualTo("INVALIDATED");
        }
        assertThat(count("SELECT count(*) FROM overtime_entry o JOIN holiday h ON h.holiday_date = o.work_date "
                + "WHERE o.status IN ('PENDING','APPROVED')")).isZero();
    }

    // ---- scheduling ----------------------------------------------------------------------------------------

    @Test
    void concurrentSchedulingNeverCreatesTwoSubstituteDaysOnOneDate() throws Exception {
        allocate(acc.employeeAId(), 20);
        holiday(LocalDate.of(2026, 8, 26));
        holiday(LocalDate.of(2026, 8, 27));
        approveLeave(leaveId(leave(empA, "ANNUAL", L_MON, L_FRI, 201)));
        List<UUID> ids = new ArrayList<>();
        entitlements().forEach(row -> ids.add((UUID) row.get("id")));
        assertThat(ids).hasSize(2);
        for (int round = 0; round < 4; round++) {
            LocalDate date = LocalDate.of(2026, 9, 8).plusDays(round);
            List<Integer> r = concurrently(4, i -> status(post("/api/substitute-holidays/" + ids.get(i % 2) + "/schedule"),
                    admin, Map.of("scheduledDate", date.toString())));
            // The first to run wins; the same entitlement may then be rescheduled to the same date (409), and the other
            // entitlement can never take it.
            assertThat(r).as("round %s", round).containsOnly(200, 409);
            assertThat(count("SELECT count(*) FROM employee_substitute_holiday WHERE scheduled_date = ?", date))
                    .as("round %s", round).isEqualTo(1);
            // Free the date for the next round by moving the holder far away.
            UUID holder = OWNER_JDBC.queryForObject("SELECT id FROM employee_substitute_holiday WHERE scheduled_date = ?",
                    UUID.class, date);
            schedule(holder, LocalDate.of(2026, 11, 2).plusDays(round), 200);
        }
        assertThat(count("SELECT count(*) FROM (SELECT scheduled_date FROM employee_substitute_holiday "
                + "WHERE scheduled_date IS NOT NULL GROUP BY employee_id, scheduled_date HAVING count(*) > 1) d")).isZero();
        JsonNode view = call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/substitute-holidays"),
                admin, null, 200);
        assertThat(view.size()).isEqualTo(2);
    }
}
