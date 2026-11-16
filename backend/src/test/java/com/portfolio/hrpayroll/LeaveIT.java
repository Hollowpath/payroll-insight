package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import tools.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Phase 2: holidays, allocations, leave requests, balances and approvals, against real PostgreSQL. */
class LeaveIT extends IntegrationTestBase {
    Accounts acc;
    String admin, officer, empA, empB;

    @BeforeEach
    void setUp() throws Exception {
        acc = seedAccounts();
        admin = bearer(login(acc.adminEmail(), acc.adminPassword()));
        officer = bearer(login(acc.officerEmail(), acc.officerPassword()));
        empA = bearer(login(acc.employeeAEmail(), acc.employeeAPassword()));
        empB = bearer(login(acc.employeeBEmail(), acc.employeeBPassword()));
    }

    @AfterEach
    void unblockAudit() {
        OWNER_JDBC.execute("ALTER TABLE audit_event DROP CONSTRAINT IF EXISTS ck_test_block");
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    JsonNode call(MockHttpServletRequestBuilder b, String token, Object body, int expected) throws Exception {
        b.header("Authorization", token);
        if (body != null) b.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        var res = mvc.perform(b).andReturn().getResponse();
        assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(expected);
        String text = res.getContentAsString();
        return text.isBlank() ? json.nullNode() : json.readTree(text);
    }

    int status(MockHttpServletRequestBuilder b, String token, Object body) throws Exception {
        b.header("Authorization", token);
        if (body != null) b.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        return mvc.perform(b).andReturn().getResponse().getStatus();
    }

    Map<String, Object> leave(String type, String start, String end) {
        Map<String, Object> m = new HashMap<>();
        m.put("leaveType", type);
        m.put("startDate", start);
        m.put("endDate", end);
        m.put("reason", "synthetic");
        return m;
    }

    JsonNode submit(String token, String type, String start, String end, int expected) throws Exception {
        return call(post("/api/leave/requests"), token, leave(type, start, end), expected);
    }

    void allocate(UUID employeeId, int year, int days) throws Exception {
        call(put("/api/leave/allocations/" + employeeId + "/" + year), admin,
                Map.of("entitlementDays", days, "reason", "synthetic grant"), 200);
    }

    JsonNode balance(String token, int year) throws Exception {
        return call(get("/api/leave/my/balance?year=" + year), token, null, 200);
    }

    void addHoliday(String date, String name) throws Exception {
        call(post("/api/leave/holidays"), admin, Map.of("date", date, "name", name, "type", "OPTIONAL_COMPANY_PAID"), 201);
    }

    long count(String sql) {
        return jdbc.queryForObject(sql, Long.class);
    }

    void blockAudit(String... actions) {
        OWNER_JDBC.execute("ALTER TABLE audit_event ADD CONSTRAINT ck_test_block CHECK (action NOT IN ('"
                + String.join("','", actions) + "')) NOT VALID");
    }

    void assertInvariant(JsonNode b) {
        assertThat(b.get("entitlement").asInt()).isEqualTo(
                b.get("used").asInt() + b.get("reserved").asInt() + b.get("available").asInt());
    }

    // ---- counting, calendar, boundaries --------------------------------------------------------------------

    @Test
    void countsMondayToFridayExcludingHolidaysAndAttributesDaysToMonths() throws Exception {
        allocate(acc.employeeAId(), 2026, 20);
        addHoliday("2026-03-04", "Synthetic Holiday"); // a Wednesday
        // Mon 2 Mar .. Mon 9 Mar: 2,3,5,6,9 counted (4 is a holiday, 7-8 weekend)
        JsonNode r = submit(empA, "ANNUAL", "2026-03-02", "2026-03-09", 201);
        assertThat(r.get("countedDays").asInt()).isEqualTo(5);
        assertThat(r.get("status").asText()).isEqualTo("PENDING");
        // Unpaid across a month boundary: Fri 27 Feb, Mon 2 Mar, Tue 3 Mar (weekend 28 Feb/1 Mar not counted)
        JsonNode u = submit(empB, "UNPAID", "2026-02-27", "2026-03-03", 201);
        assertThat(u.get("countedDays").asInt()).isEqualTo(3);
        assertThat(u.get("months")).hasSize(2);
        assertThat(u.get("months").get(0).get("monthStart").asText()).isEqualTo("2026-02-01");
        assertThat(u.get("months").get(0).get("countedDays").asInt()).isEqualTo(1);
        assertThat(u.get("months").get(1).get("monthStart").asText()).isEqualTo("2026-03-01");
        assertThat(u.get("months").get(1).get("countedDays").asInt()).isEqualTo(2);
        assertThat(count("select coalesce(sum(counted_days),0) from leave_request_month where request_id = '"
                + u.get("id").asText() + "'")).isEqualTo(3);
        JsonNode preview = call(get("/api/leave/preview?leaveType=ANNUAL&startDate=2026-03-02&endDate=2026-03-09"),
                empA, null, 200);
        assertThat(preview.get("countedDays").asInt()).isEqualTo(5);
        assertThat(preview.get("availableAfter").asInt()).isEqualTo(10); // 20 - 5 reserved - 5 more
    }

    @Test
    void rejectsInvalidRangesWeekendOnlyAndCrossYearAnnual() throws Exception {
        allocate(acc.employeeAId(), 2026, 20);
        submit(empA, "ANNUAL", "2026-03-10", "2026-03-09", 400);
        submit(empA, "ANNUAL", "2026-03-07", "2026-03-08", 400); // Saturday + Sunday only
        submit(empA, "ANNUAL", "2026-12-31", "2027-01-01", 400); // crosses calendar years
        addHoliday("2026-03-11", "Only working day");
        submit(empA, "UNPAID", "2026-03-11", "2026-03-11", 400); // single day that is a holiday
        // half-day / malformed values are not accepted at all
        assertThat(status(post("/api/leave/requests"), empA, Map.of("leaveType", "ANNUAL", "startDate", "2026-03-12",
                "endDate", "2026-03-12.5"))).isEqualTo(400);
        assertThat(status(post("/api/leave/requests"), empA, Map.of("leaveType", "SICK", "startDate", "2026-03-12",
                "endDate", "2026-03-12"))).isEqualTo(400);
        assertThat(count("select count(*) from leave_request")).isZero();
    }

    @Test
    void calendarYearBoundaries() throws Exception {
        allocate(acc.employeeAId(), 2026, 5);
        allocate(acc.employeeAId(), 2027, 5);
        // Thu 31 Dec 2026 alone is fine and counts against 2026
        submit(empA, "ANNUAL", "2026-12-31", "2026-12-31", 201);
        assertThat(balance(empA, 2026).get("reserved").asInt()).isEqualTo(1);
        assertThat(balance(empA, 2027).get("reserved").asInt()).isZero();
        // Fri 1 Jan 2027 is a separate request against 2027
        submit(empA, "ANNUAL", "2027-01-01", "2027-01-01", 201);
        assertThat(balance(empA, 2027).get("reserved").asInt()).isEqualTo(1);
        // Unpaid may span the year end (Mon 4 Jan 2027 .. Wed 6 Jan) with payroll months attributed per date
        JsonNode u = submit(empB, "UNPAID", "2026-12-30", "2027-01-05", 201);
        assertThat(u.get("countedDays").asInt()).isEqualTo(5); // Wed30 Thu31 Fri1 Mon4 Tue5
        assertThat(u.get("months").get(0).get("monthStart").asText()).isEqualTo("2026-12-01");
        assertThat(u.get("months").get(1).get("monthStart").asText()).isEqualTo("2027-01-01");
        // DB backstop: an annual request across years cannot even be inserted
        assertThrows(DataIntegrityViolationException.class, () -> OWNER_JDBC.update(
                "insert into leave_request (id, employee_id, leave_type, start_date, end_date, counted_days, status, "
                        + "submitted_by, submitted_at) values (gen_random_uuid(), ?, 'ANNUAL', '2026-12-31', '2027-01-01', "
                        + "1, 'PENDING', gen_random_uuid(), now())", acc.employeeBId()));
    }

    @Test
    void employmentDatesAreEnforcedInclusively() throws Exception {
        allocate(acc.employeeAId(), 2025, 10);
        // Join date is 2025-03-03 (Monday)
        submit(empA, "UNPAID", "2025-02-28", "2025-03-03", 400);
        submit(empA, "UNPAID", "2025-03-03", "2025-03-03", 201); // on the join date: allowed
        OWNER_JDBC.update("update employee set last_working_day = '2025-06-13' where id = ?", acc.employeeAId());
        submit(empA, "UNPAID", "2025-06-13", "2025-06-16", 400); // ends after the last working day
        submit(empA, "UNPAID", "2025-06-12", "2025-06-13", 201); // ends on the last working day: allowed
        // Entitlement years outside employment are refused
        assertThat(status(put("/api/leave/allocations/" + acc.employeeAId() + "/2024"), admin,
                Map.of("entitlementDays", 5, "reason", "x"))).isEqualTo(400);
        assertThat(status(put("/api/leave/allocations/" + acc.employeeAId() + "/2026"), admin,
                Map.of("entitlementDays", 5, "reason", "x"))).isEqualTo(400);
    }

    // ---- balances and reservations ---------------------------------------------------------------------------

    @Test
    void reservationLifecycleNeverDoubleDeducts() throws Exception {
        allocate(acc.employeeAId(), 2026, 10);
        JsonNode b0 = balance(empA, 2026);
        assertThat(b0.get("available").asInt()).isEqualTo(10);

        JsonNode r1 = submit(empA, "ANNUAL", "2026-03-02", "2026-03-06", 201); // 5 days
        JsonNode b1 = balance(empA, 2026);
        assertThat(b1.get("reserved").asInt()).isEqualTo(5);
        assertThat(b1.get("available").asInt()).isEqualTo(5);
        assertThat(b1.get("used").asInt()).isZero();
        assertInvariant(b1);

        // Reject releases
        call(post("/api/approvals/" + r1.get("id").asText() + "/reject"), officer, Map.of("reason", "busy week"), 200);
        JsonNode b2 = balance(empA, 2026);
        assertThat(b2.get("reserved").asInt()).isZero();
        assertThat(b2.get("available").asInt()).isEqualTo(10);

        // Cancel releases
        JsonNode r2 = submit(empA, "ANNUAL", "2026-03-09", "2026-03-13", 201);
        call(post("/api/leave/requests/" + r2.get("id").asText() + "/cancel"), empA, null, 200);
        assertThat(balance(empA, 2026).get("available").asInt()).isEqualTo(10);

        // Approve converts reserved to used exactly once
        JsonNode r3 = submit(empA, "ANNUAL", "2026-03-16", "2026-03-20", 201);
        call(post("/api/approvals/" + r3.get("id").asText() + "/approve"), officer, null, 200);
        JsonNode b3 = balance(empA, 2026);
        assertThat(b3.get("used").asInt()).isEqualTo(5);
        assertThat(b3.get("reserved").asInt()).isZero();
        assertThat(b3.get("available").asInt()).isEqualTo(5);
        assertInvariant(b3);

        // Exceeding available is refused with the current available days, no partial reservation
        JsonNode over = submit(empA, "ANNUAL", "2026-03-23", "2026-03-30", 409); // 6 working days > 5
        assertThat(over.get("detail").asText()).contains("only 5");
        assertThat(balance(empA, 2026).get("reserved").asInt()).isZero();
        // Unpaid leave never touches the annual balance
        submit(empA, "UNPAID", "2026-04-06", "2026-04-17", 201);
        assertThat(balance(empA, 2026).get("available").asInt()).isEqualTo(5);
        // No entitlement assigned for a year: nothing available
        submit(empB, "ANNUAL", "2026-03-02", "2026-03-02", 409);
    }

    @Test
    void overlappingPendingOrApprovedRequestsAreRejectedButRejectedOnesDoNotBlock() throws Exception {
        allocate(acc.employeeAId(), 2026, 20);
        JsonNode first = submit(empA, "ANNUAL", "2026-03-02", "2026-03-06", 201);
        JsonNode clash = submit(empA, "UNPAID", "2026-03-06", "2026-03-10", 409);
        assertThat(clash.get("detail").asText()).contains("2026-03-02 to 2026-03-06");
        call(post("/api/approvals/" + first.get("id").asText() + "/approve"), officer, null, 200);
        submit(empA, "UNPAID", "2026-03-04", "2026-03-04", 409); // approved still blocks
        // Another employee is unaffected
        submit(empB, "UNPAID", "2026-03-02", "2026-03-06", 201);
        // After a rejection the dates are free again
        JsonNode second = submit(empA, "UNPAID", "2026-03-09", "2026-03-10", 201);
        call(post("/api/approvals/" + second.get("id").asText() + "/reject"), officer, Map.of("reason", "dates clash"), 200);
        submit(empA, "UNPAID", "2026-03-09", "2026-03-10", 201);
        // Database backstop
        assertThrows(DataIntegrityViolationException.class, () -> OWNER_JDBC.update(
                "insert into leave_request (id, employee_id, leave_type, start_date, end_date, counted_days, status, "
                        + "submitted_by, submitted_at) values (gen_random_uuid(), ?, 'UNPAID', '2026-03-03', '2026-03-03', "
                        + "1, 'PENDING', gen_random_uuid(), now())", acc.employeeAId()));
    }

    @Test
    void concurrentSubmissionsCannotExceedAvailableDays() throws Exception {
        allocate(acc.employeeAId(), 2026, 5);
        // Six distinct 3-day requests at the same moment: only one fits into 5 days.
        String[][] ranges = {{"2026-03-02", "2026-03-04"}, {"2026-03-09", "2026-03-11"}, {"2026-03-16", "2026-03-18"},
                {"2026-03-23", "2026-03-25"}, {"2026-04-06", "2026-04-08"}, {"2026-04-13", "2026-04-15"}};
        List<Integer> results = concurrently(ranges.length, i -> status(post("/api/leave/requests"), empA,
                leave("ANNUAL", ranges[i][0], ranges[i][1])));
        assertThat(results.stream().filter(s -> s == 201)).hasSize(1);
        assertThat(results.stream().filter(s -> s == 409)).hasSize(5);
        JsonNode b = balance(empA, 2026);
        assertThat(b.get("reserved").asInt()).isEqualTo(3);
        assertThat(b.get("available").asInt()).isEqualTo(2);
        // Identical overlapping ranges: exactly one wins
        allocate(acc.employeeBId(), 2026, 30);
        List<Integer> same = concurrently(8, i -> status(post("/api/leave/requests"), empB,
                leave("ANNUAL", "2026-05-04", "2026-05-08")));
        assertThat(same.stream().filter(s -> s == 201)).hasSize(1);
        assertThat(count("select count(*) from leave_request where employee_id = '" + acc.employeeBId() + "'")).isEqualTo(1);
    }

    interface Call { int run(int i) throws Exception; }

    List<Integer> concurrently(int n, Call c) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            final int idx = i;
            futures.add(pool.submit(() -> {
                go.await();
                return c.run(idx);
            }));
        }
        go.countDown();
        List<Integer> out = new ArrayList<>();
        for (Future<Integer> f : futures) out.add(f.get());
        pool.shutdown();
        return out;
    }

    // ---- access, approvals, decisions --------------------------------------------------------------------------

    @Test
    void serverEnforcesRolesAndEmployeesSeeOnlyTheirOwnRequests() throws Exception {
        allocate(acc.employeeAId(), 2026, 10);
        JsonNode a = submit(empA, "ANNUAL", "2026-03-02", "2026-03-03", 201);
        JsonNode bReq = submit(empB, "UNPAID", "2026-03-02", "2026-03-03", 201);
        // Employees: no inbox, no management list, no admin endpoints, no decisions
        assertThat(status(get("/api/approvals"), empA, null)).isEqualTo(403);
        assertThat(status(get("/api/leave/requests"), empA, null)).isEqualTo(403);
        assertThat(status(get("/api/leave/allocations"), empA, null)).isEqualTo(403);
        assertThat(status(post("/api/leave/holidays"), empA, Map.of("date", "2026-05-01", "name", "x"))).isEqualTo(403);
        assertThat(status(put("/api/leave/allocations/" + acc.employeeAId() + "/2026"), empA,
                Map.of("entitlementDays", 99, "reason", "x"))).isEqualTo(403);
        assertThat(status(post("/api/approvals/" + bReq.get("id").asText() + "/approve"), empA, null)).isEqualTo(403);
        // The Officer cannot manage holidays or allocations
        assertThat(status(post("/api/leave/holidays"), officer, Map.of("date", "2026-05-01", "name", "x"))).isEqualTo(403);
        assertThat(status(put("/api/leave/allocations/" + acc.employeeAId() + "/2026"), officer,
                Map.of("entitlementDays", 99, "reason", "x"))).isEqualTo(403);
        // The Admin has no leave of their own
        assertThat(status(post("/api/leave/requests"), admin, leave("UNPAID", "2026-03-02", "2026-03-02"))).isEqualTo(403);
        assertThat(status(get("/api/leave/my/requests"), admin, null)).isEqualTo(403);
        // Unauthenticated
        assertThat(mvc.perform(get("/api/approvals")).andReturn().getResponse().getStatus()).isEqualTo(401);
        // Own list contains only own requests
        JsonNode mine = call(get("/api/leave/my/requests"), empA, null, 200);
        assertThat(mine).hasSize(1);
        assertThat(mine.get(0).get("id").asText()).isEqualTo(a.get("id").asText());
        // Cancelling someone else's request looks exactly like a missing one
        call(post("/api/leave/requests/" + bReq.get("id").asText() + "/cancel"), empA, null, 404);
        call(post("/api/leave/requests/" + UUID.randomUUID() + "/cancel"), empA, null, 404);
        assertThat(count("select count(*) from leave_request where status = 'PENDING'")).isEqualTo(2);
        // Holidays remain readable by every signed-in user
        call(get("/api/leave/holidays"), empA, null, 200);
    }

    @Test
    void approvalRoutingNoSelfApprovalNoFallbackAndRefusalsAreAudited() throws Exception {
        allocate(acc.employeeAId(), 2026, 10);
        allocate(acc.officerId(), 2026, 10);
        JsonNode eReq = submit(empA, "ANNUAL", "2026-03-02", "2026-03-03", 201);
        JsonNode oReq = submit(officer, "ANNUAL", "2026-03-02", "2026-03-03", 201);
        String eId = eReq.get("id").asText(), oId = oReq.get("id").asText();

        // Inbox scope and counts
        JsonNode officerInbox = call(get("/api/approvals"), officer, null, 200);
        assertThat(officerInbox.get("pendingCount").asInt()).isEqualTo(1);
        assertThat(officerInbox.get("items")).hasSize(1);
        assertThat(officerInbox.get("items").get(0).get("id").asText()).isEqualTo(eId);
        JsonNode adminInbox = call(get("/api/approvals"), admin, null, 200);
        assertThat(adminInbox.get("items")).hasSize(1);
        assertThat(adminInbox.get("items").get(0).get("id").asText()).isEqualTo(oId);

        long refusedBefore = count("select count(*) from audit_event where action = 'LEAVE_DECISION_REFUSED'");
        // No self-approval (approve or reject), no fallback by the Admin on an Employee's request
        call(post("/api/approvals/" + oId + "/approve"), officer, null, 403);
        call(post("/api/approvals/" + oId + "/reject"), officer, Map.of("reason", "not allowed"), 403);
        call(post("/api/approvals/" + eId + "/approve"), admin, null, 403);
        assertThat(count("select count(*) from audit_event where action = 'LEAVE_DECISION_REFUSED'"))
                .isEqualTo(refusedBefore + 3);
        assertThat(count("select count(*) from leave_request where status = 'PENDING'")).isEqualTo(2);
        assertThat(balance(empA, 2026).get("reserved").asInt()).isEqualTo(2);

        // The correct approvers succeed
        JsonNode decidedByAdmin = call(post("/api/approvals/" + oId + "/approve"), admin, null, 200);
        assertThat(decidedByAdmin.get("status").asText()).isEqualTo("APPROVED");
        JsonNode decidedByOfficer = call(post("/api/approvals/" + eId + "/reject"), officer,
                Map.of("reason", "coverage"), 200);
        assertThat(decidedByOfficer.get("status").asText()).isEqualTo("REJECTED");
        assertThat(decidedByOfficer.get("decisionReason").asText()).isEqualTo("coverage");
        // Counts refresh
        assertThat(call(get("/api/approvals"), officer, null, 200).get("pendingCount").asInt()).isZero();
        assertThat(call(get("/api/approvals?status=ALL"), officer, null, 200).get("items")).hasSize(1);
        // Admin management view sees everyone; Officer's management view excludes the Officer's own request
        assertThat(call(get("/api/leave/requests"), admin, null, 200)).hasSize(2);
        assertThat(call(get("/api/leave/requests"), officer, null, 200)).hasSize(1);
        call(post("/api/approvals/" + UUID.randomUUID() + "/approve"), officer, null, 404);
    }

    @Test
    void duplicateAndStaleDecisionsRecordExactlyOneOutcome() throws Exception {
        allocate(acc.employeeAId(), 2026, 10);
        String id = submit(empA, "ANNUAL", "2026-03-02", "2026-03-06", 201).get("id").asText();
        call(post("/api/approvals/" + id + "/approve"), officer, null, 200);
        JsonNode again = call(post("/api/approvals/" + id + "/approve"), officer, null, 409);
        assertThat(again.get("detail").asText()).contains("already");
        call(post("/api/approvals/" + id + "/reject"), officer, Map.of("reason", "too late"), 409);
        call(post("/api/leave/requests/" + id + "/cancel"), empA, null, 409); // approved cancellation: unsupported
        JsonNode b = balance(empA, 2026);
        assertThat(b.get("used").asInt()).isEqualTo(5); // counted once
        assertThat(count("select count(*) from audit_event where action = 'LEAVE_APPROVED'")).isEqualTo(1);

        // Concurrent duplicate approvals/rejections of a second request: exactly one outcome
        String id2 = submit(empA, "ANNUAL", "2026-03-09", "2026-03-10", 201).get("id").asText();
        List<Integer> res = concurrently(6, i -> status(post("/api/approvals/" + id2 + (i % 2 == 0 ? "/approve" : "/reject")),
                officer, i % 2 == 0 ? null : Map.of("reason", "racing")));
        assertThat(res.stream().filter(s -> s == 200)).hasSize(1);
        assertThat(res.stream().filter(s -> s == 409)).hasSize(5);
        assertThat(count("select count(*) from audit_event where target_id = '" + id2
                + "' and action in ('LEAVE_APPROVED','LEAVE_REJECTED')")).isEqualTo(1);
    }

    @Test
    void rejectionRequiresANonblankReasonAndApprovalNoteStaysOptional() throws Exception {
        allocate(acc.employeeAId(), 2026, 10);
        String id = submit(empA, "ANNUAL", "2026-03-02", "2026-03-06", 201).get("id").asText();
        String url = "/api/approvals/" + id + "/reject";
        long audits = count("select count(*) from audit_event");

        Map<String, Object> nullReason = new HashMap<>();
        nullReason.put("reason", null);
        // no body, empty object, null, empty and whitespace-only reasons
        List<Object> blank = new ArrayList<>(List.of(Map.of(), nullReason, Map.of("reason", ""), Map.of("reason", "   \t ")));
        blank.add(0, null);
        for (Object body : blank) {
            JsonNode problem = call(post(url), officer, body, 400);
            assertThat(problem.get("errors").get("reason").asText()).isEqualTo("A reason is required.");
        }
        call(post(url), officer, Map.of("reason", "x".repeat(501)), 400); // maximum stays 500
        assertThat(count("select count(*) from leave_request where id = '" + id + "' and status = 'PENDING' "
                + "and decision_reason is null and decided_by is null")).isEqualTo(1);
        JsonNode b = balance(empA, 2026);
        assertThat(b.get("reserved").asInt()).isEqualTo(5);
        assertThat(b.get("available").asInt()).isEqualTo(5);
        assertThat(count("select count(*) from audit_event")).isEqualTo(audits);

        // A valid reason is trimmed, stored, returned and audited; the reservation is released
        JsonNode rejected = call(post(url), officer, Map.of("reason", "  coverage gap  "), 200);
        assertThat(rejected.get("status").asText()).isEqualTo("REJECTED");
        assertThat(rejected.get("decisionReason").asText()).isEqualTo("coverage gap");
        assertThat(jdbc.queryForObject("select decision_reason from leave_request where id = '" + id + "'", String.class))
                .isEqualTo("coverage gap");
        assertThat(jdbc.queryForObject("select summary->>'reason' from audit_event where target_id = '" + id
                + "' and action = 'LEAVE_REJECTED'", String.class)).isEqualTo("coverage gap");
        assertThat(balance(empA, 2026).get("reserved").asInt()).isZero();

        // Approval without any note is unaffected
        String id2 = submit(empA, "ANNUAL", "2026-03-09", "2026-03-10", 201).get("id").asText();
        call(post("/api/approvals/" + id2 + "/approve"), officer, Map.of(), 200);
        assertThat(count("select count(*) from leave_request where id = '" + id2
                + "' and status = 'APPROVED' and decision_reason is null")).isEqualTo(1);
    }

    @Test
    void decisionVersusCancellationRaceHasOneOutcomeAndConsistentBalance() throws Exception {
        allocate(acc.employeeAId(), 2026, 30);
        for (int round = 0; round < 6; round++) {
            String start = java.time.LocalDate.of(2026, 3, 2).plusWeeks(round).toString();
            String end = java.time.LocalDate.of(2026, 3, 2).plusWeeks(round).plusDays(1).toString();
            String id = submit(empA, "ANNUAL", start, end, 201).get("id").asText();
            List<Integer> res = concurrently(2, i -> i == 0
                    ? status(post("/api/approvals/" + id + "/approve"), officer, null)
                    : status(post("/api/leave/requests/" + id + "/cancel"), empA, null));
            assertThat(res.stream().filter(s -> s == 200)).as("round " + round).hasSize(1);
            assertThat(res.stream().filter(s -> s == 409)).as("round " + round).hasSize(1);
            String status = jdbc.queryForObject("select status from leave_request where id = ?::uuid", String.class, id);
            assertThat(status).isIn("APPROVED", "CANCELLED");
            assertThat(count("select count(*) from audit_event where target_id = '" + id
                    + "' and action in ('LEAVE_APPROVED','LEAVE_CANCELLED')")).isEqualTo(1);
            JsonNode b = balance(empA, 2026);
            assertThat(b.get("reserved").asInt()).isZero();
            assertInvariant(b);
        }
    }

    // ---- allocations -------------------------------------------------------------------------------------------

    @Test
    void entitlementChangesNeedAReasonKeepHistoryAndNeverFallBelowCommittedDays() throws Exception {
        String url = "/api/leave/allocations/" + acc.employeeAId() + "/2026";
        call(put(url), admin, Map.of("entitlementDays", 10), 400); // reason missing
        call(put(url), admin, Map.of("entitlementDays", 10, "reason", "  "), 400);
        call(put(url), admin, Map.of("entitlementDays", -1, "reason", "x"), 400);
        call(put(url), admin, Map.of("entitlementDays", 10, "reason", "Initial grant"), 200);
        submit(empA, "ANNUAL", "2026-03-02", "2026-03-04", 201);  // 3 pending
        String id2 = submit(empA, "ANNUAL", "2026-03-09", "2026-03-10", 201).get("id").asText(); // 2 more
        call(post("/api/approvals/" + id2 + "/approve"), officer, null, 200); // 2 used, 3 reserved
        JsonNode low = call(put(url), admin, Map.of("entitlementDays", 4, "reason", "cut", "expectedVersion", 0), 409);
        assertThat(low.get("detail").asText()).contains("below 5");
        assertThat(balance(empA, 2026).get("entitlement").asInt()).isEqualTo(10);
        JsonNode ok = call(put(url), admin, Map.of("entitlementDays", 5, "reason", "Adjusted", "expectedVersion", 0), 200);
        assertThat(ok.get("entitlement").asInt()).isEqualTo(5);
        assertThat(ok.get("available").asInt()).isZero();
        call(put(url), admin, Map.of("entitlementDays", 8, "reason", "stale", "expectedVersion", 0), 409);
        JsonNode history = call(get(url + "/history"), admin, null, 200);
        assertThat(history).hasSize(2);
        assertThat(history.get(0).get("previousDays").asInt()).isEqualTo(10);
        assertThat(history.get(0).get("newDays").asInt()).isEqualTo(5);
        assertThat(history.get(0).get("reason").asText()).isEqualTo("Adjusted");
        assertThat(history.get(1).get("previousDays").isNull()).isTrue();
        assertThat(count("select count(*) from audit_event where action in "
                + "('LEAVE_ALLOCATION_ASSIGNED','LEAVE_ALLOCATION_CHANGED')")).isEqualTo(2);
        // Raising is always allowed; existing approved days are untouched
        call(put(url), admin, Map.of("entitlementDays", 20, "reason", "Top-up", "expectedVersion", 1), 200);
        assertThat(balance(empA, 2026).get("used").asInt()).isEqualTo(2);
        // The Admin has no employee record and therefore no allocation
        call(put("/api/leave/allocations/" + UUID.randomUUID() + "/2026"), admin,
                Map.of("entitlementDays", 5, "reason", "x"), 404);
    }

    @Test
    void entitlementChangeRacingWithASubmissionNeverLeavesLessThanCommitted() throws Exception {
        allocate(acc.employeeAId(), 2026, 5);
        List<Integer> res = concurrently(2, i -> i == 0
                ? status(put("/api/leave/allocations/" + acc.employeeAId() + "/2026"), admin,
                        Map.of("entitlementDays", 1, "reason", "cut", "expectedVersion", 0))
                : status(post("/api/leave/requests"), empA, leave("ANNUAL", "2026-03-02", "2026-03-05")));
        JsonNode b = balance(empA, 2026);
        assertThat(b.get("entitlement").asInt()).isGreaterThanOrEqualTo(b.get("used").asInt() + b.get("reserved").asInt());
        assertThat(res).doesNotContain(500);
    }

    // ---- calendar edits against existing requests ---------------------------------------------------------------

    @Test
    void calendarEditsThatWouldChangeExistingRequestsAreRefusedWithoutChange() throws Exception {
        allocate(acc.employeeAId(), 2026, 10);
        addHoliday("2026-04-01", "Keep");
        String reqId = submit(empA, "ANNUAL", "2026-03-30", "2026-04-03", 201).get("id").asText(); // 4 days (1 Apr holiday)
        // Adding a holiday inside the request, removing the one it already excludes, and moving it are refused
        call(post("/api/leave/holidays"), admin, Map.of("date", "2026-04-02", "name", "New", "type", "OPTIONAL_COMPANY_PAID"), 409);
        String holidayId = call(get("/api/leave/holidays?year=2026"), admin, null, 200).get(0).get("id").asText();
        call(delete("/api/leave/holidays/" + holidayId), admin, null, 409);
        call(put("/api/leave/holidays/" + holidayId), admin, Map.of("date", "2026-04-15", "name", "Moved"), 409);
        assertThat(count("select count(*) from holiday")).isEqualTo(1);
        assertThat(count("select counted_days from leave_request where id = '" + reqId + "'")).isEqualTo(4);
        // Renaming is harmless; weekends and unrelated dates are allowed
        call(put("/api/leave/holidays/" + holidayId), admin, Map.of("date", "2026-04-01", "name", "Renamed"), 200);
        addHoliday("2026-04-04", "Saturday holiday");
        addHoliday("2026-05-01", "Unrelated");
        call(post("/api/leave/holidays"), admin, Map.of("date", "2026-05-01", "name", "Unrelated", "type", "OPTIONAL_COMPANY_PAID"), 409);
        // Once the request is rejected the dates are free and the calendar can change
        call(post("/api/approvals/" + reqId + "/reject"), officer, Map.of("reason", "calendar change"), 200);
        call(delete("/api/leave/holidays/" + holidayId), admin, null, 204);
        assertThat(count("select count(*) from audit_event where action like 'HOLIDAY_%'")).isEqualTo(5);
    }

    // ---- audit and role privileges -------------------------------------------------------------------------------

    @Test
    void failedAuditRollsBackEveryLeaveTransition() throws Exception {
        allocate(acc.employeeAId(), 2026, 10);
        String id = submit(empA, "ANNUAL", "2026-03-02", "2026-03-04", 201).get("id").asText();
        String pendingOther = submit(empA, "UNPAID", "2026-03-09", "2026-03-10", 201).get("id").asText();
        long audits = count("select count(*) from audit_event");

        blockAudit("LEAVE_SUBMITTED", "LEAVE_APPROVED", "LEAVE_REJECTED", "LEAVE_CANCELLED",
                "LEAVE_ALLOCATION_CHANGED", "LEAVE_ALLOCATION_ASSIGNED", "HOLIDAY_ADDED", "HOLIDAY_REMOVED");
        assertThat(status(post("/api/leave/requests"), empA, leave("ANNUAL", "2026-03-16", "2026-03-17"))).isEqualTo(500);
        assertThat(status(post("/api/approvals/" + id + "/approve"), officer, null)).isEqualTo(500);
        assertThat(status(post("/api/approvals/" + id + "/reject"), officer, Map.of("reason", "audit down"))).isEqualTo(500);
        assertThat(status(post("/api/leave/requests/" + pendingOther + "/cancel"), empA, null)).isEqualTo(500);
        assertThat(status(put("/api/leave/allocations/" + acc.employeeAId() + "/2026"), admin,
                Map.of("entitlementDays", 12, "reason", "x", "expectedVersion", 0))).isEqualTo(500);
        assertThat(status(put("/api/leave/allocations/" + acc.employeeBId() + "/2026"), admin,
                Map.of("entitlementDays", 12, "reason", "x"))).isEqualTo(500);
        assertThat(status(post("/api/leave/holidays"), admin, Map.of("date", "2026-09-01", "name", "x", "type", "OPTIONAL_COMPANY_PAID"))).isEqualTo(500);

        assertThat(count("select count(*) from audit_event")).isEqualTo(audits);
        assertThat(count("select count(*) from leave_request")).isEqualTo(2);
        assertThat(count("select count(*) from leave_request where status = 'PENDING'")).isEqualTo(2);
        assertThat(count("select count(*) from leave_request_month")).isEqualTo(2);
        assertThat(count("select count(*) from annual_leave_allocation")).isEqualTo(1);
        assertThat(count("select count(*) from annual_leave_allocation_history")).isEqualTo(1);
        assertThat(count("select entitlement_days from annual_leave_allocation")).isEqualTo(10);
        assertThat(count("select count(*) from holiday")).isZero();
        assertThat(balance(empA, 2026).get("reserved").asInt()).isEqualTo(3);
    }

    @Test
    void runtimeRoleCannotRewriteOrDeleteLeaveHistory() throws Exception {
        allocate(acc.employeeAId(), 2026, 10);
        submit(empA, "UNPAID", "2026-03-02", "2026-03-03", 201);
        for (String sql : List.of(
                "DELETE FROM leave_request", "TRUNCATE leave_request CASCADE",
                "DELETE FROM annual_leave_allocation", "TRUNCATE annual_leave_allocation CASCADE",
                "UPDATE annual_leave_allocation_history SET reason = 'x'", "DELETE FROM annual_leave_allocation_history",
                "UPDATE leave_request_month SET counted_days = 9",   // V8 lets a recount rebuild month rows by delete + insert only
                "ALTER TABLE leave_request DISABLE TRIGGER ALL", "DROP TABLE holiday")) {
            DataAccessException e = assertThrows(DataAccessException.class, () -> jdbc.execute(sql), sql);
            assertThat(org.springframework.core.NestedExceptionUtils.getRootCause(e)).as(sql)
                    .isInstanceOf(org.postgresql.util.PSQLException.class);
            assertThat(((org.postgresql.util.PSQLException) org.springframework.core.NestedExceptionUtils.getRootCause(e))
                    .getSQLState()).as(sql).isEqualTo("42501");
        }
        assertThat(count("select count(*) from leave_request")).isEqualTo(1);
    }

    @Test
    void responsesCarryNoIdentityNumbersContactDetailsOrPayAmounts() throws Exception {
        allocate(acc.employeeAId(), 2026, 10);
        submit(empA, "ANNUAL", "2026-03-02", "2026-03-03", 201);
        String all = call(get("/api/approvals"), officer, null, 200).toString()
                + call(get("/api/leave/requests"), admin, null, 200)
                + call(get("/api/leave/my/requests"), empA, null, 200)
                + call(get("/api/leave/allocations"), admin, null, 200);
        assertThat(all).doesNotContain(EMPLOYEE_A_IDENTITY).doesNotContain(OFFICER_IDENTITY)
                .doesNotContain("@example.invalid").doesNotContain("+60").doesNotContainIgnoringCase("salary");
    }

    // ---- stale entitlement assignments ---------------------------------------------------------------------------

    @Test
    void nullVersionMeansNoAllocationExpectedAndUpdatesNeedTheCurrentVersion() throws Exception {
        String url = "/api/leave/allocations/" + acc.employeeAId() + "/2026";
        // A version for an allocation that does not exist yet is stale
        call(put(url), admin, Map.of("entitlementDays", 10, "reason", "x", "expectedVersion", 0), 409);
        call(put(url), admin, Map.of("entitlementDays", 10, "reason", "first"), 200);
        // Existing allocation: missing or wrong version is refused, the right one succeeds
        call(put(url), admin, Map.of("entitlementDays", 12, "reason", "no version"), 409);
        call(put(url), admin, Map.of("entitlementDays", 12, "reason", "wrong", "expectedVersion", 7), 409);
        call(put(url), admin, Map.of("entitlementDays", 12, "reason", "ok", "expectedVersion", 0), 200);
        assertThat(count("select count(*) from annual_leave_allocation_history")).isEqualTo(2);
        assertThat(count("select count(*) from audit_event where action in "
                + "('LEAVE_ALLOCATION_ASSIGNED','LEAVE_ALLOCATION_CHANGED')")).isEqualTo(2);
        // Balance floor still applies with a correct version
        submit(empA, "ANNUAL", "2026-03-02", "2026-03-06", 201);
        call(put(url), admin, Map.of("entitlementDays", 4, "reason", "cut", "expectedVersion", 1), 409);
        assertThat(balance(empA, 2026).get("entitlement").asInt()).isEqualTo(12);
    }

    @Test
    void twoFirstTimeAssignmentsProduceOneSuccessAndOneConflict() throws Exception {
        for (int round = 0; round < 3; round++) {
            String u = "/api/leave/allocations/" + acc.employeeAId() + "/" + (2025 + round);
            List<Integer> res = concurrently(2, i -> status(put(u), admin,
                    Map.of("entitlementDays", 5 + i, "reason", "race " + i)));
            assertThat(res.stream().filter(s -> s == 200)).as("round " + round).hasSize(1);
            assertThat(res.stream().filter(s -> s == 409)).as("round " + round).hasSize(1);
        }
        assertThat(count("select count(*) from annual_leave_allocation")).isEqualTo(3);
        assertThat(count("select count(*) from annual_leave_allocation_history")).isEqualTo(3);
        assertThat(count("select count(*) from audit_event where action = 'LEAVE_ALLOCATION_ASSIGNED'")).isEqualTo(3);
    }

    // ---- employment dates versus existing leave ---------------------------------------------------------------------

    Map<String, Object> editBody(UUID employeeId, String join, String last) throws Exception {
        JsonNode e = call(get("/api/employees/" + employeeId), admin, null, 200);
        Map<String, Object> m = new HashMap<>();
        for (String f : List.of("fullName", "identityNumber", "dateOfBirth", "loginEmail", "phone", "version")) {
            m.put(f, e.get(f).isNull() ? null : e.get(f).isNumber() ? e.get(f).asLong() : e.get(f).asText());
        }
        m.put("joinDate", join);
        m.put("lastWorkingDay", last);
        m.put("taxResidency", e.get("declarations").get("taxResidency").asText());
        m.put("maritalStatus", e.get("declarations").get("maritalStatus").asText());
        m.put("dependants", e.get("declarations").get("dependants").asText());
        return m;
    }

    @Test
    void employmentDateEditsCannotStrandPendingOrApprovedLeave() throws Exception {
        UUID id = acc.employeeAId();
        String path = "/api/employees/" + id;
        JsonNode pending = submit(empA, "UNPAID", "2025-03-10", "2025-03-12", 201);
        String approved = submit(empA, "UNPAID", "2025-04-01", "2025-04-03", 201).get("id").asText();
        call(post("/api/approvals/" + approved + "/approve"), officer, null, 200);

        long audits = count("select count(*) from audit_event"), salaries = count("select count(*) from salary_version"),
                version = count("select version from employee where id = '" + id + "'");
        JsonNode r = call(put(path), admin, editBody(id, "2025-03-11", null), 409);
        assertThat(r.get("errors").get("joinDate").asText()).contains("2025-03-10");
        call(put(path), admin, editBody(id, "2025-04-02", null), 409);
        call(put(path), admin, editBody(id, "2025-03-03", "2025-04-02"), 409);
        call(put(path), admin, editBody(id, "2025-03-03", "2025-03-11"), 409);
        assertThat(count("select count(*) from audit_event")).isEqualTo(audits);
        assertThat(count("select count(*) from salary_version")).isEqualTo(salaries);
        assertThat(count("select version from employee where id = '" + id + "'")).isEqualTo(version);
        assertThat(count("select count(*) from employee where join_date = '2025-03-03' and last_working_day is null"))
                .isEqualTo(3);

        // Boundaries are inclusive
        call(put(path), admin, editBody(id, "2025-03-10", null), 200);
        call(put(path), admin, editBody(id, "2025-03-10", "2025-04-03"), 200);
        // Rejected requests are history and no longer block
        call(post("/api/approvals/" + pending.get("id").asText() + "/reject"), officer, Map.of("reason", "no longer needed"), 200);
        call(put(path), admin, editBody(id, "2025-03-20", "2025-04-03"), 200);
        assertThat(count("select count(*) from leave_request where employee_id = '" + id + "'")).isEqualTo(2);
        assertThat(count("select count(*) from leave_request where status = 'REJECTED'")).isEqualTo(1);
    }

    @Test
    void phase1JoinDateCorrectionStillWorksWithLeavePresent() throws Exception {
        UUID id = acc.employeeAId();
        submit(empA, "UNPAID", "2025-03-10", "2025-03-12", 201);
        Map<String, Object> body = editBody(id, "2025-02-03", null);
        body.put("joinMonthSalary", "3900.00");
        call(put("/api/employees/" + id), admin, body, 200);
        assertThat(count("select count(*) from salary_version where employee_id = '" + id + "'")).isEqualTo(2);
    }

    @Test
    void concurrentJoinDateEditAndLeaveSubmissionCannotBothSucceed() throws Exception {
        UUID id = acc.employeeAId();
        for (int round = 0; round < 6; round++) {
            OWNER_JDBC.update("delete from leave_request_month");
            OWNER_JDBC.update("delete from leave_request");
            OWNER_JDBC.update("update employee set join_date = '2025-03-03', last_working_day = null where id = ?", id);
            Map<String, Object> body = editBody(id, "2025-03-20", null);
            List<Integer> res = concurrently(2, i -> i == 0
                    ? status(put("/api/employees/" + id), admin, body)
                    : status(post("/api/leave/requests"), empA, leave("UNPAID", "2025-03-10", "2025-03-12")));
            assertThat(res).as("round " + round).doesNotContain(500);
            assertThat(res.stream().filter(s -> s == 200 || s == 201)).as("round " + round + " " + res).hasSize(1);
            assertThat(count("select count(*) from leave_request r join employee e on e.id = r.employee_id "
                    + "where r.status in ('PENDING','APPROVED') and r.start_date < e.join_date")).as("round " + round).isZero();
        }
    }
}
