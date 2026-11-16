package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.portfolio.hrpayroll.OvertimeTestConfigs.ControllableMonthGuard;
import com.portfolio.hrpayroll.OvertimeTestConfigs.LowLimitPolicyConfig;
import com.portfolio.hrpayroll.OvertimeTestConfigs.StubMonthGuardConfig;
import com.portfolio.hrpayroll.OvertimeTestConfigs.TestClockConfig;
import com.portfolio.hrpayroll.leave.PayrollMonthGuard;
import com.portfolio.hrpayroll.overtime.OvertimePolicy;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;

/**
 * Monthly reservation and the payroll-month guard, using a test-only policy with a 480-minute monthly limit (the
 * production limit of 6,240 cannot be reached through the API) and a controllable guard standing in for the payroll
 * month locks that do not exist yet.
 */
@Import({TestClockConfig.class, LowLimitPolicyConfig.class, StubMonthGuardConfig.class})
class OvertimeReservationIT extends OvertimeTestBase {
    static final LocalDate AUG = LocalDate.of(2026, 8, 1), NEXT_MON = LocalDate.of(2026, 8, 17);

    @Autowired OvertimePolicy policy;
    @Autowired ControllableMonthGuard guard;

    @BeforeEach
    void resetGuard() {
        guard.reset();
    }

    @Test
    void theLowPolicyIsInForceHere() {
        assertThat(policy).isEqualTo(new OvertimePolicy(240, 480));
        assertThat(policy).isNotEqualTo(OvertimePolicy.PRODUCTION);
    }

    @Test
    void theDailyLimitComesFromThePolicy() throws Exception {
        assertThat(submit(empA, MON, 241, 400).get("errors").get("minutes").asText()).contains("240");
        submit(empA, MON, 240, 201);
    }

    @Test
    void pendingAndApprovedEntriesReserveTimeAndRejectedOnesDoNot() throws Exception {
        UUID a = acc.employeeAId();
        submit(empA, MON, 240, 201);
        submit(empA, TUE, 240, 201);                          // 480 reserved: the limit
        JsonNode over = submit(empA, WED, 1, 409);
        assertThat(over.get("detail").asText()).contains("480 minutes").contains("0 minutes remain");
        assertThat(over.get("errors").has("minutes")).isTrue();
        assertThat(entries()).isEqualTo(2);

        // A rejected entry stops reserving: reject Monday directly, and Wednesday fits.
        OWNER_JDBC.update("UPDATE overtime_entry SET status = 'REJECTED', decided_by = ?, decided_at = now(), "
                + "decision_reason = 'coverage gap', version = version + 1 WHERE work_date = ?", UUID.randomUUID(), MON);
        assertThat(liveMinutes(a, AUG)).isEqualTo(240);
        submit(empA, WED, 240, 201);
        // An approved entry still reserves: approve Tuesday directly, and the month is full again.
        OWNER_JDBC.update("UPDATE overtime_entry SET status = 'APPROVED', decided_by = ?, decided_at = now(), "
                + "version = version + 1 WHERE work_date = ?", UUID.randomUUID(), TUE);
        assertThat(liveMinutes(a, AUG)).isEqualTo(480);
        submit(empA, THU, 1, 409);
        // A rejected one can be resubmitted only if it fits: Monday is free but the month is full.
        submit(empA, MON, 1, 409);
    }

    @Test
    void theBoundaryIsExactAndAnotherMonthAndAnotherEmployeeAreIndependent() throws Exception {
        submit(empA, MON, 240, 201);
        submit(empA, TUE, 239, 201);                          // 479
        submit(empA, WED, 1, 201);                            // exactly 480
        submit(empA, THU, 1, 409);                            // 481 would exceed
        submit(empA, LocalDate.of(2026, 7, 31), 240, 201);    // July is its own month
        submit(empB, MON, 240, 201);                          // another employee has their own limit
        assertThat(liveMinutes(acc.employeeAId(), AUG)).isEqualTo(480);
        assertThat(liveMinutes(acc.employeeAId(), LocalDate.of(2026, 7, 1))).isEqualTo(240);
    }

    @Test
    void concurrentSubmissionsCanNeverReserveMoreThanTheMonthlyLimit() throws Exception {
        List<LocalDate> days = List.of(MON, TUE, WED, THU, FRI, NEXT_MON);
        List<Integer> r = concurrently(6, i -> submitStatus(empA, days.get(i), 240));
        assertThat(r.stream().filter(s -> s == 201)).hasSize(2);
        assertThat(r.stream().filter(s -> s == 409)).hasSize(4);
        assertThat(liveMinutes(acc.employeeAId(), AUG)).isEqualTo(480);
        assertThat(audits("OVERTIME_SUBMITTED")).isEqualTo(2);
        // Repeated rounds on fresh employees keep the same guarantee.
        for (int round = 30; round < 33; round++) {
            CreatedLogin e = newEmployee(round);
            List<Integer> rr = concurrently(5, i -> submitStatus(e.token(), days.get(i), 200));
            assertThat(rr.stream().filter(s -> s == 201)).hasSize(2);
            assertThat(liveMinutes(e.id(), AUG)).isEqualTo(400);
        }
    }

    // ---- payroll month guard -------------------------------------------------------------------------------

    @Test
    void aLockedPayrollMonthRefusesTheSubmissionAndWritesNothing() throws Exception {
        guard.lock(YearMonth.of(2026, 8));
        JsonNode r = submit(empA, MON, 60, 409);
        assertThat(r.get("detail").asText()).contains("2026-08").contains("locked");
        assertThat(entries()).isZero();
        assertThat(audits("OVERTIME_SUBMITTED")).isZero();
        assertThat(guard.callsFor(PayrollMonthGuard.Change.SUBMIT_OVERTIME)).isEqualTo(1);
        // An open month is unaffected.
        submit(empA, LocalDate.of(2026, 7, 31), 60, 201);
    }

    @Test
    void theGuardIsNotConsultedForSubmissionsAlreadyRefusedForOtherReasons() throws Exception {
        guard.lock(YearMonth.of(2026, 8));
        submit(empA, LocalDate.of(2026, 8, 15), 60, 400);                // a Saturday
        draftYear(2026);
        submit(empA, MON, 60, 409);                                      // calendar not Complete
        assertThat(guard.callsFor(PayrollMonthGuard.Change.SUBMIT_OVERTIME)).isZero();
        assertThat(entries()).isZero();
    }

    @Test
    void anAuditFailureRollsBackTheReservationToo() throws Exception {
        blockAudit("OVERTIME_SUBMITTED");
        assertThat(status(post("/api/overtime/requests"), empA, body(MON, 240, "x"))).isEqualTo(500);
        assertThat(liveMinutes(acc.employeeAId(), AUG)).isZero();
        OWNER_JDBC.execute("ALTER TABLE audit_event DROP CONSTRAINT ck_test_block");
        submit(empA, MON, 240, 201);
        submit(empA, TUE, 240, 201);                                     // the failed attempt reserved nothing
    }
}
