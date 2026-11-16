package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.portfolio.hrpayroll.employee.ClassificationService;
import com.portfolio.hrpayroll.employee.OccupationalClassification;
import java.sql.Connection;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;

/**
 * Overtime step 2: effective-dated occupational classification and the salary/classification revalidation against
 * pending or approved overtime. There is no overtime submission yet, so live entries are inserted directly as the
 * database owner. Every request runs through the application as the restricted runtime role.
 */
class ClassificationIT extends IntegrationTestBase {
    @Autowired ClassificationService classificationService;

    Accounts acc;
    String admin, officer, empA, empB;
    // Weekday work dates: 2026-03-03, 2026-04-07, 2026-05-05 and 2026-07-07 are all Tuesdays.
    static final LocalDate MAR = LocalDate.of(2026, 3, 3), APR = LocalDate.of(2026, 4, 7),
            MAY = LocalDate.of(2026, 5, 5), JUL = LocalDate.of(2026, 7, 7);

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
        if (token != null) b.header("Authorization", token);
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

    static Map<String, Object> decl(String classification, LocalDate from, String reason) {
        Map<String, Object> m = new HashMap<>();
        m.put("classification", classification);
        m.put("effectiveFrom", from == null ? null : from.toString());
        m.put("reason", reason);
        return m;
    }

    String classUrl(UUID id) {
        return "/api/employees/" + id + "/classification";
    }

    JsonNode declare(UUID id, String classification, LocalDate from, int expected) throws Exception {
        return call(post(classUrl(id)), admin, decl(classification, from, "synthetic declaration"), expected);
    }

    JsonNode addSalary(UUID id, String salary, LocalDate from, int expected) throws Exception {
        return call(post("/api/employees/" + id + "/salary-versions"), admin,
                Map.of("effectiveFrom", from.toString(), "monthlyBasicSalary", salary, "reason", "synthetic change"), expected);
    }

    /** A live or historical entry inserted as the owner (the submission service does not exist yet). */
    void entry(UUID employee, LocalDate date, String status) {
        UUID decider = "PENDING".equals(status) ? null : UUID.randomUUID();
        OWNER_JDBC.update("INSERT INTO overtime_entry (id, employee_id, work_date, minutes, reason, status, month_start, "
                        + "submitted_by, submitted_at, decided_by, decided_at, decision_reason, version) "
                        + "VALUES (?, ?, ?, 60, 'synthetic', ?, ?, ?, now(), ?, ?, ?, 0)",
                UUID.randomUUID(), employee, date, status, date.withDayOfMonth(1), UUID.randomUUID(), decider,
                decider == null ? null : OffsetDateTime.now(), "REJECTED".equals(status) ? "coverage gap" : null);
    }

    long count(String sql, Object... args) {
        return OWNER_JDBC.queryForObject(sql, Long.class, args);
    }

    long auditCount(String action) {
        return count("SELECT count(*) FROM audit_event WHERE action = ?", action);
    }

    List<Map<String, Object>> entries() {
        return OWNER_JDBC.queryForList("SELECT id, work_date, minutes, reason, status, version FROM overtime_entry ORDER BY id");
    }

    void blockAudit(String... actions) {
        OWNER_JDBC.execute("ALTER TABLE audit_event ADD CONSTRAINT ck_test_block CHECK (action NOT IN ('"
                + String.join("','", actions) + "')) NOT VALID");
    }

    // ---- authorization (D-48) ------------------------------------------------------------------------------

    @Test
    void adminManagesOfficerReadsEverythingAndAnEmployeeReadsOnlyTheirOwn() throws Exception {
        declare(acc.employeeAId(), "STANDARD_NON_MANUAL", LocalDate.of(2026, 1, 1), 201);

        // Admin reads any employee; Officer reads any employee.
        assertThat(call(get(classUrl(acc.employeeAId())), admin, null, 200).get("history")).hasSize(1);
        assertThat(call(get(classUrl(acc.employeeAId())), officer, null, 200).get("history")).hasSize(1);
        assertThat(call(get(classUrl(acc.employeeBId())), officer, null, 200).get("status").asText()).isEqualTo("NOT_DECLARED");

        // Only the Admin changes anything.
        call(post(classUrl(acc.employeeAId())), officer, decl("MANUAL_LABOUR", LocalDate.of(2026, 2, 1), "x"), 403);
        call(post(classUrl(acc.employeeAId())), empA, decl("MANUAL_LABOUR", LocalDate.of(2026, 2, 1), "x"), 403);
        call(post(classUrl(acc.employeeAId())), null, decl("MANUAL_LABOUR", LocalDate.of(2026, 2, 1), "x"), 401);

        // An employee gets 403 on the employee-keyed endpoint, even for their own id, and reads only their own via /me.
        call(get(classUrl(acc.employeeAId())), empA, null, 403);
        call(get(classUrl(acc.employeeBId())), empA, null, 403);
        call(get(classUrl(acc.employeeAId())), null, null, 401);
        JsonNode own = call(get("/api/me/classification"), empA, null, 200);
        assertThat(own.get("employeeId").asText()).isEqualTo(acc.employeeAId().toString());
        assertThat(own.get("history")).hasSize(1);
        // Employee B sees only B's (undeclared) record, never A's declaration.
        JsonNode ownB = call(get("/api/me/classification"), empB, null, 200);
        assertThat(ownB.get("employeeId").asText()).isEqualTo(acc.employeeBId().toString());
        assertThat(ownB.get("status").asText()).isEqualTo("NOT_DECLARED");
        assertThat(ownB.get("history")).isEmpty();
        // The Officer, as an employee, can read their own; the Admin has no employee record.
        assertThat(call(get("/api/me/classification"), officer, null, 200).get("employeeId").asText())
                .isEqualTo(acc.officerId().toString());
        call(get("/api/me/classification"), admin, null, 403);
        call(get("/api/me/classification"), null, null, 401);
        // Unknown employee.
        call(get(classUrl(UUID.randomUUID())), admin, null, 404);
        call(post(classUrl(UUID.randomUUID())), admin, decl("STANDARD_NON_MANUAL", LocalDate.of(2026, 1, 1), "x"), 404);
    }

    @Test
    void anEmployeeWithNoDeclarationShowsNotDeclaredToEveryReader() throws Exception {
        for (String token : List.of(admin, officer)) {
            JsonNode v = call(get(classUrl(acc.employeeBId())), token, null, 200);
            assertThat(v.get("status").asText()).isEqualTo("NOT_DECLARED");
            assertThat(v.get("classification").isNull()).isTrue();
            assertThat(v.get("effectiveFrom").isNull()).isTrue();
            assertThat(v.get("history")).isEmpty();
        }
        assertThat(call(get("/api/me/classification"), empB, null, 200).get("status").asText()).isEqualTo("NOT_DECLARED");
    }

    @Test
    void currentStatusFollowsTodayAndFutureDeclarationsOnlyAppearInHistory() throws Exception {
        LocalDate today = LocalDate.now();
        declare(acc.employeeAId(), "STANDARD_NON_MANUAL", today.minusDays(30), 201);
        declare(acc.employeeAId(), "VEHICLE_OPERATOR", today.plusDays(30), 201);
        JsonNode v = call(get(classUrl(acc.employeeAId())), admin, null, 200);
        assertThat(v.get("status").asText()).isEqualTo("DECLARED");
        assertThat(v.get("classification").asText()).isEqualTo("STANDARD_NON_MANUAL");
        assertThat(v.get("effectiveFrom").asText()).isEqualTo(today.minusDays(30).toString());
        assertThat(v.get("history")).hasSize(2);
        assertThat(v.get("history").get(0).get("classification").asText()).isEqualTo("VEHICLE_OPERATOR"); // newest first
    }

    // ---- effective-date lookup -----------------------------------------------------------------------------

    @Test
    void lookupReturnsTheLatestDeclarationOnOrBeforeTheDate() throws Exception {
        UUID e = acc.employeeAId();
        declare(e, "MANUAL_LABOUR", LocalDate.of(2026, 6, 1), 201);          // declared out of date order on purpose
        declare(e, "STANDARD_NON_MANUAL", LocalDate.of(2026, 1, 1), 201);
        declare(e, "VEHICLE_OPERATOR", LocalDate.of(2026, 3, 1), 201);

        assertThat(classificationService.effectiveOn(e, LocalDate.of(2025, 12, 31))).isEmpty();
        assertThat(kind(e, "2026-01-01")).isEqualTo(OccupationalClassification.STANDARD_NON_MANUAL); // on the date
        assertThat(kind(e, "2026-02-28")).isEqualTo(OccupationalClassification.STANDARD_NON_MANUAL);
        assertThat(kind(e, "2026-03-01")).isEqualTo(OccupationalClassification.VEHICLE_OPERATOR);
        assertThat(kind(e, "2026-05-31")).isEqualTo(OccupationalClassification.VEHICLE_OPERATOR);
        assertThat(kind(e, "2026-06-01")).isEqualTo(OccupationalClassification.MANUAL_LABOUR);
        assertThat(kind(e, "2030-01-01")).isEqualTo(OccupationalClassification.MANUAL_LABOUR);
        assertThat(classificationService.effectiveOn(acc.employeeBId(), LocalDate.of(2026, 6, 1))).isEmpty(); // another employee
    }

    private OccupationalClassification kind(UUID employee, String date) {
        return classificationService.effectiveOn(employee, LocalDate.parse(date)).orElseThrow().classification();
    }

    // ---- declaration: validation and audit -----------------------------------------------------------------

    @Test
    void aDeclarationNeedsATrimmedReasonAndAValidDateAndChangesNothingWhenRefused() throws Exception {
        UUID e = acc.employeeAId();
        long audits = count("SELECT count(*) FROM audit_event");
        LocalDate ok = LocalDate.of(2026, 1, 1);

        for (String reason : new String[]{null, "", "   ", "\t \n"}) {
            JsonNode p = call(post(classUrl(e)), admin, decl("STANDARD_NON_MANUAL", ok, reason), 400);
            assertThat(p.get("errors").has("reason")).as("reason=%s", reason).isTrue();
        }
        call(post(classUrl(e)), admin, decl("STANDARD_NON_MANUAL", ok, "x".repeat(201)), 400);
        call(post(classUrl(e)), admin, decl(null, ok, "reason"), 400);                       // missing classification
        call(post(classUrl(e)), admin, decl("NOT_DECLARED", ok, "reason"), 400);             // undeclared is no value
        call(post(classUrl(e)), admin, decl("standard_non_manual", ok, "reason"), 400);      // unknown value
        call(post(classUrl(e)), admin, decl("STANDARD_NON_MANUAL", null, "reason"), 400);    // missing date
        JsonNode early = call(post(classUrl(e)), admin, decl("STANDARD_NON_MANUAL", LocalDate.of(2025, 3, 2), "reason"), 400);
        assertThat(early.get("errors").has("effectiveFrom")).isTrue();                       // join date is 2025-03-03
        assertThat(count("SELECT count(*) FROM employee_classification WHERE employee_id = ?", e)).isZero();
        assertThat(count("SELECT count(*) FROM audit_event")).isEqualTo(audits);

        // The join date itself is accepted, and the reason is stored trimmed.
        JsonNode done = call(post(classUrl(e)), admin, decl("STANDARD_NON_MANUAL", LocalDate.of(2025, 3, 3), "  coverage  "), 201);
        assertThat(done.get("history").get(0).get("reason").asText()).isEqualTo("coverage");
        assertThat(count("SELECT count(*) FROM employee_classification WHERE reason = 'coverage'")).isEqualTo(1);
    }

    @Test
    void aSecondDeclarationForTheSameDateIsRefusedAndHistoryIsNeverEdited() throws Exception {
        UUID e = acc.employeeAId();
        declare(e, "STANDARD_NON_MANUAL", LocalDate.of(2026, 1, 1), 201);
        JsonNode dup = declare(e, "MANUAL_LABOUR", LocalDate.of(2026, 1, 1), 409);
        assertThat(dup.get("errors").has("effectiveFrom")).isTrue();
        assertThat(count("SELECT count(*) FROM employee_classification WHERE employee_id = ?", e)).isEqualTo(1);
        assertThat(OWNER_JDBC.queryForObject("SELECT classification FROM employee_classification", String.class))
                .isEqualTo("STANDARD_NON_MANUAL");
    }

    @Test
    void aSuccessfulDeclarationIsAuditedWithItsReasonAndThePreviousValue() throws Exception {
        UUID e = acc.employeeAId();
        long before = auditCount("EMPLOYEE_CLASSIFICATION_DECLARED");
        declare(e, "STANDARD_NON_MANUAL", LocalDate.of(2026, 1, 1), 201);
        declare(e, "VEHICLE_OPERATOR", LocalDate.of(2026, 6, 1), 201);
        assertThat(auditCount("EMPLOYEE_CLASSIFICATION_DECLARED")).isEqualTo(before + 2);
        List<String> summaries = OWNER_JDBC.queryForList("SELECT summary::text FROM audit_event WHERE action = "
                + "'EMPLOYEE_CLASSIFICATION_DECLARED' AND target_id = ? ORDER BY occurred_at", String.class, e);
        assertThat(summaries.get(0)).contains("\"previous\": \"NOT_DECLARED\"").contains("synthetic declaration");
        assertThat(summaries.get(1)).contains("\"previous\": \"STANDARD_NON_MANUAL\"").contains("VEHICLE_OPERATOR");
        assertThat(auditCount("OVERTIME_REVALIDATION_REFUSED")).isZero();
    }

    @Test
    void anAuditFailureRollsTheDeclarationBack() throws Exception {
        UUID e = acc.employeeAId();
        blockAudit("EMPLOYEE_CLASSIFICATION_DECLARED");
        assertThat(status(post(classUrl(e)), admin, decl("STANDARD_NON_MANUAL", LocalDate.of(2026, 1, 1), "reason")))
                .isEqualTo(500);
        assertThat(count("SELECT count(*) FROM employee_classification WHERE employee_id = ?", e)).isZero();
        assertThat(call(get(classUrl(e)), admin, null, 200).get("status").asText()).isEqualTo("NOT_DECLARED");
        OWNER_JDBC.execute("ALTER TABLE audit_event DROP CONSTRAINT ck_test_block");
        declare(e, "STANDARD_NON_MANUAL", LocalDate.of(2026, 1, 1), 201); // the failure left nothing behind
    }

    // ---- revalidation: classification ----------------------------------------------------------------------

    @Test
    void aNewClassificationAppliesFromItsEffectiveDateInclusiveSoEarlierOrEqualDatesAreRefused() throws Exception {
        UUID e = acc.employeeAId();
        declare(e, "STANDARD_NON_MANUAL", LocalDate.of(2026, 1, 1), 201);
        entry(e, JUL, "PENDING");
        List<Map<String, Object>> before = entries();
        long audits = count("SELECT count(*) FROM audit_event");

        JsonNode onTheDate = declare(e, "MANUAL_LABOUR", JUL, 409);               // effective exactly on the work date
        assertThat(onTheDate.get("detail").asText()).contains("1 pending or approved overtime entry");
        assertThat(onTheDate.get("errors").has("effectiveFrom")).isTrue();
        declare(e, "MANUAL_LABOUR", JUL.minusDays(1), 409);                       // one day earlier
        declare(e, "DOMESTIC_EMPLOYEE", LocalDate.of(2026, 2, 1), 409);           // long before, open-ended interval

        // Nothing was written, mutated or rejected; only refusal audits were added.
        assertThat(count("SELECT count(*) FROM employee_classification WHERE employee_id = ?", e)).isEqualTo(1);
        assertThat(entries()).isEqualTo(before);
        assertThat(count("SELECT count(*) FROM audit_event")).isEqualTo(audits + 3);
        assertThat(auditCount("OVERTIME_REVALIDATION_REFUSED")).isEqualTo(3);

        // The day after the entry is fine: it affects only dates from then on.
        declare(e, "MANUAL_LABOUR", JUL.plusDays(1), 201);
        assertThat(entries()).isEqualTo(before);
    }

    @Test
    void aClassificationAffectsOnlyTheIntervalUntilTheNextDeclaration() throws Exception {
        UUID e = acc.employeeAId();
        declare(e, "STANDARD_NON_MANUAL", LocalDate.of(2026, 1, 1), 201);
        declare(e, "STANDARD_NON_MANUAL", LocalDate.of(2026, 6, 1), 201); // a later declaration closes the earlier interval
        entry(e, JUL, "APPROVED");
        List<Map<String, Object>> before = entries();

        // [2026-02-01, 2026-06-01) does not contain the July entry, so this is allowed.
        declare(e, "MANUAL_LABOUR", LocalDate.of(2026, 2, 1), 201);
        // From 2026-06-02 nothing closes the interval, so the July entry would be affected.
        declare(e, "MANUAL_LABOUR", LocalDate.of(2026, 6, 2), 409);
        assertThat(entries()).isEqualTo(before);
        assertThat(count("SELECT count(*) FROM employee_classification WHERE employee_id = ?", e)).isEqualTo(3);
    }

    @Test
    void pendingAndApprovedEntriesBlockButRejectedAndAlreadyUnsupportedOnesDoNot() throws Exception {
        UUID e = acc.employeeAId();
        declare(e, "STANDARD_NON_MANUAL", LocalDate.of(2026, 1, 1), 201);
        entry(e, MAR, "PENDING");
        entry(e, MAY, "APPROVED");
        JsonNode both = declare(e, "VEHICLE_OPERATOR", LocalDate.of(2026, 2, 1), 409);
        assertThat(both.get("detail").asText()).contains("2 pending or approved overtime entries")
                .contains("1 pending, 1 approved");
        List<String> refusal = OWNER_JDBC.queryForList("SELECT summary::text FROM audit_event WHERE action = "
                + "'OVERTIME_REVALIDATION_REFUSED'", String.class);
        assertThat(refusal).singleElement().asString().contains("CLASSIFICATION_DECLARATION")
                .contains("\"pendingEntries\": 1").contains("\"approvedEntries\": 1");

        // A rejected entry never blocks; an unrelated employee's entries never block.
        OWNER_JDBC.update("DELETE FROM overtime_entry");
        entry(e, APR, "REJECTED");
        entry(acc.employeeBId(), APR, "PENDING");
        declare(e, "VEHICLE_OPERATOR", LocalDate.of(2026, 2, 1), 201);

        // An entry that was already unsupported before the change is not blamed on it (still unsupported afterwards).
        entry(e, MAY, "APPROVED");
        declare(e, "DOMESTIC_EMPLOYEE", LocalDate.of(2026, 3, 1), 201);
    }

    // ---- revalidation: salary ------------------------------------------------------------------------------

    @Test
    void aNewSalaryAppliesOnlyFromItsEffectiveMonthUntilTheNextSalary() throws Exception {
        UUID e = acc.employeeAId();
        declare(e, "STANDARD_NON_MANUAL", LocalDate.of(2025, 3, 3), 201);
        entry(e, MAR, "PENDING");
        entry(e, MAY, "APPROVED");
        List<Map<String, Object>> before = entries();

        // After both entries: allowed, and entries are untouched.
        addSalary(e, "4000.01", LocalDate.of(2026, 6, 1), 200);
        // Interval [2026-05-01, 2026-06-01) contains the approved May entry: refused.
        JsonNode may = addSalary(e, "4500.00", LocalDate.of(2026, 5, 1), 409);
        assertThat(may.get("detail").asText()).contains("1 pending or approved overtime entry").contains("1 approved");
        // Interval [2026-03-01, 2026-06-01) contains both: refused.
        assertThat(addSalary(e, "4500.00", LocalDate.of(2026, 3, 1), 409).get("detail").asText())
                .contains("2 pending or approved overtime entries");
        // Exactly the threshold is still supported, so this is allowed even though it starts before both entries.
        addSalary(e, "4000.00", LocalDate.of(2026, 2, 1), 200);
        // One sen above the threshold is not.
        addSalary(e, "4000.01", LocalDate.of(2026, 3, 1), 409);
        // A salary change after the last version and after every entry affects nothing live.
        addSalary(e, "9000.00", LocalDate.of(2026, 8, 1), 200);
        // A lower salary is always fine.
        addSalary(e, "1500.00", LocalDate.of(2026, 9, 1), 200);

        assertThat(entries()).isEqualTo(before);
        assertThat(auditCount("OVERTIME_REVALIDATION_REFUSED")).isEqualTo(3);
        // Refused changes are not recorded as salary versions or as successful salary audits.
        assertThat(count("SELECT count(*) FROM salary_version WHERE employee_id = ?", e)).isEqualTo(1 + 4);
        assertThat(auditCount("SALARY_VERSION_ADDED")).isEqualTo(4);
    }

    @Test
    void aSalaryChangeIsNotRefusedBecauseOfAnotherEmployeeOrARejectedEntry() throws Exception {
        UUID e = acc.employeeAId();
        declare(e, "STANDARD_NON_MANUAL", LocalDate.of(2025, 3, 3), 201);
        entry(e, MAR, "REJECTED");
        entry(acc.employeeBId(), MAR, "PENDING");
        addSalary(e, "6000.00", LocalDate.of(2026, 1, 1), 200);
    }

    @Test
    void anEmployeeWhoseSupportAlreadyFailsIsNotBlockedFromBeingCorrected() throws Exception {
        UUID e = acc.employeeAId();
        // No classification declared: the entry (inserted directly) was never supported, so a salary rise is not
        // "made unsupported" by this change.
        entry(e, MAR, "PENDING");
        addSalary(e, "5000.00", LocalDate.of(2026, 1, 1), 200);
    }

    // ---- locking and concurrency ---------------------------------------------------------------------------

    @Test
    void concurrentDeclarationsForTheSameDateHaveExactlyOneWinner() throws Exception {
        UUID e = acc.employeeAId();
        List<Integer> results = concurrently(6, i -> status(post(classUrl(e)), admin,
                decl(i % 2 == 0 ? "STANDARD_NON_MANUAL" : "MANUAL_LABOUR", LocalDate.of(2026, 1, 1), "race " + i)));
        assertThat(results.stream().filter(s -> s == 201)).hasSize(1);
        assertThat(results.stream().filter(s -> s == 409)).hasSize(5);
        assertThat(count("SELECT count(*) FROM employee_classification WHERE employee_id = ?", e)).isEqualTo(1);
        assertThat(auditCount("EMPLOYEE_CLASSIFICATION_DECLARED")).isEqualTo(1);
    }

    @Test
    void theEmployeeRowIsLockedBeforeDeclarationAndRevalidationSoACommittedEntryIsAlwaysSeen() throws Exception {
        UUID e = acc.employeeAId();
        declare(e, "STANDARD_NON_MANUAL", LocalDate.of(2026, 1, 1), 201);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection holder = OWNER_JDBC.getDataSource().getConnection()) {
            holder.setAutoCommit(false);
            try (var st = holder.createStatement()) {
                st.execute("SELECT 1 FROM employee WHERE id = '" + e + "' FOR UPDATE");
            }
            // The declaration must wait for the row lock, not race past it.
            Future<Integer> blocked = pool.submit(() -> status(post(classUrl(e)), admin,
                    decl("MANUAL_LABOUR", LocalDate.of(2026, 2, 1), "after the lock")));
            Thread.sleep(700);
            assertThat(blocked.isDone()).as("the declaration waits for the employee row lock").isFalse();
            // While it waits, another transaction (a future overtime submission) creates a live entry and commits.
            try (var ps = holder.prepareStatement("INSERT INTO overtime_entry (id, employee_id, work_date, minutes, reason, "
                    + "status, month_start, submitted_by, submitted_at, version) VALUES (?, ?, ?, 60, 'synthetic', "
                    + "'PENDING', ?, ?, now(), 0)")) {
                ps.setObject(1, UUID.randomUUID());
                ps.setObject(2, e);
                ps.setObject(3, JUL);
                ps.setObject(4, JUL.withDayOfMonth(1));
                ps.setObject(5, UUID.randomUUID());
                ps.executeUpdate();
            }
            holder.commit();
            // Revalidation ran after the lock was released, so it sees the entry and refuses.
            assertThat(blocked.get(15, TimeUnit.SECONDS)).isEqualTo(409);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("SELECT count(*) FROM employee_classification WHERE employee_id = ?", e)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM overtime_entry WHERE status = 'PENDING'")).isEqualTo(1);
    }

    @Test
    void aSalaryChangeAlsoWaitsForTheEmployeeRowLock() throws Exception {
        UUID e = acc.employeeAId();
        declare(e, "STANDARD_NON_MANUAL", LocalDate.of(2025, 3, 3), 201);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection holder = OWNER_JDBC.getDataSource().getConnection()) {
            holder.setAutoCommit(false);
            try (var st = holder.createStatement()) {
                st.execute("SELECT 1 FROM employee WHERE id = '" + e + "' FOR UPDATE");
            }
            Future<Integer> blocked = pool.submit(() -> status(post("/api/employees/" + e + "/salary-versions"), admin,
                    Map.of("effectiveFrom", "2026-06-01", "monthlyBasicSalary", "4500.00", "reason", "after the lock")));
            Thread.sleep(700);
            assertThat(blocked.isDone()).as("the salary change waits for the employee row lock").isFalse();
            holder.commit();
            assertThat(blocked.get(15, TimeUnit.SECONDS)).isEqualTo(200);
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- helper --------------------------------------------------------------------------------------------

    interface Call {
        int run(int i) throws Exception;
    }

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
}
