package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.portfolio.hrpayroll.OvertimeTestConfigs.TestClockConfig;
import com.portfolio.hrpayroll.notification.NotificationEvent;
import com.portfolio.hrpayroll.notification.NotificationService;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Payroll Step 2: own-notification APIs and the leave and overtime producers. Employee requests go to the Payroll
 * Officer, the Officer's to the Admin; decisions and cancellations notify only the correct counterpart; failures and
 * refusals create nothing; a notification failure rolls the business change and its audit row back.
 */
@Import(TestClockConfig.class)
class NotificationIT extends OvertimeTestBase {
    static final String LIST = "/api/notifications";
    @Autowired NotificationService notificationService;
    @Autowired PlatformTransactionManager txManager;

    @AfterEach
    void unblockNotifications() {
        OWNER_JDBC.execute("ALTER TABLE notification DROP CONSTRAINT IF EXISTS ck_test_block_n");
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    JsonNode notes(String token) throws Exception {
        return call(get(LIST), token, null, 200);
    }

    long total() {
        return count("SELECT count(*) FROM notification");
    }

    UUID userId(String email) {
        return OWNER_JDBC.queryForObject("SELECT id FROM user_identity WHERE email = ?", UUID.class, email);
    }

    void blockNotifications(String... events) {
        OWNER_JDBC.execute("ALTER TABLE notification ADD CONSTRAINT ck_test_block_n CHECK (event_type NOT IN ('"
                + String.join("','", events) + "')) NOT VALID");
    }

    Map<String, Object> leave(String start, String end) {
        Map<String, Object> m = new HashMap<>();
        m.put("leaveType", "UNPAID");
        m.put("startDate", start);
        m.put("endDate", end);
        m.put("reason", "synthetic leave reason");
        return m;
    }

    JsonNode submitLeave(String token, String start, String end, int expected) throws Exception {
        return call(post("/api/leave/requests"), token, leave(start, end), expected);
    }

    JsonNode decideLeave(String token, JsonNode request, boolean approve, int expected) throws Exception {
        return call(post("/api/approvals/" + request.get("id").asText() + (approve ? "/approve" : "/reject")), token,
                approve ? null : Map.of("reason", "synthetic rejection reason"), expected);
    }

    String otUrl(JsonNode entry, boolean approve) {
        return "/api/overtime/approvals/" + entry.get("id").asText() + (approve ? "/approve" : "/reject");
    }

    JsonNode decideOvertime(String token, JsonNode entry, boolean approve, int expected) throws Exception {
        return call(post(otUrl(entry, approve)), token,
                approve ? null : Map.of("reason", "synthetic overtime rejection"), expected);
    }

    void assertOnly(JsonNode forOfficer, JsonNode forAdmin, JsonNode forA, JsonNode forB, int officer, int admin, int a,
                    int b) {
        assertThat(forOfficer.get("notifications")).hasSize(officer);
        assertThat(forAdmin.get("notifications")).hasSize(admin);
        assertThat(forA.get("notifications")).hasSize(a);
        assertThat(forB.get("notifications")).hasSize(b);
    }

    void assertSafe(String raw) {
        // Random ids can contain any digits (a version-4 UUID can hold "4000"), so they are removed before looking for leaked values.
        String text = raw.replaceAll("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}", "<id>");
        assertThat(text).doesNotContain("synthetic").doesNotContain(OFFICER_IDENTITY).doesNotContain(EMPLOYEE_A_IDENTITY)
                .doesNotContain(EMPLOYEE_B_IDENTITY).doesNotContain("@example.invalid").doesNotContain("222 3333")
                .doesNotContain("4000").doesNotContain("salary").doesNotContain("reason");
    }

    // ---- own-notification API ------------------------------------------------------------------------------

    @Test
    void everyRoleSeesOnlyItsOwnNotificationsNewestFirstWithAnUnreadCount() throws Exception {
        UUID o = userId("officer@example.invalid"), a = userId("a@example.invalid"), ad = userId("admin@example.invalid");
        assertThat(status(get(LIST), null, null)).isEqualTo(401);
        assertThat(notes(officer).get("unreadCount").asLong()).isZero();
        for (int i = 0; i < 3; i++) {
            insertRaw(o, "PAYROLL_OFFICER", "LEAVE_SUBMITTED", "/approvals", "k" + i, i);
        }
        insertRaw(a, "EMPLOYEE", "LEAVE_APPROVED", "/leave", "ka", 0);
        insertRaw(ad, "ADMIN", "OVERTIME_SUBMITTED", "/approvals", "kad", 0);
        JsonNode mineO = notes(officer);
        assertThat(mineO.get("unreadCount").asLong()).isEqualTo(3);
        assertThat(mineO.get("notifications")).hasSize(3);
        List<String> times = new ArrayList<>();
        mineO.get("notifications").forEach(n -> times.add(n.get("createdAt").asText()));
        assertThat(times).isSortedAccordingTo(java.util.Comparator.reverseOrder());
        assertThat(notes(empA).get("notifications")).hasSize(1);
        assertThat(notes(admin).get("notifications")).hasSize(1);
        assertThat(notes(empB).get("notifications")).isEmpty();
        // limit trims the page but not the unread count.
        JsonNode one = call(get(LIST + "?limit=1"), officer, null, 200);
        assertThat(one.get("notifications")).hasSize(1);
        assertThat(one.get("unreadCount").asLong()).isEqualTo(3);
        // Responses never expose the recipient, other users' data or sensitive fields.
        String text = json.writeValueAsString(mineO);
        assertThat(text).doesNotContain("recipient").doesNotContain("audience").doesNotContain("dedupe");
    }

    @Test
    void markingReadIsIdempotentOwnOnlyAndNeutralForEveryoneElse() throws Exception {
        UUID o = userId("officer@example.invalid");
        UUID id = insertRaw(o, "PAYROLL_OFFICER", "LEAVE_SUBMITTED", "/approvals", "k", 0);
        String url = LIST + "/" + id + "/read";
        assertThat(status(post(url), null, null)).isEqualTo(401);
        // Another user's notification and an unknown id look identical: a neutral 404.
        UUID unknownId = UUID.randomUUID();
        // The problem body echoes only the path the caller sent, so the ids are normalised before comparing.
        String other = rawBody(post(url), empA).replace(id.toString(), "ID");
        String unknown = rawBody(post(LIST + "/" + unknownId + "/read"), empA).replace(unknownId.toString(), "ID");
        assertThat(status(post(url), empA, null)).isEqualTo(404);
        assertThat(status(post(url), admin, null)).isEqualTo(404);
        assertThat(other).isEqualTo(unknown).doesNotContain("LEAVE").doesNotContain("officer");
        assertThat(count("SELECT count(*) FROM notification WHERE read_at IS NOT NULL")).isZero();
        // The owner marks it read; a repeat changes nothing.
        JsonNode first = call(post(url), officer, null, 200);
        assertThat(first.get("readAt").isNull()).isFalse();
        JsonNode again = call(post(url), officer, null, 200);
        assertThat(again.get("readAt").asText()).isEqualTo(first.get("readAt").asText());
        assertThat(notes(officer).get("unreadCount").asLong()).isZero();
        assertThat(count("SELECT count(*) FROM notification WHERE read_at IS NOT NULL")).isEqualTo(1);
    }

    @Test
    void thereIsNoWayToCreateEditOrDeleteANotificationThroughTheApi() throws Exception {
        UUID o = userId("officer@example.invalid");
        UUID id = insertRaw(o, "PAYROLL_OFFICER", "LEAVE_SUBMITTED", "/approvals", "k", 0);
        Map<String, Object> forged = Map.of("eventType", "PAYROLL_PAID", "linkPath", "https://example.invalid",
                "recipientUserId", o.toString());
        for (String token : List.of(admin, officer, empA)) {
            // No such route exists, so none of these succeeds (the shared handler reports the unsupported method as an
            // error status; the point is that nothing is created, edited or deleted).
            assertThat(status(post(LIST), token, forged)).as("create").isGreaterThanOrEqualTo(400);
            assertThat(status(put(LIST + "/" + id), token, forged)).as("edit").isGreaterThanOrEqualTo(400);
            assertThat(status(delete(LIST + "/" + id), token, null)).as("delete").isGreaterThanOrEqualTo(400);
        }
        assertThat(total()).isEqualTo(1);
    }

    // ---- routing: overtime ---------------------------------------------------------------------------------

    @Test
    void anEmployeeOvertimeSubmissionNotifiesOnlyTheOfficerAndCarriesNoSensitiveContent() throws Exception {
        JsonNode entry = submit(empA, MON, 60, 201);
        assertOnly(notes(officer), notes(admin), notes(empA), notes(empB), 1, 0, 0, 0);
        JsonNode n = notes(officer).get("notifications").get(0);
        assertThat(n.get("eventType").asText()).isEqualTo("OVERTIME_SUBMITTED");
        assertThat(n.get("subjectType").asText()).isEqualTo("OVERTIME_ENTRY");
        assertThat(n.get("subjectId").asText()).isEqualTo(entry.get("id").asText());
        assertThat(n.get("linkPath").asText()).isEqualTo("/approvals");
        assertThat(n.get("readAt").isNull()).isTrue();
        assertThat(keys(n.get("params"))).containsExactlyInAnyOrder("requesterName", "workDate", "minutes");
        assertThat(n.get("params").get("requesterName").asText()).isEqualTo("Test Employee A");
        assertSafe(json.writeValueAsString(notes(officer)));
    }

    @Test
    void anOfficerOvertimeSubmissionNotifiesOnlyTheAdmin() throws Exception {
        submit(officer, TUE, 60, 201);
        assertOnly(notes(officer), notes(admin), notes(empA), notes(empB), 0, 1, 0, 0);
        assertThat(notes(admin).get("notifications").get(0).get("params").get("requesterName").asText())
                .isEqualTo("Test Officer");
    }

    @Test
    void overtimeDecisionsNotifyOnlyTheRequesterInBothRoutes() throws Exception {
        JsonNode e1 = submit(empA, MON, 60, 201), e2 = submit(empA, TUE, 60, 201), e3 = submit(officer, WED, 60, 201);
        decideOvertime(officer, e1, true, 200);
        decideOvertime(officer, e2, false, 200);
        decideOvertime(admin, e3, true, 200);
        JsonNode forA = notes(empA);
        assertThat(forA.get("notifications")).hasSize(2);
        List<String> events = new ArrayList<>();
        forA.get("notifications").forEach(n -> events.add(n.get("eventType").asText()));
        assertThat(events).containsExactlyInAnyOrder("OVERTIME_APPROVED", "OVERTIME_REJECTED");
        for (JsonNode n : forA.get("notifications")) {
            assertThat(n.get("linkPath").asText()).isEqualTo("/overtime");
            assertThat(keys(n.get("params"))).containsExactlyInAnyOrder("workDate", "minutes", "decidedByRole");
            assertThat(n.get("params").get("decidedByRole").asText()).isEqualTo("PAYROLL_OFFICER");
        }
        assertSafe(json.writeValueAsString(forA));
        // The Officer got only the two submissions routed to them (not their own decisions or their own request).
        assertThat(count("SELECT count(*) FROM notification n JOIN user_identity u ON u.id = n.recipient_user_id "
                + "WHERE u.role = 'PAYROLL_OFFICER' AND n.event_type = 'OVERTIME_SUBMITTED'")).isEqualTo(2);
        JsonNode forOfficer = notes(officer);
        for (JsonNode n : forOfficer.get("notifications")) {
            assertThat(n.get("eventType").asText()).isIn("OVERTIME_SUBMITTED", "OVERTIME_APPROVED");
        }
        // The Officer's own request was approved by the Admin: the Officer is told, the Admin is not.
        assertThat(forOfficer.get("notifications").toString()).contains("OVERTIME_APPROVED");
        assertThat(notes(admin).get("notifications")).hasSize(1); // only the Officer's submission
        assertThat(notes(empB).get("notifications")).isEmpty();
    }

    // ---- routing: leave ------------------------------------------------------------------------------------

    @Test
    void leaveSubmissionRoutingAndSafeContent() throws Exception {
        JsonNode byA = submitLeave(empA, "2026-09-14", "2026-09-15", 201);
        assertOnly(notes(officer), notes(admin), notes(empA), notes(empB), 1, 0, 0, 0);
        JsonNode n = notes(officer).get("notifications").get(0);
        assertThat(n.get("eventType").asText()).isEqualTo("LEAVE_SUBMITTED");
        assertThat(n.get("subjectType").asText()).isEqualTo("LEAVE_REQUEST");
        assertThat(n.get("subjectId").asText()).isEqualTo(byA.get("id").asText());
        assertThat(n.get("linkPath").asText()).isEqualTo("/approvals");
        assertThat(keys(n.get("params"))).containsExactlyInAnyOrder("requesterName", "leaveType", "startDate", "endDate",
                "countedDays");
        assertThat(n.get("params").get("countedDays").asInt()).isEqualTo(2);
        submitLeave(officer, "2026-10-12", "2026-10-13", 201);
        assertOnly(notes(officer), notes(admin), notes(empA), notes(empB), 1, 1, 0, 0);
        assertSafe(json.writeValueAsString(notes(officer)));
        assertSafe(json.writeValueAsString(notes(admin)));
    }

    @Test
    void leaveDecisionsNotifyOnlyTheRequesterWithoutTheDecisionReason() throws Exception {
        JsonNode r1 = submitLeave(empA, "2026-09-14", "2026-09-15", 201);
        JsonNode r2 = submitLeave(empA, "2026-09-21", "2026-09-22", 201);
        JsonNode r3 = submitLeave(officer, "2026-10-12", "2026-10-13", 201);
        decideLeave(officer, r1, true, 200);
        decideLeave(officer, r2, false, 200);
        decideLeave(admin, r3, false, 200);
        JsonNode forA = notes(empA);
        List<String> events = new ArrayList<>();
        forA.get("notifications").forEach(n -> events.add(n.get("eventType").asText()));
        assertThat(events).containsExactlyInAnyOrder("LEAVE_APPROVED", "LEAVE_REJECTED");
        for (JsonNode n : forA.get("notifications")) {
            assertThat(n.get("linkPath").asText()).isEqualTo("/leave");
            assertThat(keys(n.get("params"))).containsExactlyInAnyOrder("leaveType", "startDate", "endDate",
                    "countedDays", "decidedByRole");
        }
        assertSafe(json.writeValueAsString(forA));
        // The rejected Officer request notifies the Officer, decided by the Admin.
        JsonNode forOfficer = notes(officer);
        boolean told = false;
        for (JsonNode n : forOfficer.get("notifications")) {
            if (n.get("eventType").asText().equals("LEAVE_REJECTED")) {
                told = true;
                assertThat(n.get("params").get("decidedByRole").asText()).isEqualTo("ADMIN");
            }
        }
        assertThat(told).isTrue();
        assertSafe(json.writeValueAsString(forOfficer));
        // Nobody is notified of their own action: the Admin has only the Officer's submission.
        assertThat(notes(admin).get("notifications")).hasSize(1);
        assertThat(notes(empB).get("notifications")).isEmpty();
    }

    @Test
    void cancellingPendingLeaveNotifiesOnlyTheRoutedApprover() throws Exception {
        JsonNode r1 = submitLeave(empA, "2026-09-14", "2026-09-15", 201);
        JsonNode r2 = submitLeave(officer, "2026-10-12", "2026-10-13", 201);
        call(post("/api/leave/requests/" + r1.get("id").asText() + "/cancel"), empA, null, 200);
        call(post("/api/leave/requests/" + r2.get("id").asText() + "/cancel"), officer, null, 200);
        assertThat(count("SELECT count(*) FROM notification WHERE event_type = 'LEAVE_CANCELLED'")).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM notification n JOIN user_identity u ON u.id = n.recipient_user_id "
                + "WHERE n.event_type = 'LEAVE_CANCELLED' AND u.role = 'PAYROLL_OFFICER'")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM notification n JOIN user_identity u ON u.id = n.recipient_user_id "
                + "WHERE n.event_type = 'LEAVE_CANCELLED' AND u.role = 'ADMIN'")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM notification n JOIN user_identity u ON u.id = n.recipient_user_id "
                + "WHERE u.role = 'EMPLOYEE'")).isZero();
        assertSafe(json.writeValueAsString(notes(officer)));
    }

    // ---- no notification on refusal or failure -------------------------------------------------------------

    @Test
    void refusedAndFailedActionsCreateNoNotification() throws Exception {
        // Validation: end before start, and an unknown leave type.
        assertThat(status(post("/api/leave/requests"), empA, leave("2026-09-15", "2026-09-14"))).isEqualTo(400);
        Map<String, Object> bad = leave("2026-09-14", "2026-09-15");
        bad.put("leaveType", "SICK");
        assertThat(status(post("/api/leave/requests"), empA, bad)).isEqualTo(400);
        // Overtime validation and a conflict (a weekend date; a duplicate date).
        assertThat(submitStatus(empA, MON.plusDays(5), 60)).isEqualTo(400);
        submit(empA, MON, 60, 201);
        long afterOne = total();
        assertThat(submitStatus(empA, MON, 60)).isEqualTo(409);
        // Leave overlap conflict.
        submitLeave(empA, "2026-09-14", "2026-09-15", 201);
        long afterLeave = total();
        submitLeave(empA, "2026-09-15", "2026-09-16", 409);
        // Authorization: a peer, the wrong role and self-decision.
        JsonNode pending = submitLeave(empB, "2026-09-28", "2026-09-29", 201);
        long beforeRefusals = total();
        assertThat(status(post("/api/approvals/" + pending.get("id").asText() + "/approve"), empA, null)).isEqualTo(403);
        assertThat(status(post("/api/approvals/" + pending.get("id").asText() + "/approve"), admin, null)).isEqualTo(403);
        JsonNode own = submitLeave(officer, "2026-10-12", "2026-10-13", 201);
        long beforeSelf = total();
        assertThat(status(post("/api/approvals/" + own.get("id").asText() + "/approve"), officer, null)).isEqualTo(403);
        assertThat(status(post("/api/leave/requests/" + pending.get("id").asText() + "/cancel"), empA, null))
                .isEqualTo(404);
        // A rejection without a reason is a validation failure.
        assertThat(status(post("/api/approvals/" + pending.get("id").asText() + "/reject"), officer, null)).isEqualTo(400);
        assertThat(afterLeave).isGreaterThan(afterOne);
        assertThat(total()).isEqualTo(beforeSelf);
        assertThat(beforeSelf).isGreaterThan(beforeRefusals);
        // A stale decision: the second decision is a conflict and adds nothing.
        decideLeave(officer, pending, true, 200);
        long afterDecision = total();
        decideLeave(officer, pending, true, 409);
        decideLeave(officer, pending, false, 409);
        assertThat(total()).isEqualTo(afterDecision);
    }

    @Test
    void anAuditFailureCreatesNoNotificationOrBusinessChange() throws Exception {
        blockAudit("LEAVE_SUBMITTED", "OVERTIME_SUBMITTED");
        assertThat(status(post("/api/leave/requests"), empA, leave("2026-09-14", "2026-09-15"))).isEqualTo(500);
        assertThat(submitStatus(empA, MON, 60)).isEqualTo(500);
        assertThat(total()).isZero();
        assertThat(count("SELECT count(*) FROM leave_request")).isZero();
        assertThat(entries()).isZero();
    }

    // ---- notification failure rolls everything back --------------------------------------------------------

    @Test
    void aNotificationFailureRollsBackASubmissionItsAuditRowAndItsState() throws Exception {
        blockNotifications("LEAVE_SUBMITTED", "OVERTIME_SUBMITTED");
        assertThat(status(post("/api/leave/requests"), empA, leave("2026-09-14", "2026-09-15"))).isEqualTo(500);
        assertThat(submitStatus(empA, MON, 60)).isEqualTo(500);
        assertThat(count("SELECT count(*) FROM leave_request")).isZero();
        assertThat(count("SELECT count(*) FROM leave_request_month")).isZero();
        assertThat(entries()).isZero();
        assertThat(audits("LEAVE_SUBMITTED")).isZero();
        assertThat(audits("OVERTIME_SUBMITTED")).isZero();
        assertThat(total()).isZero();
        OWNER_JDBC.execute("ALTER TABLE notification DROP CONSTRAINT ck_test_block_n");
        // Nothing was left behind: the same requests now succeed.
        submitLeave(empA, "2026-09-14", "2026-09-15", 201);
        submit(empA, MON, 60, 201);
        assertThat(total()).isEqualTo(2);
    }

    @Test
    void aNotificationFailureRollsBackACancellationAndBothDecisions() throws Exception {
        JsonNode leave = submitLeave(empA, "2026-09-14", "2026-09-15", 201);
        JsonNode second = submitLeave(empA, "2026-09-21", "2026-09-22", 201);
        JsonNode ot = submit(empA, MON, 60, 201);
        long before = total();
        blockNotifications("LEAVE_CANCELLED", "LEAVE_APPROVED", "OVERTIME_REJECTED");
        assertThat(status(post("/api/leave/requests/" + leave.get("id").asText() + "/cancel"), empA, null)).isEqualTo(500);
        assertThat(status(post("/api/approvals/" + second.get("id").asText() + "/approve"), officer, null)).isEqualTo(500);
        assertThat(status(post(otUrl(ot, false)), officer, Map.of("reason", "synthetic"))).isEqualTo(500);
        assertThat(count("SELECT count(*) FROM leave_request WHERE status = 'PENDING'")).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM overtime_entry WHERE status = 'PENDING'")).isEqualTo(1);
        assertThat(audits("LEAVE_CANCELLED")).isZero();
        assertThat(audits("LEAVE_APPROVED")).isZero();
        assertThat(audits("OVERTIME_REJECTED")).isZero();
        assertThat(total()).isEqualTo(before);
        OWNER_JDBC.execute("ALTER TABLE notification DROP CONSTRAINT ck_test_block_n");
        call(post("/api/leave/requests/" + leave.get("id").asText() + "/cancel"), empA, null, 200);
        decideLeave(officer, second, true, 200);
        decideOvertime(officer, ot, false, 200);
        assertThat(total()).isEqualTo(before + 3);
    }

    // ---- dedupe and repeated or concurrent processing ------------------------------------------------------

    @Test
    void theSameEventForTheSameRecipientIsCreatedOnce() {
        UUID officerUser = userId("officer@example.invalid");
        UUID subject = UUID.randomUUID();
        TransactionTemplate tx = new TransactionTemplate(txManager);
        for (int i = 0; i < 3; i++) {
            tx.executeWithoutResult(s -> notificationService.create(officerUser, null, NotificationEvent.LEAVE_SUBMITTED,
                    subject, Map.of("leaveType", "UNPAID"), subject.toString()));
        }
        assertThat(total()).isEqualTo(1);
        // No recipient, or the actor as recipient, creates nothing.
        tx.executeWithoutResult(s -> notificationService.create(null, null, NotificationEvent.LEAVE_SUBMITTED, subject,
                Map.of(), "x"));
        tx.executeWithoutResult(s -> notificationService.create(officerUser, officerUser, NotificationEvent.LEAVE_SUBMITTED,
                subject, Map.of(), "y"));
        assertThat(total()).isEqualTo(1);
    }

    @Test
    void creationRequiresATransactionAndRefusesUnsafeParameters() {
        UUID officerUser = userId("officer@example.invalid");
        UUID subject = UUID.randomUUID();
        assertThatThrownBy(() -> notificationService.create(officerUser, null, NotificationEvent.LEAVE_SUBMITTED, subject,
                Map.of(), "k")).isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
        TransactionTemplate tx = new TransactionTemplate(txManager);
        for (String key : List.of("reason", "identityNumber", "email", "salary", "decisionReason", "note")) {
            assertThatThrownBy(() -> tx.executeWithoutResult(s -> notificationService.create(officerUser, null,
                    NotificationEvent.LEAVE_SUBMITTED, subject, Map.of(key, "x"), "k-" + key)))
                    .isInstanceOf(IllegalArgumentException.class).as(key);
        }
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> notificationService.create(officerUser, null,
                NotificationEvent.LEAVE_SUBMITTED, subject, Map.of("requesterName", "x".repeat(151)), "long")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(total()).isZero();
    }

    @Test
    void concurrentDecisionsOnOneRequestNotifyTheRequesterExactlyOnce() throws Exception {
        JsonNode leave = submitLeave(empA, "2026-09-14", "2026-09-15", 201);
        List<Integer> results = concurrently(6, i -> status(post("/api/approvals/" + leave.get("id").asText()
                + "/approve"), officer, null));
        assertThat(results.stream().filter(s -> s == 200)).hasSize(1);
        assertThat(results.stream().filter(s -> s == 409)).hasSize(5);
        assertThat(count("SELECT count(*) FROM notification WHERE event_type = 'LEAVE_APPROVED'")).isEqualTo(1);
        JsonNode ot = submit(empA, TUE, 60, 201);
        List<Integer> otResults = concurrently(6, i -> status(post(otUrl(ot, i % 2 == 0)), officer,
                i % 2 == 0 ? null : Map.of("reason", "synthetic")));
        assertThat(otResults.stream().filter(s -> s == 200)).hasSize(1);
        assertThat(count("SELECT count(*) FROM notification WHERE event_type IN ('OVERTIME_APPROVED','OVERTIME_REJECTED')"))
                .isEqualTo(1);
    }

    // ---- no backfill and unchanged behavior ----------------------------------------------------------------

    @Test
    void existingRecordsAreNeverBackfilledAndListsAndCountsAreUnchanged() throws Exception {
        UUID existing = seed(acc.employeeAId(), MON, 60, "PENDING");
        seed(acc.employeeAId(), TUE, 60, "APPROVED");
        assertThat(total()).isZero();
        assertThat(notes(officer).get("notifications")).isEmpty();
        // The approvals lists and counts behave exactly as before notifications existed.
        JsonNode approvals = call(get("/api/overtime/approvals"), officer, null, 200);
        assertThat(approvals.get("pendingCount").asInt()).isEqualTo(1);
        JsonNode entry = submit(empA, WED, 60, 201);
        assertThat(call(get("/api/overtime/approvals"), officer, null, 200).get("pendingCount").asInt()).isEqualTo(2);
        decideOvertime(officer, entry, true, 200);
        assertThat(call(get("/api/overtime/approvals"), officer, null, 200).get("pendingCount").asInt()).isEqualTo(1);
        // Deciding a record that existed before notifications still notifies its requester once.
        call(post("/api/overtime/approvals/" + existing + "/approve"), officer, null, 200);
        assertThat(notes(empA).get("notifications")).hasSize(2);
    }

    // ---- a missing approver or an inactive requester --------------------------------------------------------

    void deactivate(String role) {
        OWNER_JDBC.update("UPDATE user_identity SET active = false WHERE role = ?", role);
    }

    void assertNothingLeftBehind() {
        assertThat(count("SELECT count(*) FROM leave_request")).isZero();
        assertThat(count("SELECT count(*) FROM leave_request_month")).isZero();
        assertThat(entries()).isZero();
        assertThat(audits("LEAVE_SUBMITTED")).isZero();
        assertThat(audits("OVERTIME_SUBMITTED")).isZero();
        assertThat(total()).isZero();
    }

    @Test
    void anEmployeeSubmissionWithoutAnActiveOfficerIsRefusedAndFullyRolledBack() throws Exception {
        deactivate("PAYROLL_OFFICER");
        JsonNode leave = call(post("/api/leave/requests"), empA, leave("2026-09-14", "2026-09-15"), 409);
        assertThat(leave.get("detail").asText()).contains("Payroll Officer");
        JsonNode ot = call(post("/api/overtime/requests"), empA, body(MON, 60, "synthetic reason"), 409);
        assertThat(ot.get("detail").asText()).contains("Payroll Officer");
        assertNothingLeftBehind();
    }

    @Test
    void anOfficerSubmissionWithoutAnActiveAdminIsRefusedAndFullyRolledBack() throws Exception {
        deactivate("ADMIN");
        JsonNode leave = call(post("/api/leave/requests"), officer, leave("2026-10-12", "2026-10-13"), 409);
        assertThat(leave.get("detail").asText()).contains("Admin");
        JsonNode ot = call(post("/api/overtime/requests"), officer, body(TUE, 60, "synthetic reason"), 409);
        assertThat(ot.get("detail").asText()).contains("Admin");
        assertNothingLeftBehind();
    }

    @Test
    void cancellationStillWorksWithoutAnApproverAndADecisionStillWorksForAnInactiveRequester() throws Exception {
        JsonNode toCancel = submitLeave(empA, "2026-09-14", "2026-09-15", 201);
        JsonNode toApprove = submitLeave(empB, "2026-09-21", "2026-09-22", 201);
        JsonNode ot = submit(empA, MON, 60, 201);
        long before = total();
        // The routed approver disappears: cancelling is still allowed and notifies nobody.
        deactivate("PAYROLL_OFFICER");
        call(post("/api/leave/requests/" + toCancel.get("id").asText() + "/cancel"), empA, null, 200);
        assertThat(count("SELECT count(*) FROM leave_request WHERE status = 'CANCELLED'")).isEqualTo(1);
        assertThat(total()).isEqualTo(before);
        // The requester becomes inactive: the Officer's decision is still allowed and notifies nobody.
        OWNER_JDBC.update("UPDATE user_identity SET active = true WHERE role = 'PAYROLL_OFFICER'");
        OWNER_JDBC.update("UPDATE user_identity SET active = false WHERE id = ?", userId("b@example.invalid"));
        decideLeave(officer, toApprove, true, 200);
        assertThat(count("SELECT count(*) FROM leave_request WHERE status = 'APPROVED'")).isEqualTo(1);
        OWNER_JDBC.update("UPDATE user_identity SET active = false WHERE id = ?", userId("a@example.invalid"));
        decideOvertime(officer, ot, true, 200);
        assertThat(count("SELECT count(*) FROM overtime_entry WHERE status = 'APPROVED'")).isEqualTo(1);
        assertThat(total()).isEqualTo(before);
        assertThat(count("SELECT count(*) FROM notification WHERE event_type IN ('LEAVE_CANCELLED','LEAVE_APPROVED',"
                + "'OVERTIME_APPROVED')")).isZero();
    }

    // ---- unsupported methods -------------------------------------------------------------------------------

    @Test
    void anUnsupportedMethodIsA405InTheProjectsProblemShapeWithTheAllowHeader() throws Exception {
        var forNotifications = mvc.perform(post(LIST).header("Authorization", empA)).andReturn().getResponse();
        assertThat(forNotifications.getStatus()).isEqualTo(405);
        assertThat(forNotifications.getHeader("Allow")).contains("GET");
        JsonNode problem = json.readTree(forNotifications.getContentAsString());
        assertThat(problem.get("status").asInt()).isEqualTo(405);
        assertThat(problem.get("title").asText()).isEqualTo("Method not allowed");
        assertThat(problem.get("instance").asText()).isEqualTo(LIST);
        // An existing endpoint behaves the same way (it previously answered 500).
        var existing = mvc.perform(post("/api/leave/my/balance").header("Authorization", empA)).andReturn().getResponse();
        assertThat(existing.getStatus()).isEqualTo(405);
        assertThat(existing.getHeader("Allow")).contains("GET");
        assertThat(json.readTree(existing.getContentAsString()).get("title").asText()).isEqualTo("Method not allowed");
        // Nothing was created by either call.
        assertThat(total()).isZero();
    }

    // ---- helpers (raw rows) --------------------------------------------------------------------------------

    UUID insertRaw(UUID recipient, String audienceRole, String event, String link, String dedupe, int secondsAgo) {
        UUID id = UUID.randomUUID();
        OWNER_JDBC.update("INSERT INTO notification (id, recipient_user_id, audience_role, event_type, subject_type, "
                        + "subject_id, link_path, params, dedupe_key, created_at) VALUES (?, ?, ?, ?, 'LEAVE_REQUEST', "
                        + "gen_random_uuid(), ?, '{}'::jsonb, ?, now() - (? * interval '1 second'))",
                id, recipient, audienceRole, event, link, dedupe, secondsAgo);
        return id;
    }

    String rawBody(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder b, String token) throws Exception {
        b.header("Authorization", token);
        return mvc.perform(b).andReturn().getResponse().getContentAsString();
    }

    static List<String> keys(JsonNode object) {
        List<String> k = new ArrayList<>();
        object.propertyNames().forEach(k::add);
        return k;
    }
}
