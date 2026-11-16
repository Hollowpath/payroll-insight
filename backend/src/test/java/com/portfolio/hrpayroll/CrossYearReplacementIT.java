package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.portfolio.hrpayroll.OvertimeTestConfigs.ControllableMonthGuard;
import com.portfolio.hrpayroll.OvertimeTestConfigs.StubMonthGuardConfig;
import com.portfolio.hrpayroll.OvertimeTestConfigs.TestClockConfig;
import java.sql.Connection;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
 * D-61 replacements on one continuous calendar: a December Sunday holiday can need a January replacement. 31 December
 * 2023 is a Sunday; 1 January 2024 is a Monday and 2 January a Tuesday.
 */
@Import({TestClockConfig.class, StubMonthGuardConfig.class})
class CrossYearReplacementIT extends OvertimeTestBase {
    static final String DEC31 = "2023-12-31", JAN1 = "2024-01-01", JAN2 = "2024-01-02", JAN3 = "2024-01-03";
    static final long CALENDAR_LOCK = 7_201_100_001L;

    @Autowired ControllableMonthGuard guard;

    @BeforeEach
    void reset() {
        guard.reset();
    }

    JsonNode add(String date, String name, int expected) throws Exception {
        return call(post("/api/leave/holidays"), admin,
                Map.of("date", date, "name", name, "type", "OPTIONAL_COMPANY_PAID"), expected);
    }

    List<String> derivedDates() {
        return OWNER_JDBC.queryForList("SELECT holiday_date::text FROM holiday WHERE holiday_type = 'STATUTORY_SUBSTITUTE' "
                + "ORDER BY holiday_date", String.class);
    }

    String snapshot() {
        return OWNER_JDBC.queryForList("SELECT id::text || '|' || holiday_date || '|' || name || '|' || holiday_type || '|' "
                + "|| version FROM holiday ORDER BY id", String.class) + " audits=" + count("SELECT count(*) FROM audit_event");
    }

    // ---- derivation over the boundary ----------------------------------------------------------------------

    @Test
    void aDecemberSundayWithJanuaryFirstOccupiedTakesTheNextFreeWorkingDay() throws Exception {
        assertThat(LocalDate.parse(DEC31).getDayOfWeek()).isEqualTo(DayOfWeek.SUNDAY);
        add(JAN1, "New Year", 201);
        JsonNode origin = add(DEC31, "Year-end Sunday", 201);
        assertThat(derivedDates()).containsExactly(JAN2);
        var row = OWNER_JDBC.queryForMap("SELECT replaces_holiday_id, replacement_reason FROM holiday WHERE holiday_date = ?",
                LocalDate.parse(JAN2));
        assertThat(row.get("replaces_holiday_id").toString()).isEqualTo(origin.get("id").asText());
        assertThat(row.get("replacement_reason")).isEqualTo("SUNDAY_REST_DAY");
    }

    @Test
    void withoutAJanuaryHolidayTheReplacementIsJanuaryFirstAndAddingOneLaterDisplacesIt() throws Exception {
        add(DEC31, "Year-end Sunday", 201);
        assertThat(derivedDates()).containsExactly(JAN1);
        // Both years Draft: adding the January holiday moves the replacement to the next free day.
        add(JAN1, "New Year", 201);
        assertThat(derivedDates()).containsExactly(JAN2);
    }

    @Test
    void removingOrMovingTheOriginRemovesItsReplacementInTheNextYear() throws Exception {
        add(JAN1, "New Year", 201);
        JsonNode origin = add(DEC31, "Year-end Sunday", 201);
        String id = origin.get("id").asText();
        call(put("/api/leave/holidays/" + id), admin, Map.of("date", "2023-12-29", "name", "Year-end Friday",
                "version", origin.get("version").asLong(), "type", "OPTIONAL_COMPANY_PAID"), 200);
        assertThat(derivedDates()).isEmpty();
        call(put("/api/leave/holidays/" + id), admin, Map.of("date", DEC31, "name", "Year-end Sunday",
                "version", origin.get("version").asLong() + 1, "type", "OPTIONAL_COMPANY_PAID"), 200);
        assertThat(derivedDates()).containsExactly(JAN2);
        call(delete("/api/leave/holidays/" + id), admin, null, 204);
        assertThat(derivedDates()).isEmpty();
        assertThat(count("SELECT count(*) FROM holiday")).isEqualTo(1);
    }

    // ---- a Complete landing year ---------------------------------------------------------------------------

    @Test
    void aCompleteJanuaryRefusesTheWholeDecemberEditAndNothingChanges() throws Exception {
        add(JAN1, "New Year", 201);
        completeOk(2024);
        String before = snapshot();
        JsonNode refused = add(DEC31, "Year-end Sunday", 409);
        assertThat(refused.get("detail").asText()).contains("2024").contains("Complete").contains("No change was made");
        assertThat(snapshot()).isEqualTo(before);
        assertThat(derivedDates()).isEmpty();
        assertThat(count("SELECT count(*) FROM holiday WHERE holiday_date = ?", LocalDate.parse(DEC31))).isZero();
    }

    @Test
    void movingOrRemovingAnOriginWhoseReplacementLiesInACompleteYearIsRefusedAndUnchanged() throws Exception {
        add(JAN1, "New Year", 201);
        JsonNode origin = add(DEC31, "Year-end Sunday", 201);
        String id = origin.get("id").asText();
        completeOk(2024);                 // completion checks the Dec 31 origin's replacement landing in January
        String before = snapshot();
        call(put("/api/leave/holidays/" + id), admin, Map.of("date", "2023-12-29", "name", "Year-end Friday",
                "version", origin.get("version").asLong(), "type", "OPTIONAL_COMPANY_PAID"), 409);
        call(delete("/api/leave/holidays/" + id), admin, null, 409);
        assertThat(snapshot()).isEqualTo(before);
        assertThat(derivedDates()).containsExactly(JAN2);

        // A name-only correction is still allowed and the replacement's label follows it, without any date change.
        call(put("/api/leave/holidays/" + id), admin, Map.of("date", DEC31, "name", "Renamed Sunday",
                "version", origin.get("version").asLong(), "type", "OPTIONAL_COMPANY_PAID"), 200);
        assertThat(OWNER_JDBC.queryForObject("SELECT name FROM holiday WHERE holiday_type = 'STATUTORY_SUBSTITUTE'",
                String.class)).isEqualTo("Renamed Sunday (replacement)");
        assertThat(derivedDates()).containsExactly(JAN2);

        call(post("/api/leave/calendar-years/2024/reopen"), admin, Map.of("reason", "synthetic"), 200);
        call(delete("/api/leave/holidays/" + id), admin, null, 204);
        assertThat(derivedDates()).isEmpty();
    }

    @Test
    void aJanuaryHolidayEditThatWouldDisplaceACompleteDecemberOriginsReplacementIsRefused() throws Exception {
        add(DEC31, "Year-end Sunday", 201);          // replacement on 1 January
        completeOk(2023);                            // 2023 Complete, 2024 Draft
        String before = snapshot();
        add(JAN1, "New Year", 409);                  // would move the replacement belonging to the Complete 2023
        assertThat(snapshot()).isEqualTo(before);
        assertThat(derivedDates()).containsExactly(JAN1);
    }

    // ---- guards on the derived date ------------------------------------------------------------------------

    @Test
    void pendingLeaveOnTheDerivedDateRefusesTheOriginEdit() throws Exception {
        add(JAN1, "New Year", 201);
        OWNER_JDBC.update("INSERT INTO leave_request (id, employee_id, leave_type, start_date, end_date, counted_days, reason, "
                + "status, submitted_by, submitted_at, version) VALUES (?, ?, 'UNPAID', ?, ?, 1, 'synthetic', 'PENDING', ?, "
                + "now(), 0)", UUID.randomUUID(), acc.employeeAId(), LocalDate.parse(JAN2), LocalDate.parse(JAN2), acc.employeeAId());
        String before = snapshot();
        JsonNode refused = add(DEC31, "Year-end Sunday", 409);
        assertThat(refused.get("detail").asText()).contains(JAN2).contains("leave");
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void liveOvertimeOnTheDerivedDateRefusesTheOriginEdit() throws Exception {
        add(JAN1, "New Year", 201);
        OWNER_JDBC.update("INSERT INTO overtime_entry (id, employee_id, work_date, minutes, reason, status, month_start, "
                + "submitted_by, submitted_at, version) VALUES (?, ?, ?, 60, 'synthetic', 'PENDING', ?, ?, now(), 0)",
                UUID.randomUUID(), acc.employeeAId(), LocalDate.parse(JAN2), LocalDate.parse("2024-01-01"), UUID.randomUUID());
        String before = snapshot();
        JsonNode refused = add(DEC31, "Year-end Sunday", 409);
        assertThat(refused.get("detail").asText()).contains(JAN2).contains("overtime");
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void aLockedPayrollMonthOfTheDerivedDateRefusesAddingAndRemovingTheOrigin() throws Exception {
        add(JAN1, "New Year", 201);
        guard.lock(YearMonth.of(2024, 1));
        String before = snapshot();
        add(DEC31, "Year-end Sunday", 409);                 // origin month (Dec 2023) is open; the derived January is not
        assertThat(snapshot()).isEqualTo(before);

        guard.reset();
        JsonNode origin = add(DEC31, "Year-end Sunday", 201);
        guard.lock(YearMonth.of(2024, 1));
        String withReplacement = snapshot();
        call(delete("/api/leave/holidays/" + origin.get("id").asText()), admin, null, 409);
        assertThat(snapshot()).isEqualTo(withReplacement);
        guard.reset();
        call(delete("/api/leave/holidays/" + origin.get("id").asText()), admin, null, 204);
    }

    // ---- completion on both sides --------------------------------------------------------------------------

    @Test
    void completionValidatesReplacementsOriginatingInOrLandingInTheYear() throws Exception {
        add(JAN1, "New Year", 201);
        add(DEC31, "Year-end Sunday", 201);
        prepareCompletable(2023);
        prepareCompletable(2024);
        // Remove the stored replacement behind the application's back: both years now fail, for the right reason.
        OWNER_JDBC.update("DELETE FROM holiday WHERE holiday_type = 'STATUTORY_SUBSTITUTE'");
        for (int year : new int[]{2023, 2024}) {
            JsonNode refused = call(post("/api/leave/calendar-years/" + year + "/complete"), admin, NOTICE, 409);
            assertThat(refused.get("detail").asText()).contains("replacement");
        }
        // Any holiday edit in a Draft pair repairs it, and then both Complete.
        add("2023-12-28", "Another", 201);
        assertThat(derivedDates()).containsExactly(JAN2);
        call(post("/api/leave/calendar-years/2023/complete"), admin, NOTICE, 200);
        call(post("/api/leave/calendar-years/2024/complete"), admin, NOTICE, 200);
    }

    // ---- the upper supported-year boundary -----------------------------------------------------------------

    @Test
    void aReplacementThatWouldFallIn2101IsRefusedWithoutCreatingAnyRow() throws Exception {
        assertThat(LocalDate.of(2100, 12, 26).getDayOfWeek()).isEqualTo(DayOfWeek.SUNDAY);
        assertThat(LocalDate.of(2100, 12, 31).getDayOfWeek()).isEqualTo(DayOfWeek.FRIDAY);
        for (int day = 27; day <= 31; day++) {
            add("2100-12-" + day, "Filler " + day, 201);       // Monday-Friday, so no replacement is needed
        }
        String before = snapshot();
        JsonNode refused = add("2100-12-26", "Last Sunday", 409);
        assertThat(refused.get("detail").asText()).contains("outside the supported calendar years");
        assertThat(snapshot()).isEqualTo(before);
        assertThat(count("SELECT count(*) FROM holiday WHERE extract(year FROM holiday_date) > 2100")).isZero();
        assertThat(count("SELECT count(*) FROM holiday_calendar_year WHERE calendar_year > 2100")).isZero();
    }

    // ---- lock order ----------------------------------------------------------------------------------------

    @Test
    void classificationTakesTheCalendarLockBeforeTheHolidayRowSoACalendarSensitiveOperationQueuesBehindIt() throws Exception {
        UUID legacy = UUID.randomUUID();
        OWNER_JDBC.update("INSERT INTO holiday (id, holiday_date, name, holiday_type, version, created_at, updated_at) "
                + "VALUES (?, '2024-03-04', 'Legacy', 'UNCLASSIFIED', 0, now(), now())", legacy);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (Connection row = OWNER_JDBC.getDataSource().getConnection()) {
            row.setAutoCommit(false);
            try (var st = row.createStatement()) {      // someone else holds the holiday row, and no calendar lock
                st.execute("SELECT id FROM holiday WHERE id = '" + legacy + "' FOR UPDATE");
            }
            Future<Integer> classify = pool.submit(() -> status(post("/api/leave/holidays/" + legacy + "/classify"), admin,
                    Map.of("type", "OPTIONAL_COMPANY_PAID")));
            // The classification acquires the exclusive calendar lock first and then waits for the row.
            awaitTrue("SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND granted "
                    + "AND ((classid::bigint << 32) | objid::bigint) = " + CALENDAR_LOCK);
            assertThat(classify.isDone()).isFalse();
            // A calendar-sensitive operation (an overtime submission needs the shared calendar lock) queues behind it.
            Future<Integer> submit = pool.submit(() -> submitStatus(empA, MON, 60));
            Thread.sleep(700);
            assertThat(submit.isDone()).as("the submission waits behind the classification").isFalse();
            row.commit();
            assertThat(classify.get(15, TimeUnit.SECONDS)).isEqualTo(200);
            assertThat(submit.get(15, TimeUnit.SECONDS)).isEqualTo(201);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("SELECT count(*) FROM holiday WHERE id = ? AND holiday_type = 'OPTIONAL_COMPANY_PAID'", legacy)).isEqualTo(1);
    }

    private void awaitTrue(String countSql) throws Exception {
        for (int i = 0; i < 100; i++) {
            if (count(countSql) > 0) return;
            Thread.sleep(100);
        }
        throw new AssertionError("condition never held: " + countSql);
    }

    // ---- company time: the default year ----------------------------------------------------------------------

    @Test
    void theDefaultYearIsTheKualaLumpurYearWhenUtcIsStillThe31stOfDecember() throws Exception {
        clock.set(Instant.parse("2026-12-31T17:00:00Z"));          // 2027-01-01 01:00 in Kuala Lumpur
        assertThat(call(get("/api/leave/my/balance"), empA, null, 200).get("year").asInt()).isEqualTo(2027);
        JsonNode rows = call(get("/api/leave/allocations"), admin, null, 200);
        assertThat(rows.size()).isGreaterThan(0);
        assertThat(rows.get(0).get("balance").get("year").asInt()).isEqualTo(2027);
        clock.set(Instant.parse("2026-12-31T15:59:00Z"));          // still 31 December in Kuala Lumpur
        assertThat(call(get("/api/leave/my/balance"), empA, null, 200).get("year").asInt()).isEqualTo(2026);
        assertThat(call(get("/api/leave/allocations"), admin, null, 200).get(0).get("balance").get("year").asInt())
                .isEqualTo(2026);
    }
}
