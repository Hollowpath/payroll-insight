package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.leave.HolidayService;
import com.portfolio.hrpayroll.payroll.run.PayrollRunService;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthCalculator;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.YearToDate;
import com.portfolio.hrpayroll.payroll.source.PayrollSourceReader;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryRuleCatalog;
import com.portfolio.hrpayroll.seed.LocalSeeder;
import com.portfolio.hrpayroll.seed.PayrollDemoPlan;
import com.portfolio.hrpayroll.seed.PayrollDemoPlan.Report;
import com.portfolio.hrpayroll.seed.PayrollFixtureSeeder.Result;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * The demo plan against a database that really is named hrpayroll_demo (created in the test container, migrated V1-V13, and
 * used as the application's own database for this class). The ordinary test database is untouched, which is asserted.
 */
@Import(OvertimeTestConfigs.TestClockConfig.class)
class PayrollDemoPlanIT extends IntegrationTestBase {
    static final JdbcTemplate DEMO_OWNER;

    static String demoUrl() {
        return POSTGRES.getJdbcUrl().replaceFirst("(jdbc:postgresql://[^/]+/)[^?]+", "$1hrpayroll_demo");
    }

    static {
        if (OWNER_JDBC.queryForObject("select count(*) from pg_database where datname = 'hrpayroll_demo'", Long.class) == 0) {
            OWNER_JDBC.execute("CREATE DATABASE hrpayroll_demo");
        }
        DataSource owner = new DriverManagerDataSource(demoUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().dataSource(owner).locations("classpath:db/migration").load().migrate();
        DEMO_OWNER = new JdbcTemplate(owner);
    }

    /** The application's own (restricted-role) connection for this class is the demo database. */
    @org.springframework.boot.test.context.TestConfiguration
    static class DemoDataSourceConfig {
        @org.springframework.context.annotation.Bean
        @org.springframework.context.annotation.Primary
        DataSource demoDataSource() {
            return org.springframework.boot.jdbc.DataSourceBuilder.create().url(demoUrl()).username(RUNTIME_ROLE).password(RUNTIME_PASSWORD).build();
        }
    }

    static final List<String> TABLES = List.of("company_payroll_settings", "company_forfeiture_policy", "employee_work_jurisdiction",
            "employee_tax_declaration", "employee_contribution_history", "employee_classification", "holiday", "holiday_calendar_year",
            "payslip_glossary_version", "employee", "user_identity", "salary_version", "leave_request", "overtime_entry");

    @Autowired LocalSeeder base;
    @Autowired PayrollDemoPlan plan;
    @Autowired OvertimeTestConfigs.TestClock clock;
    @Autowired PayrollRunService runs;
    @Autowired PayrollSourceReader reader;
    @Autowired StatutoryRuleCatalog catalog;
    @TempDir Path dir;

    @BeforeEach
    void freshDemoDatabase() {
        DEMO_OWNER.execute("TRUNCATE audit_event, salary_version, user_identity, employee, holiday, holiday_calendar_year, company_payroll_settings, "
                + "company_forfeiture_policy, payroll_run, idempotency_record, payslip_glossary_version RESTART IDENTITY CASCADE");
        DEMO_OWNER.execute("ALTER SEQUENCE employee_no_seq RESTART WITH 1");
        clock.set(Instant.parse("2026-01-15T04:00:00Z"));
    }

    Path baseCreds() {
        return dir.resolve("demo-credentials.txt");
    }

    Path planCreds() {
        return dir.resolve("demo-plan-credentials.txt");
    }

    Report applyAll() throws Exception {
        base.seed(baseCreds(), false);
        return plan.apply(planCreds());
    }

    long count(String sql, Object... args) {
        return DEMO_OWNER.queryForObject(sql, Long.class, args);
    }

    UUID employee(String email) {
        return DEMO_OWNER.queryForObject("select employee_id from user_identity where email = ?", UUID.class, email);
    }

    Set<String> rows(String table) {
        return new TreeSet<>(DEMO_OWNER.queryForList("select t::text from " + table + " t", String.class));
    }

    Map<String, Set<String>> snapshot() {
        Map<String, Set<String>> m = new LinkedHashMap<>();
        for (String t : TABLES) m.put(t, rows(t));
        return m;
    }

    @Test
    void theDatabaseIsTheDemoOneAndTheOrdinaryTestDatabaseIsUntouched() throws Exception {
        assertThat(DEMO_OWNER.queryForObject("select current_database()", String.class)).isEqualTo("hrpayroll_demo");
        assertThat(jdbc.queryForObject("select current_database()", String.class)).isEqualTo("hrpayroll_demo");   // the application's own connection
        applyAll();
        for (String table : new String[] {"employee", "user_identity", "company_payroll_settings", "holiday", "audit_event", "leave_request"}) {
            assertThat(OWNER_JDBC.queryForObject("select count(*) from " + table, Long.class)).as("ordinary database: " + table).isZero();
        }
    }

    @Test
    void buildsTheSupportedPlanAndPreservesTheBlockedDemonstrations() throws Exception {
        Report report = applyAll();
        Map<String, String> salary = Map.of("demo.full2600@example.invalid", "2600.00", "demo.full5500@example.invalid", "5500.00",
                "demo.joiner3100@example.invalid", "3100.00", "demo.unpaid3100@example.invalid", "3100.00",
                "demo.overtime2600@example.invalid", "2600.00", "demo.leaver3100@example.invalid", "3100.00");
        for (var e : salary.entrySet()) {
            UUID id = employee(e.getKey());
            assertThat(DEMO_OWNER.queryForObject("select monthly_basic_salary::text from salary_version where employee_id = ?", String.class, id)).isEqualTo(e.getValue());
            assertThat(count("select count(*) from employee_work_jurisdiction where employee_id = ?", id)).isEqualTo(1);
            assertThat(count("select count(*) from employee_tax_declaration where employee_id = ? and category_1 = 'YES' and tax_residency = 'RESIDENT'", id)).isEqualTo(1);
            assertThat(count("select count(*) from employee_contribution_history where employee_id = ?", id)).isEqualTo(2);
            assertThat(count("select count(*) from employee_classification where employee_id = ?", id)).isEqualTo(1);
        }
        assertThat(DEMO_OWNER.queryForObject("select join_date::text from employee where id = ?", String.class, employee("demo.joiner3100@example.invalid"))).isEqualTo("2026-08-16");
        assertThat(DEMO_OWNER.queryForObject("select last_working_day::text from employee where id = ?", String.class, employee("demo.leaver3100@example.invalid"))).isEqualTo("2026-08-16");
        // The deliberate demonstrations are untouched: B incomplete, C unsupported, neither has payroll declarations.
        for (String email : List.of("employee.b@example.invalid", "employee.c@example.invalid")) {
            UUID id = employee(email);
            for (String t : List.of("employee_work_jurisdiction", "employee_tax_declaration", "employee_contribution_history")) {
                assertThat(count("select count(*) from " + t + " where employee_id = ?", id)).as(t + " for " + email).isZero();
            }
        }
        // Two separate approved unpaid working days in August (WE-P02).
        UUID unpaid = employee("demo.unpaid3100@example.invalid");
        assertThat(DEMO_OWNER.queryForList("select start_date::text from leave_request where employee_id = ? and status = 'APPROVED' and leave_type = 'UNPAID' order by start_date", String.class, unpaid))
                .containsExactly("2026-08-10", "2026-08-12");
        // The overtime case needs the Complete calendar, which the Admin completes through the normal flow (not the seeder): reported, not forced.
        assertThat(report.steps()).anyMatch((s) -> s.name().startsWith("WE-02 approved overtime") && s.result() == Result.SKIPPED && s.detail().contains("Complete"));
        assertThat(count("select count(*) from overtime_entry")).isZero();
        // No invented calendar, glossary or documents.
        assertThat(count("select count(*) from holiday where holiday_type <> 'STATUTORY_SUBSTITUTE'")).isEqualTo(12);
        assertThat(count("select count(*) from holiday where holiday_type = 'MANDATORY'")).isEqualTo(5);
        assertThat(count("select count(*) from holiday where holiday_type = 'SELECTED_SIX'")).isEqualTo(6);
        assertThat(count("select count(*) from holiday where holiday_type = 'ADDITIONAL_FEDERAL' and holiday_date = '2026-03-20'")).isEqualTo(1);
        assertThat(count("select count(*) from holiday where holiday_type = 'STATUTORY_SUBSTITUTE' and holiday_date = '2026-06-02'")).isEqualTo(1);
        assertThat(count("select count(*) from holiday where name = 'Thaipusam'")).isZero();
        assertThat(count("select count(*) from holiday_calendar_year where status = 'COMPLETE' or notice_declared_at is not null")).isZero();
        assertThat(count("select count(*) from payslip_glossary_version")).isZero();
        assertThat(count("select count(*) from payslip_document")).isZero();
        // Every plan account can sign in with the generated password, which is only in the dedicated file.
        List<String> lines = Files.readAllLines(planCreds());
        assertThat(lines).anyMatch((l) -> l.contains("demo.full2600@example.invalid"));
        assertThat(lines.stream().filter((l) -> !l.startsWith("#")).count()).isEqualTo(6);
    }

    @Test
    void aSecondApplyChangesNothingAndTheCredentialsFileIsNeverRewritten() throws Exception {
        applyAll();
        byte[] planBefore = Files.readAllBytes(planCreds());
        byte[] baseBefore = Files.readAllBytes(baseCreds());
        Map<String, Set<String>> after1 = snapshot();
        long audits1 = count("select count(*) from audit_event");

        base.seed(baseCreds(), false);
        Report second = plan.apply(planCreds());
        assertThat(snapshot()).isEqualTo(after1);                                       // byte-for-byte identical rows in every table
        assertThat(count("select count(*) from audit_event")).isEqualTo(audits1);
        assertThat(second.count(Result.CREATED)).isZero();
        assertThat(Files.readAllBytes(planCreds())).isEqualTo(planBefore);
        assertThat(Files.readAllBytes(baseCreds())).isEqualTo(baseBefore);
    }

    @Test
    void anExistingCredentialsFileIsNeverOverwrittenAndAMismatchChangesNothing() throws Exception {
        base.seed(baseCreds(), false);
        Map<String, Set<String>> before = snapshot();
        long audits = count("select count(*) from audit_event");
        // A file that is not the plan's (incomplete): refused, untouched, and no account or fixture row was created.
        Files.writeString(planCreds(), "# someone else's file\nEMPLOYEE | other@example.invalid | not-a-real-secret\n", StandardCharsets.UTF_8);
        byte[] foreign = Files.readAllBytes(planCreds());
        IllegalStateException incomplete = assertThrows(IllegalStateException.class, () -> plan.apply(planCreds()));
        assertThat(incomplete.getMessage()).contains("incomplete").contains("not overwritten");
        assertThat(Files.readAllBytes(planCreds())).isEqualTo(foreign);
        assertThat(snapshot()).isEqualTo(before);
        assertThat(count("select count(*) from audit_event")).isEqualTo(audits);
        // Accounts exist but the file is gone: refused, nothing written.
        Files.delete(planCreds());
        plan.apply(planCreds());                                                      // creates accounts and a new file
        byte[] written = Files.readAllBytes(planCreds());
        Files.delete(planCreds());
        Map<String, Set<String>> afterCreate = snapshot();
        IllegalStateException missing = assertThrows(IllegalStateException.class, () -> plan.apply(planCreds()));
        assertThat(missing.getMessage()).contains("cannot be recovered");
        assertThat(planCreds()).doesNotExist();
        assertThat(snapshot()).isEqualTo(afterCreate);
        // A complete file with the wrong passwords: refused and the file is untouched.
        String wrong = new String(written, StandardCharsets.UTF_8).replaceAll("\\| ([^|\\s]+)$", "| wrong-wrong-wrong");
        Files.writeString(planCreds(), wrong.replaceAll("(?m)\\| [^|\\n]+$", "| 0000000000000000wrong"), StandardCharsets.UTF_8);
        byte[] mismatched = Files.readAllBytes(planCreds());
        IllegalStateException mismatch = assertThrows(IllegalStateException.class, () -> plan.apply(planCreds()));
        assertThat(mismatch.getMessage()).contains("does not match").contains("not overwritten");
        assertThat(Files.readAllBytes(planCreds())).isEqualTo(mismatched);
        assertThat(snapshot()).isEqualTo(afterCreate);
    }

    @Test
    void reproducesTheReviewedJanuaryFiguresThroughTheRealRunEngine() throws Exception {
        applyAll();
        UUID officerUser = DEMO_OWNER.queryForObject("select id from user_identity where email = 'officer@example.invalid'", UUID.class);
        Actor officer = Actor.user(officerUser, "PAYROLL_OFFICER");
        runs.prepare("2026-01", LocalDate.of(2026, 1, 30), officerUser, officer, "demo-prepare");
        runs.calculate("2026-01", officerUser, officer, "demo-calculate");

        // WE-01: RM2,600 in January (and the overtime-case employee, whose approved overtime is not seeded, so the same figures).
        for (String email : List.of("demo.full2600@example.invalid", "demo.overtime2600@example.invalid")) {
            assertFigures(email, "2600.00", "2600.00", "286.00", "12.75", "5.10", "0.00", "2296.15", "338.00", "44.65", "5.10");
        }
        // WE-04: RM5,500 in January with the PCB of 152.50.
        assertFigures("demo.full5500@example.invalid", "5500.00", "5500.00", "605.00", "27.25", "10.90", "152.50", "4704.35", "660.00", "95.35", "10.90");
        // The leaver is still employed all of January, and the joiner has not joined yet.
        assertThat(DEMO_OWNER.queryForObject("select basic.amount::text from payroll_component_line basic join payroll_employee_result r on r.id = basic.result_id "
                + "where r.employee_id = ? and basic.code = 'BASIC_PAYABLE'", String.class, employee("demo.leaver3100@example.invalid"))).isEqualTo("3100.00");
        assertThat(count("select count(*) from payroll_employee_result where employee_id = ?", employee("demo.joiner3100@example.invalid"))).isZero();
    }

    void assertFigures(String email, String basic, String gross, String epf, String socso, String eis, String pcb, String net,
                       String erEpf, String erSocso, String erEis) {
        UUID id = employee(email);
        assertThat(DEMO_OWNER.queryForObject("select status from payroll_employee_result where employee_id = ?", String.class, id)).isEqualTo("INCLUDED");
        Map<String, String> v = new LinkedHashMap<>();
        for (Map<String, Object> r : DEMO_OWNER.queryForList("select l.code || ':' || l.side as k, l.amount::text as a from payroll_component_line l "
                + "join payroll_employee_result r on r.id = l.result_id where r.employee_id = ?", id)) {
            v.put((String) r.get("k"), (String) r.get("a"));
        }
        assertThat(v).containsEntry("BASIC_PAYABLE:EARNING", basic).containsEntry("EPF:EMPLOYEE", epf).containsEntry("SOCSO:EMPLOYEE", socso)
                .containsEntry("EIS:EMPLOYEE", eis).containsEntry("PCB:EMPLOYEE", pcb).containsEntry("EPF:EMPLOYER", erEpf)
                .containsEntry("SOCSO:EMPLOYER", erSocso).containsEntry("EIS:EMPLOYER", erEis);
        assertThat(DEMO_OWNER.queryForObject("select gross::text from payroll_employee_result where employee_id = ?", String.class, id)).isEqualTo(gross);
        assertThat(DEMO_OWNER.queryForObject("select net_pay::text from payroll_employee_result where employee_id = ?", String.class, id)).isEqualTo(net);
    }

    @Test
    void reproducesTheReviewedAugustBasicPayFiguresThroughTheRealSourceReader() throws Exception {
        applyAll();
        clock.set(Instant.parse("2026-08-20T04:00:00Z"));
        YearMonth august = YearMonth.of(2026, 8);
        Map<String, String> expected = Map.of(
                "demo.joiner3100@example.invalid", "1600.00",     // WE-P01: joins 16 August, 16 eligible calendar days
                "demo.unpaid3100@example.invalid", "2900.00",     // WE-P02: two separate approved unpaid working days
                "demo.leaver3100@example.invalid", "1600.00");    // WE-P03: last working day 16 August
        for (var e : expected.entrySet()) {
            var result = EmployeeMonthCalculator.calculate(catalog.rules(), reader.read(employee(e.getKey()), august, YearToDate.NONE));
            assertThat(result).as(e.getKey()).isInstanceOf(EmployeeMonthCalculator.Supported.class);
            assertThat(((EmployeeMonthCalculator.Supported) result).basicPay().basicPayable().toPlainString()).as(e.getKey()).isEqualTo(e.getValue());
        }
    }

    // ---- existing accounts must match the complete specification, not just the credentials

    @org.junit.jupiter.api.AfterEach
    void dropInjectedConstraints() {
        DEMO_OWNER.execute("ALTER TABLE audit_event DROP CONSTRAINT IF EXISTS ck_test_block");
    }

    String emp(String email) {
        return "(select employee_id from user_identity where email = '" + email + "')";
    }

    void assertRefusedUnchanged(String label, String email, String field, byte[] credentials) throws Exception {
        Map<String, Set<String>> before = snapshot();
        long audits = count("select count(*) from audit_event");
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> plan.apply(planCreds()), label);
        assertThat(e.getMessage()).as(label).contains("do not match the demo plan specification").contains(email).contains(field).contains("Nothing was changed");
        assertThat(snapshot()).as(label + ": tables").isEqualTo(before);
        assertThat(count("select count(*) from audit_event")).as(label + ": audit").isEqualTo(audits);
        assertThat(Files.readAllBytes(planCreds())).as(label + ": credentials").isEqualTo(credentials);
        // The fixtures were not run either: the rows removed below were not put back.
        assertThat(count("select count(*) from company_payroll_settings")).as(label + ": fixtures not run").isZero();
        assertThat(count("select count(*) from holiday")).as(label + ": calendar not touched").isZero();
    }

    @Test
    void matchingCredentialsDoNotMakeAMismatchedProfileAcceptable() throws Exception {
        applyAll();
        byte[] credentials = Files.readAllBytes(planCreds());
        // Remove what the fixtures created, so any write made before the refusal would be visible.
        DEMO_OWNER.execute("TRUNCATE company_payroll_settings, company_forfeiture_policy, holiday, holiday_calendar_year CASCADE");
        String full = "demo.full2600@example.invalid";
        String leaver = "demo.leaver3100@example.invalid";
        Object[][] mutations = {
                {"name", full, "name", "update employee set full_name = 'Someone Else' where id = " + emp(full), "update employee set full_name = 'Demo Full-Year RM2600' where id = " + emp(full)},
                {"identity number", full, "identity number", "update employee set identity_number = '000000999999' where id = " + emp(full), "update employee set identity_number = '000000100001' where id = " + emp(full)},
                {"date of birth", full, "date of birth", "update employee set date_of_birth = '1991-01-15' where id = " + emp(full), "update employee set date_of_birth = '1990-01-15' where id = " + emp(full)},
                {"join date", full, "join date", "update employee set join_date = '2025-01-07' where id = " + emp(full), "update employee set join_date = '2025-01-06' where id = " + emp(full)},
                {"last working day set", full, "last working day", "update employee set last_working_day = '2026-12-31' where id = " + emp(full), "update employee set last_working_day = null where id = " + emp(full)},
                {"last working day cleared", leaver, "last working day", "update employee set last_working_day = null where id = " + emp(leaver), "update employee set last_working_day = '2026-08-16' where id = " + emp(leaver)},
        };
        for (Object[] m : mutations) {
            DEMO_OWNER.execute((String) m[3]);
            assertRefusedUnchanged((String) m[0], (String) m[1], (String) m[2], credentials);
            DEMO_OWNER.execute((String) m[4]);
        }
        // (The role cannot be varied here: the schema allows one Officer and an Admin has no employee, so no other valid role exists for a plan account.)
        // With everything restored the same file and the same call are accepted again.
        plan.apply(planCreds());
        assertThat(count("select count(*) from company_payroll_settings")).isEqualTo(1);
        // A second salary version (the specification has exactly one, from the join month).
        DEMO_OWNER.execute("TRUNCATE company_payroll_settings, company_forfeiture_policy, holiday, holiday_calendar_year CASCADE");
        DEMO_OWNER.update("insert into salary_version (id, employee_id, effective_from, monthly_basic_salary, reason, created_at) "
                + "values (gen_random_uuid(), " + emp(full) + ", '2026-03-01', 2700.00, 'owner change', now())");
        assertRefusedUnchanged("salary version", full, "salary version", credentials);
    }

    // ---- each service-driven case is atomic

    @Test
    void aFailureAfterTheFirstUnpaidLeaveDayRollsBackTheWholeCase() throws Exception {
        base.seed(baseCreds(), false);
        // The second day's submission audit row is refused, after the first day was submitted and approved.
        DEMO_OWNER.execute("ALTER TABLE audit_event ADD CONSTRAINT ck_test_block CHECK (NOT (action = 'LEAVE_SUBMITTED' AND summary::text LIKE '%2026-08-12%'))");
        Report report = plan.apply(planCreds());
        var step = report.steps().stream().filter((x) -> x.name().startsWith("WE-P02 unpaid leave")).findFirst().orElseThrow();
        assertThat(step.result()).isEqualTo(Result.SKIPPED);
        assertThat(step.detail()).contains("rolled back");
        UUID unpaid = employee("demo.unpaid3100@example.invalid");
        assertThat(count("select count(*) from leave_request where employee_id = ?", unpaid)).isZero();             // not one day left behind
        assertThat(count("select count(*) from audit_event where action like 'LEAVE_%'")).isZero();
        assertThat(count("select count(*) from notification where event_type like 'LEAVE_%'")).isZero();
        assertThat(count("select count(*) from leave_request_month")).isZero();
        // The rest of the plan was not affected by the skipped case, and a retry once the cause is gone completes it.
        assertThat(count("select count(*) from employee_tax_declaration where employee_id = ?", unpaid)).isEqualTo(1);
        DEMO_OWNER.execute("ALTER TABLE audit_event DROP CONSTRAINT ck_test_block");
        Report retry = plan.apply(planCreds());
        assertThat(retry.steps()).anyMatch((x) -> x.name().startsWith("WE-P02 unpaid leave") && x.result() == Result.CREATED);
        assertThat(count("select count(*) from leave_request where employee_id = ? and status = 'APPROVED'", unpaid)).isEqualTo(2);
    }

    @Test
    void aFailedOvertimeApprovalNeverLeavesThePendingEntryBehind() throws Exception {
        base.seed(baseCreds(), false);
        // A Complete calendar (set directly here, as the owner's later completion would) lets the submission succeed.
        UUID admin = DEMO_OWNER.queryForObject("select id from user_identity where role = 'ADMIN'", UUID.class);
        DEMO_OWNER.update("insert into holiday_calendar_year (calendar_year, status, completed_by, completed_at, jurisdiction, notice_declared_by, notice_declared_at, "
                + "completion_rules_version, version, updated_at) values (2026, 'COMPLETE', ?, now(), 'SELANGOR', ?, now(), 1, 0, now())", admin, admin);
        DEMO_OWNER.execute("ALTER TABLE audit_event ADD CONSTRAINT ck_test_block CHECK (action <> 'OVERTIME_APPROVED')");
        Report report = plan.apply(planCreds());
        var step = report.steps().stream().filter((x) -> x.name().startsWith("WE-02 approved overtime")).findFirst().orElseThrow();
        assertThat(step.result()).isEqualTo(Result.SKIPPED);
        assertThat(step.detail()).contains("rolled back");
        assertThat(count("select count(*) from overtime_entry")).isZero();                                      // no pending entry
        assertThat(count("select count(*) from audit_event where action like 'OVERTIME_%'")).isZero();
        assertThat(count("select count(*) from notification where event_type like 'OVERTIME_%'")).isZero();
        // Once the cause is gone the same plan completes the case.
        DEMO_OWNER.execute("ALTER TABLE audit_event DROP CONSTRAINT ck_test_block");
        Report retry = plan.apply(planCreds());
        assertThat(retry.steps()).anyMatch((x) -> x.name().startsWith("WE-02 approved overtime") && x.result() == Result.CREATED);
        assertThat(DEMO_OWNER.queryForObject("select status from overtime_entry", String.class)).isEqualTo("APPROVED");
    }

    // ---- the guarded reconciliation of the first fixture calendar

    @Autowired HolidayService holidayService;
    @Autowired org.springframework.test.web.servlet.MockMvc http;

    /** The calendar the first fixture dataset seeded, with the audit provenance it left. */
    void seedOldFixtureCalendar(String actorLabel) {
        var actor = com.portfolio.hrpayroll.audit.Actor.system(actorLabel);
        holidayService.create(LocalDate.of(2026, 2, 1), "Thaipusam", com.portfolio.hrpayroll.leave.HolidayType.SELECTED_SIX, null, actor);
        holidayService.create(LocalDate.of(2026, 5, 31), "Wesak Day", com.portfolio.hrpayroll.leave.HolidayType.SELECTED_SIX, null, actor);
        holidayService.create(LocalDate.of(2026, 6, 1), "Yang di-Pertuan Agong's Birthday", com.portfolio.hrpayroll.leave.HolidayType.MANDATORY,
                com.portfolio.hrpayroll.leave.MandatoryKind.AGONG_BIRTHDAY, actor);
        for (String d : List.of("2026-02-01", "2026-05-31", "2026-06-01")) {
            DEMO_OWNER.update("insert into audit_event (id, occurred_at, actor_user_id, actor_label, action, target_type, target_id, summary) "
                    + "values (gen_random_uuid(), now(), null, ?, 'FIXTURE_HOLIDAY_SEEDED', 'HOLIDAY', ?, '{}'::jsonb)", actorLabel,
                    java.util.UUID.nameUUIDFromBytes(("payroll-fixture:holiday-" + d).getBytes(StandardCharsets.UTF_8)));
        }
    }

    Map<String, UUID> idsByName() {
        Map<String, UUID> m = new LinkedHashMap<>();
        for (Map<String, Object> r : DEMO_OWNER.queryForList("select name, id from holiday")) m.put((String) r.get("name"), (UUID) r.get("id"));
        return m;
    }

    @Test
    void theObsoleteThaipusamPairIsReconciledAndTheApprovedCalendarIsSeeded() throws Exception {
        base.seed(baseCreds(), false);
        seedOldFixtureCalendar("PAYROLL_FIXTURE_SEED");
        assertThat(count("select count(*) from holiday")).isEqualTo(5);                     // Thaipusam + replacement, Wesak + replacement, Agong
        Map<String, UUID> before = idsByName();

        Report report = plan.apply(planCreds());
        assertThat(report.steps()).anyMatch((s) -> s.name().equals("calendar reconciliation") && s.result() == Result.CREATED);
        assertThat(count("select count(*) from holiday where name ilike 'Thaipusam%'")).isZero();                  // the origin and its derived replacement are gone
        assertThat(count("select count(*) from holiday where holiday_type <> 'STATUTORY_SUBSTITUTE'")).isEqualTo(12);
        assertThat(count("select count(*) from holiday where holiday_type = 'STATUTORY_SUBSTITUTE' and holiday_date = '2026-06-02'")).isEqualTo(1);
        assertThat(count("select count(*) from holiday where holiday_type = 'STATUTORY_SUBSTITUTE'")).isEqualTo(1);
        // Wesak, its replacement and the Agong's Birthday were neither deleted nor recreated.
        Map<String, UUID> after = idsByName();
        for (String kept : List.of("Wesak Day", "Wesak Day (replacement)", "Yang di-Pertuan Agong's Birthday")) assertThat(after.get(kept)).as(kept).isEqualTo(before.get(kept));
        // The removal went through the normal service and is audited, with one reconciliation record.
        assertThat(count("select count(*) from audit_event where action = 'HOLIDAY_REMOVED' and summary->>'name' = 'Thaipusam'")).isEqualTo(1);
        assertThat(count("select count(*) from audit_event where action = 'HOLIDAY_REPLACEMENT_REMOVED' and summary->>'date' = '2026-02-02'")).isEqualTo(1);
        assertThat(count("select count(*) from audit_event where action = 'DEMO_CALENDAR_RECONCILED' and actor_label = 'PAYROLL_DEMO_PLAN'")).isEqualTo(1);
        // The year is still Draft with no notice: only the Admin completes it.
        assertThat(count("select count(*) from holiday_calendar_year where status = 'COMPLETE' or notice_declared_at is not null")).isZero();
        // A second apply changes nothing.
        Map<String, Set<String>> state = snapshot();
        long audits = count("select count(*) from audit_event");
        Report second = plan.apply(planCreds());
        assertThat(snapshot()).isEqualTo(state);
        assertThat(count("select count(*) from audit_event")).isEqualTo(audits);
        assertThat(second.count(Result.CREATED)).isZero();
    }

    @Test
    void theReconciliationRefusesAnyUnexpectedRowAndChangesNothing() throws Exception {
        record Scenario(String label, Runnable build) {}
        List<Scenario> scenarios = List.of(
                new Scenario("an owner holiday exists", () -> {
                    seedOldFixtureCalendar("PAYROLL_FIXTURE_SEED");
                    DEMO_OWNER.update("insert into holiday (id, holiday_date, name, holiday_type, mandatory_kind, version, created_at, updated_at) "
                            + "values (gen_random_uuid(), '2026-03-03', 'Owner Company Day', 'OPTIONAL_COMPANY_PAID', null, 0, now(), now())");
                }),
                new Scenario("the Thaipusam row was changed", () -> {
                    seedOldFixtureCalendar("PAYROLL_FIXTURE_SEED");
                    DEMO_OWNER.update("update holiday set holiday_type = 'OPTIONAL_COMPANY_PAID' where name = 'Thaipusam'");
                }),
                new Scenario("the Thaipusam rows lack the fixture's provenance", () -> seedOldFixtureCalendar("SOMEONE_ELSE")),
                new Scenario("the Thaipusam replacement was moved", () -> {
                    seedOldFixtureCalendar("PAYROLL_FIXTURE_SEED");
                    DEMO_OWNER.update("update holiday set holiday_date = '2026-02-03', version = 1 where name = 'Thaipusam (replacement)'");
                }),
                new Scenario("an approved row has another type", () -> {
                    seedOldFixtureCalendar("PAYROLL_FIXTURE_SEED");
                    DEMO_OWNER.update("update holiday set holiday_type = 'MANDATORY', mandatory_kind = 'NATIONAL_DAY' where name = 'Wesak Day'");
                }),
                new Scenario("the Wesak replacement is missing", () -> {
                    seedOldFixtureCalendar("PAYROLL_FIXTURE_SEED");
                    DEMO_OWNER.update("delete from holiday where name = 'Wesak Day (replacement)'");
                }),
                new Scenario("the Wesak replacement was moved to another date", () -> {
                    seedOldFixtureCalendar("PAYROLL_FIXTURE_SEED");
                    DEMO_OWNER.update("update holiday set holiday_date = '2026-06-03' where name = 'Wesak Day (replacement)'");
                }),
                new Scenario("the Wesak replacement has another reason", () -> {
                    seedOldFixtureCalendar("PAYROLL_FIXTURE_SEED");
                    DEMO_OWNER.update("update holiday set replacement_reason = 'OVERLAP' where name = 'Wesak Day (replacement)'");
                }),
                new Scenario("the Wesak replacement was renamed", () -> {
                    seedOldFixtureCalendar("PAYROLL_FIXTURE_SEED");
                    DEMO_OWNER.update("update holiday set name = 'Wesak Day (substitute)' where name = 'Wesak Day (replacement)'");
                }),
                new Scenario("the Wesak replacement is not in its original version", () -> {
                    seedOldFixtureCalendar("PAYROLL_FIXTURE_SEED");
                    DEMO_OWNER.update("update holiday set version = 5 where name = 'Wesak Day (replacement)'");
                }),
                new Scenario("an extra replacement references an approved origin", () -> {
                    seedOldFixtureCalendar("PAYROLL_FIXTURE_SEED");
                    DEMO_OWNER.update("insert into holiday (id, holiday_date, name, holiday_type, mandatory_kind, replaces_holiday_id, replacement_reason, version, created_at, updated_at) "
                            + "values (gen_random_uuid(), '2026-06-03', 'Agong Birthday (replacement)', 'STATUTORY_SUBSTITUTE', null, "
                            + "(select id from holiday where name = 'Yang di-Pertuan Agong''s Birthday'), 'OVERLAP', 0, now(), now())");
                }),
                new Scenario("the calendar is Complete", () -> {
                    seedOldFixtureCalendar("PAYROLL_FIXTURE_SEED");
                    UUID admin = DEMO_OWNER.queryForObject("select id from user_identity where role = 'ADMIN'", UUID.class);
                    DEMO_OWNER.update("insert into holiday_calendar_year (calendar_year, status, completed_by, completed_at, jurisdiction, notice_declared_by, notice_declared_at, "
                            + "completion_rules_version, version, updated_at) values (2026, 'COMPLETE', ?, now(), 'SELANGOR', ?, now(), 1, 0, now())", admin, admin);
                }));
        for (Scenario sc : scenarios) {
            freshDemoDatabase();
            Files.deleteIfExists(planCreds());
            base.seed(baseCreds(), false);
            sc.build().run();
            Map<String, Set<String>> before = snapshot();
            long audits = count("select count(*) from audit_event");
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> plan.apply(planCreds()), sc.label());
            assertThat(e.getMessage()).as(sc.label()).contains("calendar reconciliation refused").contains("Nothing was changed");
            assertThat(snapshot()).as(sc.label() + ": tables").isEqualTo(before);
            assertThat(count("select count(*) from audit_event")).as(sc.label() + ": audit").isEqualTo(audits);
            assertThat(planCreds()).as(sc.label() + ": no credentials file written").doesNotExist();
        }
    }

    @Test
    void afterReconciliationTheAdminCompletesTheCalendarThroughTheApiAndARerunSeedsTheOvertimeCase() throws Exception {
        base.seed(baseCreds(), false);
        seedOldFixtureCalendar("PAYROLL_FIXTURE_SEED");
        Report first = plan.apply(planCreds());
        assertThat(first.steps()).anyMatch((s) -> s.name().startsWith("WE-02 approved overtime") && s.result() == Result.SKIPPED);
        assertThat(count("select count(*) from overtime_entry")).isZero();

        String adminPassword = Files.readAllLines(baseCreds()).stream().filter((l) -> l.startsWith("ADMIN")).findFirst().orElseThrow().split(" \\| ")[2];
        String token = bearer(login("admin@example.invalid", adminPassword));
        var response = http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/leave/calendar-years/2026/complete")
                .header("Authorization", token).contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{\"noticeConfirmed\":true}")).andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        assertThat(count("select count(*) from audit_event where action = 'CALENDAR_YEAR_COMPLETED' and actor_label = 'ADMIN'")).isEqualTo(1);

        Report rerun = plan.apply(planCreds());
        assertThat(rerun.steps()).anyMatch((s) -> s.name().startsWith("WE-02 approved overtime") && s.result() == Result.CREATED);
        assertThat(DEMO_OWNER.queryForObject("select status from overtime_entry", String.class)).isEqualTo("APPROVED");
        assertThat(count("select count(*) from holiday where name = 'Thaipusam'")).isZero();      // the Complete year was not touched again
    }
}
