package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.portfolio.hrpayroll.OvertimeTestConfigs.ControllableMonthGuard;
import com.portfolio.hrpayroll.OvertimeTestConfigs.LowLimitPolicyConfig;
import com.portfolio.hrpayroll.OvertimeTestConfigs.StubMonthGuardConfig;
import com.portfolio.hrpayroll.OvertimeTestConfigs.TestClockConfig;
import com.portfolio.hrpayroll.leave.PayrollMonthGuard.Change;
import java.sql.Connection;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;

/**
 * Overtime step 5: approval and rejection. Uses the controllable clock, a controllable month guard and the test-only
 * 480-minute monthly policy (so reservation effects are reachable). Every request runs through the application as the
 * restricted runtime role.
 */
@Import({TestClockConfig.class, LowLimitPolicyConfig.class, StubMonthGuardConfig.class})
class OvertimeDecisionIT extends OvertimeTestBase {
    static final String LIST = "/api/overtime/approvals";
    static final LocalDate AUG = LocalDate.of(2026, 8, 1);

    @Autowired ControllableMonthGuard guard;

    @BeforeEach
    void resetGuard() {
        guard.reset();
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    static String approveUrl(Object id) { return LIST + "/" + id + "/approve"; }
    static String rejectUrl(Object id) { return LIST + "/" + id + "/reject"; }

    UUID pending(String token, LocalDate date) throws Exception {
        return UUID.fromString(submit(token, date, 60, 201).get("id").asText());
    }

    JsonNode approve(String token, UUID id, Object body, int expected) throws Exception {
        return call(post(approveUrl(id)), token, body, expected);
    }

    JsonNode reject(String token, UUID id, Object body, int expected) throws Exception {
        return call(post(rejectUrl(id)), token, body, expected);
    }

    static Map<String, Object> note(String reason) {
        Map<String, Object> m = new HashMap<>();
        m.put("reason", reason);
        return m;
    }

    String statusOf(UUID id) {
        return OWNER_JDBC.queryForObject("SELECT status FROM overtime_entry WHERE id = ?", String.class, id);
    }

    long refusals(String code) {
        return count("SELECT count(*) FROM audit_event WHERE action = 'OVERTIME_DECISION_REFUSED' "
                + "AND summary->>'refusedBecause' = ?", code);
    }

    /** The entry is exactly as submitted: still pending, undecided, version unchanged. */
    void assertUntouched(UUID id) {
        var row = OWNER_JDBC.queryForMap("SELECT status, decided_by, decided_at, decision_reason, version FROM overtime_entry "
                + "WHERE id = ?", id);
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(row.get("decided_by")).isNull();
        assertThat(row.get("decided_at")).isNull();
        assertThat(row.get("decision_reason")).isNull();
        assertThat(row.get("version")).isEqualTo(0L);
    }

    // ---- authorization, routing, masking -------------------------------------------------------------------

    @Test
    void everyRoleAndRouteIsAuthorizedAsSpecified() throws Exception {
        UUID e = pending(empA, MON);
        // The inbox and the decisions need an approver role; an Employee and an anonymous caller get nothing.
        call(get(LIST), empA, null, 403);
        call(get(LIST), null, null, 401);
        call(get(LIST), officer, null, 200);
        call(get(LIST), admin, null, 200);
        for (String token : new String[]{empA, empB}) {
            call(post(approveUrl(e)), token, null, 403);
            call(post(rejectUrl(e)), token, note("x"), 403);
        }
        call(post(approveUrl(e)), null, null, 401);
        call(post(rejectUrl(e)), null, note("x"), 401);
        call(post(approveUrl(UUID.randomUUID())), officer, null, 404);
        call(post(rejectUrl(UUID.randomUUID())), admin, note("x"), 404);
        assertUntouched(e);
        assertThat(audits("OVERTIME_DECISION_REFUSED")).isZero(); // role-level refusals happen before the service
    }

    @Test
    void theOfficerDecidesEmployeesAndTheAdminDecidesTheOfficerAndNobodyDecidesTheirOwn() throws Exception {
        UUID byEmployee = pending(empA, MON);
        UUID byOfficer = pending(officer, TUE);

        // Self-decision: the Officer cannot decide the Officer's own entry, in either direction.
        call(post(approveUrl(byOfficer)), officer, null, 403);
        call(post(rejectUrl(byOfficer)), officer, note("mine"), 403);
        assertThat(refusals("SELF_DECISION")).isEqualTo(2);
        // Wrong approver: the Admin cannot decide an Employee's entry (no fallback).
        call(post(approveUrl(byEmployee)), admin, null, 403);
        call(post(rejectUrl(byEmployee)), admin, note("not mine"), 403);
        assertThat(refusals("NOT_THE_APPROVER")).isEqualTo(2);
        assertUntouched(byEmployee);
        assertUntouched(byOfficer);

        // The correct approvers succeed.
        assertThat(approve(officer, byEmployee, null, 200).get("status").asText()).isEqualTo("APPROVED");
        assertThat(reject(admin, byOfficer, note("coverage"), 200).get("status").asText()).isEqualTo("REJECTED");
        assertThat(audits("OVERTIME_APPROVED")).isEqualTo(1);
        assertThat(audits("OVERTIME_REJECTED")).isEqualTo(1);
    }

    @Test
    void responsesAndListsCarryNoPayAmountsAndEachApproverSeesOnlyTheirScope() throws Exception {
        UUID a = pending(empA, MON);
        pending(empB, TUE);
        pending(officer, WED);

        JsonNode officerView = call(get(LIST), officer, null, 200);
        assertThat(officerView.get("items")).hasSize(2);                       // the Employees' entries, not their own
        officerView.get("items").forEach(i -> assertThat(i.get("requesterRole").asText()).isEqualTo("EMPLOYEE"));
        JsonNode adminView = call(get(LIST), admin, null, 200);
        assertThat(adminView.get("items")).hasSize(1);
        assertThat(adminView.get("items").get(0).get("requesterRole").asText()).isEqualTo("PAYROLL_OFFICER");

        JsonNode decided = approve(officer, a, null, 200);
        Set<String> keys = new HashSet<>();
        decided.propertyNames().forEach(keys::add);
        assertThat(keys).containsExactlyInAnyOrder("id", "employeeId", "employeeNo", "employeeName", "requesterRole",
                "workDate", "minutes", "reason", "status", "submittedAt", "decidedByName", "decidedAt", "decisionReason", "version", "invalidatedAt", "invalidatedByName",
                "invalidationReason");
        for (JsonNode node : List.of(decided, officerView.get("items").get(0), adminView.get("items").get(0))) {
            node.propertyNames().forEach(k ->
                    assertThat(k.toLowerCase()).doesNotContain("amount", "salary", "rate", "pay", "wage"));
        }
        assertThat(decided.get("decidedByName").asText()).isNotBlank();
    }

    // ---- reasons and notes ---------------------------------------------------------------------------------

    @Test
    void aRejectionNeedsATrimmedReasonOfAtMost500CharactersAndAnApprovalNoteIsOptional() throws Exception {
        UUID e = pending(empA, MON);
        for (String bad : new String[]{null, "", "   ", "\t\n"}) {
            assertThat(reject(officer, e, note(bad), 400).get("errors").has("reason")).as("reason=%s", bad).isTrue();
        }
        call(post(rejectUrl(e)), officer, null, 400);                                    // no body at all
        reject(officer, e, note("x".repeat(501)), 400);
        assertUntouched(e);
        assertThat(audits("OVERTIME_REJECTED")).isZero();

        JsonNode rejected = reject(officer, e, note("  " + "r".repeat(500) + "  "), 200);   // trimmed before the check
        assertThat(rejected.get("decisionReason").asText()).isEqualTo("r".repeat(500));
        assertThat(rejected.get("status").asText()).isEqualTo("REJECTED");

        // Approval: no note, a padded note, a blank note and an over-long note.
        UUID noNote = pending(empA, TUE);
        assertThat(approve(officer, noNote, null, 200).get("decisionReason").isNull()).isTrue();
        UUID padded = pending(empA, WED);
        assertThat(approve(officer, padded, note("  looks fine  "), 200).get("decisionReason").asText()).isEqualTo("looks fine");
        UUID blank = pending(empA, THU);
        assertThat(approve(officer, blank, note("   "), 200).get("decisionReason").isNull()).isTrue();
        UUID tooLong = pending(empA, FRI);
        assertThat(approve(officer, tooLong, note("n".repeat(501)), 400).get("errors").has("reason")).isTrue();
        assertUntouched(tooLong);
    }

    @Test
    void validationIsCheckedAfterAuthorizationSoAWrongApproverStillGetsAForbidden() throws Exception {
        UUID e = pending(empA, MON);
        call(post(rejectUrl(e)), admin, note("   "), 403);   // not their entry: refused before the reason is judged
        assertThat(refusals("NOT_THE_APPROVER")).isEqualTo(1);
    }

    // ---- approval-time rechecks ----------------------------------------------------------------------------

    private void assertRefusedApproval(UUID id, String code) throws Exception {
        long before = refusals(code);
        JsonNode r = approve(officer, id, null, 409);
        assertThat(r.get("errors").has("workDate")).isTrue();
        assertUntouched(id);
        assertThat(refusals(code)).isEqualTo(before + 1);
        assertThat(audits("OVERTIME_APPROVED")).isZero();
    }

    @Test
    void aDraftCalendarBlocksApprovalButNotRejection() throws Exception {
        UUID toApprove = pending(empA, MON);
        UUID toReject = pending(empB, MON);
        draftYear(2026);
        assertThat(approve(officer, toApprove, null, 409).get("detail").asText()).contains("not Complete").contains("rejected");
        assertThat(refusals("CALENDAR_NOT_COMPLETE")).isEqualTo(1);
        assertUntouched(toApprove);
        reject(officer, toReject, note("calendar reopened"), 200);       // rejection never needs the recheck
        assertThat(statusOf(toReject)).isEqualTo("REJECTED");
        completeYear(2026);
        assertThat(approve(officer, toApprove, null, 200).get("status").asText()).isEqualTo("APPROVED");
    }

    @Test
    void employmentDatesAreRecheckedAtApproval() throws Exception {
        UUID e = pending(empA, MON);
        OWNER_JDBC.update("UPDATE employee SET last_working_day = ? WHERE id = ?", MON.minusDays(1), acc.employeeAId());
        assertRefusedApproval(e, "OUTSIDE_EMPLOYMENT");
        OWNER_JDBC.update("UPDATE employee SET last_working_day = ? WHERE id = ?", MON, acc.employeeAId()); // inclusive
        assertThat(approve(officer, e, null, 200).get("status").asText()).isEqualTo("APPROVED");
        UUID late = pending(empB, TUE);
        OWNER_JDBC.update("UPDATE employee SET join_date = ? WHERE id = ?", WED, acc.employeeBId());
        assertRefusedApproval2(late, "OUTSIDE_EMPLOYMENT");
    }

    /** Like assertRefusedApproval for an entry of employee B (the audit count is cumulative per code). */
    private void assertRefusedApproval2(UUID id, String code) throws Exception {
        long before = refusals(code);
        approve(officer, id, null, 409);
        assertUntouched(id);
        assertThat(refusals(code)).isEqualTo(before + 1);
    }

    @Test
    void aConfiguredHolidayAddedAfterSubmissionBlocksApproval() throws Exception {
        UUID e = pending(empA, MON);
        holiday(MON);                                         // inserted directly: the holiday service would refuse this
        assertRefusedApproval(e, "COMPANY_HOLIDAY");
        reject(officer, e, note("holiday"), 200);             // and it can still be rejected
    }

    @Test
    void theEffectiveClassificationIsRecheckedAtApproval() throws Exception {
        UUID a = acc.employeeAId();
        UUID e = pending(empA, MON);
        classify(a, MON, "VEHICLE_OPERATOR");                 // effective on the work date, inserted directly
        assertRefusedApproval(e, "CLASSIFICATION_UNSUPPORTED");
        OWNER_JDBC.update("DELETE FROM employee_classification WHERE employee_id = ?", a);
        long before = refusals("CLASSIFICATION_UNDECLARED");
        approve(officer, e, null, 409);
        assertThat(refusals("CLASSIFICATION_UNDECLARED")).isEqualTo(before + 1);
        standard(a);
        assertThat(approve(officer, e, null, 200).get("status").asText()).isEqualTo("APPROVED");
    }

    @Test
    void theEffectiveSalaryIsRecheckedAtApprovalWithAnExactThreshold() throws Exception {
        UUID a = acc.employeeAId();
        UUID e = pending(empA, MON);
        salary(a, AUG, "4000.01");
        assertRefusedApproval(e, "SALARY_ABOVE_THRESHOLD");
        OWNER_JDBC.update("DELETE FROM salary_version WHERE employee_id = ? AND effective_from = ?", a, AUG);
        salary(a, AUG, "4000.00");                            // exactly the threshold is still supported
        assertThat(approve(officer, e, null, 200).get("status").asText()).isEqualTo("APPROVED");

        UUID b = pending(empB, TUE);
        OWNER_JDBC.update("DELETE FROM salary_version WHERE employee_id = ?", acc.employeeBId());
        long before = refusals("SALARY_MISSING");
        approve(officer, b, null, 409);
        assertThat(refusals("SALARY_MISSING")).isEqualTo(before + 1);
        assertUntouched(b);
    }

    @Test
    void aLockedPayrollMonthBlocksApprovalThroughTheNewGuardActionButNotRejection() throws Exception {
        UUID toApprove = pending(empA, MON);
        UUID toReject = pending(empB, MON);
        guard.lock(YearMonth.of(2026, 8));
        int before = guard.callsFor(Change.APPROVE_OVERTIME);
        assertThat(approve(officer, toApprove, null, 409).get("detail").asText()).contains("2026-08").contains("locked");
        assertThat(guard.callsFor(Change.APPROVE_OVERTIME)).isEqualTo(before + 1);
        assertThat(refusals("PAYROLL_MONTH_LOCKED")).isEqualTo(1);
        assertUntouched(toApprove);
        reject(officer, toReject, note("locked month"), 200);
        assertThat(guard.callsFor(Change.APPROVE_OVERTIME)).isEqualTo(before + 1);          // rejection never consults it
        guard.reset();
        assertThat(approve(officer, toApprove, null, 200).get("status").asText()).isEqualTo("APPROVED");
    }

    // ---- repeated and concurrent decisions -----------------------------------------------------------------

    @Test
    void aDecidedEntryCannotBeDecidedAgainAndEachStaleAttemptIsAuditedWithoutChangingIt() throws Exception {
        UUID e = pending(empA, MON);
        approve(officer, e, note("ok"), 200);
        approve(officer, e, null, 409);
        reject(officer, e, note("late"), 409);
        assertThat(statusOf(e)).isEqualTo("APPROVED");
        assertThat(audits("OVERTIME_APPROVED")).isEqualTo(1);
        assertThat(audits("OVERTIME_REJECTED")).isZero();
        assertThat(refusals("NOT_PENDING")).isEqualTo(2);
        assertThat(OWNER_JDBC.queryForObject("SELECT version FROM overtime_entry WHERE id = ?", Long.class, e)).isEqualTo(1L);

        UUID r = pending(empA, TUE);
        reject(officer, r, note("no"), 200);
        approve(officer, r, null, 409);
        reject(officer, r, note("again"), 409);
        assertThat(statusOf(r)).isEqualTo("REJECTED");
    }

    @Test
    void concurrentApproveAndRejectAttemptsHaveExactlyOneOutcome() throws Exception {
        UUID e = pending(empA, MON);
        List<Integer> r = concurrently(8, i -> i % 2 == 0
                ? status(post(approveUrl(e)), officer, null)
                : status(post(rejectUrl(e)), officer, note("race " + i)));
        assertThat(r.stream().filter(s -> s == 200)).hasSize(1);
        assertThat(r.stream().filter(s -> s == 409)).hasSize(7);
        assertThat(count("SELECT count(*) FROM audit_event WHERE target_id = ? AND action IN "
                + "('OVERTIME_APPROVED','OVERTIME_REJECTED')", e)).isEqualTo(1);
        assertThat(refusals("NOT_PENDING")).isEqualTo(7);
        assertThat(OWNER_JDBC.queryForObject("SELECT version FROM overtime_entry WHERE id = ?", Long.class, e)).isEqualTo(1L);
    }

    // ---- reservation and date ------------------------------------------------------------------------------

    @Test
    void approvalKeepsTheReservationAndTheDateAndRejectionReleasesBoth() throws Exception {
        UUID a = acc.employeeAId();
        UUID monday = UUID.fromString(submit(empA, MON, 240, 201).get("id").asText());
        UUID tuesday = UUID.fromString(submit(empA, TUE, 240, 201).get("id").asText());
        submit(empA, WED, 1, 409);                                         // 480 reserved: the month is full

        approve(officer, monday, null, 200);
        assertThat(liveMinutes(a, AUG)).isEqualTo(480);                    // approval keeps the reservation
        submit(empA, WED, 1, 409);
        submit(empA, MON, 60, 409);                                        // and holds the date

        reject(officer, tuesday, note("not needed"), 200);
        assertThat(liveMinutes(a, AUG)).isEqualTo(240);                    // rejection releases the minutes
        submit(empA, TUE, 240, 201);                                       // and the date: it can be resubmitted
        assertThat(liveMinutes(a, AUG)).isEqualTo(480);
        assertThat(count("SELECT count(*) FROM overtime_entry WHERE work_date = ?", TUE)).isEqualTo(2); // history kept
    }

    @Test
    void aRejectionRacingAResubmissionOfTheSameDateNeverLeavesTwoLiveEntries() throws Exception {
        for (int round = 0; round < 5; round++) {
            CreatedLogin e = newEmployee(60 + round);
            UUID first = UUID.fromString(submit(e.token(), MON, 60, 201).get("id").asText());
            List<Integer> r = concurrently(2, i -> i == 0
                    ? status(post(rejectUrl(first)), officer, note("race"))
                    : submitStatus(e.token(), MON, 60));
            assertThat(r.get(0)).as("round %s: %s", round, r).isEqualTo(200);
            assertThat(r.get(1)).as("round %s: %s", round, r).isIn(201, 409);   // after the rejection, or still a duplicate
            long live = count("SELECT count(*) FROM overtime_entry WHERE employee_id = ? AND work_date = ? "
                    + "AND status IN ('PENDING','APPROVED')", e.id(), MON);
            assertThat(live).isEqualTo(r.get(1) == 201 ? 1 : 0);
            assertThat(statusOf(first)).isEqualTo("REJECTED");
        }
    }

    @Test
    void aRejectionRacingASubmissionAtTheMonthlyLimitNeverReservesMoreThanTheLimit() throws Exception {
        for (int round = 0; round < 5; round++) {
            CreatedLogin e = newEmployee(70 + round);
            UUID monday = UUID.fromString(submit(e.token(), MON, 240, 201).get("id").asText());
            submit(e.token(), TUE, 240, 201);                              // 480: full
            List<Integer> r = concurrently(2, i -> i == 0
                    ? status(post(rejectUrl(monday)), officer, note("race"))
                    : submitStatus(e.token(), WED, 240));
            assertThat(r.get(0)).isEqualTo(200);
            assertThat(r.get(1)).as("round %s: %s", round, r).isIn(201, 409);
            long reserved = liveMinutes(e.id(), AUG);
            assertThat(reserved).isLessThanOrEqualTo(480);
            assertThat(reserved).isEqualTo(r.get(1) == 201 ? 480 : 240);   // never a stale sum either way
        }
    }

    // ---- audit ---------------------------------------------------------------------------------------------

    @Test
    void successfulDecisionsAreAuditedWithTheirNoteAndAnAuditFailureRollsTheDecisionBack() throws Exception {
        UUID e = pending(empA, MON);
        blockAudit("OVERTIME_APPROVED");
        assertThat(status(post(approveUrl(e)), officer, null)).isEqualTo(500);
        assertUntouched(e);
        OWNER_JDBC.execute("ALTER TABLE audit_event DROP CONSTRAINT ck_test_block");
        blockAudit("OVERTIME_REJECTED");
        assertThat(status(post(rejectUrl(e)), officer, note("x"))).isEqualTo(500);
        assertUntouched(e);
        assertThat(liveMinutes(acc.employeeAId(), AUG)).isEqualTo(60);        // the reservation survived both failures
        OWNER_JDBC.execute("ALTER TABLE audit_event DROP CONSTRAINT ck_test_block");

        approve(officer, e, note("  fine  "), 200);
        String summary = OWNER_JDBC.queryForObject("SELECT summary::text FROM audit_event WHERE action = 'OVERTIME_APPROVED'",
                String.class);
        assertThat(summary).contains(MON.toString()).contains("\"previousStatus\": \"PENDING\"").contains("\"reason\": \"fine\"");
        UUID r = pending(empA, TUE);
        reject(officer, r, note("coverage gap"), 200);
        assertThat(OWNER_JDBC.queryForObject("SELECT summary::text FROM audit_event WHERE action = 'OVERTIME_REJECTED'",
                String.class)).contains("coverage gap");
    }

    @Test
    void refusalAuditsAreCommittedSeparatelyFromTheRolledBackAttempt() throws Exception {
        UUID e = pending(empA, MON);
        call(post(approveUrl(e)), admin, null, 403);
        UUID refusalTarget = OWNER_JDBC.queryForObject("SELECT target_id FROM audit_event WHERE action = "
                + "'OVERTIME_DECISION_REFUSED'", UUID.class);
        assertThat(refusalTarget).isEqualTo(e);
        assertThat(OWNER_JDBC.queryForObject("SELECT summary::text FROM audit_event WHERE action = 'OVERTIME_DECISION_REFUSED'",
                String.class)).contains("NOT_THE_APPROVER").contains("\"previousStatus\": \"PENDING\"");
        assertUntouched(e);
    }

    // ---- inbox and counts ----------------------------------------------------------------------------------

    @Test
    void thePendingListAndCountsRefreshAsEntriesAreDecidedAndStayApartFromTheLeaveCount() throws Exception {
        UUID a = pending(empA, MON);
        UUID b = pending(empB, TUE);
        UUID o = pending(officer, WED);

        assertThat(call(get(LIST), officer, null, 200).get("pendingCount").asInt()).isEqualTo(2);
        assertThat(call(get(LIST), admin, null, 200).get("pendingCount").asInt()).isEqualTo(1);
        // The existing leave inbox also reports the overtime count, without changing its own pendingCount.
        JsonNode leaveInbox = call(get("/api/approvals"), officer, null, 200);
        assertThat(leaveInbox.get("overtimePendingCount").asInt()).isEqualTo(2);
        assertThat(leaveInbox.get("pendingCount").asInt()).isZero();
        assertThat(call(get("/api/approvals"), admin, null, 200).get("overtimePendingCount").asInt()).isEqualTo(1);

        approve(officer, a, null, 200);
        JsonNode afterOne = call(get(LIST), officer, null, 200);
        assertThat(afterOne.get("pendingCount").asInt()).isEqualTo(1);
        assertThat(afterOne.get("items")).hasSize(1);
        assertThat(call(get(LIST + "?status=ALL"), officer, null, 200).get("items")).hasSize(2);   // history stays listed
        assertThat(call(get("/api/approvals"), officer, null, 200).get("overtimePendingCount").asInt()).isEqualTo(1);

        reject(officer, b, note("no"), 200);
        assertThat(call(get(LIST), officer, null, 200).get("pendingCount").asInt()).isZero();
        assertThat(call(get(LIST), officer, null, 200).get("items")).isEmpty();

        reject(admin, o, note("no"), 200);
        assertThat(call(get(LIST), admin, null, 200).get("pendingCount").asInt()).isZero();
        assertThat(call(get("/api/approvals"), admin, null, 200).get("overtimePendingCount").asInt()).isZero();
    }

    // ---- lock order ----------------------------------------------------------------------------------------

    interface HolderAction {
        void prepare(Connection c) throws Exception;
    }

    private int whileHolding(Callable<Integer> request, HolderAction action) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection c = OWNER_JDBC.getDataSource().getConnection()) {
            c.setAutoCommit(false);
            action.prepare(c);
            Future<Integer> f = pool.submit(request);
            Thread.sleep(700);
            assertThat(f.isDone()).as("the decision waits for the lock").isFalse();
            c.commit();
            return f.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    private static void exec(Connection c, String sql) throws Exception {
        try (var st = c.createStatement()) {
            st.execute(sql);
        }
    }

    @Test
    void anApprovalWaitsForTheCalendarAndEmployeeLocksAndThenSeesWhatChanged() throws Exception {
        UUID a = acc.employeeAId();
        UUID e = pending(empA, MON);
        // A calendar-year change holding the exclusive calendar lock: the approval waits, then sees Draft.
        assertThat(whileHolding(() -> status(post(approveUrl(e)), officer, null), c -> {
            exec(c, "SELECT pg_advisory_xact_lock(7201100001)");
            exec(c, "UPDATE holiday_calendar_year SET status = 'DRAFT', completed_by = NULL, completed_at = NULL, jurisdiction = NULL, "
                    + "notice_declared_by = NULL, notice_declared_at = NULL, completion_rules_version = NULL "
                    + "WHERE calendar_year = 2026");
        })).isEqualTo(409);
        assertUntouched(e);
        completeYear(2026);

        // A salary change holding the employee row: the approval waits for it, then sees it.
        assertThat(whileHolding(() -> status(post(approveUrl(e)), officer, null), c -> {
            exec(c, "SELECT 1 FROM employee WHERE id = '" + a + "' FOR UPDATE");
            exec(c, "INSERT INTO salary_version (id, employee_id, effective_from, monthly_basic_salary, reason, created_at) "
                    + "VALUES ('" + UUID.randomUUID() + "', '" + a + "', '2026-08-01', 4500.00, 'race', now())");
        })).isEqualTo(409);
        assertUntouched(e);
        assertThat(refusals("CALENDAR_NOT_COMPLETE")).isEqualTo(1);
        assertThat(refusals("SALARY_ABOVE_THRESHOLD")).isEqualTo(1);
    }

    @Test
    void aRejectionWaitsForTheEmployeeRowSoItSerializesWithThatEmployeesOtherChanges() throws Exception {
        UUID a = acc.employeeAId();
        UUID e = pending(empA, MON);
        assertThat(whileHolding(() -> status(post(rejectUrl(e)), officer, note("waited")), c ->
                exec(c, "SELECT 1 FROM employee WHERE id = '" + a + "' FOR UPDATE"))).isEqualTo(200);
        assertThat(statusOf(e)).isEqualTo("REJECTED");
    }
}
