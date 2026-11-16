package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.portfolio.hrpayroll.OvertimeTestConfigs.StubMonthGuardConfig;
import com.portfolio.hrpayroll.OvertimeTestConfigs.TestClockConfig;
import com.portfolio.hrpayroll.leave.PayrollMonthGuard.Change;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;

/** Payroll Step 4: binding Federal holidays and adopted optional events (D-63, D-64, D-69, AC-CAL-3/4). */
@Import({TestClockConfig.class, StubMonthGuardConfig.class})
class BindingHolidayIT extends Step4TestBase {
    static final LocalDate AUG26 = LocalDate.of(2026, 8, 26);   // a Wednesday in the future leave week

    UUID leaveCount(String type, String token, LocalDate start, LocalDate end, boolean approve) throws Exception {
        JsonNode r = leave(token, type, start, end, 201);
        UUID id = leaveId(r);
        if (approve) approveLeave(id);
        return id;
    }

    int counted(UUID id) {
        return OWNER_JDBC.queryForObject("SELECT counted_days FROM leave_request WHERE id = ?", Integer.class, id);
    }

    // ---- recount -------------------------------------------------------------------------------------------

    @Test
    void aBindingHolidayRecountsPendingAndApprovedLeaveRebuildsMonthRowsAndLeavesHistoryAlone() throws Exception {
        allocate(acc.employeeAId(), 20);
        allocate(acc.employeeBId(), 20);
        // History that must never be rewritten: a rejected and a cancelled request covering the new date.
        JsonNode rejected = leave(empA, "ANNUAL", L_MON, L_WED, 201);
        call(post("/api/approvals/" + rejected.get("id").asText() + "/reject"), officer, Map.of("reason", "busy"), 200);
        JsonNode cancelled = leave(empB, "ANNUAL", L_MON, L_FRI, 201);
        call(post("/api/leave/requests/" + cancelled.get("id").asText() + "/cancel"), empB, null, 200);
        UUID a = leaveCount("ANNUAL", empA, L_MON, L_FRI, false);                  // pending annual
        UUID b = leaveCount("ANNUAL", empB, L_MON, L_FRI, true);                   // approved annual
        JsonNode officerLeave = leave(officer, "UNPAID", L_MON, L_FRI, 201);        // approved unpaid (Admin decides)
        call(post("/api/approvals/" + officerLeave.get("id").asText() + "/approve"), admin, null, 200);
        UUID u = leaveId(officerLeave);
        assertThat(counted(a)).isEqualTo(5);
        assertThat(entitlements()).isEmpty();
        long recountAudits = audits("LEAVE_RECOUNTED");

        JsonNode result = bind(AUG26, "Synthetic Federal Day", 201);
        assertThat(result.get("leaveRecounted").asInt()).isEqualTo(3);
        assertThat(result.get("entitlementsCreated").asInt()).isEqualTo(1);       // approved annual only
        assertThat(result.get("overtimeInvalidated").asInt()).isZero();
        assertThat(counted(a)).isEqualTo(4);
        assertThat(counted(b)).isEqualTo(4);
        assertThat(counted(u)).isEqualTo(4);                                       // unpaid working days exclude the holiday
        assertThat(count("SELECT sum(counted_days) FROM leave_request_month WHERE request_id = ?", a)).isEqualTo(4);
        assertThat(counted(leaveId(rejected))).isEqualTo(3);                       // history untouched
        assertThat(counted(leaveId(cancelled))).isEqualTo(5);
        assertThat(OWNER_JDBC.queryForObject("SELECT status FROM leave_request WHERE id = ?", String.class,
                leaveId(cancelled))).isEqualTo("CANCELLED");
        assertThat(audits("LEAVE_RECOUNTED")).isEqualTo(recountAudits + 3);
        assertThat(audits("HOLIDAY_BINDING_ADDED")).isEqualTo(1);
        var e = entitlements().get(0);
        assertThat(e.get("employee_id")).isEqualTo(acc.employeeBId());
        assertThat(e.get("leave_request_id")).isEqualTo(b);
        assertThat(e.get("origin_holiday_type")).isEqualTo("ADDITIONAL_FEDERAL");
        // Balances reflect the new count exactly once (pending reserved 4, approved used 4) and no approval is cancelled.
        assertThat(balance(empA).get("reserved").asInt()).isEqualTo(4);
        assertThat(balance(empB).get("used").asInt()).isEqualTo(4);
        assertThat(OWNER_JDBC.queryForObject("SELECT status FROM leave_request WHERE id = ?", String.class, b)).isEqualTo("APPROVED");
        assertLeaveInvariants();

        // A retry cannot double anything: the holiday already exists.
        String after = worldSnapshot();
        bind(AUG26, "Synthetic Federal Day", 409);
        assertThat(worldSnapshot()).isEqualTo(after);
        assertThat(entitlements()).hasSize(1);
    }

    @Test
    void aRequestWhoseOnlyWorkingDayBecomesAHolidayDropsToZeroWithNoMonthRow() throws Exception {
        allocate(acc.employeeAId(), 20);
        allocate(acc.employeeBId(), 20);
        UUID pending = leaveCount("ANNUAL", empA, AUG26, AUG26, false);
        UUID approved = leaveCount("ANNUAL", empB, AUG26, AUG26, true);
        assertThat(balance(empA).get("reserved").asInt()).isEqualTo(1);
        assertThat(balance(empB).get("used").asInt()).isEqualTo(1);
        bind(AUG26, "Synthetic Federal Day", 201);
        for (UUID id : new UUID[]{pending, approved}) {
            assertThat(counted(id)).isZero();
            assertThat(count("SELECT count(*) FROM leave_request_month WHERE request_id = ?", id)).isZero();
        }
        assertThat(balance(empA).get("reserved").asInt()).isZero();
        assertThat(balance(empB).get("used").asInt()).isZero();
        assertThat(entitlements()).hasSize(1);                                      // the approved annual one
        assertLeaveInvariants();
        // The request is still live and can still be decided.
        approveLeave(pending);
        assertThat(counted(pending)).isZero();
    }

    @Test
    void multiMonthLeaveHasItsMonthRowsRebuiltAndTheDuplicateRowOnOneDateIsSubtractedOnce() throws Exception {
        allocate(acc.employeeBId(), 20);
        UUID id = leaveCount("ANNUAL", empB, LocalDate.of(2026, 8, 31), LocalDate.of(2026, 9, 4), true);   // Aug 1 + Sep 4
        assertThat(counted(id)).isEqualTo(5);
        bind(LocalDate.of(2026, 9, 2), "Synthetic Federal Day", 201);
        assertThat(counted(id)).isEqualTo(4);
        var months = OWNER_JDBC.queryForList("SELECT month_start::text AS m, counted_days AS c FROM leave_request_month "
                + "WHERE request_id = ? ORDER BY month_start", id);
        assertThat(months).hasSize(2);
        assertThat(months.get(0).get("c")).isEqualTo(1);
        assertThat(months.get(1).get("c")).isEqualTo(3);
        assertLeaveInvariants();
    }

    @Test
    void anExistingLegacyRowOnTheDateIsSubtractedOnceAndTheNewTypedRowStillCreatesTheEntitlement() throws Exception {
        allocate(acc.employeeBId(), 20);
        // A legacy UNCLASSIFIED row already makes 2 September a non-working day (counted once, no entitlement).
        OWNER_JDBC.update("INSERT INTO holiday (id, holiday_date, name, holiday_type, version, created_at, updated_at) "
                + "VALUES (?, '2026-09-02', 'Legacy row', 'UNCLASSIFIED', 0, now(), now())", UUID.randomUUID());
        UUID id = leaveCount("ANNUAL", empB, LocalDate.of(2026, 8, 31), LocalDate.of(2026, 9, 4), true);
        assertThat(counted(id)).isEqualTo(4);
        assertThat(entitlements()).isEmpty();
        JsonNode again = bind(LocalDate.of(2026, 9, 2), "Typed row, same date", 201);
        assertThat(again.get("leaveRecounted").asInt()).isZero();               // never subtracted twice
        assertThat(counted(id)).isEqualTo(4);
        assertThat(again.get("entitlementsCreated").asInt()).isEqualTo(1);       // now it is a paid holiday
        assertThat(entitlements()).hasSize(1);
        assertLeaveInvariants();
    }

    // ---- overtime ------------------------------------------------------------------------------------------

    @Test
    void conflictingOvertimeIsInvalidatedNotRejectedAndItsReservationAndDateAreReleased() throws Exception {
        UUID pending = submitOvertime(empA, WED);
        UUID approved = submitOvertime(empB, WED);
        call(post(otApprove(approved)), officer, null, 200);
        UUID other = submitOvertime(empA, THU);                                    // a different date: untouched
        assertThat(count("SELECT coalesce(sum(minutes), 0) FROM overtime_entry WHERE employee_id = ? AND status IN ('PENDING','APPROVED')",
                acc.employeeAId())).isEqualTo(120);

        JsonNode result = bind(WED, "Synthetic Federal Day", 201);
        assertThat(result.get("overtimeInvalidated").asInt()).isEqualTo(2);
        assertThat(overtimeStatus(pending)).isEqualTo("INVALIDATED");
        assertThat(overtimeStatus(approved)).isEqualTo("INVALIDATED");
        assertThat(overtimeStatus(other)).isEqualTo("PENDING");
        var row = OWNER_JDBC.queryForMap("SELECT invalidated_by, invalidated_at, invalidation_reason, decided_by, decided_at "
                + "FROM overtime_entry WHERE id = ?", approved);
        assertThat(row.get("invalidated_by")).isNotNull();
        assertThat(row.get("invalidated_at")).isNotNull();
        assertThat(row.get("invalidation_reason").toString()).contains("Synthetic Federal Day").isEqualTo(
                row.get("invalidation_reason").toString().trim());
        assertThat(row.get("decided_by")).isNotNull();                              // the earlier approval is history
        assertThat(audits("OVERTIME_INVALIDATED")).isEqualTo(2);
        assertThat(audits("OVERTIME_REJECTED")).isZero();                           // not a rejection
        String summary = OWNER_JDBC.queryForObject("SELECT summary::text FROM audit_event WHERE action = 'OVERTIME_INVALIDATED' "
                + "AND target_id = ?", String.class, approved);
        assertThat(summary).contains("\"previousStatus\": \"APPROVED\"");
        // The reservation is released: only the untouched entry still counts.
        assertThat(count("SELECT coalesce(sum(minutes), 0) FROM overtime_entry WHERE employee_id = ? AND status IN ('PENDING','APPROVED')",
                acc.employeeAId())).isEqualTo(60);
        // The date is a holiday now, so resubmission is refused; stale decisions are refused as already invalidated.
        submit(empA, WED, 60, 400);
        JsonNode staleApprove = call(post(otApprove(pending)), officer, null, 409);
        assertThat(staleApprove.get("detail").asText()).contains("invalidated");
        call(post(otReject(pending)), officer, Map.of("reason", "late"), 409);
        // Visible and distinguishable in the API: own list and the approver's history.
        boolean seen = false;
        for (JsonNode e : call(get("/api/overtime/my/requests"), empA, null, 200)) {
            if (e.get("id").asText().equals(pending.toString())) {
                assertThat(e.get("status").asText()).isEqualTo("INVALIDATED");
                assertThat(e.get("invalidationReason").asText()).contains("Synthetic Federal Day");
                assertThat(e.get("invalidatedAt").isNull()).isFalse();
                seen = true;
            }
        }
        assertThat(seen).isTrue();
        for (JsonNode e : call(get("/api/overtime/approvals?status=ALL"), officer, null, 200).get("items")) {
            if (e.get("id").asText().equals(approved.toString())) {
                assertThat(e.get("status").asText()).isEqualTo("INVALIDATED");
                assertThat(e.get("invalidatedByName").asText()).isNotBlank();
                assertThat(e.toString()).doesNotContain("pay").doesNotContain("amount");
            }
        }
    }

    // ---- atomicity, guard and entitlement collisions -------------------------------------------------------

    /** A world with leave (pending and approved annual) and overtime on the binding date, to roll back as a whole. */
    void worldWithEverythingAffected() throws Exception {
        allocate(acc.employeeAId(), 20);
        allocate(acc.employeeBId(), 20);
        leaveCount("ANNUAL", empA, L_MON, L_FRI, false);
        leaveCount("ANNUAL", empB, L_MON, L_FRI, true);
        submitOvertime(empA, LocalDate.of(2026, 8, 12));
        UUID approved = submitOvertime(empB, LocalDate.of(2026, 8, 12));
        call(post(otApprove(approved)), officer, null, 200);
    }

    @Test
    void anAuditFailureAnywhereInTheOperationRollsEverythingBack() throws Exception {
        worldWithEverythingAffected();
        String before = worldSnapshot();
        for (String blocked : new String[]{"HOLIDAY_BINDING_ADDED", "LEAVE_RECOUNTED", "SUBSTITUTE_ENTITLEMENT_CREATED"}) {
            blockAudit(blocked);
            assertThat(status(post("/api/leave/holidays/binding-federal"), admin,
                    Map.of("date", "2026-08-26", "name", "Synthetic Federal Day", "confirmed", true))).as(blocked).isEqualTo(500);
            unblockAudit2();
            assertThat(worldSnapshot()).as(blocked).isEqualTo(before);
        }
        // The overtime audit is only reached on the overtime date.
        blockAudit("OVERTIME_INVALIDATED");
        assertThat(status(post("/api/leave/holidays/binding-federal"), admin,
                Map.of("date", "2026-08-12", "name", "Synthetic Federal Day", "confirmed", true))).isEqualTo(500);
        unblockAudit2();
        assertThat(worldSnapshot()).isEqualTo(before);
        assertThat(entitlements()).isEmpty();
        assertThat(count("SELECT count(*) FROM holiday")).isZero();
        bind(AUG26, "Synthetic Federal Day", 201);                                // and it works once nothing is blocked
    }

    @Test
    void aLockedPayrollMonthRefusesTheWholeBindingHolidayAndAdoption() throws Exception {
        worldWithEverythingAffected();
        guard.lock(YearMonth.of(2026, 8));
        String before = worldSnapshot();
        bind(AUG26, "Synthetic Federal Day", 409);
        assertThat(worldSnapshot()).isEqualTo(before);
        assertThat(guard.callsFor(Change.BINDING_HOLIDAY)).isGreaterThan(0);
        // Calendar completion and reopening consult the guard too (CALENDAR_COMPLETE), so the reopen happens before the
        // payroll month is locked again.
        guard.reset();
        call(post("/api/leave/calendar-years/2026/reopen"), admin, Map.of("reason", "synthetic"), 200);
        guard.lock(YearMonth.of(2026, 8));
        String reopened = worldSnapshot();
        adopt(AUG26, "Synthetic State Event", 409);
        assertThat(guard.callsFor(Change.ADOPT_OPTIONAL_HOLIDAY)).isGreaterThan(0);
        assertThat(worldSnapshot().replaceAll(" audits=\\d+", "")).isEqualTo(reopened.replaceAll(" audits=\\d+", ""));
        guard.reset();
        adopt(AUG26, "Synthetic State Event", 201);
    }

    @Test
    void aDateAnEmployeeHasScheduledAsASubstituteCannotBecomeAnAdoptedOptionalHoliday() throws Exception {
        allocate(acc.employeeAId(), 20);
        holiday(H1_AUG);
        approveLeave(leaveId(leave(empA, "ANNUAL", L_MON, L_FRI, 201)));
        UUID e = onlyEntitlement();
        schedule(e, LocalDate.of(2026, 9, 8), 200);
        String before = worldSnapshot();
        call(post("/api/leave/calendar-years/2026/reopen"), admin, Map.of("reason", "synthetic"), 200);
        before = worldSnapshot();
        JsonNode refused = adopt(LocalDate.of(2026, 9, 8), "Synthetic State Event", 409);   // an optional event is refused
        assertThat(refused.get("detail").asText()).contains("scheduled substitute");
        assertThat(worldSnapshot()).isEqualTo(before);
    }

    static final LocalDate H1_AUG = LocalDate.of(2026, 8, 25);

    // ---- optional events (D-69) ----------------------------------------------------------------------------

    @Test
    void optionalAdoptionNeedsConfirmationAndAReopenedYearAndRecordsWhoAdoptedIt() throws Exception {
        allocate(acc.employeeBId(), 20);
        UUID leaveB = leaveCount("ANNUAL", empB, L_MON, L_FRI, true);
        UUID ot = submitOvertime(empA, LocalDate.of(2026, 8, 12));
        call(post("/api/leave/holidays/optional-adoption"), admin,
                Map.of("date", "2026-08-26", "name", "Synthetic State Event"), 400);                // no confirmation
        call(post("/api/leave/holidays/optional-adoption"), admin,
                Map.of("date", "2026-08-26", "name", "Synthetic State Event", "confirmed", false), 400);
        JsonNode complete = adopt(AUG26, "Synthetic State Event", 409);                              // year still Complete
        assertThat(complete.get("detail").asText()).contains("Complete").contains("Reopen");
        assertThat(count("SELECT count(*) FROM holiday")).isZero();

        call(post("/api/leave/calendar-years/2026/reopen"), admin, Map.of("reason", "synthetic"), 200);
        JsonNode done = adopt(AUG26, "Synthetic State Event", 201);
        assertThat(done.get("holiday").get("type").asText()).isEqualTo("OPTIONAL_COMPANY_PAID");
        assertThat(done.get("leaveRecounted").asInt()).isEqualTo(1);
        assertThat(done.get("entitlementsCreated").asInt()).isEqualTo(1);
        var row = OWNER_JDBC.queryForMap("SELECT adopted_by, adopted_at FROM holiday WHERE holiday_date = ?", AUG26);
        assertThat(row.get("adopted_by")).isEqualTo(OWNER_JDBC.queryForObject("SELECT id FROM user_identity WHERE email = ?",
                UUID.class, acc.adminEmail()));
        assertThat(row.get("adopted_at")).isNotNull();
        assertThat(counted(leaveB)).isEqualTo(4);
        assertThat(audits("HOLIDAY_OPTIONAL_ADOPTED")).isEqualTo(1);
        adopt(AUG26, "Synthetic State Event", 409);                                                  // retry
        assertThat(overtimeStatus(ot)).isEqualTo("PENDING");                                         // other date untouched

        // An ordinary calendar entry never masquerades as an adopted event.
        call(post("/api/leave/holidays"), admin,
                Map.of("date", "2026-10-01", "name", "Ordinary optional", "type", "OPTIONAL_COMPANY_PAID"), 201);
        assertThat(OWNER_JDBC.queryForMap("SELECT adopted_by, adopted_at FROM holiday WHERE name = 'Ordinary optional'")
                .values()).containsOnlyNulls();
        assertLeaveInvariants();
    }

    @Test
    void aBindingFederalHolidayIsRecordableInACompleteYearAndItsSundayReplacementIsRecountedToo() throws Exception {
        allocate(acc.employeeBId(), 20);
        UUID id = leaveCount("ANNUAL", empB, LocalDate.of(2026, 8, 31), LocalDate.of(2026, 9, 4), true);   // Mon-Fri
        assertThat(counted(id)).isEqualTo(5);
        // 2026-08-30 is a Sunday: the replacement is Monday 31 August, which the leave now excludes.
        JsonNode result = bind(LocalDate.of(2026, 8, 30), "Synthetic Sunday Federal Day", 201);
        assertThat(result.get("leaveRecounted").asInt()).isEqualTo(1);
        assertThat(counted(id)).isEqualTo(4);
        assertThat(count("SELECT count(*) FROM holiday WHERE holiday_type = 'STATUTORY_SUBSTITUTE' AND holiday_date = '2026-08-31'"))
                .isEqualTo(1);
        var e = entitlements().get(0);
        assertThat(e.get("origin_holiday_type")).isEqualTo("STATUTORY_SUBSTITUTE");
        assertThat(e.get("origin_date").toString()).isEqualTo("2026-08-31");
        assertLeaveInvariants();
        // Only the Admin can use either path.
        call(post("/api/leave/holidays/binding-federal"), officer, Map.of("date", "2026-10-02", "name", "x", "confirmed", true), 403);
        call(post("/api/leave/holidays/optional-adoption"), empA, Map.of("date", "2026-10-02", "name", "x", "confirmed", true), 403);
    }
}
