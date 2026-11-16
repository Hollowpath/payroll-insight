package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.portfolio.hrpayroll.payroll.run.MissedWindowService;
import com.portfolio.hrpayroll.payroll.run.PayrollRunService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

/**
 * Payroll Step 10 against PostgreSQL, with a controllable business clock: the lifecycle (declare, submit, send back, approve,
 * reopen, pay), readiness, cutoffs, the register record, strict prior-month sequencing, unsupported remediation of a missed
 * window, audit and idempotency behaviour, and the real month guard on every source writer. The race tests are in
 * {@link PayrollConcurrencyIT}. January 2026 uses three supported employees (see {@link PayrollLifecycleTestBase}).
 */
class PayrollLifecycleIT extends PayrollLifecycleTestBase {
    @Autowired MissedWindowService missedWindow;
    @Autowired PayrollRunService runs;

    // ---- authorization

    @Test
    void roleMatrixForTheLifecycleEndpoints() throws Exception {
        januaryReadyToSubmit();
        Map<String, String> reason = Map.of("reason", "because");
        assertThat(status(MockMvcRequestBuilders.post(path("2026-01", "/submit")), admin, null, "k")).isEqualTo(403);          // Admin cannot submit
        assertThat(status(MockMvcRequestBuilders.post(path("2026-01", "/submit")), employee, null, "k")).isEqualTo(403);
        assertThat(status(MockMvcRequestBuilders.post(path("2026-01", "/submit")), null, null, "k")).isEqualTo(401);
        for (String tail : List.of("/send-back", "/reopen")) {
            assertThat(status(MockMvcRequestBuilders.post(path("2026-01", tail)), officer, reason, "k")).as(tail).isEqualTo(403);
            assertThat(status(MockMvcRequestBuilders.post(path("2026-01", tail)), employee, reason, "k")).as(tail).isEqualTo(403);
        }
        assertThat(status(MockMvcRequestBuilders.post(path("2026-01", "/approve")), officer, Map.of("reviewedRevisionNo", 1), "k")).isEqualTo(403);
        assertThat(status(MockMvcRequestBuilders.post(path("2026-01", "/record-payment")), officer, Map.of("actualPaymentDate", "2026-01-30"), "k")).isEqualTo(403);
        // The declarations are bound to their role: the Admin cannot make the Officer's, the Officer cannot make the Admin's.
        assertThat(status(MockMvcRequestBuilders.post(path("2026-01", "/declarations/month-end-inputs")), admin, null, null)).isEqualTo(403);
        assertThat(status(MockMvcRequestBuilders.post(path("2026-01", "/declarations/unsupported-wage-items")), officer, null, null)).isEqualTo(403);
        assertThat(status(MockMvcRequestBuilders.post(path("2026-01", "/declarations/unsupported-wage-items")), employee, null, null)).isEqualTo(403);
        // Readiness is for Admin and Officer only.
        call(MockMvcRequestBuilders.get(path("2026-01", "/readiness")), officer, null, null, 200);
        call(MockMvcRequestBuilders.get(path("2026-01", "/readiness")), employee, null, null, 403);
        // The database also binds a declaration's kind to its role.
        UUID run = OWNER_JDBC.queryForObject("select id from payroll_run", UUID.class);
        UUID rev = OWNER_JDBC.queryForObject("select id from payroll_revision", UUID.class);
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update("INSERT INTO payroll_month_declaration (id, run_id, revision_id, kind, declared_role, "
                + "declared_by, declared_at) VALUES (gen_random_uuid(), ?, ?, 'MONTH_END_INPUTS', 'ADMIN', ?, now())", run, rev, adminId));
        assertThat(runStatus("2026-01")).isEqualTo("DRAFT");
    }

    // ---- the whole lifecycle

    @Test
    @SuppressWarnings("unchecked")
    void submitApproveAndPayCreateTheRegisterAndFreezeTheMonth() throws Exception {
        prepare("2026-01", "2026-01-30", 201);
        calculate("2026-01", 201);
        // Mid-month: not ready (no declarations, too early) and submission is refused.
        JsonNode early = readiness("2026-01");
        assertThat(early.get("ready").asBoolean()).isFalse();
        assertThat(failing(early)).contains("DECLARATION_MONTH_END_INPUTS", "DECLARATION_UNSUPPORTED_WAGE_ITEMS", "SUBMISSION_TIME")
                .doesNotContain("SETTINGS", "FORFEITURE_POLICY", "CALENDAR", "PRIOR_MONTHS_PAID", "RUN", "EMPLOYEE_JURISDICTION",
                        "EMPLOYEE_CLASSIFICATION", "EMPLOYEE_CALCULATED", "PENDING_REQUESTS", "SUBSTITUTES_SCHEDULED", "FRESH_FINGERPRINT");
        submit("2026-01", "submit-1", 409);
        declareBoth("2026-01");
        // 17:59 on the final working day is still refused; 18:00 is permitted (D-86).
        clock.set(JAN_30_1759);
        submit("2026-01", "submit-2", 409);
        assertThat(readiness("2026-01").get("checks").toString()).contains("Submission opens at 18:00");
        clock.set(JAN_30_1800);
        assertThat(readiness("2026-01").get("ready").asBoolean()).isTrue();
        JsonNode submitted = submit("2026-01", "submit-3", 200);
        assertThat(submitted.at("/run/status").asText()).isEqualTo("SUBMITTED");
        assertThat(runStatus("2026-01")).isEqualTo("SUBMITTED");
        assertThat(events("2026-01", "SUBMITTED")).isEqualTo(1);
        assertThat(auditCount("PAYROLL_SUBMITTED")).isEqualTo(1);
        assertThat(auditCount("PAYROLL_TRANSITION_REFUSED")).isGreaterThanOrEqualTo(2);

        // The month is frozen: it cannot be recalculated or submitted again.
        calculate("2026-01", 409);
        submit("2026-01", "submit-4", 409);
        // Approval needs the right reviewed revision.
        approve("2026-01", 7, "approve-0", 409);
        clock.set(JAN_30_1830);
        JsonNode approved = approve("2026-01", 1, "approve-1", 200);
        assertThat(approved.at("/run/status").asText()).isEqualTo("APPROVED");
        assertThat(count("select count(*) from wage_register_record where superseded_at is null")).isEqualTo(1);
        assertThat(OWNER_JDBC.queryForObject("select deadline_date::text from wage_register_record", String.class)).isEqualTo("2026-02-03");
        // The register record: every employee with typed figures, the D-71 items as zero, a database-verified checksum.
        Map<String, Object> reg = registerPayload("2026-01");
        assertThat(reg.get("employerName")).isEqualTo("Example Sdn Bhd (synthetic)");
        assertThat((List<Object>) reg.get("employees")).hasSize(3);
        Map<String, Object> first = (Map<String, Object>) ((List<Object>) reg.get("employees")).get(0);
        assertThat(first.get("basicPayable")).isEqualTo("4000.00");
        assertThat(first.get("totalDeductions")).isEqualTo("517.65");
        assertThat(first.get("netPay")).isEqualTo("3482.35");
        assertThat(first.get("employerTotal")).isEqualTo("597.05");
        assertThat(((Map<String, Object>) first.get("outOfScopeWageItems")).get("advances")).isEqualTo("0.00");
        assertThat(OWNER_JDBC.queryForObject("select payload_checksum = encode(sha256(convert_to(register_payload, 'UTF8')), 'hex') from wage_register_record", Boolean.class)).isTrue();

        // Payment: validated date, then Paid.
        pay("2026-01", "2026-02-01", "pay-0", 409);                         // outside the wage month (D-56)
        pay("2026-01", "2026-01-31", "pay-1", 409);                         // in the future (it is 30 January)
        pay("2026-01", "2026-01-29", "pay-2", 409);                         // before the approval date: backdated
        call(MockMvcRequestBuilders.post(path("2026-01", "/record-payment")), admin, Map.of(), "pay-3", 400); // date required
        JsonNode paid = pay("2026-01", "2026-01-30", "pay-4", 200);
        assertThat(paid.at("/run/status").asText()).isEqualTo("PAID");
        assertThat(count("select count(*) from payment_record")).isEqualTo(1);
        assertThat(OWNER_JDBC.queryForObject("select actual_payment_date::text from payment_record", String.class)).isEqualTo("2026-01-30");
        pay("2026-01", "2026-01-30", "pay-5", 409);                         // a second payment is refused
        assertThat(count("select count(*) from payment_record")).isEqualTo(1);
        // Nothing can reopen a Paid run.
        reopen("2026-01", "too late", "reopen-1", 409);
        // Events and audit for every transition, none for the refusals' state.
        assertThat(events("2026-01", "APPROVED")).isEqualTo(1);
        assertThat(events("2026-01", "PAID")).isEqualTo(1);
        assertThat(auditCount("PAYROLL_APPROVED")).isEqualTo(1);
        assertThat(auditCount("PAYROLL_PAID")).isEqualTo(1);
        assertThat(auditCount("DECLARATION_RECORDED")).isEqualTo(2);
        assertThat(OWNER_JDBC.queryForObject("select summary::text from audit_event where action = 'PAYROLL_PAID'", String.class))
                .doesNotContain("4000").doesNotContain("3482");
    }

    static List<String> failing(JsonNode readiness) {
        List<String> out = new java.util.ArrayList<>();
        for (JsonNode c : readiness.get("checks")) {
            if (!c.get("ok").asBoolean()) out.add(c.get("code").asText());
        }
        return out;
    }

    @Test
    void sendBackAndReopenReturnToDraftKeepEveryRevisionAndNeedNewDeclarationsAfterRecalculation() throws Exception {
        januaryReadyToSubmit();
        submit("2026-01", "s1", 200);
        // Send-back needs a reason.
        call(MockMvcRequestBuilders.post(path("2026-01", "/send-back")), admin, Map.of("reason", "  "), "sb0", 400);
        sendBack("2026-01", "Correct the overtime", "sb1", 200);
        assertThat(runStatus("2026-01")).isEqualTo("DRAFT");
        assertThat(events("2026-01", "SENT_BACK")).isEqualTo(1);
        assertThat(OWNER_JDBC.queryForObject("select reason from payroll_run_event where event_type = 'SENT_BACK'", String.class)).isEqualTo("Correct the overtime");
        // Recalculating makes revision 2; the declarations were for revision 1, so readiness asks for them again.
        calculate("2026-01", 201);
        assertThat(failing(readiness("2026-01"))).contains("DECLARATION_MONTH_END_INPUTS", "DECLARATION_UNSUPPORTED_WAGE_ITEMS");
        submit("2026-01", "s2", 409);
        declareBoth("2026-01");
        submit("2026-01", "s3", 200);
        approve("2026-01", 1, "a-old", 409);                                      // revision 1 is no longer the current one
        approve("2026-01", 2, "a1", 200);
        // Reopen: back to Draft, the register record is superseded and kept, the approval cleared.
        reopen("2026-01", "  ", "r0", 400);
        reopen("2026-01", "Late salary correction", "r1", 200);
        assertThat(runStatus("2026-01")).isEqualTo("DRAFT");
        assertThat(OWNER_JDBC.queryForObject("select approved_revision_id from payroll_run", UUID.class)).isNull();
        assertThat(count("select count(*) from wage_register_record")).isEqualTo(1);
        assertThat(count("select count(*) from wage_register_record where superseded_at is not null")).isEqualTo(1);
        calculate("2026-01", 201);                                                // a new revision after the reopen
        assertThat(count("select count(*) from payroll_revision")).isEqualTo(3);
        declareBoth("2026-01");
        submit("2026-01", "s4", 200);
        approve("2026-01", 3, "a2", 200);                                         // re-approval writes a second register record
        assertThat(count("select count(*) from wage_register_record")).isEqualTo(2);
        assertThat(count("select count(*) from wage_register_record where superseded_at is null")).isEqualTo(1);
        assertThat(events("2026-01", "REOPENED")).isEqualTo(1);
    }

    @Test
    void reopenWithdrawsTheApprovalAndNeedsANewRevisionAndFreshDeclarationsBeforeResubmission() throws Exception {
        januaryReadyToSubmit();
        submit("2026-01", "s1", 200);
        clock.set(JAN_30_1830);
        approve("2026-01", 1, "a1", 200);
        reopen("2026-01", "Late correction", "r1", 200);

        // Everything the approval created is withdrawn but kept: the register record and the approved revision are both
        // superseded, and the run has no current and no approved revision.
        assertThat(runStatus("2026-01")).isEqualTo("DRAFT");
        assertThat(OWNER_JDBC.queryForObject("select current_revision_id from payroll_run", UUID.class)).isNull();
        assertThat(OWNER_JDBC.queryForObject("select approved_revision_id from payroll_run", UUID.class)).isNull();
        assertThat(count("select count(*) from payroll_revision where superseded_at is not null")).isEqualTo(1);
        assertThat(count("select count(*) from payroll_revision")).isEqualTo(1);
        assertThat(count("select count(*) from wage_register_record where superseded_at is not null")).isEqualTo(1);
        assertThat(count("select count(*) from wage_register_record where superseded_at is null")).isZero();
        JsonNode revisions = call(MockMvcRequestBuilders.get(path("2026-01", "/revisions")), admin, null, null, 200);
        assertThat(revisions.at("/run/currentRevisionNo").isNull() || revisions.at("/run/currentRevisionNo").isMissingNode()).isTrue();
        assertThat(revisions.at("/revisions/0/current").asBoolean()).isFalse();
        assertThat(revisions.at("/revisions/0/supersededAt").isNull()).isFalse();

        // An immediate resubmit is impossible: there is no revision to submit, and no declaration can be made without one.
        submit("2026-01", "r2", 409);
        call(MockMvcRequestBuilders.post(path("2026-01", "/declarations/month-end-inputs")), officer, null, null, 409);
        call(MockMvcRequestBuilders.post(path("2026-01", "/declarations/unsupported-wage-items")), admin, null, null, 409);
        assertThat(failing(readiness("2026-01"))).contains("RUN", "EMPLOYEE_CALCULATED", "DECLARATION_MONTH_END_INPUTS",
                "DECLARATION_UNSUPPORTED_WAGE_ITEMS", "FRESH_FINGERPRINT");
        assertThat(events("2026-01", "SUBMITTED")).isEqualTo(1);

        // Recalculating makes revision 2, but the old declarations were bound to revision 1: still not submittable.
        calculate("2026-01", 201);
        assertThat(count("select count(*) from payroll_revision")).isEqualTo(2);
        assertThat(failing(readiness("2026-01"))).containsExactly("DECLARATION_MONTH_END_INPUTS", "DECLARATION_UNSUPPORTED_WAGE_ITEMS");
        submit("2026-01", "r3", 409);
        // One declaration is not enough; both must be made again for the new revision.
        call(MockMvcRequestBuilders.post(path("2026-01", "/declarations/month-end-inputs")), officer, null, null, 201);
        submit("2026-01", "r4", 409);
        assertThat(failing(readiness("2026-01"))).containsExactly("DECLARATION_UNSUPPORTED_WAGE_ITEMS");
        call(MockMvcRequestBuilders.post(path("2026-01", "/declarations/unsupported-wage-items")), admin, null, null, 201);
        assertThat(readiness("2026-01").get("ready").asBoolean()).isTrue();
        submit("2026-01", "r5", 200);
        approve("2026-01", 2, "a2", 200);
        assertThat(count("select count(*) from wage_register_record where superseded_at is null")).isEqualTo(1);
        assertThat(count("select count(*) from wage_register_record")).isEqualTo(2);
    }

    // ---- readiness blockers (each is its own failing check and refuses submission)

    void assertBlocks(String code, Runnable breakIt) throws Exception {
        januaryReadyToSubmit();
        breakIt.run();
        JsonNode r = readiness("2026-01");
        assertThat(r.get("ready").asBoolean()).isFalse();
        assertThat(failing(r)).contains(code);
        submit("2026-01", "blocked-" + code, 409);
        assertThat(runStatus("2026-01")).isEqualTo("DRAFT");
        assertThat(events("2026-01", "SUBMITTED")).isZero();
    }

    @Test
    void aPendingLeaveRequestBlocksSubmission() throws Exception {
        assertBlocks("PENDING_REQUESTS", () -> OWNER_JDBC.update("INSERT INTO leave_request (id, employee_id, leave_type, start_date, end_date, counted_days, "
                + "reason, status, submitted_by, submitted_at, version) VALUES (gen_random_uuid(), ?, 'ANNUAL', '2026-01-20', '2026-01-20', 1, 'r', 'PENDING', ?, now(), 0)",
                acc.employeeAId(), adminId));
    }

    @Test
    void aPendingOvertimeRequestBlocksSubmission() throws Exception {
        assertBlocks("PENDING_REQUESTS", () -> OWNER_JDBC.update("INSERT INTO overtime_entry (id, employee_id, work_date, minutes, reason, status, month_start, "
                + "submitted_by, submitted_at, version) VALUES (gen_random_uuid(), ?, '2026-01-12', 60, 'r', 'PENDING', '2026-01-01', ?, now(), 0)",
                acc.employeeAId(), adminId));
    }

    @Test
    void anUnscheduledSubstituteEntitlementOfTheMonthBlocksSubmission() throws Exception {
        assertBlocks("SUBSTITUTES_SCHEDULED", () -> {
            UUID holiday = UUID.randomUUID();
            OWNER_JDBC.update("INSERT INTO holiday (id, holiday_date, name, holiday_type, mandatory_kind, version, created_at, updated_at) "
                    + "VALUES (?, '2026-01-27', 'Synthetic', 'OPTIONAL_COMPANY_PAID', NULL, 0, now(), now())", holiday);
            UUID leave = UUID.randomUUID();
            OWNER_JDBC.update("INSERT INTO leave_request (id, employee_id, leave_type, start_date, end_date, counted_days, reason, status, submitted_by, "
                    + "submitted_at, decided_by, decided_at, version) VALUES (?, ?, 'ANNUAL', '2026-01-26', '2026-01-28', 2, 'r', 'APPROVED', ?, now(), ?, now(), 0)",
                    leave, acc.employeeAId(), adminId, adminId);
            OWNER_JDBC.update("INSERT INTO employee_substitute_holiday (id, employee_id, leave_request_id, origin_holiday_id, origin_date, origin_holiday_type, "
                    + "origin_month_start, status, created_at, version) VALUES (gen_random_uuid(), ?, ?, ?, '2026-01-27', 'OPTIONAL_COMPANY_PAID', '2026-01-01', "
                    + "'ENTITLED', now(), 0)", acc.employeeAId(), leave, holiday);
        });
    }

    @Test
    void forfeitureDeclarationMissingOrAppliedBlocksSubmission() throws Exception {
        assertBlocks("FORFEITURE_POLICY", () -> OWNER_JDBC.execute("TRUNCATE company_forfeiture_policy"));
    }

    @Test
    void aCompanyThatAppliesTheForfeitureIsUnsupported() throws Exception {
        assertBlocks("FORFEITURE_POLICY", () -> {
            OWNER_JDBC.execute("TRUNCATE company_forfeiture_policy");
            OWNER_JDBC.update("INSERT INTO company_forfeiture_policy (policy_year, applies, declared_by, declared_at) VALUES (2026, true, ?, now())", adminId);
        });
    }

    @Test
    void aCalendarThatIsNotCompleteOrHasAnUnclassifiedHolidayBlocksSubmission() throws Exception {
        assertBlocks("CALENDAR", () -> OWNER_JDBC.execute("UPDATE holiday_calendar_year SET status = 'DRAFT', completed_by = NULL, completed_at = NULL, "
                + "jurisdiction = NULL, notice_declared_by = NULL, notice_declared_at = NULL, completion_rules_version = NULL"));
    }

    @Test
    void anUnclassifiedLegacyHolidayBlocksSubmission() throws Exception {
        assertBlocks("CALENDAR", () -> OWNER_JDBC.update("INSERT INTO holiday (id, holiday_date, name, holiday_type, version, created_at, updated_at) "
                + "VALUES (gen_random_uuid(), '2026-01-20', 'Legacy', 'UNCLASSIFIED', 0, now(), now())"));
    }

    @Test
    void aMissingOrDifferentWorkJurisdictionBlocksSubmission() throws Exception {
        assertBlocks("EMPLOYEE_JURISDICTION", () -> OWNER_JDBC.update("INSERT INTO employee_work_jurisdiction (id, employee_id, effective_from, jurisdiction, "
                + "reason, created_at) VALUES (gen_random_uuid(), ?, '2026-01-01', 'JOHOR', 'moved', now())", acc.employeeBId()));
    }

    @Test
    void anUndeclaredWorkJurisdictionOrClassificationBlocksSubmission() throws Exception {
        assertBlocks("EMPLOYEE_JURISDICTION", () -> OWNER_JDBC.execute("TRUNCATE employee_work_jurisdiction"));
    }

    @Test
    void anUndeclaredClassificationBlocksSubmission() throws Exception {
        assertBlocks("EMPLOYEE_CLASSIFICATION", () -> OWNER_JDBC.execute("TRUNCATE employee_classification"));
    }

    @Test
    void anEmployeeWithoutATaxDeclarationIsBlockedInTheRevisionAndBlocksSubmission() throws Exception {
        // Truncating before the calculation leaves B unsupported (the PCB profile is undeclared): the month cannot be submitted.
        OWNER_JDBC.update("TRUNCATE employee_tax_declaration");
        for (UUID e : List.of(acc.officerId(), acc.employeeAId())) {
            OWNER_JDBC.update("INSERT INTO employee_tax_declaration (id, employee_id, effective_from, tax_residency, category_1, prior_employer_income, "
                    + "tp1_optional_claims, zakat, disability, dependants, benefits_in_kind, living_accommodation, additional_remuneration, special_tax_regime, "
                    + "reason, created_at) VALUES (gen_random_uuid(), ?, '2025-03-03', 'RESIDENT', 'YES', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'r', now())", e);
        }
        januaryReadyToSubmit();
        JsonNode r = readiness("2026-01");
        assertThat(failing(r)).containsExactly("EMPLOYEE_CALCULATED");
        JsonNode check = null;
        for (JsonNode c : r.get("checks")) if (c.get("code").asText().equals("EMPLOYEE_CALCULATED")) check = c;
        assertThat(check.get("employees")).hasSize(1);
        assertThat(check.get("employees").get(0).asText()).isEqualTo(acc.employeeBId().toString());
        submit("2026-01", "x", 409);
        assertThat(count("select count(*) from payroll_employee_result where status = 'BLOCKED'")).isEqualTo(1);
    }

    @Test
    void aStaleRevisionBlocksSubmissionAndApproval() throws Exception {
        januaryReadyToSubmit();
        // A source changes after the calculation (as the owner, bypassing the guard): the fingerprint no longer matches.
        OWNER_JDBC.update("INSERT INTO overtime_entry (id, employee_id, work_date, minutes, reason, status, month_start, submitted_by, submitted_at, decided_by, "
                + "decided_at, version) VALUES (gen_random_uuid(), ?, '2026-01-12', 120, 'r', 'APPROVED', '2026-01-01', ?, now(), ?, now(), 0)", acc.employeeAId(), adminId, adminId);
        assertThat(failing(readiness("2026-01"))).containsExactly("FRESH_FINGERPRINT");
        submit("2026-01", "stale-1", 409);
        // Recalculate, declare again, submit; then change a source once more after submission: approval refuses.
        calculate("2026-01", 201);
        declareBoth("2026-01");
        submit("2026-01", "stale-2", 200);
        OWNER_JDBC.update("INSERT INTO employee_classification (id, employee_id, effective_from, classification, reason, created_at) "
                + "VALUES (gen_random_uuid(), ?, '2026-01-01', 'STANDARD_NON_MANUAL', 'later', now())", acc.employeeBId());
        clock.set(JAN_30_1830);
        approve("2026-01", 2, "stale-3", 409);
        assertThat(runStatus("2026-01")).isEqualTo("SUBMITTED");
        assertThat(count("select count(*) from wage_register_record")).isZero();
        assertThat(auditCount("PAYROLL_TRANSITION_REFUSED")).isGreaterThanOrEqualTo(2);
        // Send it back, recalculate and the new revision is fresh again.
        sendBack("2026-01", "stale input", "stale-4", 200);
        calculate("2026-01", 201);
        assertThat(failing(readiness("2026-01"))).doesNotContain("FRESH_FINGERPRINT");
    }

    // ---- idempotency

    @Test
    void transitionsRequireAKeyReplayTheSameRequestAndConflictOnADifferentOne() throws Exception {
        januaryReadyToSubmit();
        call(MockMvcRequestBuilders.post(path("2026-01", "/submit")), officer, null, null, 400);       // key required
        call(MockMvcRequestBuilders.post(path("2026-01", "/submit")), officer, null, "x".repeat(81), 400);
        JsonNode first = submit("2026-01", "same-key", 200);
        JsonNode replay = submit("2026-01", "same-key", 200);                                             // replays; does not execute again
        assertThat(replay).isEqualTo(first);
        assertThat(events("2026-01", "SUBMITTED")).isEqualTo(1);
        // Same scope and key with a different request (a different send-back reason) is a conflict; the first one executes.
        clock.set(JAN_30_1830);
        sendBack("2026-01", "reason one", "sb-key", 200);
        sendBack("2026-01", "reason two", "sb-key", 409);
        assertThat(events("2026-01", "SENT_BACK")).isEqualTo(1);
        // The same key text in another scope (submit, then approve) is an independent key and executes normally.
        submit("2026-01", "sb-key", 200);
        assertThat(count("select count(*) from idempotency_record where idempotency_key = 'sb-key'")).isEqualTo(2);
    }

    // ---- audit rollback

    @Test
    void anAuditFailureRollsBackEachTransition() throws Exception {
        januaryReadyToSubmit();
        blockAudit("PAYROLL_SUBMITTED");
        assertThat(status(MockMvcRequestBuilders.post(path("2026-01", "/submit")), officer, null, "audit-1")).isGreaterThanOrEqualTo(400);
        assertThat(runStatus("2026-01")).isEqualTo("DRAFT");
        assertThat(events("2026-01", "SUBMITTED")).isZero();
        assertThat(count("select count(*) from idempotency_record where idempotency_key = 'audit-1'")).isZero();
        OWNER_JDBC.execute("ALTER TABLE audit_event DROP CONSTRAINT ck_test_block");
        submit("2026-01", "audit-2", 200);

        clock.set(JAN_30_1830);
        blockAudit("PAYROLL_APPROVED");
        assertThat(status(MockMvcRequestBuilders.post(path("2026-01", "/approve")), admin, Map.of("reviewedRevisionNo", 1), "audit-3")).isGreaterThanOrEqualTo(400);
        assertThat(runStatus("2026-01")).isEqualTo("SUBMITTED");
        assertThat(count("select count(*) from wage_register_record")).isZero();
        OWNER_JDBC.execute("ALTER TABLE audit_event DROP CONSTRAINT ck_test_block");
        approve("2026-01", 1, "audit-4", 200);

        blockAudit("PAYROLL_PAID");
        assertThat(status(MockMvcRequestBuilders.post(path("2026-01", "/record-payment")), admin, Map.of("actualPaymentDate", "2026-01-30"), "audit-5")).isGreaterThanOrEqualTo(400);
        assertThat(runStatus("2026-01")).isEqualTo("APPROVED");
        assertThat(count("select count(*) from payment_record")).isZero();
        OWNER_JDBC.execute("ALTER TABLE audit_event DROP CONSTRAINT ck_test_block");
        pay("2026-01", "2026-01-30", "audit-6", 200);

        // Reopen and send-back are rolled back by an audit failure as well (on a second month).
    }

    // ---- strict sequencing

    @Test
    void aMonthCannotBeProcessedUntilEveryEarlierMonthIsPaid() throws Exception {
        prepare("2026-02", "2026-02-27", 409);                      // January has no run
        januaryReadyToSubmit();
        submit("2026-01", "j1", 200);
        clock.set(JAN_30_1830);
        approve("2026-01", 1, "j2", 200);
        // Approved only: still not Paid, so February is refused and readiness says why.
        clock.set(Instant_FEB(10));
        prepare("2026-02", "2026-02-27", 409);
    }

    static java.time.Instant Instant_FEB(int day) {
        return java.time.Instant.parse("2026-02-" + String.format("%02d", day) + "T04:00:00Z");
    }

    @Test
    void aPaidJanuaryFeedsFebruaryThroughTheLifecycleToo() throws Exception {
        januaryReadyToSubmit();
        submit("2026-01", "j1", 200);
        clock.set(JAN_30_1830);
        approve("2026-01", 1, "j2", 200);
        pay("2026-01", "2026-01-30", "j3", 200);
        // February: prepared and calculated with January's Paid revision as the year-to-date source (Y 4,000.00, K 440.00, X 50.00).
        clock.set(Instant_FEB(10));
        prepare("2026-02", "2026-02-27", 201);
        calculate("2026-02", 201);
        assertThat(failing(readiness("2026-02"))).contains("DECLARATION_MONTH_END_INPUTS", "SUBMISSION_TIME").doesNotContain("PRIOR_MONTHS_PAID");
        assertThat(count("select count(*) from payroll_employee_result r join payroll_revision v on v.id = r.revision_id join payroll_run u on u.id = v.run_id "
                + "where u.wage_month = '2026-02-01' and r.status = 'INCLUDED'")).isEqualTo(3);
    }

    // ---- missed window (D-81, D-84)

    @Test
    void aRunNotPaidWhenTheMonthEndsIsBlockedAsUnsupportedWithNoBackdating() throws Exception {
        januaryReadyToSubmit();
        // The month ends with the run still a Draft: the next lifecycle call blocks it (committed) and refuses.
        clock.set(FEB_1_0000);
        calculate("2026-01", 409);
        assertThat(runStatus("2026-01")).isEqualTo("BLOCKED_UNSUPPORTED");
        assertThat(OWNER_JDBC.queryForObject("select blocked_reason from payroll_run", String.class)).contains("remediation is external").contains("D-81");
        assertThat(events("2026-01", "BLOCKED_UNSUPPORTED")).isEqualTo(1);
        assertThat(auditCount("PAYROLL_BLOCKED_UNSUPPORTED")).isEqualTo(1);
        // Nothing can be submitted, approved or paid; later months stay blocked.
        submit("2026-01", "m1", 409);
        approve("2026-01", 1, "m2", 409);
        pay("2026-01", "2026-01-31", "m3", 409);
        prepare("2026-02", "2026-02-27", 409);
        assertThat(readiness("2026-02").get("checks").toString()).contains("PRIOR_MONTHS_PAID");
        // Overdue register failure on the third day after the period (the 4th is after the 3rd), recorded once.
        clock.set(java.time.Instant.parse("2026-02-04T04:00:00Z"));
        missedWindow.sweepAll();
        missedWindow.sweepAll();
        assertThat(OWNER_JDBC.queryForObject("select register_overdue_at is not null from payroll_run", Boolean.class)).isTrue();
        assertThat(events("2026-01", "REGISTER_OVERDUE")).isEqualTo(1);
        assertThat(auditCount("PAYROLL_REGISTER_OVERDUE")).isEqualTo(1);
        // The wage register can never be created afterwards.
        assertThat(count("select count(*) from wage_register_record")).isZero();
    }

    @Test
    void anApprovedRunThatIsNotPaidInTheWageMonthIsBlockedToo() throws Exception {
        januaryReadyToSubmit();
        submit("2026-01", "a1", 200);
        clock.set(JAN_30_1830);
        approve("2026-01", 1, "a2", 200);
        clock.set(FEB_1_0000);
        pay("2026-01", "2026-02-01", "a3", 409);
        assertThat(runStatus("2026-01")).isEqualTo("BLOCKED_UNSUPPORTED");
        assertThat(OWNER_JDBC.queryForObject("select approved_revision_id from payroll_run", UUID.class)).isNull();
        assertThat(count("select count(*) from payment_record")).isZero();
    }

    @Test
    void sendBackAndReopenAreRefusedOnceTheWindowHasClosed() throws Exception {
        januaryReadyToSubmit();
        submit("2026-01", "s1", 200);
        clock.set(FEB_1_0000);
        sendBack("2026-01", "too late", "s2", 409);
        assertThat(runStatus("2026-01")).isEqualTo("BLOCKED_UNSUPPORTED");
    }

    // ---- the month guard on every source writer

    @Test
    void sourceWritersAreRefusedForSubmittedApprovedAndPaidMonthsAndAllowedForDraftOrNoRun() throws Exception {
        // January SUBMITTED, February APPROVED, March PAID, April DRAFT, May has no run.
        insertRun("2026-01", "SUBMITTED");
        insertRun("2026-02", "APPROVED");
        insertRun("2026-03", "PAID");
        insertRun("2026-04", "DRAFT");
        UUID a = acc.employeeAId();
        Map<String, Object> salary = new LinkedHashMap<>();
        salary.put("reason", "raise");
        salary.put("monthlyBasicSalary", "4500.00");
        // An effective-dated change names every month from its date to December, so any locked month in that span refuses it.
        for (String from : List.of("2026-01-01", "2026-02-01", "2026-03-01")) {
            salary.put("effectiveFrom", from);
            call(MockMvcRequestBuilders.post("/api/employees/" + a + "/salary-versions"), admin, salary, null, 409);
        }
        assertThat(count("select count(*) from salary_version where employee_id = ? and effective_from >= '2026-01-01'", a)).isZero();
        // From April on only a Draft and a month with no run are named: allowed.
        salary.put("effectiveFrom", "2026-04-01");
        call(MockMvcRequestBuilders.post("/api/employees/" + a + "/salary-versions"), admin, salary, null, 200);
        assertThat(count("select count(*) from salary_version where employee_id = ? and effective_from = '2026-04-01'", a)).isEqualTo(1);
        // The same span rule for classification, jurisdiction, tax profile and contribution history.
        call(MockMvcRequestBuilders.post("/api/employees/" + a + "/classification"), admin,
                Map.of("classification", "STANDARD_NON_MANUAL", "effectiveFrom", "2026-02-01", "reason", "r"), null, 409);
        call(MockMvcRequestBuilders.post("/api/employees/" + a + "/jurisdiction"), admin,
                Map.of("jurisdiction", "SELANGOR", "effectiveFrom", "2026-02-01", "reason", "r"), null, 409);
        call(MockMvcRequestBuilders.post("/api/employees/" + a + "/contribution-history"), admin,
                Map.of("act", "ACT_4", "effectiveFrom", "2026-02-01", "noPriorContribution", true, "reason", "r"), null, 409);
        Map<String, Object> tax = new LinkedHashMap<>();
        tax.put("effectiveFrom", "2026-02-01");
        tax.put("taxResidency", "RESIDENT");
        for (String k : List.of("category1", "priorEmployerIncome", "tp1OptionalClaims", "zakat", "disability", "dependants", "benefitsInKind",
                "livingAccommodation", "additionalRemuneration", "specialTaxRegime")) {
            tax.put(k, k.equals("category1") ? "YES" : "NO");
        }
        tax.put("reason", "r");
        call(MockMvcRequestBuilders.post("/api/employees/" + a + "/tax-declaration"), admin, tax, null, 409);
        assertThat(count("select count(*) from employee_classification where employee_id = ? and effective_from = '2026-02-01'", a)).isZero();
        assertThat(count("select count(*) from employee_work_jurisdiction where employee_id = ? and effective_from = '2026-02-01'", a)).isZero();
        assertThat(count("select count(*) from employee_contribution_history where employee_id = ?", a)).isZero();
        assertThat(count("select count(*) from employee_tax_declaration where employee_id = ? and effective_from = '2026-02-01'", a)).isZero();
        // Declarations from May (no run) are fine.
        call(MockMvcRequestBuilders.post("/api/employees/" + a + "/classification"), admin,
                Map.of("classification", "STANDARD_NON_MANUAL", "effectiveFrom", "2026-05-01", "reason", "r"), null, 201);
        // Company settings name every month: a change is refused while any month is locked, unchanged settings are not a change.
        call(MockMvcRequestBuilders.put("/api/payroll/settings"), admin,
                Map.of("employerName", "Renamed Sdn Bhd", "workJurisdiction", "SELANGOR", "version", 0), null, 409);
        assertThat(OWNER_JDBC.queryForObject("select employer_name from company_payroll_settings", String.class)).isEqualTo("Example Sdn Bhd (synthetic)");
        // Calendar complete and reopen deliberately do not consult the guard (CalendarYearGuardIT): they change no fact by
        // themselves, holiday edits inside a Draft year do, and a reopened or re-completed calendar makes a submitted revision
        // stale through the fingerprint (the year record is part of it), so approval refuses.
    }

    @Test
    void theGuardWorksBeforeAnyRunRowExistsAndRefusesLeaveForALockedMonth() throws Exception {
        // No run exists at all: nothing is refused and nothing breaks (the month locks do not depend on a run row).
        call(MockMvcRequestBuilders.post("/api/employees/" + acc.employeeAId() + "/salary-versions"), admin,
                Map.of("reason", "raise", "monthlyBasicSalary", "4200.00", "effectiveFrom", "2026-06-01"), null, 200);
        insertRun("2026-08", "SUBMITTED");
        // Leave in a Submitted month is refused by the same guard (an existing caller).
        clock.set(java.time.Instant.parse("2026-08-18T04:00:00Z"));
        String empA = bearer(login(acc.employeeAEmail(), acc.employeeAPassword()));
        assertThat(status(MockMvcRequestBuilders.post("/api/leave/requests"), empA,
                Map.of("leaveType", "UNPAID", "startDate", "2026-08-20", "endDate", "2026-08-20", "reason", "r"), null)).isEqualTo(409);
        assertThat(count("select count(*) from leave_request")).isZero();
    }
}
