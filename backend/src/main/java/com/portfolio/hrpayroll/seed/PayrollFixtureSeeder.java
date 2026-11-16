package com.portfolio.hrpayroll.seed;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.leave.HolidayService;
import com.portfolio.hrpayroll.leave.HolidayType;
import com.portfolio.hrpayroll.leave.MandatoryKind;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The local-only payroll demonstration fixtures (planning section 12.1). Separate from {@link LocalSeeder}, which it neither
 * calls nor changes. Every step is <strong>insert-if-missing</strong>, runs in its own transaction, is audited under the
 * system actor {@code PAYROLL_FIXTURE_SEED}, and never updates or deletes a row that already exists: a row an owner (or an
 * earlier run) put there is left byte-for-byte as it is, and a step whose precondition is not met is skipped and reported
 * rather than forced. Running it again therefore changes nothing.
 *
 * <p>What it seeds, and what it deliberately does not:
 * <ul>
 *   <li>company settings (a synthetic employer in Selangor) and the 2026 forfeiture policy ({@code applies = false}), only
 *       when absent (the forfeiture row records the synthetic Admin as the declarer, because the schema requires one);</li>
 *   <li>for the Payroll Officer and Employee A only: work jurisdiction, a resident category-1 tax declaration with every
 *       exclusion flag {@code NO}, and Act 4 and Act 800 contribution history, each only when the employee has none.
 *       Employee B (incomplete) and Employee C (unsupported) get nothing, on purpose;</li>
 *   <li>the owner-approved synthetic-demo 2026 calendar (planning/PAYROLL_CALENDAR_2026_PROPOSAL.md, "Owner decision"): the five
 *       mandatory holidays, six selected holidays and the additional federal day of 20 March, as Draft rows through the normal
 *       holiday service (the 2 June replacement of Wesak is derived by the existing rules, never entered), and only if the year is
 *       not Complete and holds no 2026 holiday row this fixture did not create. It never makes the annual-notice declaration and
 *       never completes the year: that stays an Admin action through the normal flow. It is a synthetic choice, not an assurance
 *       that it meets the Employment Act for any real employer;</li>
 *   <li>no glossary, no reviewer, no payslip release, and no database creation (the separate demo database is the demo plan's).</li>
 * </ul>
 */
@Component
@Profile("local")
public class PayrollFixtureSeeder {
    static final Actor FIXTURE = Actor.system("PAYROLL_FIXTURE_SEED");
    static final String SOURCE = "planning/PAYROLL_CALENDAR_2026_PROPOSAL.md and planning/sources/holidays-2026/SOURCES.txt";

    /** The only fixture employees, by their local seed e-mail: the Payroll Officer and Employee A. B and C are never touched. */
    static final List<String> SUPPORTED_EMAILS = List.of("officer@example.invalid", "employee.a@example.invalid");

    /** One approved holiday of the synthetic-demo calendar and the basis it is seeded on. */
    record Evidence(LocalDate date, String name, HolidayType type, MandatoryKind kind, String statement) {}

    private static final String OWNER = "owner decision 2026-11-16 (PAYROLL_CALENDAR_2026_PROPOSAL.md)";

    /** The approved calendar. 2 June is deliberately absent: the rules derive it from Wesak overlapping 1 June. */
    static final List<Evidence> HOLIDAYS = List.of(
            new Evidence(LocalDate.of(2026, 2, 17), "Chinese New Year", HolidayType.SELECTED_SIX, null, "selected holiday; E1 federal schedule; " + OWNER),
            new Evidence(LocalDate.of(2026, 2, 18), "Chinese New Year (Day 2)", HolidayType.SELECTED_SIX, null, "selected holiday; E1; " + OWNER),
            new Evidence(LocalDate.of(2026, 3, 20), "Hari Raya Aidilfitri (additional holiday)", HolidayType.ADDITIONAL_FEDERAL, null,
                    "additional federal holiday; P.U.(B) 111/2026 (E2) with E3; " + OWNER),
            new Evidence(LocalDate.of(2026, 5, 1), "Workers' Day", HolidayType.MANDATORY, MandatoryKind.WORKERS_DAY, "mandatory s.60D(1)(a)(iv); E1; " + OWNER),
            new Evidence(LocalDate.of(2026, 5, 31), "Wesak Day", HolidayType.SELECTED_SIX, null, "selected holiday (a Sunday); E1, JTKSM E7; " + OWNER),
            new Evidence(LocalDate.of(2026, 6, 1), "Yang di-Pertuan Agong's Birthday", HolidayType.MANDATORY, MandatoryKind.AGONG_BIRTHDAY,
                    "mandatory s.60D(1)(a)(ii); E1, JTKSM E7; " + OWNER),
            new Evidence(LocalDate.of(2026, 6, 17), "Awal Muharram", HolidayType.SELECTED_SIX, null, "selected holiday; E1; " + OWNER),
            new Evidence(LocalDate.of(2026, 8, 25), "Maulidur Rasul", HolidayType.SELECTED_SIX, null, "selected holiday; E1; " + OWNER),
            new Evidence(LocalDate.of(2026, 8, 31), "National Day", HolidayType.MANDATORY, MandatoryKind.NATIONAL_DAY, "mandatory s.60D(1)(a)(i); E1; " + OWNER),
            new Evidence(LocalDate.of(2026, 9, 16), "Malaysia Day", HolidayType.MANDATORY, MandatoryKind.MALAYSIA_DAY, "mandatory s.60D(1)(a)(v); E1; " + OWNER),
            new Evidence(LocalDate.of(2026, 12, 11), "Sultan of Selangor's Birthday", HolidayType.MANDATORY, MandatoryKind.RULER_OR_FT_DAY,
                    "mandatory s.60D(1)(a)(iii); E1; " + OWNER),
            new Evidence(LocalDate.of(2026, 12, 25), "Christmas Day", HolidayType.SELECTED_SIX, null, "selected holiday; E1; " + OWNER));

    public enum Result { CREATED, PRESENT, SKIPPED }

    public record Step(String name, Result result, String detail) {}

    public record Report(List<Step> steps) {
        public long count(Result r) {
            return steps.stream().filter((s) -> s.result() == r).count();
        }
    }

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final HolidayService holidays;
    private final Clock clock;
    private final TransactionTemplate tx;

    public PayrollFixtureSeeder(JdbcClient jdbc, AuditService audit, HolidayService holidays, Clock clock, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.holidays = holidays;
        this.clock = clock;
        this.tx = new TransactionTemplate(txManager);
    }

    public Report seed() {
        List<Step> steps = new ArrayList<>();
        steps.add(settings());
        steps.add(forfeiturePolicy());
        for (String email : SUPPORTED_EMAILS) {
            steps.addAll(supportedDeclarations(email));
        }
        steps.add(calendar());
        steps.add(new Step("glossary", Result.SKIPPED, "none is seeded: payslip generation stays blocked until the owner supplies a reviewed glossary release"));
        steps.add(new Step("demo database", Result.SKIPPED, "not created by this seeder: the separate hrpayroll_demo database is created only by scripts/demo-db.ps1"));
        return new Report(steps);
    }

    private Timestamp now() {
        return Timestamp.from(Instant.now(clock));
    }

    static UUID fixedId(String name) {
        return UUID.nameUUIDFromBytes(("payroll-fixture:" + name).getBytes(StandardCharsets.UTF_8));
    }

    private void audited(String action, String targetType, UUID target, Map<String, Object> summary) {
        Map<String, Object> s = new LinkedHashMap<>(summary);
        s.put("source", "payroll fixture seed (synthetic local data)");
        audit.record(FIXTURE, action, targetType, target, s);
    }

    private Step settings() {
        return tx.execute((s) -> {
            if (count("select count(*) from company_payroll_settings") > 0) {
                return new Step("company settings", Result.PRESENT, "left unchanged");
            }
            jdbc.sql("insert into company_payroll_settings (id, employer_name, work_jurisdiction, payroll_year, version, created_at, updated_at) "
                    + "values (1, 'Example Sdn Bhd (synthetic)', 'SELANGOR', 2026, 0, :t, :t)").param("t", now()).update();
            audited("FIXTURE_SETTINGS_SEEDED", "COMPANY_PAYROLL_SETTINGS", fixedId("settings"), Map.of("jurisdiction", "SELANGOR"));
            return new Step("company settings", Result.CREATED, "synthetic employer, Selangor");
        });
    }

    private Step forfeiturePolicy() {
        return tx.execute((s) -> {
            if (count("select count(*) from company_forfeiture_policy where policy_year = 2026") > 0) {
                return new Step("forfeiture policy", Result.PRESENT, "left unchanged");
            }
            Optional<UUID> admin = jdbc.sql("select id from user_identity where role = 'ADMIN' order by created_at, id limit 1").query(UUID.class).optional();
            if (admin.isEmpty()) {
                return new Step("forfeiture policy", Result.SKIPPED, "no Admin account exists yet; run the base seed first");
            }
            jdbc.sql("insert into company_forfeiture_policy (policy_year, applies, declared_by, declared_at) values (2026, false, :a, :t)")
                    .param("a", admin.get()).param("t", now()).update();
            audited("FIXTURE_FORFEITURE_POLICY_SEEDED", "COMPANY_FORFEITURE_POLICY", fixedId("forfeiture-2026"), Map.of("applies", false));
            return new Step("forfeiture policy", Result.CREATED, "applies = false (recorded against the synthetic Admin, as the schema requires)");
        });
    }

    private record Person(UUID id, LocalDate joinDate) {}

    /** The supported declarations for one fixture employee (insert-if-none each); public so the demo plan can reuse the same rules. */
    public List<Step> supportedDeclarations(String email) {
        Optional<Person> person = jdbc.sql("select e.id, e.join_date from user_identity u join employee e on e.id = u.employee_id where u.email = :e")
                .param("e", email).query((rs, n) -> new Person(rs.getObject(1, UUID.class), rs.getObject(2, LocalDate.class))).optional();
        if (person.isEmpty()) {
            return List.of(new Step("declarations for " + email, Result.SKIPPED, "the account does not exist yet; run the base seed first"));
        }
        Person p = person.get();
        List<Step> out = new ArrayList<>();
        out.add(tx.execute((s) -> insertIfNone("work jurisdiction for " + email, "employee_work_jurisdiction", p, "FIXTURE_WORK_JURISDICTION_SEEDED",
                "insert into employee_work_jurisdiction (id, employee_id, effective_from, jurisdiction, reason, created_at) "
                        + "values (gen_random_uuid(), :e, :d, 'SELANGOR', 'Fixture: synthetic Selangor employee', :t)",
                p.joinDate().isAfter(LocalDate.of(2026, 1, 1)) ? p.joinDate().withDayOfMonth(1) : LocalDate.of(2026, 1, 1))));
        out.add(tx.execute((s) -> insertIfNone("tax declaration for " + email, "employee_tax_declaration", p, "FIXTURE_TAX_DECLARATION_SEEDED",
                "insert into employee_tax_declaration (id, employee_id, effective_from, tax_residency, category_1, prior_employer_income, tp1_optional_claims, "
                        + "zakat, disability, dependants, benefits_in_kind, living_accommodation, additional_remuneration, special_tax_regime, reason, created_at) "
                        + "values (gen_random_uuid(), :e, :d, 'RESIDENT', 'YES', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', "
                        + "'Fixture: synthetic resident, category 1, no exclusions', :t)", p.joinDate())));
        for (String act : List.of("ACT_4", "ACT_800")) {
            out.add(tx.execute((s) -> {
                long existing = count("select count(*) from employee_contribution_history where employee_id = '" + p.id() + "' and act = '" + act + "'");
                if (existing > 0) return new Step(act + " contribution history for " + email, Result.PRESENT, "left unchanged");
                jdbc.sql("insert into employee_contribution_history (id, employee_id, act, effective_from, first_contribution_date, no_prior_contribution, reason, created_at) "
                                + "values (gen_random_uuid(), :e, :a, :d, :d, false, 'Fixture: synthetic first contribution on the join date', :t)")
                        .param("e", p.id()).param("a", act).param("d", p.joinDate()).param("t", now()).update();
                audited("FIXTURE_CONTRIBUTION_HISTORY_SEEDED", "EMPLOYEE", p.id(), Map.of("act", act));
                return new Step(act + " contribution history for " + email, Result.CREATED, "first contribution on the join date");
            }));
        }
        return out;
    }

    private Step insertIfNone(String name, String table, Person p, String action, String insertSql, LocalDate effective) {
        if (count("select count(*) from " + table + " where employee_id = '" + p.id() + "'") > 0) {
            return new Step(name, Result.PRESENT, "left unchanged");
        }
        jdbc.sql(insertSql).param("e", p.id()).param("d", effective).param("t", now()).update();
        audited(action, "EMPLOYEE", p.id(), Map.of("effectiveFrom", effective.toString()));
        return new Step(name, Result.CREATED, "effective " + effective);
    }

    /**
     * The calendar step. Each holiday is created in its own transaction: the month guard runs a committed missed-window check
     * that needs the payroll-month locks, so two holiday creations in one transaction would wait on locks the first still holds.
     * The step is skipped, and the calendar left untouched, if the year is Complete or already holds any holiday row that this
     * fixture did not create (an owner's own rows are never supplemented); otherwise each evidence-backed holiday that is still
     * missing is added.
     */
    private Step calendar() {
        if (count("select count(*) from holiday_calendar_year where calendar_year = 2026 and status = 'COMPLETE'") > 0) {
            return new Step("2026 calendar", Result.SKIPPED, "calendar untouched; the year is already Complete");
        }
        List<Evidence> missing = new ArrayList<>();
        for (Evidence h : HOLIDAYS) {
            boolean present = count("select count(*) from holiday where holiday_date = date '" + h.date() + "' and name = '" + h.name().replace("'", "''") + "'") > 0;
            boolean ours = count("select count(*) from audit_event where action = 'FIXTURE_HOLIDAY_SEEDED' and target_id = '" + fixedId("holiday-" + h.date()) + "'") > 0;
            if (present && !ours) {
                return new Step("2026 calendar", Result.SKIPPED, "calendar untouched; classify and complete manually (holiday rows already exist)");
            }
            if (!present) missing.add(h);
        }
        String known = HOLIDAYS.stream().map((h) -> "(date '" + h.date() + "', '" + h.name().replace("'", "''") + "')").collect(java.util.stream.Collectors.joining(","));
        long others = count("select count(*) from holiday where holiday_date between date '2026-01-01' and date '2026-12-31' "
                + "and holiday_type <> 'STATUTORY_SUBSTITUTE' and (holiday_date, name) not in (" + known + ")");
        if (others > 0) {
            return new Step("2026 calendar", Result.SKIPPED, "calendar untouched; classify and complete manually (holiday rows already exist)");
        }
        if (missing.isEmpty()) {
            return new Step("2026 calendar", Result.PRESENT, "the evidence-backed holidays are already there; left unchanged");
        }
        for (Evidence h : missing) {
            tx.executeWithoutResult((s) -> {
                holidays.create(h.date(), h.name(), h.type(), h.kind(), FIXTURE);
                audited("FIXTURE_HOLIDAY_SEEDED", "HOLIDAY", fixedId("holiday-" + h.date()),
                        Map.of("date", h.date().toString(), "name", h.name(), "evidence", h.statement(), "record", SOURCE));
            });
        }
return new Step("2026 calendar", Result.CREATED, missing.size() + " approved synthetic-demo Draft holidays (owner decision; not an assurance for any real employer); "
                + "the year stays Draft and the notice is not declared: the Admin confirms it and completes the year through the normal flow");
    }

    private long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }
}
