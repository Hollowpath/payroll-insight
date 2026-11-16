package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.portfolio.hrpayroll.OvertimeTestConfigs.TestClockConfig;
import java.sql.Connection;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;

/**
 * Overtime step 4: Draft/Complete management of holiday-calendar years and overtime-safe holiday edits. Every request
 * runs through the application as the restricted runtime role. Overtime entries are seeded directly as the owner.
 */
@Import(TestClockConfig.class)
class CalendarYearIT extends OvertimeTestBase {
    static final long CALENDAR_LOCK = 7_201_100_001L;

    static String cy(int year) {
        return "/api/leave/calendar-years/" + year;
    }

    static final LocalDate H1 = LocalDate.of(2026, 8, 13), H2 = LocalDate.of(2026, 8, 14), OTHER = LocalDate.of(2026, 8, 12);

    // ---- status reads and authorization --------------------------------------------------------------------

    @Test
    void everyRoleCanReadTheStatusButOnlyTheAdminCanCompleteOrReopen() throws Exception {
        for (String token : List.of(admin, officer, empA)) {
            assertThat(call(get(cy(2031)), token, null, 200).get("status").asText()).isEqualTo("DRAFT");
        }
        call(get(cy(2031)), null, null, 401);

        Map<String, String> reason = Map.of("reason", "synthetic");
        for (String token : new String[]{officer, empA}) {
            call(post(cy(2031) + "/complete"), token, null, 403);
            call(post(cy(2031) + "/reopen"), token, reason, 403);
        }
        call(post(cy(2031) + "/complete"), null, null, 401);
        call(post(cy(2031) + "/reopen"), null, reason, 401);
        assertThat(count("SELECT count(*) FROM holiday_calendar_year WHERE calendar_year = 2031")).isZero(); // nothing changed

        completeOk(2031);
        call(post(cy(2031) + "/reopen"), officer, reason, 403);
        assertThat(call(get(cy(2031)), empA, null, 200).get("status").asText()).isEqualTo("COMPLETE");
    }

    @Test
    void aYearWithNoRowIsDraftAndTheYearBoundariesAreEnforced() throws Exception {
        JsonNode none = call(get(cy(2031)), admin, null, 200);
        assertThat(none.get("status").asText()).isEqualTo("DRAFT");
        assertThat(none.get("completedAt").isNull()).isTrue();
        assertThat(none.get("completedByName").isNull()).isTrue();
        assertThat(count("SELECT count(*) FROM holiday_calendar_year WHERE calendar_year = 2031")).isZero(); // a read never writes

        call(get(cy(2000)), admin, null, 200);
        call(get(cy(2100)), admin, null, 200);
        call(get(cy(1999)), admin, null, 400);
        call(get(cy(2101)), admin, null, 400);
        call(get("/api/leave/calendar-years/abc"), admin, null, 400);
        call(post(cy(1999) + "/complete"), admin, null, 400);
        call(post(cy(2101) + "/complete"), admin, null, 400);
        call(post(cy(2101) + "/reopen"), admin, Map.of("reason", "x"), 400);
        completeOk(2100);
        completeOk(2000);
        assertThat(count("SELECT count(*) FROM holiday_calendar_year WHERE calendar_year IN (1999, 2101)")).isZero();
    }

    // ---- transitions ---------------------------------------------------------------------------------------

    @Test
    void completeAndReopenMoveBetweenStatesWithConsistentMetadataAndATrimmedReason() throws Exception {
        UUID adminId = OWNER_JDBC.queryForObject("SELECT id FROM user_identity WHERE email = 'admin@example.invalid'", UUID.class);
        JsonNode done = completeOk(2031);
        assertThat(done.get("status").asText()).isEqualTo("COMPLETE");
        assertThat(done.get("completedAt").isNull()).isFalse();
        assertThat(done.get("completedByName").asText()).isEqualTo("Test Admin");
        var row = OWNER_JDBC.queryForMap("SELECT status, completed_by, completed_at, version FROM holiday_calendar_year "
                + "WHERE calendar_year = 2031");
        assertThat(row.get("status")).isEqualTo("COMPLETE");
        assertThat(row.get("completed_by")).isEqualTo(adminId);
        assertThat(row.get("completed_at")).isNotNull();
        assertThat(row.get("version")).isEqualTo(0L);
        call(post(cy(2031) + "/complete"), admin, NOTICE, 409);                       // already Complete

        // Reopen needs a trimmed, nonblank reason of at most 500 characters.
        for (String bad : new String[]{null, "", "   ", "\t\n"}) {
            Map<String, Object> b = new HashMap<>();
            b.put("reason", bad);
            assertThat(call(post(cy(2031) + "/reopen"), admin, b, 400).get("errors").has("reason")).isTrue();
        }
        assertThat(call(post(cy(2031) + "/reopen"), admin, Map.of("reason", "x".repeat(501)), 400).get("errors").has("reason"))
                .isTrue();
        call(post(cy(2031) + "/reopen"), admin, null, 400);                          // no body at all
        assertThat(call(get(cy(2031)), admin, null, 200).get("status").asText()).isEqualTo("COMPLETE"); // nothing changed

        // Padding around a 500-character reason is trimmed away before the length check.
        JsonNode reopened = call(post(cy(2031) + "/reopen"), admin, Map.of("reason", "  " + "r".repeat(500) + "  "), 200);
        assertThat(reopened.get("status").asText()).isEqualTo("DRAFT");
        assertThat(reopened.get("completedAt").isNull()).isTrue();
        var draft = OWNER_JDBC.queryForMap("SELECT status, completed_by, completed_at, version FROM holiday_calendar_year "
                + "WHERE calendar_year = 2031");
        assertThat(draft.get("status")).isEqualTo("DRAFT");
        assertThat(draft.get("completed_by")).isNull();
        assertThat(draft.get("completed_at")).isNull();
        assertThat(draft.get("version")).isEqualTo(1L);
        String audited = OWNER_JDBC.queryForObject("SELECT summary->>'reason' FROM audit_event WHERE action = "
                + "'CALENDAR_YEAR_REOPENED'", String.class);
        assertThat(audited).isEqualTo("r".repeat(500));

        call(post(cy(2031) + "/reopen"), admin, Map.of("reason", "again"), 409);     // already Draft
        call(post(cy(2032) + "/reopen"), admin, Map.of("reason", "no row"), 409);    // no row is Draft
        completeOk(2031);                        // and can be Completed again
        assertThat(count("SELECT version FROM holiday_calendar_year WHERE calendar_year = 2031")).isEqualTo(2);
        assertThat(audits("CALENDAR_YEAR_COMPLETED")).isEqualTo(2);
        assertThat(audits("CALENDAR_YEAR_REOPENED")).isEqualTo(1);
    }

    @Test
    void anAuditFailureRollsBackCompleteAndReopen() throws Exception {
        blockAudit("CALENDAR_YEAR_COMPLETED");
        prepareCompletable(2031);
        assertThat(status(post(cy(2031) + "/complete"), admin, NOTICE)).isEqualTo(500);
        assertThat(count("SELECT count(*) FROM holiday_calendar_year WHERE calendar_year = 2031")).isZero();
        assertThat(call(get(cy(2031)), admin, null, 200).get("status").asText()).isEqualTo("DRAFT");
        OWNER_JDBC.execute("ALTER TABLE audit_event DROP CONSTRAINT ck_test_block");
        completeOk(2031);

        blockAudit("CALENDAR_YEAR_REOPENED");
        assertThat(status(post(cy(2031) + "/reopen"), admin, Map.of("reason", "x"))).isEqualTo(500);
        var row = OWNER_JDBC.queryForMap("SELECT status, completed_by, completed_at FROM holiday_calendar_year "
                + "WHERE calendar_year = 2031");
        assertThat(row.get("status")).isEqualTo("COMPLETE");
        assertThat(row.get("completed_by")).isNotNull();
        assertThat(row.get("completed_at")).isNotNull();
    }

    // ---- holiday edits against the status ------------------------------------------------------------------

    private JsonNode addHoliday(LocalDate date, int expected) throws Exception {
        return call(post("/api/leave/holidays"), admin, Map.of("date", date.toString(), "name", "Synthetic " + date, "type", "OPTIONAL_COMPANY_PAID"), expected);
    }

    private JsonNode move(JsonNode holiday, LocalDate to, int expected) throws Exception {
        return call(put("/api/leave/holidays/" + holiday.get("id").asText()), admin,
                Map.of("date", to.toString(), "name", holiday.get("name").asText(), "version", holiday.get("version").asLong()), expected);
    }

    @Test
    void addDeleteAndMoveAreBlockedWhileCompleteButANameOnlyCorrectionIsAllowed() throws Exception {
        draftYear(2026);
        JsonNode h1 = addHoliday(H1, 201);
        JsonNode h2 = addHoliday(H2, 201);
        completeOk(2026);
        long audits = count("SELECT count(*) FROM audit_event");

        JsonNode refused = addHoliday(OTHER, 409);
        assertThat(refused.get("detail").asText()).contains("2026 holiday calendar is Complete").contains("Reopen");
        move(h1, OTHER, 409);
        call(delete("/api/leave/holidays/" + h2.get("id").asText()), admin, null, 409);
        assertThat(count("SELECT count(*) FROM holiday WHERE holiday_type = 'OPTIONAL_COMPANY_PAID'")).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM holiday WHERE holiday_date IN (?, ?)", H1, H2)).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM audit_event")).isEqualTo(audits);   // refusals change and audit nothing

        // A name-only correction stays allowed while Complete.
        JsonNode renamed = call(put("/api/leave/holidays/" + h1.get("id").asText()), admin,
                Map.of("date", H1.toString(), "name", "Renamed", "version", h1.get("version").asLong()), 200);
        assertThat(renamed.get("name").asText()).isEqualTo("Renamed");
        assertThat(call(get("/api/leave/calendar-years/2026"), admin, null, 200).get("status").asText()).isEqualTo("COMPLETE");

        // Reopening makes every edit possible again.
        call(post(cy(2026) + "/reopen"), admin, Map.of("reason", "fix the calendar"), 200);
        addHoliday(OTHER, 201);
        move(renamed, LocalDate.of(2026, 8, 11), 200);
        call(delete("/api/leave/holidays/" + h2.get("id").asText()), admin, null, 204);
    }

    @Test
    void movingAcrossYearsNeedsBothYearsToBeDraft() throws Exception {
        draftYear(2026);
        draftYear(2027);
        JsonNode h = addHoliday(LocalDate.of(2026, 12, 31), 201);   // Thursday
        LocalDate newYear = LocalDate.of(2027, 1, 1);               // Friday

        completeYear(2027);                                         // target year Complete
        assertThat(move(h, newYear, 409).get("detail").asText()).contains("2027");
        draftYear(2027);
        completeYear(2026);                                         // source year Complete
        assertThat(move(h, newYear, 409).get("detail").asText()).contains("2026");
        assertThat(count("SELECT count(*) FROM holiday WHERE holiday_date = ?", LocalDate.of(2026, 12, 31))).isEqualTo(1);

        draftYear(2026);                                            // both Draft
        JsonNode moved = move(h, newYear, 200);
        assertThat(moved.get("date").asText()).isEqualTo("2027-01-01");
        // Moving within one year needs only that year to be Draft.
        completeYear(2026);
        move(moved, LocalDate.of(2027, 1, 4), 200);
    }

    // ---- overtime blocks conflicting holiday edits ---------------------------------------------------------

    @Test
    void pendingAndApprovedOvertimeBlockAHolidayAddOrMoveButRejectedOvertimeDoesNot() throws Exception {
        draftYear(2026);
        JsonNode existing = addHoliday(FRI, 201);
        seed(acc.employeeAId(), MON, 60, "PENDING");
        seed(acc.employeeBId(), TUE, 60, "APPROVED");   // another employee's entry blocks as well: the calendar is company-wide
        seed(acc.employeeAId(), WED, 60, "REJECTED");
        var before = OWNER_JDBC.queryForList("SELECT id, status, version, minutes FROM overtime_entry ORDER BY id");
        long audits = count("SELECT count(*) FROM audit_event");
        long holidays = count("SELECT count(*) FROM holiday");

        assertThat(addHoliday(MON, 409).get("detail").asText()).contains("1 pending or approved overtime entry");
        addHoliday(TUE, 409);
        move(existing, MON, 409);
        assertThat(move(existing, TUE, 409).get("errors").has("date")).isTrue();
        assertThat(count("SELECT count(*) FROM holiday")).isEqualTo(holidays);
        assertThat(count("SELECT count(*) FROM audit_event")).isEqualTo(audits);
        assertThat(OWNER_JDBC.queryForList("SELECT id, status, version, minutes FROM overtime_entry ORDER BY id")).isEqualTo(before);

        // A date holding only a rejected entry, or none, is fine; entries are still untouched afterwards.
        addHoliday(WED, 201);
        move(existing, THU, 200);
        assertThat(OWNER_JDBC.queryForList("SELECT id, status, version, minutes FROM overtime_entry ORDER BY id")).isEqualTo(before);
        // Deleting a holiday never conflicts with overtime.
        call(delete("/api/leave/holidays/" + existing.get("id").asText() + "?version=" + 1), admin, null, 204);
    }

    @Test
    void reopeningLeavesOvertimeUnchangedAndBlocksSubmissionWhileDraft() throws Exception {
        UUID a = acc.employeeAId();
        submit(empA, MON, 60, 201);
        seed(a, TUE, 60, "APPROVED");
        var before = OWNER_JDBC.queryForList("SELECT id, status, version, minutes, reason FROM overtime_entry ORDER BY id");

        call(post(cy(2026) + "/reopen"), admin, Map.of("reason", "late holiday announced"), 200);
        assertThat(OWNER_JDBC.queryForList("SELECT id, status, version, minutes, reason FROM overtime_entry ORDER BY id"))
                .isEqualTo(before);
        submit(empA, WED, 60, 409);                                  // blocked while Draft
        completeOk(2026);
        submit(empA, WED, 60, 201);                                  // and possible again once Complete
        assertThat(entries()).isEqualTo(3);
    }

    // ---- locking and races ---------------------------------------------------------------------------------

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
            assertThat(f.isDone()).as("the request waits for the calendar lock").isFalse();
            c.commit();
            return f.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    /** What an in-flight overtime submission holds: the shared calendar lock. */
    private static void holdShared(Connection c) throws Exception {
        try (var st = c.createStatement()) {
            st.execute("SELECT pg_advisory_xact_lock_shared(" + CALENDAR_LOCK + ")");
        }
    }

    @Test
    void completeReopenAndHolidayEditsWaitForAnInFlightSubmissionBecauseTheyTakeTheExclusiveLock() throws Exception {
        prepareCompletable(2031);
        assertThat(whileHolding(() -> status(post(cy(2031) + "/complete"), admin, NOTICE), CalendarYearIT::holdShared))
                .isEqualTo(200);
        assertThat(whileHolding(() -> status(post(cy(2031) + "/reopen"), admin, Map.of("reason", "x")),
                CalendarYearIT::holdShared)).isEqualTo(200);
        draftYear(2026);
        assertThat(whileHolding(() -> status(post("/api/leave/holidays"), admin, Map.of("date", H1.toString(), "name", "h", "type", "OPTIONAL_COMPANY_PAID")),
                CalendarYearIT::holdShared)).isEqualTo(201);
    }

    @Test
    void aSubmissionWaitsForAStatusChangeHoldingTheExclusiveLockAndThenSeesIt() throws Exception {
        int s = whileHolding(() -> submitStatus(empA, MON, 60), c -> {
            try (var st = c.createStatement()) {
                st.execute("SELECT pg_advisory_xact_lock(" + CALENDAR_LOCK + ")");
                st.execute("UPDATE holiday_calendar_year SET status = 'DRAFT', completed_by = NULL, completed_at = NULL, jurisdiction = NULL, "
                    + "notice_declared_by = NULL, notice_declared_at = NULL, completion_rules_version = NULL "
                        + "WHERE calendar_year = 2026");
            }
        });
        assertThat(s).isEqualTo(409);
        assertThat(entries()).isZero();
    }

    @Test
    void reopenHolidayAddAndSubmissionRacingNeverLeaveOvertimeOnAHoliday() throws Exception {
        for (int round = 0; round < 5; round++) {
            completeYear(2026);
            CreatedLogin e = newEmployee(40 + round);
            LocalDate date = MON.plusDays(round);
            List<Integer> r = concurrently(3, i -> switch (i) {
                case 0 -> status(post(cy(2026) + "/reopen"), admin, Map.of("reason", "race"));
                case 1 -> status(post("/api/leave/holidays"), admin, Map.of("date", date.toString(), "name", "race holiday", "type", "OPTIONAL_COMPANY_PAID"));
                default -> submitStatus(e.token(), date, 60);
            });
            assertThat(r.get(0)).as("reopen of a Complete year, round %s: %s", round, r).isEqualTo(200);
            // The holiday and the overtime entry can never both succeed for the same date.
            assertThat(r.get(1) == 201 && r.get(2) == 201).as("round %s: %s", round, r).isFalse();
            // A holiday can only be added after the reopen; an entry only before it.
            if (r.get(2) == 201) assertThat(r.get(1)).isEqualTo(409);
        }
        assertThat(count("SELECT count(*) FROM overtime_entry o JOIN holiday h ON h.holiday_date = o.work_date "
                + "WHERE o.status IN ('PENDING','APPROVED')")).isZero();
    }
}
