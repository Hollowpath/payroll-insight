package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.portfolio.hrpayroll.OvertimeTestConfigs.StubMonthGuardConfig;
import com.portfolio.hrpayroll.OvertimeTestConfigs.TestClockConfig;
import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.leave.PayrollMonthGuard.Change;
import com.portfolio.hrpayroll.leave.SubstituteHolidayService;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/** Payroll Step 4: D-62 entitlements and D-66 scheduling of per-employee substitute holidays. */
@Import({TestClockConfig.class, StubMonthGuardConfig.class})
class SubstituteHolidayIT extends Step4TestBase {
    static final LocalDate H1 = LocalDate.of(2026, 8, 26), H2 = LocalDate.of(2026, 8, 27);

    @Autowired SubstituteHolidayService service;
    @Autowired PlatformTransactionManager txManager;

    /** Two holidays inside Employee A's approved annual leave of 24-28 August: three counted days, two entitlements. */
    UUID fixture() throws Exception {
        allocate(acc.employeeAId(), 20);
        holiday(H1);
        holiday(H2);
        JsonNode req = leave(empA, "ANNUAL", L_MON, L_FRI, 201);
        assertThat(req.get("countedDays").asInt()).isEqualTo(3);
        assertThat(entitlements()).isEmpty();                    // pending leave creates nothing
        approveLeave(leaveId(req));
        return leaveId(req);
    }

    // ---- creation ------------------------------------------------------------------------------------------

    @Test
    void approvingAnnualLeaveWithPaidHolidaysCreatesOneEntitlementPerHolidayAndChargesNoBalance() throws Exception {
        UUID request = fixture();
        List<Map<String, Object>> rows = entitlements();
        assertThat(rows).hasSize(2);
        Map<String, Object> first = rows.get(0);
        assertThat(first.get("employee_id")).isEqualTo(acc.employeeAId());
        assertThat(first.get("leave_request_id")).isEqualTo(request);
        assertThat(first.get("origin_date").toString()).isEqualTo(H1.toString());
        assertThat(first.get("origin_holiday_type")).isEqualTo("OPTIONAL_COMPANY_PAID");
        assertThat(first.get("origin_month_start").toString()).isEqualTo("2026-08-01");
        assertThat(first.get("status")).isEqualTo("ENTITLED");
        assertThat(first.get("scheduled_date")).isNull();
        assertThat(balance(empA).get("used").asInt()).isEqualTo(3);                 // 5 days, 2 paid holidays
        assertThat(audits("SUBSTITUTE_ENTITLEMENT_CREATED")).isEqualTo(2);
    }

    @Test
    void creationIsIdempotentPerLeaveRequestAndHoliday() throws Exception {
        UUID request = fixture();
        int again = new TransactionTemplate(txManager).execute(s -> service.createForApprovedAnnualLeave(
                acc.employeeAId(), request, L_MON, L_FRI, Actor.system("TEST")));
        assertThat(again).isZero();
        assertThat(entitlements()).hasSize(2);
        assertThat(audits("SUBSTITUTE_ENTITLEMENT_CREATED")).isEqualTo(2);
    }

    @Test
    void noEntitlementForUnpaidLeaveUnclassifiedRowsWeekendsOrDatesOutsideEmploymentAndOneForDuplicateRows() throws Exception {
        allocate(acc.employeeAId(), 20);
        // Unpaid leave never creates one, even though the holiday is excluded from its working days.
        holiday(LocalDate.of(2026, 9, 2));
        JsonNode unpaid = leave(empA, "UNPAID", LocalDate.of(2026, 8, 31), LocalDate.of(2026, 9, 4), 201);
        assertThat(unpaid.get("countedDays").asInt()).isEqualTo(4);
        approveLeave(leaveId(unpaid));
        // A legacy UNCLASSIFIED row is not a paid holiday.
        OWNER_JDBC.update("INSERT INTO holiday (id, holiday_date, name, holiday_type, version, created_at, updated_at) "
                + "VALUES (?, '2026-09-09', 'Legacy', 'UNCLASSIFIED', 0, now(), now())", UUID.randomUUID());
        approveLeave(leaveId(leave(empA, "ANNUAL", LocalDate.of(2026, 9, 7), LocalDate.of(2026, 9, 11), 201)));
        // A Saturday holiday is not a working day, so it never creates an entitlement.
        OWNER_JDBC.update("INSERT INTO holiday (id, holiday_date, name, holiday_type, version, created_at, updated_at) "
                + "VALUES (?, '2026-09-19', 'Saturday one', 'OPTIONAL_COMPANY_PAID', 0, now(), now())", UUID.randomUUID());
        JsonNode weekend = leave(empA, "ANNUAL", LocalDate.of(2026, 9, 14), LocalDate.of(2026, 9, 20), 201);
        assertThat(weekend.get("countedDays").asInt()).isEqualTo(5);
        approveLeave(leaveId(weekend));
        // A holiday after the last working day is outside inclusive employment.
        holiday(LocalDate.of(2026, 9, 23));
        UUID late = leaveId(leave(empA, "ANNUAL", LocalDate.of(2026, 9, 21), LocalDate.of(2026, 9, 25), 201));
        OWNER_JDBC.update("UPDATE employee SET last_working_day = '2026-09-22' WHERE id = ?", acc.employeeAId());
        approveLeave(late);
        assertThat(entitlements()).isEmpty();
        // Two holiday rows on one date still make one entitlement and subtract the date once.
        holiday(LocalDate.of(2026, 9, 30));
        OWNER_JDBC.update("INSERT INTO holiday (id, holiday_date, name, holiday_type, version, created_at, updated_at) "
                + "VALUES (?, '2026-09-30', 'Second row', 'SELECTED_SIX', 0, now(), now())", UUID.randomUUID());
        OWNER_JDBC.update("UPDATE employee SET last_working_day = NULL WHERE id = ?", acc.employeeAId());
        JsonNode dup = leave(empA, "ANNUAL", LocalDate.of(2026, 9, 28), LocalDate.of(2026, 10, 2), 201);
        assertThat(dup.get("countedDays").asInt()).isEqualTo(4);
        approveLeave(leaveId(dup));
        assertThat(entitlements()).hasSize(1);
        assertThat(entitlements().get(0).get("origin_date").toString()).isEqualTo("2026-09-30");
        assertLeaveInvariants();
    }

    @Test
    void rejectedLeaveCreatesNoEntitlement() throws Exception {
        allocate(acc.employeeAId(), 20);
        holiday(H1);
        JsonNode req = leave(empA, "ANNUAL", L_MON, L_FRI, 201);
        call(post("/api/approvals/" + req.get("id").asText() + "/reject"), officer, Map.of("reason", "busy"), 200);
        assertThat(entitlements()).isEmpty();
    }

    // ---- who can schedule and who can read -----------------------------------------------------------------

    @Test
    void onlyTheAdminSchedulesTheOfficerReadsAllAndAnEmployeeReadsOnlyTheirOwn() throws Exception {
        fixture();
        UUID id = (UUID) entitlements().get(0).get("id");
        Map<String, Object> body = Map.of("scheduledDate", "2026-09-08");
        call(post("/api/substitute-holidays/" + id + "/schedule"), officer, body, 403);
        call(post("/api/substitute-holidays/" + id + "/schedule"), empA, body, 403);
        call(post("/api/substitute-holidays/" + id + "/schedule"), null, body, 401);
        assertThat(entitlements().get(0).get("status")).isEqualTo("ENTITLED");

        assertThat(call(get("/api/substitute-holidays"), admin, null, 200).size()).isEqualTo(2);
        assertThat(call(get("/api/substitute-holidays"), officer, null, 200).size()).isEqualTo(2);
        call(get("/api/substitute-holidays"), empA, null, 403);
        call(get("/api/substitute-holidays"), empB, null, 403);
        assertThat(call(get("/api/leave/my/substitute-holidays"), empA, null, 200).size()).isEqualTo(2);
        assertThat(call(get("/api/leave/my/substitute-holidays"), empB, null, 200).size()).isZero();
        assertThat(call(get("/api/leave/my/substitute-holidays"), officer, null, 200).size()).isZero();   // own, not all
        call(get("/api/leave/my/substitute-holidays"), admin, null, 403);
        for (JsonNode row : call(get("/api/leave/my/substitute-holidays"), empA, null, 200)) {
            assertThat(row.get("employeeId").asText()).isEqualTo(acc.employeeAId().toString());
        }
    }

    // ---- scheduling rules ----------------------------------------------------------------------------------

    @Test
    void theDateMustBeAnOrdinaryWorkingDayIn2026InsideEmploymentWithNoConflict() throws Exception {
        fixture();
        UUID e1 = (UUID) entitlements().get(0).get("id"), e2 = (UUID) entitlements().get(1).get("id");
        String before = worldSnapshot();
        // Fixable by the Admin: 400.
        assertThat(schedule(e1, LocalDate.of(2027, 1, 5), 400).get("errors").has("scheduledDate")).isTrue();
        schedule(e1, LocalDate.of(2025, 12, 1), 400);
        schedule(e1, LocalDate.of(2026, 9, 12), 400);                       // Saturday
        schedule(e1, LocalDate.of(2026, 9, 13), 400);                       // Sunday
        OWNER_JDBC.update("UPDATE employee SET last_working_day = '2026-10-30' WHERE id = ?", acc.employeeAId());
        schedule(e1, LocalDate.of(2026, 11, 3), 400);                       // after the last working day
        OWNER_JDBC.update("UPDATE employee SET last_working_day = NULL WHERE id = ?", acc.employeeAId());
        call(post("/api/substitute-holidays/" + e1 + "/schedule"), admin, Map.of(), 400);        // no date
        assertThat(worldSnapshot()).isEqualTo(before);

        // States: 409.
        holiday(LocalDate.of(2026, 9, 16));
        // The SPA keeps the typed date and does not refresh when a refusal carries errors.scheduledDate: every business clash must.
        assertThat(schedule(e1, LocalDate.of(2026, 9, 16), 409).get("errors").has("scheduledDate")).isTrue();   // a company holiday
        schedule(e1, H1, 409);                                              // the holiday it stands in for
        schedule(e1, H2, 409);                                              // another holiday
        assertThat(schedule(e1, L_MON, 409).get("errors").has("scheduledDate")).isTrue();                      // inside the employee's own approved leave
        JsonNode pendingLeave = leave(empA, "UNPAID", LocalDate.of(2026, 9, 1), LocalDate.of(2026, 9, 1), 201);
        schedule(e1, LocalDate.of(2026, 9, 1), 409);                        // pending leave
        call(post("/api/approvals/" + pendingLeave.get("id").asText() + "/approve"), officer, null, 200);
        schedule(e1, LocalDate.of(2026, 9, 1), 409);                        // approved leave
        UUID pendingOt = submitOvertime(empA, MON);
        schedule(e1, MON, 409);                                             // pending overtime
        call(post(otApprove(pendingOt)), officer, null, 200);
        schedule(e1, MON, 409);                                             // approved overtime
        schedule(e1, LocalDate.of(2026, 9, 8), 200);
        schedule(e2, LocalDate.of(2026, 9, 8), 409);                        // already another substitute day
        assertThat(entitlements().get(1).get("status")).isEqualTo("ENTITLED");
        // A stale version is refused too, and WITHOUT a field error: that is how the SPA tells "refresh the list" from "choose another date".
        JsonNode stale = call(post("/api/substitute-holidays/" + e1 + "/schedule"), admin,
                Map.of("scheduledDate", "2026-09-10", "version", 0), 409);
        assertThat(stale.has("errors")).isFalse();
        assertThat(call(get("/api/substitute-holidays"), admin, null, 200).get(0).get("scheduleYear").asInt()).isEqualTo(2026);
        assertThat(entitlements().get(0).get("scheduled_date").toString()).isEqualTo("2026-09-08");
    }

    @Test
    void schedulingIsAuditedRecordedAsAnImmutableEventAndNotifiesOnlyTheAffectedEmployee() throws Exception {
        fixture();
        UUID e1 = (UUID) entitlements().get(0).get("id");
        JsonNode done = schedule(e1, LocalDate.of(2026, 9, 8), 200);
        assertThat(done.get("status").asText()).isEqualTo("SCHEDULED");
        assertThat(done.get("scheduledDate").asText()).isEqualTo("2026-09-08");
        assertThat(audits("SUBSTITUTE_SCHEDULED")).isEqualTo(1);
        var event = OWNER_JDBC.queryForMap("SELECT event_type, old_date, new_date, actor_user_id FROM employee_substitute_holiday_event");
        assertThat(event.get("event_type")).isEqualTo("SCHEDULED");
        assertThat(event.get("old_date")).isNull();
        assertThat(event.get("new_date").toString()).isEqualTo("2026-09-08");

        JsonNode mine = call(get("/api/notifications"), empA, null, 200).get("notifications");
        assertThat(mine).hasSize(2);   // leave approval, then scheduling (newest first)
        JsonNode note = null;
        for (JsonNode n : mine) {
            if (n.get("eventType").asText().equals("SUBSTITUTE_SCHEDULED")) note = n;   // same-instant rows: find by type
        }
        assertThat(note).isNotNull();
        assertThat(note.get("linkPath").asText()).isEqualTo("/substitute-days");
        java.util.Set<String> keys = new java.util.HashSet<>();
        note.get("params").propertyNames().forEach(keys::add);
        assertThat(keys).containsExactlyInAnyOrder("originDate", "scheduledDate");
        assertThat(count("SELECT count(*) FROM notification WHERE event_type = 'SUBSTITUTE_SCHEDULED'")).isEqualTo(1);
        for (String other : List.of(admin, officer, empB)) {
            for (JsonNode n : call(get("/api/notifications"), other, null, 200).get("notifications")) {
                assertThat(n.get("eventType").asText()).isNotEqualTo("SUBSTITUTE_SCHEDULED");
            }
        }
    }

    @Test
    void aScheduledDateIsAPaidNonWorkingDayForThatEmployeeOnly() throws Exception {
        fixture();
        UUID e1 = (UUID) entitlements().get(0).get("id");
        allocate(acc.employeeBId(), 20);
        LocalDate day = LocalDate.of(2026, 8, 11);                 // Tuesday in the past, for overtime
        String preview = "/api/leave/preview?leaveType=ANNUAL&startDate=2026-08-10&endDate=2026-08-14";
        assertThat(call(get(preview), empA, null, 200).get("countedDays").asInt()).isEqualTo(5);
        schedule(e1, day, 200);
        assertThat(call(get(preview), empA, null, 200).get("countedDays").asInt()).isEqualTo(4);   // annual excludes it
        assertThat(call(get(preview.replace("ANNUAL", "UNPAID")), empA, null, 200).get("countedDays").asInt()).isEqualTo(4);
        assertThat(call(get(preview), empB, null, 200).get("countedDays").asInt()).isEqualTo(5);   // other employees unaffected
        // Overtime: refused at submission, and at approval for an entry that somehow exists.
        JsonNode refused = submit(empA, day, 60, 400);
        assertThat(refused.get("errors").get("workDate").asText()).contains("substitute");
        submit(empB, day, 60, 201);
        UUID stray = UUID.randomUUID();
        OWNER_JDBC.update("INSERT INTO overtime_entry (id, employee_id, work_date, minutes, reason, status, month_start, "
                + "submitted_by, submitted_at, version) VALUES (?, ?, ?, 60, 'synthetic', 'PENDING', ?, ?, now(), 0)",
                stray, acc.employeeAId(), day, day.withDayOfMonth(1), acc.employeeAId());
        long refusals = audits("OVERTIME_DECISION_REFUSED");
        JsonNode approval = call(post(otApprove(stray)), officer, null, 409);
        assertThat(approval.get("detail").asText()).contains("substitute");
        assertThat(overtimeStatus(stray)).isEqualTo("PENDING");
        assertThat(audits("OVERTIME_DECISION_REFUSED")).isEqualTo(refusals + 1);
    }

    @Test
    void reschedulingRestoresTheOldDateAndAppliesTheRuleToTheNewOne() throws Exception {
        fixture();
        UUID e1 = (UUID) entitlements().get(0).get("id");
        LocalDate oldDay = LocalDate.of(2026, 8, 11), newDay = LocalDate.of(2026, 9, 15);
        schedule(e1, oldDay, 200);
        submit(empA, oldDay, 60, 400);
        JsonNode moved = schedule(e1, newDay, 200);
        assertThat(moved.get("scheduledDate").asText()).isEqualTo(newDay.toString());
        // Old date: ordinary again. New date: a paid non-working day.
        submit(empA, oldDay, 60, 201);
        assertThat(call(get("/api/leave/preview?leaveType=ANNUAL&startDate=2026-08-10&endDate=2026-08-14"), empA, null, 200)
                .get("countedDays").asInt()).isEqualTo(5);
        assertThat(leave(empA, "UNPAID", LocalDate.of(2026, 9, 14), LocalDate.of(2026, 9, 18), 201).get("countedDays").asInt())
                .isEqualTo(4);
        var events = OWNER_JDBC.queryForList("SELECT event_type, old_date::text, new_date::text FROM employee_substitute_holiday_event "
                + "ORDER BY old_date NULLS FIRST");
        assertThat(events).hasSize(2);
        assertThat(events.get(1).get("event_type")).isEqualTo("RESCHEDULED");
        assertThat(events.get(1).get("old_date")).isEqualTo(oldDay.toString());
        assertThat(events.get(1).get("new_date")).isEqualTo(newDay.toString());
        assertThat(audits("SUBSTITUTE_RESCHEDULED")).isEqualTo(1);
        String summary = OWNER_JDBC.queryForObject("SELECT summary::text FROM audit_event WHERE action = 'SUBSTITUTE_RESCHEDULED'",
                String.class);
        assertThat(summary).contains("previousDate").contains(oldDay.toString());
        int withPrevious = 0;
        for (JsonNode n : call(get("/api/notifications"), empA, null, 200).get("notifications")) {
            if (n.get("eventType").asText().equals("SUBSTITUTE_SCHEDULED") && n.get("params").has("previousDate")) {
                assertThat(n.get("params").get("previousDate").asText()).isEqualTo(oldDay.toString());
                withPrevious++;
            }
        }
        assertThat(withPrevious).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM notification WHERE event_type = 'SUBSTITUTE_SCHEDULED'")).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM employee_substitute_holiday WHERE scheduled_date IS NOT NULL")).isEqualTo(1);
        // The history is append-only for the runtime role.
        assertThat(count("SELECT count(*) FROM employee_substitute_holiday_event")).isEqualTo(2);
    }

    // ---- atomicity and the payroll-month guard -------------------------------------------------------------

    @Test
    void anAuditFailureRollsTheWholeSchedulingBack() throws Exception {
        fixture();
        UUID e1 = (UUID) entitlements().get(0).get("id");
        String before = worldSnapshot();
        blockAudit("SUBSTITUTE_SCHEDULED");
        assertThat(status(post("/api/substitute-holidays/" + e1 + "/schedule"), admin, Map.of("scheduledDate", "2026-09-08")))
                .isEqualTo(500);
        unblockAudit2();
        assertThat(worldSnapshot()).isEqualTo(before);
        assertThat(count("SELECT count(*) FROM employee_substitute_holiday_event")).isZero();
        schedule(e1, LocalDate.of(2026, 9, 8), 200);
    }

    @Test
    void aNotificationFailureRollsTheWholeSchedulingBack() throws Exception {
        fixture();
        UUID e1 = (UUID) entitlements().get(0).get("id");
        String before = worldSnapshot();
        blockNotifications("SUBSTITUTE_SCHEDULED");
        assertThat(status(post("/api/substitute-holidays/" + e1 + "/schedule"), admin, Map.of("scheduledDate", "2026-09-08")))
                .isEqualTo(500);
        OWNER_JDBC.execute("ALTER TABLE notification DROP CONSTRAINT ck_test_block_n");
        assertThat(worldSnapshot()).isEqualTo(before);
        assertThat(count("SELECT count(*) FROM employee_substitute_holiday_event")).isZero();
        assertThat(audits("SUBSTITUTE_SCHEDULED")).isZero();
    }

    @Test
    void aLockedPayrollMonthRefusesSchedulingAndReschedulingOutOfIt() throws Exception {
        fixture();
        UUID e1 = (UUID) entitlements().get(0).get("id");
        guard.lock(YearMonth.of(2026, 9));
        String before = worldSnapshot();
        schedule(e1, LocalDate.of(2026, 9, 8), 409);
        assertThat(worldSnapshot()).isEqualTo(before);
        assertThat(guard.callsFor(Change.SCHEDULE_SUBSTITUTE)).isGreaterThan(0);
        guard.reset();
        schedule(e1, LocalDate.of(2026, 8, 11), 200);
        guard.lock(YearMonth.of(2026, 8));                                  // the OLD month is locked
        String scheduled = worldSnapshot();
        schedule(e1, LocalDate.of(2026, 9, 15), 409);
        assertThat(worldSnapshot()).isEqualTo(scheduled);
        guard.reset();
        schedule(e1, LocalDate.of(2026, 9, 15), 200);
    }
}
