package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.portfolio.hrpayroll.OvertimeTestConfigs.TestClockConfig;
import com.portfolio.hrpayroll.overtime.OvertimePolicy;
import java.sql.Connection;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;

/**
 * Overtime step 3: eligibility, submission and own listing, with the production policy and a controllable clock.
 * Every request runs through the application as the restricted runtime role.
 */
@Import(TestClockConfig.class)
class OvertimeSubmissionIT extends OvertimeTestBase {
    static final String URL = "/api/overtime/requests", MY = "/api/overtime/my/requests";
    static final LocalDate SAT = LocalDate.of(2026, 8, 15), SUN = LocalDate.of(2026, 8, 16);

    @Autowired OvertimePolicy policy;

    // ---- policy --------------------------------------------------------------------------------------------

    @Test
    void theProductionLimitsAreConstantsInCodeAndNotConfigurable() {
        assertThat(OvertimePolicy.PRODUCTION.dailyLimitMinutes()).isEqualTo(240);
        assertThat(OvertimePolicy.PRODUCTION.monthlyLimitMinutes()).isEqualTo(6_240);
        assertThat(policy).isEqualTo(OvertimePolicy.PRODUCTION);
        assertThat(OvertimePolicy.class.isAnnotationPresent(ConfigurationProperties.class)).isFalse();
    }

    // ---- authorization, response shape ---------------------------------------------------------------------

    @Test
    void theAdminCannotSubmitOrListAndAnUnauthenticatedCallerIsRefused() throws Exception {
        call(post(URL), admin, body(MON, 60, "x"), 403);
        call(post(URL), null, body(MON, 60, "x"), 401);
        call(get(MY), admin, null, 403);
        call(get(MY), null, null, 401);
        assertThat(entries()).isZero();
    }

    @Test
    void anEmployeeAndTheOfficerSubmitAndSeeOnlyTheirOwnEntriesWithNoPayAmounts() throws Exception {
        JsonNode a = submit(empA, MON, 90, 201);
        submit(officer, MON, 60, 201);
        submit(empB, TUE, 30, 201);

        Set<String> keys = new HashSet<>();
        a.propertyNames().forEach(keys::add);
        assertThat(keys).containsExactlyInAnyOrder("id", "workDate", "minutes", "reason", "status", "submittedAt",
                "decidedAt", "decisionReason", "invalidatedAt", "invalidationReason");
        assertThat(a.get("status").asText()).isEqualTo("PENDING");
        assertThat(a.get("minutes").asInt()).isEqualTo(90);
        assertThat(a.get("decidedAt").isNull()).isTrue();

        JsonNode mineA = call(get(MY), empA, null, 200);
        assertThat(mineA).hasSize(1);
        assertThat(mineA.get(0).get("workDate").asText()).isEqualTo(MON.toString());
        assertThat(call(get(MY), empB, null, 200)).singleElement().satisfies(
                e -> assertThat(e.get("workDate").asText()).isEqualTo(TUE.toString()));
        assertThat(call(get(MY), officer, null, 200)).hasSize(1);
        // No field anywhere names a pay amount, rate or salary.
        String text = mineA.toString().toLowerCase();
        for (String forbidden : List.of("amount", "salary", "rate", "pay", "wage")) {
            assertThat(text).as("field containing '%s'", forbidden).doesNotContain("\"" + forbidden);
        }
        mineA.get(0).propertyNames().forEach(k ->
                assertThat(k.toLowerCase()).doesNotContain("amount", "salary", "rate", "pay", "wage"));
    }

    @Test
    void theTrimmedReasonIsStoredAndTheSubmissionIsAuditedInTheSameTransaction() throws Exception {
        JsonNode r = call(post(URL), empA, body(MON, 45, "  covering a deadline  "), 201);
        assertThat(r.get("reason").asText()).isEqualTo("covering a deadline");
        assertThat(count("SELECT count(*) FROM overtime_entry WHERE reason = 'covering a deadline'")).isEqualTo(1);
        assertThat(audits("OVERTIME_SUBMITTED")).isEqualTo(1);
        String summary = OWNER_JDBC.queryForObject("SELECT summary::text FROM audit_event WHERE action = 'OVERTIME_SUBMITTED'",
                String.class);
        assertThat(summary).contains(MON.toString()).contains("\"minutes\": 45").doesNotContain("deadline");
    }

    @Test
    void anAuditFailureRollsTheWholeSubmissionBack() throws Exception {
        blockAudit("OVERTIME_SUBMITTED");
        assertThat(submitStatus(empA, MON, 60)).isEqualTo(500);
        assertThat(entries()).isZero();
        OWNER_JDBC.execute("ALTER TABLE audit_event DROP CONSTRAINT ck_test_block");
        submit(empA, MON, 60, 201); // nothing was left behind (no stale duplicate, no reservation)
        assertThat(entries()).isEqualTo(1);
    }

    // ---- date rules ----------------------------------------------------------------------------------------

    @Test
    void todayIsAcceptedAndTomorrowIsRefusedUsingTheInjectedClockInTheCompanyTimeZone() throws Exception {
        submit(empA, TODAY, 60, 201);
        JsonNode future = submit(empA, TODAY.plusDays(1), 60, 400);
        assertThat(future.get("errors").get("workDate").asText()).contains("future");
        assertThat(entries()).isEqualTo(1);

        // 17:00 UTC on the 18th is already the 19th in Kuala Lumpur, so the 19th is "today" and the 20th is tomorrow.
        clock.set(Instant.parse("2026-08-18T17:00:00Z"));
        submit(empA, TODAY.plusDays(1), 60, 201);
        submit(empA, TODAY.plusDays(2), 60, 400);
        assertThat(entries()).isEqualTo(2);
    }

    @Test
    void theJoinDateAndTheLastWorkingDayAreInclusiveAndTheAdjacentDatesAreRefused() throws Exception {
        submit(empA, JOIN, 60, 201);                                // Monday 2025-03-03, the join date
        submit(empA, JOIN.minusDays(3), 60, 400);                    // Friday 2025-02-28
        OWNER_JDBC.update("UPDATE employee SET last_working_day = ? WHERE id = ?", LocalDate.of(2026, 7, 15), acc.employeeAId());
        submit(empA, LocalDate.of(2026, 7, 15), 60, 201);            // the last working day itself
        JsonNode after = submit(empA, LocalDate.of(2026, 7, 16), 60, 400);
        assertThat(after.get("errors").get("workDate").asText()).contains("last working day");
        assertThat(entries()).isEqualTo(2);
    }

    @Test
    void onlyMondayToFridayWhichAreNotConfiguredHolidaysAreAccepted() throws Exception {
        submit(empA, SAT, 60, 400);
        submit(empA, SUN, 60, 400);
        submit(empA, FRI, 60, 201);
        holiday(THU);
        JsonNode holiday = submit(empA, THU, 60, 400);
        assertThat(holiday.get("errors").get("workDate").asText()).contains("company holiday");
        submit(empA, WED, 60, 201);
        assertThat(entries()).isEqualTo(2);
    }

    // ---- calendar year -------------------------------------------------------------------------------------

    @Test
    void theCalendarYearMustBeCompleteAndAYearWithNoRowIsDraft() throws Exception {
        draftYear(2026);
        JsonNode draft = submit(empA, MON, 60, 409);
        assertThat(draft.get("errors").has("workDate")).isTrue();
        assertThat(draft.get("detail").asText()).contains("not been marked Complete");
        OWNER_JDBC.update("DELETE FROM holiday_calendar_year WHERE calendar_year = 2026");   // no row at all
        submit(empA, MON, 60, 409);
        completeYear(2026);
        submit(empA, MON, 60, 201);
        // Each year stands alone: 2026 being Complete does not help a date in a Draft 2025.
        draftYear(2025);
        submit(empA, JOIN, 60, 409);
        assertThat(entries()).isEqualTo(1);
    }

    // ---- classification and salary -------------------------------------------------------------------------

    @Test
    void onlyADeclaredStandardNonManualClassificationOnTheWorkDateIsSupported() throws Exception {
        UUID b = acc.employeeBId();
        OWNER_JDBC.update("DELETE FROM employee_classification WHERE employee_id = ?", b);
        JsonNode none = submit(empB, MON, 60, 409);
        assertThat(none.get("detail").asText()).contains("not been declared");
        for (String unsupported : List.of("MANUAL_LABOUR", "VEHICLE_OPERATOR", "MANUAL_LABOUR_SUPERVISOR", "DOMESTIC_EMPLOYEE")) {
            OWNER_JDBC.update("DELETE FROM employee_classification WHERE employee_id = ?", b);
            classify(b, JOIN, unsupported);
            assertThat(submit(empB, MON, 60, 409).get("detail").asText()).as(unsupported).contains("not supported");
        }
        assertThat(entries()).isZero();

        // Effective-dated: standard until 2026-08-10, manual labour from 2026-08-11.
        UUID a = acc.employeeAId();
        classify(a, LocalDate.of(2026, 8, 11), "MANUAL_LABOUR");
        submit(empA, MON, 60, 201);
        submit(empA, TUE, 60, 409);
    }

    @Test
    void exactlyRm4000IsSupportedAndRm4000Point01IsNotJudgedByTheSalaryInEffectOnTheWorkDate() throws Exception {
        salary(acc.employeeAId(), LocalDate.of(2026, 8, 1), "4000.01");
        salary(acc.employeeBId(), LocalDate.of(2026, 8, 1), "4000.00");
        submit(empA, LocalDate.of(2026, 7, 31), 60, 201);            // still RM4,000.00 on 31 July
        JsonNode above = submit(empA, LocalDate.of(2026, 8, 3), 60, 409);   // RM4,000.01 from 1 August
        assertThat(above.get("detail").asText()).contains("above RM4000.00");
        submit(empB, LocalDate.of(2026, 8, 3), 60, 201);            // exactly the threshold
        submit(empB, LocalDate.of(2026, 8, 4), 60, 201);
        assertThat(entries()).isEqualTo(3);
    }

    @Test
    void aMissingSalaryOnTheWorkDateIsRefused() throws Exception {
        OWNER_JDBC.update("DELETE FROM salary_version WHERE employee_id = ?", acc.employeeBId());
        assertThat(submit(empB, MON, 60, 409).get("detail").asText()).contains("No monthly basic salary");
        assertThat(entries()).isZero();
    }

    // ---- values --------------------------------------------------------------------------------------------

    @Test
    void minutesMustBeWholeAndBetweenOneAndTwoHundredForty() throws Exception {
        for (Object bad : new Object[]{0, -1, 241, 100000, 90.5, 1e12}) {
            JsonNode p = submit(empA, MON, bad, 400);
            assertThat(p.get("errors").has("minutes")).as("minutes=%s", bad).isTrue();
        }
        submit(empA, MON, null, 400);                                // missing
        call(post(URL), empA, Map.of("workDate", MON.toString(), "minutes", "abc", "reason", "x"), 400);
        assertThat(entries()).isZero();
        submit(empA, MON, 1, 201);
        submit(empA, TUE, 240, 201);
        assertThat(liveMinutes(acc.employeeAId(), MON.withDayOfMonth(1))).isEqualTo(241);
    }

    @Test
    void theReasonIsRequiredTrimmedAndAtMostFiveHundredCharacters() throws Exception {
        for (String reason : new String[]{null, "", "   ", "\t\n"}) {
            JsonNode p = call(post(URL), empA, body(MON, 60, reason), 400);
            assertThat(p.get("errors").has("reason")).as("reason=%s", reason).isTrue();
        }
        call(post(URL), empA, body(MON, 60, "x".repeat(501)), 400);
        call(post(URL), empA, body(null, 60, "x"), 400);
        assertThat(entries()).isZero();
        call(post(URL), empA, body(MON, 60, "x".repeat(500)), 201);
    }

    // ---- duplicates and resubmission -----------------------------------------------------------------------

    @Test
    void oneLiveEntryPerDateAndARejectedEntryFreesIt() throws Exception {
        submit(empA, MON, 60, 201);
        JsonNode dup = submit(empA, MON, 30, 409);
        assertThat(dup.get("errors").has("workDate")).isTrue();
        assertThat(entries()).isEqualTo(1);

        // A directly seeded rejection frees the date for a resubmission; the rejected row stays as history.
        OWNER_JDBC.update("UPDATE overtime_entry SET status = 'REJECTED', decided_by = ?, decided_at = now(), "
                + "decision_reason = 'coverage gap', version = version + 1", UUID.randomUUID());
        submit(empA, MON, 30, 201);
        assertThat(count("SELECT count(*) FROM overtime_entry WHERE work_date = ?", MON)).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM overtime_entry WHERE work_date = ? AND status = 'PENDING'", MON)).isEqualTo(1);

        // An approved entry holds the date too.
        seed(acc.employeeAId(), TUE, 60, "APPROVED");
        submit(empA, TUE, 60, 409);
        // Another employee is unaffected.
        submit(empB, MON, 60, 201);
    }

    @Test
    void theDatabaseUniquenessBackstopIsMappedToAConflictNotAServerError() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection owner = OWNER_JDBC.getDataSource().getConnection()) {
            owner.setAutoCommit(false);
            // A live entry staged by another transaction that does not take the employee lock, so the service's own
            // duplicate check cannot see it. Its insert then waits on the unique index.
            try (var ps = owner.prepareStatement("INSERT INTO overtime_entry (id, employee_id, work_date, minutes, reason, "
                    + "status, month_start, submitted_by, submitted_at, version) VALUES (?, ?, ?, 60, 'staged', 'PENDING', ?, "
                    + "?, now(), 0)")) {
                ps.setObject(1, UUID.randomUUID());
                ps.setObject(2, acc.employeeAId());
                ps.setObject(3, MON);
                ps.setObject(4, MON.withDayOfMonth(1));
                ps.setObject(5, UUID.randomUUID());
                ps.executeUpdate();
            }
            Future<Integer> f = pool.submit(() -> submitStatus(empA, MON, 60));
            Thread.sleep(700);
            assertThat(f.isDone()).as("the insert waits on the unique index").isFalse();
            owner.commit();
            assertThat(f.get(15, TimeUnit.SECONDS)).isEqualTo(409);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("SELECT count(*) FROM overtime_entry WHERE work_date = ?", MON)).isEqualTo(1);
        assertThat(audits("OVERTIME_SUBMITTED")).isZero();
    }

    // ---- locking: the submission waits for, and then sees, every concurrent change -------------------------

    interface HolderAction {
        void prepare(Connection c) throws Exception;
    }

    private int submitWhileHolding(String token, LocalDate date, HolderAction action) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection c = OWNER_JDBC.getDataSource().getConnection()) {
            c.setAutoCommit(false);
            action.prepare(c);
            Future<Integer> f = pool.submit(() -> submitStatus(token, date, 60));
            Thread.sleep(700);
            assertThat(f.isDone()).as("the submission waits for the lock").isFalse();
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

    private void lockEmployee(Connection c, UUID employee) throws Exception {
        exec(c, "SELECT 1 FROM employee WHERE id = '" + employee + "' FOR UPDATE");
    }

    @Test
    void aHolidayEditHoldingTheExclusiveCalendarLockIsWaitedForAndThenSeen() throws Exception {
        int s = submitWhileHolding(empA, MON, c -> {
            exec(c, "SELECT pg_advisory_xact_lock(7201100001)");
            exec(c, "INSERT INTO holiday (id, holiday_date, name, holiday_type, version, created_at, updated_at) VALUES ('"
                    + UUID.randomUUID() + "', '" + MON + "', 'Added during the race', 'OPTIONAL_COMPANY_PAID', 0, now(), now())");
        });
        assertThat(s).isEqualTo(400); // without the shared calendar lock the submission would have succeeded
        assertThat(entries()).isZero();
    }

    @Test
    void aCalendarYearReopenedWhileSubmittingIsSeenAfterTheLockIsReleased() throws Exception {
        int s = submitWhileHolding(empA, MON, c -> {
            exec(c, "SELECT pg_advisory_xact_lock(7201100001)");
            exec(c, "UPDATE holiday_calendar_year SET status = 'DRAFT', completed_by = NULL, completed_at = NULL, jurisdiction = NULL, "
                    + "notice_declared_by = NULL, notice_declared_at = NULL, completion_rules_version = NULL "
                    + "WHERE calendar_year = 2026");
        });
        assertThat(s).isEqualTo(409);
        assertThat(entries()).isZero();
    }

    @Test
    void employmentSalaryAndClassificationChangesHoldingTheEmployeeLockAreWaitedForAndThenSeen() throws Exception {
        UUID a = acc.employeeAId();
        assertThat(submitWhileHolding(empA, MON, c -> {
            lockEmployee(c, a);
            exec(c, "UPDATE employee SET last_working_day = '" + MON.minusDays(1) + "' WHERE id = '" + a + "'");
        })).isEqualTo(400);

        OWNER_JDBC.update("UPDATE employee SET last_working_day = NULL WHERE id = ?", a);
        assertThat(submitWhileHolding(empA, MON, c -> {
            lockEmployee(c, a);
            exec(c, "INSERT INTO salary_version (id, employee_id, effective_from, monthly_basic_salary, reason, created_at) "
                    + "VALUES ('" + UUID.randomUUID() + "', '" + a + "', '2026-08-01', 4500.00, 'race', now())");
        })).isEqualTo(409);

        OWNER_JDBC.update("DELETE FROM salary_version WHERE employee_id = ? AND effective_from = '2026-08-01'", a);
        assertThat(submitWhileHolding(empA, MON, c -> {
            lockEmployee(c, a);
            exec(c, "INSERT INTO employee_classification (id, employee_id, effective_from, classification, reason, created_at) "
                    + "VALUES ('" + UUID.randomUUID() + "', '" + a + "', '2026-08-01', 'MANUAL_LABOUR', 'race', now())");
        })).isEqualTo(409);
        assertThat(entries()).isZero();
    }

    @Test
    void concurrentSubmissionsForOneDateHaveExactlyOneWinner() throws Exception {
        List<Integer> r = concurrently(6, i -> submitStatus(empA, MON, 60));
        assertThat(r.stream().filter(s -> s == 201)).hasSize(1);
        assertThat(r.stream().filter(s -> s == 409)).hasSize(5);
        assertThat(count("SELECT count(*) FROM overtime_entry WHERE work_date = ?", MON)).isEqualTo(1);
        assertThat(audits("OVERTIME_SUBMITTED")).isEqualTo(1);
    }

    // ---- submission racing the changes it depends on (invariant: no live entry ever unsupported) -------------

    private void assertOneOf(List<Integer> actual, List<Integer>... allowed) {
        assertThat(List.of(allowed).contains(actual)).as("outcome %s", actual).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void submissionRacingASalaryChangeNeverLeavesAnEntryOnAnUnsupportedSalary() throws Exception {
        for (int round = 0; round < 4; round++) {
            CreatedLogin e = newEmployee(round);
            List<Integer> r = concurrently(2, i -> i == 0 ? submitStatus(e.token(), MON, 60)
                    : status(post("/api/employees/" + e.id() + "/salary-versions"), admin,
                    Map.of("effectiveFrom", "2026-08-01", "monthlyBasicSalary", "4500.00", "reason", "race")));
            assertOneOf(r, List.of(201, 409), List.of(409, 200)); // submission first, or salary first
        }
        assertThat(count("SELECT count(*) FROM overtime_entry o WHERE o.status IN ('PENDING','APPROVED') AND "
                + "(SELECT s.monthly_basic_salary FROM salary_version s WHERE s.employee_id = o.employee_id "
                + "AND s.effective_from <= o.work_date ORDER BY s.effective_from DESC LIMIT 1) > 4000")).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void submissionRacingAClassificationChangeNeverLeavesAnEntryOnAnUnsupportedClassification() throws Exception {
        for (int round = 10; round < 14; round++) {
            CreatedLogin e = newEmployee(round);
            List<Integer> r = concurrently(2, i -> i == 0 ? submitStatus(e.token(), MON, 60)
                    : status(post("/api/employees/" + e.id() + "/classification"), admin,
                    Map.of("classification", "MANUAL_LABOUR", "effectiveFrom", "2026-08-01", "reason", "race")));
            assertOneOf(r, List.of(201, 409), List.of(409, 201));
        }
        assertThat(count("SELECT count(*) FROM overtime_entry o WHERE o.status IN ('PENDING','APPROVED') AND "
                + "(SELECT c.classification FROM employee_classification c WHERE c.employee_id = o.employee_id "
                + "AND c.effective_from <= o.work_date ORDER BY c.effective_from DESC LIMIT 1) <> 'STANDARD_NON_MANUAL'"))
                .isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void submissionRacingAnEmploymentDateChangeNeverLeavesAnEntryOutsideEmployment() throws Exception {
        for (int round = 20; round < 24; round++) {
            CreatedLogin e = newEmployee(round);
            Map<String, Object> update = updateBody(e.id(), null, MON.minusDays(1));
            List<Integer> r = concurrently(2, i -> i == 0 ? submitStatus(e.token(), MON, 60)
                    : status(put("/api/employees/" + e.id()), admin, update));
            assertOneOf(r, List.of(201, 409), List.of(400, 200));
        }
        assertThat(count("SELECT count(*) FROM overtime_entry o JOIN employee e ON e.id = o.employee_id WHERE "
                + "o.status IN ('PENDING','APPROVED') AND (o.work_date < e.join_date OR "
                + "(e.last_working_day IS NOT NULL AND o.work_date > e.last_working_day))")).isZero();
    }

    // ---- D-45: employment-date guard -----------------------------------------------------------------------

    private Map<String, Object> updateBody(UUID id, LocalDate join, LocalDate last) throws Exception {
        JsonNode v = call(get("/api/employees/" + id), admin, null, 200);
        Map<String, Object> m = new HashMap<>();
        m.put("fullName", v.get("fullName").asText());
        m.put("identityNumber", v.get("identityNumber").asText());
        m.put("dateOfBirth", v.get("dateOfBirth").asText());
        m.put("loginEmail", v.get("loginEmail").asText());
        m.put("phone", v.get("phone").isNull() ? null : v.get("phone").asText());
        m.put("joinDate", join != null ? join.toString() : v.get("joinDate").asText());
        m.put("lastWorkingDay", last != null ? last.toString()
                : (v.get("lastWorkingDay").isNull() ? null : v.get("lastWorkingDay").asText()));
        m.put("taxResidency", v.get("declarations").get("taxResidency").asText());
        m.put("maritalStatus", v.get("declarations").get("maritalStatus").asText());
        m.put("dependants", v.get("declarations").get("dependants").asText());
        m.put("version", v.get("version").asLong());
        return m;
    }

    private JsonNode update(UUID id, LocalDate join, LocalDate last, int expected) throws Exception {
        return call(put("/api/employees/" + id), admin, updateBody(id, join, last), expected);
    }

    @Test
    void employmentDateChangesThatWouldStrandPendingOrApprovedOvertimeAreRefusedAndNothingIsMutated() throws Exception {
        UUID a = acc.employeeAId();
        seed(a, MON, 60, "PENDING");
        seed(a, WED, 60, "APPROVED");
        seed(a, TUE, 60, "REJECTED");           // history: never blocks
        seed(acc.employeeBId(), MON, 60, "PENDING");   // another employee: never blocks
        long employeeVersion = count("SELECT version FROM employee WHERE id = ?", a);
        long entriesBefore = entries();
        long audits = audits("OVERTIME_REVALIDATION_REFUSED");

        // A last working day before the approved entry, or before both, is refused.
        JsonNode r1 = update(a, null, TUE, 409);
        assertThat(r1.get("errors").has("lastWorkingDay")).isTrue();
        update(a, null, MON.minusDays(1), 409);
        // A join date after the pending entry is refused.
        JsonNode r2 = update(a, TUE, null, 409);
        assertThat(r2.get("errors").has("joinDate")).isTrue();

        assertThat(audits("OVERTIME_REVALIDATION_REFUSED")).isEqualTo(audits + 3);
        assertThat(entries()).isEqualTo(entriesBefore);
        assertThat(count("SELECT version FROM employee WHERE id = ?", a)).isEqualTo(employeeVersion);
        assertThat(count("SELECT count(*) FROM overtime_entry WHERE status = 'REJECTED'")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM overtime_entry WHERE employee_id = ? AND status = 'PENDING'", a)).isEqualTo(1);

        // The boundaries themselves are inclusive: the last working day may be the last entry's date, the join date the first's.
        update(a, null, WED, 200);
        update(a, MON, null, 200);
        assertThat(entries()).isEqualTo(entriesBefore);
        // Clearing the last working day can never strand anything.
        update(a, null, null, 200);
    }

    // ---- regressions through this class's context ----------------------------------------------------------

    @Test
    void salaryAndClassificationGuardsFromStepTwoStillApply() throws Exception {
        UUID a = acc.employeeAId();
        submit(empA, MON, 60, 201);
        call(post("/api/employees/" + a + "/salary-versions"), admin,
                Map.of("effectiveFrom", "2026-08-01", "monthlyBasicSalary", "4000.01", "reason", "x"), 409);
        call(post("/api/employees/" + a + "/classification"), admin,
                Map.of("classification", "VEHICLE_OPERATOR", "effectiveFrom", MON.toString(), "reason", "x"), 409);
        call(post("/api/employees/" + a + "/salary-versions"), admin,
                Map.of("effectiveFrom", "2026-09-01", "monthlyBasicSalary", "9000.00", "reason", "x"), 200);
        assertThat(entries()).isEqualTo(1);
    }
}
