package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.portfolio.hrpayroll.employee.EmployeeClassification;
import com.portfolio.hrpayroll.employee.EmployeeClassificationRepository;
import com.portfolio.hrpayroll.employee.OccupationalClassification;
import com.portfolio.hrpayroll.identity.Role;
import com.portfolio.hrpayroll.leave.CalendarYearStatus;
import com.portfolio.hrpayroll.leave.HolidayCalendarYear;
import com.portfolio.hrpayroll.leave.HolidayCalendarYearRepository;
import com.portfolio.hrpayroll.overtime.OvertimeEntry;
import com.portfolio.hrpayroll.overtime.OvertimeEntryRepository;
import com.portfolio.hrpayroll.overtime.OvertimeStatus;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataAccessException;

/**
 * Step 1 of the overtime work: schema, constraints, immutability and runtime-role privileges only. Every statement runs
 * through the application's restricted connection ({@code jdbc}) unless it needs the owner, so each success also proves
 * the runtime role is sufficient and each refusal is the database speaking, not application code.
 */
class OvertimeSchemaIT extends IntegrationTestBase {
    static final String CHECK = "23514", UNIQUE = "23505", FOREIGN_KEY = "23503", DENIED = "42501";
    // 2026-08-17 is a Monday, 2026-08-22 a Saturday.
    static final LocalDate MON = LocalDate.of(2026, 8, 17), TUE = MON.plusDays(1), WED = MON.plusDays(2),
            THU = MON.plusDays(3), FRI = MON.plusDays(4), SAT = LocalDate.of(2026, 8, 22);

    @Autowired EmployeeClassificationRepository classifications;
    @Autowired HolidayCalendarYearRepository calendarYears;
    @Autowired OvertimeEntryRepository overtime;

    UUID emp;

    @BeforeEach
    void employee() {
        emp = createEmployee("Overtime Tester", "000000555555", "ot@example.invalid", Role.EMPLOYEE, null).employee().id();
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private void assertState(String expected, String sql, Object... args) {
        Throwable thrown = assertThrows(DataAccessException.class, () -> jdbc.update(sql, args), sql);
        Throwable root = NestedExceptionUtils.getRootCause(thrown);
        assertThat(root).as(sql).isInstanceOf(PSQLException.class);
        assertThat(((PSQLException) root).getSQLState()).as("SQLSTATE for: " + sql).isEqualTo(expected);
    }

    private static final String INSERT_OT = "INSERT INTO overtime_entry (id, employee_id, work_date, minutes, reason, "
            + "status, month_start, submitted_by, submitted_at, decided_by, decided_at, decision_reason, version) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, now(), ?, ?, ?, 0)";

    private Object[] ot(UUID id, LocalDate date, int minutes, String reason, String status, LocalDate month,
                        UUID decidedBy, String decisionReason) {
        return new Object[]{id, emp, date, minutes, reason, status, month, UUID.randomUUID(), decidedBy,
                decidedBy == null ? null : OffsetDateTime.now(), decisionReason};
    }

    private UUID insertPending(LocalDate date, int minutes) {
        UUID id = UUID.randomUUID();
        jdbc.update(INSERT_OT, ot(id, date, minutes, "synthetic", "PENDING", date.withDayOfMonth(1), null, null));
        return id;
    }

    private void insertDecided(LocalDate date, String status, String decisionReason) {
        jdbc.update(INSERT_OT, ot(UUID.randomUUID(), date, 60, "synthetic", status, date.withDayOfMonth(1),
                UUID.randomUUID(), decisionReason));
    }

    private void assertOt(String expected, LocalDate date, int minutes, String reason, String status, LocalDate month,
                          UUID decidedBy, String decisionReason) {
        assertState(expected, INSERT_OT, ot(UUID.randomUUID(), date, minutes, reason, status, month, decidedBy, decisionReason));
    }

    private boolean privilege(String table, String column, String privilege) {
        String sql = column == null ? "SELECT has_table_privilege(?::name, ?::text, ?::text)"
                : "SELECT has_column_privilege(?::name, ?::text, ?::text, ?::text)";
        Object[] args = column == null ? new Object[]{RUNTIME_ROLE, table, privilege}
                : new Object[]{RUNTIME_ROLE, table, column, privilege};
        return Boolean.TRUE.equals(OWNER_JDBC.queryForObject(sql, Boolean.class, args));
    }

    // ---- employee_classification ----------------------------------------------------------------------------

    private static final String INSERT_CLASS = "INSERT INTO employee_classification (id, employee_id, effective_from, "
            + "classification, reason, created_at) VALUES (?, ?, ?, ?, ?, now())";

    @Test
    void classificationAcceptsEveryDeclaredValueAndRejectsEverythingElse() {
        int i = 0;
        for (OccupationalClassification c : OccupationalClassification.values()) {
            jdbc.update(INSERT_CLASS, UUID.randomUUID(), emp, LocalDate.of(2026, 1 + i++, 1), c.name(), "synthetic");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM employee_classification", Long.class)).isEqualTo(5);

        LocalDate d = LocalDate.of(2027, 1, 1);
        assertState(CHECK, INSERT_CLASS, UUID.randomUUID(), emp, d, "NOT_DECLARED", "synthetic"); // undeclared is no row
        assertState(CHECK, INSERT_CLASS, UUID.randomUUID(), emp, d, "standard_non_manual", "synthetic");
        assertState(CHECK, INSERT_CLASS, UUID.randomUUID(), emp, d, "STANDARD_NON_MANUAL", "   ");
        assertState(UNIQUE, INSERT_CLASS, UUID.randomUUID(), emp, LocalDate.of(2026, 1, 1), "MANUAL_LABOUR", "again");
        assertState(FOREIGN_KEY, INSERT_CLASS, UUID.randomUUID(), UUID.randomUUID(), d, "STANDARD_NON_MANUAL", "synthetic");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM employee_classification", Long.class)).isEqualTo(5);
    }

    @Test
    void classificationHistoryIsAppendOnlyForTheRuntimeRole() {
        jdbc.update(INSERT_CLASS, UUID.randomUUID(), emp, LocalDate.of(2026, 1, 1), "STANDARD_NON_MANUAL", "synthetic");
        assertState(DENIED, "UPDATE employee_classification SET classification = 'MANUAL_LABOUR'");
        assertState(DENIED, "UPDATE employee_classification SET reason = 'rewritten'");
        assertState(DENIED, "DELETE FROM employee_classification");
        assertThat(privilege("employee_classification", null, "TRUNCATE")).isFalse();
        assertThat(jdbc.queryForObject("SELECT classification FROM employee_classification", String.class))
                .isEqualTo("STANDARD_NON_MANUAL");
    }

    @Test
    void existingEmployeesAreNotBackfilledSoUndeclaredIsTheDefault() {
        // createEmployee runs the normal creation path; it must not invent a classification.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM employee_classification", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM employee", Long.class)).isEqualTo(1);
    }

    // ---- holiday_calendar_year ------------------------------------------------------------------------------

    private static final String INSERT_YEAR = "INSERT INTO holiday_calendar_year (calendar_year, status, completed_by, "
            + "completed_at, version, updated_at) VALUES (?, ?, ?, ?, 0, now())";

    @Test
    void completionMetadataExistsExactlyWhenTheYearIsComplete() {
        OffsetDateTime now = OffsetDateTime.now();
        UUID admin = UUID.randomUUID();
        jdbc.update(INSERT_YEAR, 2026, "DRAFT", null, null);
        jdbc.update(INSERT_YEAR, 2027, "COMPLETE", admin, now);

        assertState(CHECK, INSERT_YEAR, 2028, "COMPLETE", null, null);      // complete without metadata
        assertState(CHECK, INSERT_YEAR, 2028, "COMPLETE", admin, null);     // half the metadata
        assertState(CHECK, INSERT_YEAR, 2028, "COMPLETE", null, now);
        assertState(CHECK, INSERT_YEAR, 2028, "DRAFT", admin, now);         // draft carrying metadata
        assertState(CHECK, INSERT_YEAR, 2028, "DRAFT", admin, null);
        assertState(CHECK, INSERT_YEAR, 2028, "DRAFT", null, now);
        assertState(CHECK, INSERT_YEAR, 2028, "OPEN", null, null);          // unknown status
        assertState(CHECK, INSERT_YEAR, 1999, "DRAFT", null, null);         // outside 2000-2100
        assertState(CHECK, INSERT_YEAR, 2101, "DRAFT", null, null);
        assertState(UNIQUE, INSERT_YEAR, 2026, "DRAFT", null, null);        // one row per year
        assertThat(jdbc.queryForObject("SELECT count(*) FROM holiday_calendar_year", Long.class)).isEqualTo(2);
    }

    @Test
    void reopeningMustClearTheCompletionMetadataInTheSameStatement() {
        jdbc.update(INSERT_YEAR, 2026, "COMPLETE", UUID.randomUUID(), OffsetDateTime.now());
        // Flipping only the status would leave a draft carrying completion metadata.
        assertState(CHECK, "UPDATE holiday_calendar_year SET status = 'DRAFT' WHERE calendar_year = 2026");
        // Clearing the metadata alone would leave a complete year without it.
        assertState(CHECK, "UPDATE holiday_calendar_year SET completed_by = NULL, completed_at = NULL "
                + "WHERE calendar_year = 2026");
        jdbc.update("UPDATE holiday_calendar_year SET status = 'DRAFT', completed_by = NULL, completed_at = NULL, "
                + "version = version + 1, updated_at = now() WHERE calendar_year = 2026");
        assertThat(jdbc.queryForObject("SELECT status FROM holiday_calendar_year WHERE calendar_year = 2026",
                String.class)).isEqualTo("DRAFT");
        // Completing again needs the metadata too.
        assertState(CHECK, "UPDATE holiday_calendar_year SET status = 'COMPLETE' WHERE calendar_year = 2026");
        jdbc.update("UPDATE holiday_calendar_year SET status = 'COMPLETE', completed_by = ?, completed_at = now() "
                + "WHERE calendar_year = 2026", UUID.randomUUID());
    }

    @Test
    void calendarYearRowsCannotBeDeletedByTheRuntimeRole() {
        jdbc.update(INSERT_YEAR, 2026, "DRAFT", null, null);
        assertState(DENIED, "DELETE FROM holiday_calendar_year");
        assertThat(privilege("holiday_calendar_year", null, "TRUNCATE")).isFalse();
    }

    // ---- overtime_entry: constraints ------------------------------------------------------------------------

    @Test
    void minutesAreWholeAndBetweenOneAndTwoHundredForty() {
        LocalDate month = MON.withDayOfMonth(1);
        assertOt(CHECK, MON, 0, "synthetic", "PENDING", month, null, null);
        assertOt(CHECK, MON, -5, "synthetic", "PENDING", month, null, null);
        assertOt(CHECK, MON, 241, "synthetic", "PENDING", month, null, null);
        insertPending(MON, 1);
        insertPending(TUE, 240);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM overtime_entry", Long.class)).isEqualTo(2);
    }

    @Test
    void onlyMondayToFridayDatesAndTheirOwnMonthAreAccepted() {
        assertOt(CHECK, SAT, 60, "synthetic", "PENDING", SAT.withDayOfMonth(1), null, null);
        assertOt(CHECK, SAT.plusDays(1), 60, "synthetic", "PENDING", SAT.withDayOfMonth(1), null, null); // Sunday
        assertOt(CHECK, MON, 60, "synthetic", "PENDING", MON.withDayOfMonth(1).plusMonths(1), null, null);
        assertOt(CHECK, MON, 60, "synthetic", "PENDING", MON, null, null); // not the first of the month
        insertPending(MON, 60);
    }

    @Test
    void reasonAndStatusAreRequiredAndKnown() {
        LocalDate month = MON.withDayOfMonth(1);
        assertOt(CHECK, MON, 60, "   ", "PENDING", month, null, null);
        assertOt(CHECK, MON, 60, "synthetic", "CANCELLED", month, null, null);
        assertOt(CHECK, MON, 60, "synthetic", "pending", month, null, null);
        assertState(FOREIGN_KEY, INSERT_OT, UUID.randomUUID(), UUID.randomUUID(), MON, 60, "synthetic", "PENDING",
                month, UUID.randomUUID(), null, null, null);
    }

    @Test
    void decisionColumnsMatchTheStatus() {
        LocalDate month = FRI.withDayOfMonth(1);
        UUID by = UUID.randomUUID();
        // Pending carries no decision.
        assertOt(CHECK, WED, 60, "synthetic", "PENDING", month, by, null);
        assertOt(CHECK, WED, 60, "synthetic", "PENDING", month, null, "note");
        // Decided entries need a decider.
        assertOt(CHECK, WED, 60, "synthetic", "APPROVED", month, null, null);
        assertOt(CHECK, WED, 60, "synthetic", "REJECTED", month, null, "reason");
        // Approval note is optional (null or text); rejection needs a trimmed 1..500 reason (D-47).
        insertDecided(MON, "APPROVED", null);
        insertDecided(TUE, "APPROVED", "ok");
        assertOt(CHECK, WED, 60, "synthetic", "REJECTED", month, by, null);
        assertOt(CHECK, WED, 60, "synthetic", "REJECTED", month, by, "");
        assertOt(CHECK, WED, 60, "synthetic", "REJECTED", month, by, "   ");
        assertOt(CHECK, WED, 60, "synthetic", "REJECTED", month, by, " padded ");
        assertOt("22001", WED, 60, "synthetic", "REJECTED", month, by, "x".repeat(501)); // column is varchar(500)
        insertDecided(WED, "REJECTED", "x".repeat(500));
        insertDecided(THU, "REJECTED", "coverage gap");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM overtime_entry", Long.class)).isEqualTo(4);
    }

    @Test
    void oneLiveEntryPerEmployeeAndDateAndARejectionFreesTheDate() {
        UUID first = insertPending(MON, 60);
        assertState(UNIQUE, INSERT_OT, ot(UUID.randomUUID(), MON, 30, "again", "PENDING", MON.withDayOfMonth(1), null, null));
        // An approved entry also holds the date.
        jdbc.update("UPDATE overtime_entry SET status = 'APPROVED', decided_by = ?, decided_at = now(), version = version + 1 "
                + "WHERE id = ?", UUID.randomUUID(), first);
        assertState(UNIQUE, INSERT_OT, ot(UUID.randomUUID(), MON, 30, "again", "PENDING", MON.withDayOfMonth(1), null, null));

        // Another employee, or another date, is unaffected.
        insertPending(TUE, 60);
        // Rejected entries do not hold a date, and several may coexist.
        insertDecided(WED, "REJECTED", "first");
        insertDecided(WED, "REJECTED", "second");
        insertPending(WED, 60);
        assertState(UNIQUE, INSERT_OT, ot(UUID.randomUUID(), WED, 30, "again", "PENDING", WED.withDayOfMonth(1), null, null));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM overtime_entry WHERE work_date = ?", Long.class, WED)).isEqualTo(3);
    }

    // ---- overtime_entry: immutability and privileges ---------------------------------------------------------

    @Test
    void submittedEntriesAreImmutableApartFromTheirDecision() {
        UUID id = insertPending(MON, 60);
        String where = " WHERE id = ?";
        assertState(DENIED, "UPDATE overtime_entry SET minutes = 120" + where, id);
        assertState(DENIED, "UPDATE overtime_entry SET work_date = ?" + where, TUE, id);
        assertState(DENIED, "UPDATE overtime_entry SET reason = 'rewritten'" + where, id);
        assertState(DENIED, "UPDATE overtime_entry SET employee_id = ?" + where, UUID.randomUUID(), id);
        assertState(DENIED, "UPDATE overtime_entry SET month_start = ?" + where, MON.withDayOfMonth(1).plusMonths(1), id);
        assertState(DENIED, "UPDATE overtime_entry SET submitted_by = ?" + where, UUID.randomUUID(), id);
        assertState(DENIED, "UPDATE overtime_entry SET submitted_at = now()" + where, id);
        assertState(DENIED, "UPDATE overtime_entry SET id = ?" + where, UUID.randomUUID(), id);
        assertThat(jdbc.queryForMap("SELECT minutes, reason, work_date FROM overtime_entry WHERE id = ?", id))
                .containsEntry("minutes", 60).containsEntry("reason", "synthetic");

        // The decision columns and the version are the only writable ones.
        assertThat(jdbc.update("UPDATE overtime_entry SET status = 'REJECTED', decided_by = ?, decided_at = now(), "
                + "decision_reason = 'coverage gap', version = version + 1" + where, UUID.randomUUID(), id)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM overtime_entry WHERE id = ?", String.class, id)).isEqualTo("REJECTED");
    }

    @Test
    void runtimeRoleHoldsExactlyTheOvertimePrivilegesThePlanGrants() {
        List<String> writable = List.of("status", "decided_by", "decided_at", "decision_reason", "version");
        List<String> immutable = List.of("id", "employee_id", "work_date", "minutes", "reason", "month_start",
                "submitted_by", "submitted_at");
        writable.forEach(c -> assertThat(privilege("overtime_entry", c, "UPDATE")).as("UPDATE " + c).isTrue());
        immutable.forEach(c -> assertThat(privilege("overtime_entry", c, "UPDATE")).as("UPDATE " + c).isFalse());
        assertThat(privilege("overtime_entry", null, "SELECT")).isTrue();
        assertThat(privilege("overtime_entry", null, "INSERT")).isTrue();
        assertThat(privilege("overtime_entry", null, "DELETE")).isFalse();
        assertThat(privilege("overtime_entry", null, "TRUNCATE")).isFalse();
        assertThat(privilege("employee_classification", null, "UPDATE")).isFalse();
        assertThat(privilege("holiday_calendar_year", null, "UPDATE")).isTrue();
        assertThat(privilege("holiday_calendar_year", null, "DELETE")).isFalse();
        // Nothing is owned by the runtime role, as for every existing table.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE n.nspname = 'public' AND pg_get_userbyid(c.relowner) = current_user", Long.class)).isZero();
    }

    @Test
    void overtimeEntriesCannotBeDeletedOrTruncatedByTheRuntimeRole() {
        insertPending(MON, 60);
        assertState(DENIED, "DELETE FROM overtime_entry");
        assertState(DENIED, "TRUNCATE overtime_entry");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM overtime_entry", Long.class)).isEqualTo(1);
    }

    // ---- persistence mapping (Hibernate validates the entities against the migrated schema at startup) ---------

    @Test
    void persistenceEntitiesRoundTripThroughTheRepositories() {
        Instant now = Instant.parse("2026-08-17T00:00:00Z");
        classifications.save(new EmployeeClassification(emp, LocalDate.of(2026, 1, 1),
                OccupationalClassification.MANUAL_LABOUR, "synthetic", now, null));
        assertThat(classifications.existsByEmployeeId(emp)).isTrue();
        assertThat(classifications.findByEmployeeIdOrderByEffectiveFromDesc(emp)).singleElement()
                .satisfies(c -> assertThat(c.classification()).isEqualTo(OccupationalClassification.MANUAL_LABOUR));

        calendarYears.saveAndFlush(new HolidayCalendarYear(2026, CalendarYearStatus.DRAFT, null, null, now));
        calendarYears.saveAndFlush(new HolidayCalendarYear(2027, CalendarYearStatus.COMPLETE, UUID.randomUUID(), now, now));
        assertThat(calendarYears.findById(2026)).get().satisfies(y -> {
            assertThat(y.status()).isEqualTo(CalendarYearStatus.DRAFT);
            assertThat(y.completedBy()).isNull();
        });
        assertThat(calendarYears.findById(2027)).get().satisfies(y -> assertThat(y.completedAt()).isNotNull());
        assertThat(calendarYears.findById(2030)).isEmpty(); // no row means Draft; the repository reports no row

        overtime.saveAndFlush(new OvertimeEntry(emp, MON, 90, "synthetic", UUID.randomUUID(), now));
        assertThat(overtime.findByEmployeeIdOrderByWorkDateDesc(emp)).singleElement().satisfies(e -> {
            assertThat(e.status()).isEqualTo(OvertimeStatus.PENDING);
            assertThat(e.minutes()).isEqualTo(90);
            assertThat(e.monthStart()).isEqualTo(LocalDate.of(2026, 8, 1));
            assertThat(e.decidedBy()).isNull();
        });
    }
}
