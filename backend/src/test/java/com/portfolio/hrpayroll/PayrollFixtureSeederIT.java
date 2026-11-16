package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.leave.HolidayService;
import com.portfolio.hrpayroll.seed.LocalSeeder;
import com.portfolio.hrpayroll.seed.PayrollFixtureSeeder;
import com.portfolio.hrpayroll.seed.PayrollFixtureSeeder.Report;
import com.portfolio.hrpayroll.seed.PayrollFixtureSeeder.Result;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * The separate payroll fixture seeder: insert-if-missing, independently idempotent, audited, unable to change an existing row,
 * and never completing the calendar. The base {@link LocalSeeder} is used as it is, and is not modified.
 */
class PayrollFixtureSeederIT extends IntegrationTestBase {
    static final List<String> TABLES = List.of("company_payroll_settings", "company_forfeiture_policy", "employee_work_jurisdiction",
            "employee_tax_declaration", "employee_contribution_history", "holiday", "holiday_calendar_year", "payslip_glossary_version",
            "employee", "user_identity", "salary_version");

    @Autowired LocalSeeder base;
    @Autowired PayrollFixtureSeeder fixtures;
    @TempDir Path dir;

    Path creds() {
        return dir.resolve("seed-credentials.txt");
    }

    void baseSeed() throws Exception {
        base.seed(creds(), false);
    }

    Set<String> rows(String table) {
        return new TreeSet<>(OWNER_JDBC.queryForList("select t::text from " + table + " t", String.class));
    }

    Map<String, Set<String>> snapshot() {
        Map<String, Set<String>> m = new LinkedHashMap<>();
        for (String t : TABLES) m.put(t, rows(t));
        return m;
    }

    long count(String sql, Object... args) {
        return OWNER_JDBC.queryForObject(sql, Long.class, args);
    }

    UUID employee(String email) {
        return OWNER_JDBC.queryForObject("select employee_id from user_identity where email = ?", UUID.class, email);
    }

    long auditCount(String like) {
        return count("select count(*) from audit_event where action like ?", like);
    }

    @Test
    void aFreshRunSeedsOnlyTheSupportedPartsAndLeavesBAndCAlone() throws Exception {
        baseSeed();
        Report report = fixtures.seed();
        assertThat(report.count(Result.CREATED)).isGreaterThanOrEqualTo(11);

        assertThat(count("select count(*) from company_payroll_settings where employer_name = 'Example Sdn Bhd (synthetic)' and work_jurisdiction = 'SELANGOR' and payroll_year = 2026")).isEqualTo(1);
        assertThat(count("select count(*) from company_forfeiture_policy where policy_year = 2026 and applies = false")).isEqualTo(1);
        for (String email : List.of("officer@example.invalid", "employee.a@example.invalid")) {
            UUID e = employee(email);
            assertThat(count("select count(*) from employee_work_jurisdiction where employee_id = ? and jurisdiction = 'SELANGOR' and effective_from >= date '2026-01-01'", e)).isEqualTo(1);
            assertThat(count("select count(*) from employee_tax_declaration where employee_id = ? and tax_residency = 'RESIDENT' and category_1 = 'YES' "
                    + "and prior_employer_income = 'NO' and tp1_optional_claims = 'NO' and zakat = 'NO' and disability = 'NO' and dependants = 'NO' "
                    + "and benefits_in_kind = 'NO' and living_accommodation = 'NO' and additional_remuneration = 'NO' and special_tax_regime = 'NO'", e)).isEqualTo(1);
            assertThat(count("select count(*) from employee_contribution_history where employee_id = ? and first_contribution_date is not null", e)).isEqualTo(2);
        }
        // Employee B (incomplete) and Employee C (unsupported) get nothing.
        for (String email : List.of("employee.b@example.invalid", "employee.c@example.invalid")) {
            UUID e = employee(email);
            for (String table : List.of("employee_work_jurisdiction", "employee_tax_declaration", "employee_contribution_history")) {
                assertThat(count("select count(*) from " + table + " where employee_id = ?", e)).as(table + " for " + email).isZero();
            }
        }
        // The approved synthetic-demo calendar as Draft rows; the calendar is not Complete and no notice was declared.
        assertApprovedCalendar();
        assertThat(count("select count(*) from holiday_calendar_year where calendar_year = 2026 and (status = 'COMPLETE' or notice_declared_at is not null)")).isZero();
        // No glossary, no payslip document and no separate demo database were created.
        assertThat(count("select count(*) from payslip_glossary_version")).isZero();
        assertThat(count("select count(*) from payslip_document")).isZero();
        // Every seeded part is audited under the fixture actor.
        assertThat(auditCount("FIXTURE_SETTINGS_SEEDED")).isEqualTo(1);
        assertThat(auditCount("FIXTURE_FORFEITURE_POLICY_SEEDED")).isEqualTo(1);
        assertThat(auditCount("FIXTURE_WORK_JURISDICTION_SEEDED")).isEqualTo(2);
        assertThat(auditCount("FIXTURE_TAX_DECLARATION_SEEDED")).isEqualTo(2);
        assertThat(auditCount("FIXTURE_CONTRIBUTION_HISTORY_SEEDED")).isEqualTo(4);
        assertThat(auditCount("FIXTURE_HOLIDAY_SEEDED")).isEqualTo(12);
        assertThat(count("select count(*) from audit_event where action like 'FIXTURE_%' and actor_label <> 'PAYROLL_FIXTURE_SEED'")).isZero();
        // The report is honest about what was not done.
        assertThat(report.steps()).anyMatch((s) -> s.name().equals("glossary") && s.result() == Result.SKIPPED);
        assertThat(report.steps()).anyMatch((s) -> s.name().equals("demo database") && s.result() == Result.SKIPPED);
        assertThat(report.steps()).anyMatch((s) -> s.name().equals("2026 calendar") && s.detail().contains("approved synthetic-demo") && s.detail().contains("not an assurance"));
    }

    @Test
    void holidaysInAnotherYearAreUntouchedAndDoNotPreventTheEvidenceBackedRows() throws Exception {
        baseSeed();
        // The owner's rows in other years (the holiday table has no year column of its own; the date decides).
        OWNER_JDBC.update("insert into holiday (id, holiday_date, name, holiday_type, mandatory_kind, version, created_at, updated_at) "
                + "values (gen_random_uuid(), '2025-03-03', 'Owner 2025 Day', 'OPTIONAL_COMPANY_PAID', null, 0, now(), now()), "
                + "(gen_random_uuid(), '2027-04-05', 'Owner 2027 Day', 'OPTIONAL_COMPANY_PAID', null, 0, now(), now())");
        Set<String> otherYears = new TreeSet<>(OWNER_JDBC.queryForList(
                "select t::text from holiday t where holiday_date not between '2026-01-01' and '2026-12-31'", String.class));
        assertThat(otherYears).hasSize(2);

        Report report = fixtures.seed();
        assertThat(report.steps()).anyMatch((s) -> s.name().equals("2026 calendar") && s.result() == Result.CREATED);
        assertThat(count("select count(*) from holiday where holiday_date between '2026-01-01' and '2026-12-31' and holiday_type <> 'STATUTORY_SUBSTITUTE'")).isEqualTo(12);
        assertThat(count("select count(*) from holiday where holiday_date = '2026-06-01' and holiday_type = 'MANDATORY'")).isEqualTo(1);
        assertThat(new TreeSet<>(OWNER_JDBC.queryForList("select t::text from holiday t where holiday_date not between '2026-01-01' and '2026-12-31'", String.class)))
                .isEqualTo(otherYears);                                                       // the other years' rows are byte-identical
        // A second run still changes nothing.
        Map<String, Set<String>> after = snapshot();
        fixtures.seed();
        assertThat(snapshot()).isEqualTo(after);
    }

    @Test
    void aSecondRunChangesNothingAndTheCredentialsFileIsUntouched() throws Exception {
        baseSeed();
        byte[] credentialsBefore = Files.readAllBytes(creds());
        fixtures.seed();
        Map<String, Set<String>> after1 = snapshot();
        long audits1 = count("select count(*) from audit_event");
        long fixtureAudits1 = auditCount("FIXTURE_%");

        Report second = fixtures.seed();
        assertThat(snapshot()).isEqualTo(after1);                                      // byte-for-byte identical rows in every table
        assertThat(count("select count(*) from audit_event")).isEqualTo(audits1);
        assertThat(auditCount("FIXTURE_%")).isEqualTo(fixtureAudits1);
        assertThat(second.count(Result.CREATED)).isZero();
        assertThat(Files.readAllBytes(creds())).isEqualTo(credentialsBefore);
    }

    @Test
    void existingOwnerRowsAreNeverChangedAndEveryStepIsIndependent() throws Exception {
        baseSeed();
        UUID admin = OWNER_JDBC.queryForObject("select id from user_identity where role = 'ADMIN'", UUID.class);
        UUID a = employee("employee.a@example.invalid");
        // The owner already has settings (different values), a forfeiture policy that applies, a declaration for A and a holiday.
        OWNER_JDBC.update("insert into company_payroll_settings (id, employer_name, work_jurisdiction, payroll_year, version, created_at, updated_at) "
                + "values (1, 'Owner Company (synthetic)', 'JOHOR', 2026, 3, now(), now())");
        OWNER_JDBC.update("insert into company_forfeiture_policy (policy_year, applies, declared_by, declared_at) values (2026, true, ?, now())", admin);
        OWNER_JDBC.update("insert into employee_tax_declaration (id, employee_id, effective_from, tax_residency, category_1, prior_employer_income, tp1_optional_claims, "
                + "zakat, disability, dependants, benefits_in_kind, living_accommodation, additional_remuneration, special_tax_regime, reason, created_at) "
                + "values (gen_random_uuid(), ?, '2025-02-03', 'RESIDENT', 'NO', 'NO', 'YES', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'owner declaration', now())", a);
        OWNER_JDBC.update("insert into holiday (id, holiday_date, name, holiday_type, mandatory_kind, version, created_at, updated_at) "
                + "values (gen_random_uuid(), '2026-03-03', 'Owner Company Day', 'OPTIONAL_COMPANY_PAID', null, 0, now(), now())");
        Map<String, Set<String>> before = snapshot();

        Report report = fixtures.seed();
        Map<String, Set<String>> after = snapshot();
        // Nothing that existed was altered or removed: every earlier row is still there, character for character.
        for (String table : TABLES) assertThat(after.get(table)).as(table).containsAll(before.get(table));
        // The parts the owner already provided were not touched or supplemented at all.
        for (String table : List.of("company_payroll_settings", "company_forfeiture_policy", "holiday", "holiday_calendar_year")) {
            assertThat(after.get(table)).as(table).isEqualTo(before.get(table));
        }
        assertThat(report.steps()).anyMatch((s) -> s.name().equals("company settings") && s.result() == Result.PRESENT);
        assertThat(report.steps()).anyMatch((s) -> s.name().equals("forfeiture policy") && s.result() == Result.PRESENT);
        assertThat(report.steps()).anyMatch((s) -> s.name().equals("2026 calendar") && s.result() == Result.SKIPPED && s.detail().contains("calendar untouched"));
        // Independence: A keeps only the owner's tax declaration, but the Officer (who had none) was still completed.
        assertThat(count("select count(*) from employee_tax_declaration where employee_id = ?", a)).isEqualTo(1);
        assertThat(count("select count(*) from employee_tax_declaration where employee_id = ?", employee("officer@example.invalid"))).isEqualTo(1);
        assertThat(count("select count(*) from employee_work_jurisdiction where employee_id = ?", a)).isEqualTo(1);
    }

    @Test
    void withoutTheBaseAccountsOnlyWhatCanBeSeededIsAndALaterRunCompletesTheRest() throws Exception {
        Report first = fixtures.seed();
        assertThat(count("select count(*) from company_payroll_settings")).isEqualTo(1);
        assertThat(count("select count(*) from company_forfeiture_policy")).isZero();                     // no Admin yet to record
        assertThat(first.steps()).anyMatch((s) -> s.name().equals("forfeiture policy") && s.result() == Result.SKIPPED);
        assertThat(first.steps()).anyMatch((s) -> s.name().startsWith("declarations for officer") && s.result() == Result.SKIPPED);
        baseSeed();
        Report second = fixtures.seed();
        assertThat(count("select count(*) from company_forfeiture_policy where applies = false")).isEqualTo(1);
        assertThat(count("select count(*) from employee_tax_declaration")).isEqualTo(2);
        assertThat(count("select count(*) from company_payroll_settings")).isEqualTo(1);
        assertThat(second.steps()).anyMatch((s) -> s.name().equals("company settings") && s.result() == Result.PRESENT);
    }

    /** The approved calendar and nothing else: five mandatory (each kind once), six selected, one additional federal day, Wesak's derived 2 June. */
    void assertApprovedCalendar() {
        assertThat(count("select count(*) from holiday where holiday_type <> 'STATUTORY_SUBSTITUTE'")).isEqualTo(12);
        assertThat(count("select count(*) from holiday where holiday_type = 'MANDATORY'")).isEqualTo(5);
        for (String kind : List.of("WORKERS_DAY", "AGONG_BIRTHDAY", "NATIONAL_DAY", "MALAYSIA_DAY", "RULER_OR_FT_DAY")) {
            assertThat(count("select count(*) from holiday where holiday_type = 'MANDATORY' and mandatory_kind = ?", kind)).as(kind).isEqualTo(1);
        }
        for (String d : List.of("2026-05-01", "2026-06-01", "2026-08-31", "2026-09-16", "2026-12-11")) {
            assertThat(count("select count(*) from holiday where holiday_type = 'MANDATORY' and holiday_date = ?::date", d)).as(d).isEqualTo(1);
        }
        assertThat(count("select count(*) from holiday where holiday_type = 'SELECTED_SIX'")).isEqualTo(6);
        for (String d : List.of("2026-02-17", "2026-02-18", "2026-05-31", "2026-06-17", "2026-08-25", "2026-12-25")) {
            assertThat(count("select count(*) from holiday where holiday_type = 'SELECTED_SIX' and holiday_date = ?::date", d)).as(d).isEqualTo(1);
        }
        assertThat(count("select count(*) from holiday where holiday_type = 'ADDITIONAL_FEDERAL' and holiday_date = '2026-03-20'")).isEqualTo(1);
        // 2 June is derived (Wesak, a Sunday, overlapping the mandatory 1 June), never entered; nothing for the excluded days.
        assertThat(count("select count(*) from holiday h join holiday o on o.id = h.replaces_holiday_id where h.holiday_type = 'STATUTORY_SUBSTITUTE' "
                + "and h.holiday_date = '2026-06-02' and o.holiday_date = '2026-05-31' and o.name = 'Wesak Day'")).isEqualTo(1);
        assertThat(count("select count(*) from holiday where holiday_type = 'STATUTORY_SUBSTITUTE'")).isEqualTo(1);
        assertThat(count("select count(*) from holiday where name ilike '%thaipusam%' or name ilike '%raya%' and name not ilike '%additional%' or name ilike '%qurban%' "
                + "or name ilike '%deepavali%' or name ilike '%sukma%' or name ilike '%jubilee%'")).isZero();
        assertThat(count("select count(*) from holiday where holiday_type = 'UNCLASSIFIED'")).isZero();
    }

    @Test
    void theFixtureNeverCompletesTheCalendarButTheAdminCanThroughTheNormalFlow() throws Exception {
        baseSeed();
        fixtures.seed();
        assertThat(count("select count(*) from holiday_calendar_year where calendar_year = 2026 and (status = 'COMPLETE' or notice_declared_at is not null)")).isZero();
        String adminPassword = Files.readAllLines(creds()).stream().filter((l) -> l.startsWith("ADMIN")).findFirst().orElseThrow().split(" \\| ")[2];
        String token = bearer(login("admin@example.invalid", adminPassword));
        // The notice must be confirmed by the Admin: without it the normal flow refuses.
        int refused = mvc.perform(MockMvcRequestBuilders.post("/api/leave/calendar-years/2026/complete").header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON).content("{\"noticeConfirmed\":false}")).andReturn().getResponse().getStatus();
        assertThat(refused).isEqualTo(400);
        assertThat(count("select count(*) from holiday_calendar_year where calendar_year = 2026 and status = 'COMPLETE'")).isZero();
        // With the confirmation the approved dataset satisfies the completion rules (D-60).
        var response = mvc.perform(MockMvcRequestBuilders.post("/api/leave/calendar-years/2026/complete").header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON).content("{\"noticeConfirmed\":true}")).andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        assertThat(count("select count(*) from holiday_calendar_year where calendar_year = 2026 and status = 'COMPLETE' and notice_declared_at is not null")).isEqualTo(1);
        assertThat(auditCount("CALENDAR_YEAR_COMPLETED")).isEqualTo(1);
        // A later fixture run does not touch the Complete year.
        Map<String, Set<String>> after = snapshot();
        assertThat(fixtures.seed().steps()).anyMatch((s) -> s.name().equals("2026 calendar") && s.result() == Result.SKIPPED && s.detail().contains("already Complete"));
        assertThat(snapshot()).isEqualTo(after);
    }

    @Autowired HolidayService holidayService;

    /** The calendar the first fixture dataset seeded (Thaipusam, Wesak, the Agong's Birthday), with its audit provenance. */
    void seedOldFixtureCalendar(String actorLabel) {
        var actor = com.portfolio.hrpayroll.audit.Actor.system(actorLabel);
        holidayService.create(java.time.LocalDate.of(2026, 2, 1), "Thaipusam", com.portfolio.hrpayroll.leave.HolidayType.SELECTED_SIX, null, actor);
        holidayService.create(java.time.LocalDate.of(2026, 5, 31), "Wesak Day", com.portfolio.hrpayroll.leave.HolidayType.SELECTED_SIX, null, actor);
        holidayService.create(java.time.LocalDate.of(2026, 6, 1), "Yang di-Pertuan Agong's Birthday", com.portfolio.hrpayroll.leave.HolidayType.MANDATORY,
                com.portfolio.hrpayroll.leave.MandatoryKind.AGONG_BIRTHDAY, actor);
        for (String d : List.of("2026-02-01", "2026-05-31", "2026-06-01")) {
            OWNER_JDBC.update("insert into audit_event (id, occurred_at, actor_user_id, actor_label, action, target_type, target_id, summary) "
                    + "values (gen_random_uuid(), now(), null, ?, 'FIXTURE_HOLIDAY_SEEDED', 'HOLIDAY', ?, '{}'::jsonb)", actorLabel,
                    UUID.nameUUIDFromBytes(("payroll-fixture:holiday-" + d).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        }
    }

    @Test
    void anOrdinaryDatabaseHoldingTheOldFixtureCalendarIsLeftExactlyAsItIs() throws Exception {
        baseSeed();
        seedOldFixtureCalendar("PAYROLL_FIXTURE_SEED");
        Map<String, Set<String>> before = snapshot();
        Report report = fixtures.seed();
        assertThat(report.steps()).anyMatch((s) -> s.name().equals("2026 calendar") && s.result() == Result.SKIPPED && s.detail().contains("calendar untouched"));
        assertThat(snapshot().get("holiday")).isEqualTo(before.get("holiday"));                    // the obsolete Thaipusam rows stay: nothing is added or removed
        assertThat(snapshot().get("holiday_calendar_year")).isEqualTo(before.get("holiday_calendar_year"));
        assertThat(count("select count(*) from holiday where name = 'Thaipusam'")).isEqualTo(1);
        assertThat(count("select count(*) from holiday where holiday_type <> 'STATUTORY_SUBSTITUTE'")).isEqualTo(3);
    }
}
