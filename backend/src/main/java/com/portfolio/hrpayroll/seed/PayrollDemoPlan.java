package com.portfolio.hrpayroll.seed;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.employee.Declarations.Dependants;
import com.portfolio.hrpayroll.employee.Declarations.MaritalStatus;
import com.portfolio.hrpayroll.employee.Declarations.TaxResidency;
import com.portfolio.hrpayroll.employee.EmployeeRequests.CreateEmployeeRequest;
import com.portfolio.hrpayroll.employee.EmployeeRequests.UpdateEmployeeRequest;
import com.portfolio.hrpayroll.employee.EmployeeService;
import com.portfolio.hrpayroll.employee.EmployeeViews.AdminEmployeeView;
import com.portfolio.hrpayroll.identity.IdentityService;
import com.portfolio.hrpayroll.identity.PasswordGenerator;
import com.portfolio.hrpayroll.identity.Role;
import com.portfolio.hrpayroll.leave.LeaveService;
import com.portfolio.hrpayroll.leave.LeaveType;
import com.portfolio.hrpayroll.overtime.OvertimeDecisionService;
import com.portfolio.hrpayroll.overtime.OvertimeService;
import com.portfolio.hrpayroll.security.AppPrincipal;
import com.portfolio.hrpayroll.seed.PayrollFixtureSeeder.Result;
import com.portfolio.hrpayroll.seed.PayrollFixtureSeeder.Step;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The synthetic full-year demonstration plan (planning section 12.1, item 6). It runs ONLY against the database named
 * exactly {@code hrpayroll_demo} (see {@link DemoDatabaseGuard}) and refuses before doing anything otherwise.
 *
 * <p>It adds six supported synthetic employees whose data reproduces the reviewed worked examples: a full-year employee at
 * RM2,600 (WE-01) and one at RM5,500 (WE-04), a RM3,100 mid-month joiner on 16 August (WE-P01), a RM3,100 employee with two
 * approved unpaid working days in August (WE-P02), a RM2,600 employee for the approved-overtime case (WE-02), and a RM3,100
 * leaver whose last working day is 16 August (WE-P03). The base seed's Employee B (incomplete) and C (unsupported) are left
 * exactly as they are, on purpose.
 *
 * <p>Everything is insert-if-missing and independently idempotent, and nothing outside the plan's own accounts is modified.
 * It uses the normal services wherever a rule applies, so a rule the owner's inputs do not yet satisfy refuses the step and it
 * is reported, never bypassed: the overtime case needs the 2026 calendar to be Complete, which needs the owner's verified
 * holiday dataset, so it is reported as not seeded. The plan's passwords go to its own credentials file, written before any
 * account exists, never overwritten and never logged.
 */
@Component
@Profile("local")
public class PayrollDemoPlan {
    static final Actor DEMO = Actor.system("PAYROLL_DEMO_PLAN");

    record Spec(String key, String email, String name, String identity, LocalDate dob, LocalDate join, String salary, LocalDate lastWorkingDay) {}

    /** Synthetic only: example.invalid addresses and 000000-prefixed identity numbers. */
    public static final List<Spec> SPECS = List.of(
            new Spec("WE-01", "demo.full2600@example.invalid", "Demo Full-Year RM2600", "000000100001", LocalDate.of(1990, 1, 15), LocalDate.of(2025, 1, 6), "2600.00", null),
            new Spec("WE-04", "demo.full5500@example.invalid", "Demo Full-Year RM5500", "000000100002", LocalDate.of(1988, 6, 2), LocalDate.of(2025, 1, 6), "5500.00", null),
            new Spec("WE-P01", "demo.joiner3100@example.invalid", "Demo Mid-Month Joiner RM3100", "000000100003", LocalDate.of(1996, 3, 10), LocalDate.of(2026, 8, 16), "3100.00", null),
            new Spec("WE-P02", "demo.unpaid3100@example.invalid", "Demo Unpaid Leave RM3100", "000000100004", LocalDate.of(1992, 9, 21), LocalDate.of(2025, 1, 6), "3100.00", null),
            new Spec("WE-02", "demo.overtime2600@example.invalid", "Demo Overtime RM2600", "000000100005", LocalDate.of(1993, 11, 5), LocalDate.of(2025, 1, 6), "2600.00", null),
            new Spec("WE-P03", "demo.leaver3100@example.invalid", "Demo Leaver RM3100", "000000100006", LocalDate.of(1991, 4, 18), LocalDate.of(2025, 1, 6), "3100.00", LocalDate.of(2026, 8, 16)));

    /** The two approved unpaid working days of WE-P02 (separate days, neither a holiday). */
    static final List<LocalDate> UNPAID_DAYS = List.of(LocalDate.of(2026, 8, 10), LocalDate.of(2026, 8, 12));
    /** The approved normal-day overtime of WE-02: two hours on a Monday in January. */
    static final LocalDate OVERTIME_DAY = LocalDate.of(2026, 1, 12);

    private final DemoDatabaseGuard guard;
    private final PayrollFixtureSeeder fixtures;
    private final DemoCalendarReconciler reconciler;
    private final EmployeeService employees;
    private final IdentityService identities;
    private final LeaveService leave;
    private final OvertimeService overtime;
    private final OvertimeDecisionService overtimeDecisions;
    private final JdbcClient jdbc;
    private final AuditService audit;
    private final Clock clock;
    private final TransactionTemplate tx;

    public PayrollDemoPlan(DemoDatabaseGuard guard, PayrollFixtureSeeder fixtures, DemoCalendarReconciler reconciler, EmployeeService employees, IdentityService identities,
                           LeaveService leave, OvertimeService overtime, OvertimeDecisionService overtimeDecisions, JdbcClient jdbc,
                           AuditService audit, Clock clock, PlatformTransactionManager txManager) {
        this.guard = guard;
        this.fixtures = fixtures;
        this.reconciler = reconciler;
        this.employees = employees;
        this.identities = identities;
        this.leave = leave;
        this.overtime = overtime;
        this.overtimeDecisions = overtimeDecisions;
        this.jdbc = jdbc;
        this.audit = audit;
        this.clock = clock;
        this.tx = new TransactionTemplate(txManager);
    }

    public record Report(List<Step> steps) {
        public long count(Result r) {
            return steps.stream().filter((s) -> s.result() == r).count();
        }
    }

    public Report apply(Path credentialsFile) throws IOException {
        guard.requireDemoDatabase();                       // fail closed before anything is read or written
        // Every existing plan account must match its complete specification (read-only), before credentials, fixtures or any write.
        validateExistingProfiles();
        // The calendar rows are validated too (read-only): an unexpected row refuses the whole apply before anything is written.
        DemoCalendarReconciler.Plan calendarPlan = reconciler.plan();
        // The credentials are settled first (read-only unless the file is new), so a refusal here changes nothing at all.
        Map<String, String> passwords = credentials(credentialsFile);
        List<Step> steps = new ArrayList<>();
        steps.add(reconciler.apply(calendarPlan));
        steps.addAll(fixtures.seed().steps());
        for (Spec s : SPECS) {
            steps.add(account(s, passwords.get(s.email())));
            if (identityExists(s.email())) {
                steps.addAll(fixtures.supportedDeclarations(s.email()));
                steps.add(classification(s));
            }
        }
        steps.add(unpaidLeave());
        steps.add(approvedOvertime());
        steps.add(new Step("blocked demonstrations", Result.PRESENT, "Employee B (incomplete) and Employee C (unsupported) from the base seed are left exactly as they are"));
        return new Report(steps);
    }

    // ---- existing accounts must match the complete immutable specification

    private void validateExistingProfiles() {
        List<String> problems = new ArrayList<>();
        for (Spec s : SPECS) {
            if (!identityExists(s.email())) continue;
            List<String> bad = profileMismatches(s);
            if (!bad.isEmpty()) problems.add(s.email() + " (" + String.join(", ", bad) + ")");
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Existing demo accounts do not match the demo plan specification: " + String.join("; ", problems)
                    + ". Nothing was changed and no file was written.");
        }
    }

    private record Row(String role, UUID employeeId, String name, String identity, LocalDate dob, LocalDate join, LocalDate last) {}

    /** The names of the fields that differ from the specification (never their values). */
    private List<String> profileMismatches(Spec s) {
        Row row = jdbc.sql("select u.role, u.employee_id, e.full_name, e.identity_number, e.date_of_birth, e.join_date, e.last_working_day "
                        + "from user_identity u left join employee e on e.id = u.employee_id where u.email = :e").param("e", s.email())
                .query((rs, n) -> new Row(rs.getString(1), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4),
                        rs.getObject(5, LocalDate.class), rs.getObject(6, LocalDate.class), rs.getObject(7, LocalDate.class))).single();
        List<String> bad = new ArrayList<>();
        if (!Role.EMPLOYEE.name().equals(row.role())) bad.add("role");
        if (row.employeeId() == null) {
            bad.add("linked employee");
            return bad;
        }
        if (!s.name().equals(row.name())) bad.add("name");
        if (!s.identity().equals(row.identity())) bad.add("identity number");
        if (!s.dob().equals(row.dob())) bad.add("date of birth");
        if (!s.join().equals(row.join())) bad.add("join date");
        if (!java.util.Objects.equals(s.lastWorkingDay(), row.last())) bad.add("last working day");
        List<Object[]> salaries = jdbc.sql("select monthly_basic_salary, effective_from from salary_version where employee_id = :e")
                .param("e", row.employeeId()).query((rs, n) -> new Object[] {rs.getBigDecimal(1), rs.getObject(2, LocalDate.class)}).list();
        if (salaries.size() != 1 || ((BigDecimal) salaries.get(0)[0]).compareTo(new BigDecimal(s.salary())) != 0
                || !s.join().withDayOfMonth(1).equals(salaries.get(0)[1])) {          // salary versions start on the first of the month
            bad.add("salary version");
        }
        return bad;
    }

    // ---- credentials: written before any account exists, never overwritten, never logged

    private Map<String, String> credentials(Path file) throws IOException {
        List<String> existingAccounts = SPECS.stream().map(Spec::email).filter(this::identityExists).toList();
        if (Files.exists(file)) {
            Map<String, String> recorded = read(file);
            for (Spec s : SPECS) {
                if (blank(recorded.get(s.email()))) {
                    throw new IllegalStateException("The demo credentials file " + file.toAbsolutePath() + " exists but is incomplete. It was not overwritten and nothing was changed.");
                }
            }
            for (String email : existingAccounts) {
                if (!identities.passwordMatches(email, recorded.get(email))) {
                    throw new IllegalStateException("The demo credentials file " + file.toAbsolutePath() + " does not match the existing demo accounts. It was not overwritten and nothing was changed.");
                }
            }
            return recorded;
        }
        if (!existingAccounts.isEmpty()) {
            throw new IllegalStateException("Demo accounts already exist but the credentials file " + file.toAbsolutePath()
                    + " is missing, so their passwords cannot be recovered. Nothing was changed and no file was written.");
        }
        Map<String, String> fresh = new LinkedHashMap<>();
        for (Spec s : SPECS) fresh.put(s.email(), PasswordGenerator.generate());
        writeNew(file, fresh);
        return fresh;
    }

    private static Map<String, String> read(Path file) throws IOException {
        Map<String, String> m = new LinkedHashMap<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            String[] p = t.split(" \\| ", 3);
            if (p.length != 3 || blank(p[1]) || blank(p[2])) {
                throw new IllegalStateException("The demo credentials file " + file.toAbsolutePath() + " is malformed. It was not overwritten and nothing was changed.");
            }
            m.put(p[1].trim().toLowerCase(Locale.ROOT), p[2].trim());
        }
        return m;
    }

    /** Creates the file only if it does not exist (a temporary sibling moved into place without replacing). */
    private static void writeNew(Path file, Map<String, String> passwords) throws IOException {
        Path absolute = file.toAbsolutePath();
        if (absolute.getParent() != null) Files.createDirectories(absolute.getParent());
        List<String> lines = new ArrayList<>();
        lines.add("# SYNTHETIC LOCAL DEMO CREDENTIALS (hrpayroll_demo only) - never commit or reuse.");
        lines.add("# role | email | password");
        for (Spec s : SPECS) lines.add(Role.EMPLOYEE.name() + " | " + s.email() + " | " + passwords.get(s.email()));
        Path tmp = absolute.resolveSibling(absolute.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        try {
            Files.write(tmp, lines, StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE_NEW);
            Files.move(tmp, absolute);                      // no REPLACE_EXISTING: an existing file is never overwritten
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    // ---- accounts

    private boolean identityExists(String email) {
        return jdbc.sql("select count(*) from user_identity where email = :e").param("e", email).query(Long.class).single() > 0;
    }

    private Step account(Spec s, String password) {
        String name = s.key() + " " + s.name();
        if (identityExists(s.email())) {
            return new Step(name, Result.PRESENT, "left unchanged");
        }
        // One transaction: an account is never left half built (for example a leaver without its last working day).
        tx.executeWithoutResult((st) -> {
            var created = employees.create(new CreateEmployeeRequest(s.name(), s.identity(), s.dob(), "MALAYSIAN", s.email(), null, Role.EMPLOYEE,
                    s.join(), new BigDecimal(s.salary()), TaxResidency.RESIDENT, MaritalStatus.SINGLE, Dependants.NONE), DEMO, password);
            if (s.lastWorkingDay() != null) {
                AdminEmployeeView v = created.employee();
                employees.update(v.id(), new UpdateEmployeeRequest(v.fullName(), v.identityNumber(), v.dateOfBirth(), v.loginEmail(), v.phone(), v.joinDate(),
                        s.lastWorkingDay(), TaxResidency.RESIDENT, MaritalStatus.SINGLE, Dependants.NONE, v.version(), null), DEMO);
            }
        });
        return new Step(name, Result.CREATED, "RM" + s.salary() + (s.lastWorkingDay() != null ? ", last working day " + s.lastWorkingDay() : "") + ", joined " + s.join());
    }

    private Step classification(Spec s) {
        UUID id = employeeId(s.email());
        return tx.execute((st) -> {
            if (jdbc.sql("select count(*) from employee_classification where employee_id = :e").param("e", id).query(Long.class).single() > 0) {
                return new Step("classification for " + s.email(), Result.PRESENT, "left unchanged");
            }
            jdbc.sql("insert into employee_classification (id, employee_id, effective_from, classification, reason, created_at) "
                            + "values (gen_random_uuid(), :e, :d, 'STANDARD_NON_MANUAL', 'Demo plan: synthetic standard non-manual employee', :t)")
                    .param("e", id).param("d", s.join()).param("t", Timestamp.from(Instant.now(clock))).update();
            audit.record(DEMO, "DEMO_CLASSIFICATION_SEEDED", "EMPLOYEE", id, Map.of("classification", "STANDARD_NON_MANUAL", "source", "payroll demo plan (synthetic)"));
            return new Step("classification for " + s.email(), Result.CREATED, "standard non-manual from the join date");
        });
    }

    private UUID employeeId(String email) {
        return jdbc.sql("select employee_id from user_identity where email = :e").param("e", email).query(UUID.class).single();
    }

    private Optional<AppPrincipal> principal(String email, Role role) {
        return jdbc.sql("select id, employee_id from user_identity where email = :e and role = :r").param("e", email).param("r", role.name())
                .query((rs, n) -> new AppPrincipal(rs.getObject(1, UUID.class), role, rs.getObject(2, UUID.class))).optional();
    }

    // ---- cases that go through the normal services (so a rule that is not met refuses, and is reported)

    private Step unpaidLeave() {
        String name = "WE-P02 unpaid leave (two approved working days in August)";
        Optional<AppPrincipal> requester = principal("demo.unpaid3100@example.invalid", Role.EMPLOYEE);
        Optional<AppPrincipal> approver = principal("officer@example.invalid", Role.PAYROLL_OFFICER);
        if (requester.isEmpty() || approver.isEmpty()) {
            return new Step(name, Result.SKIPPED, "the demo employee or the Payroll Officer does not exist yet");
        }
        try {
            // One transaction for the whole case: if any submission or approval fails, every change of the case is rolled back
            // (no leave day, notification or audit row is left behind) before the case is reported as skipped.
            Integer created = tx.execute((st) -> {
                int made = 0;
                for (LocalDate day : UNPAID_DAYS) {
                    long existing = jdbc.sql("select count(*) from leave_request where employee_id = :e and start_date = :d and status in ('PENDING','APPROVED')")
                            .param("e", requester.get().employeeId()).param("d", day).query(Long.class).single();
                    if (existing > 0) continue;
                    var request = leave.submit(requester.get(), LeaveType.UNPAID, day, day, "Demo plan: WE-P02 approved unpaid working day");
                    leave.decide(approver.get(), request.id(), true, "Demo plan: approved");
                    made++;
                }
                return made;
            });
            return created == 0 ? new Step(name, Result.PRESENT, "left unchanged") : new Step(name, Result.CREATED, created + " approved unpaid day(s)");
        } catch (RuntimeException e) {
            return new Step(name, Result.SKIPPED, "refused by the leave rules and not forced; the whole case was rolled back: " + e.getMessage());
        }
    }

    private Step approvedOvertime() {
        String name = "WE-02 approved overtime (two normal-day hours)";
        Optional<AppPrincipal> requester = principal("demo.overtime2600@example.invalid", Role.EMPLOYEE);
        Optional<AppPrincipal> approver = principal("officer@example.invalid", Role.PAYROLL_OFFICER);
        if (requester.isEmpty() || approver.isEmpty()) {
            return new Step(name, Result.SKIPPED, "the demo employee or the Payroll Officer does not exist yet");
        }
        try {
            // One transaction for the whole case: a failed approval never leaves the submitted entry pending.
            return tx.execute((st) -> {
                long existing = jdbc.sql("select count(*) from overtime_entry where employee_id = :e and work_date = :d")
                        .param("e", requester.get().employeeId()).param("d", OVERTIME_DAY).query(Long.class).single();
                if (existing > 0) {
                    return new Step(name, Result.PRESENT, "left unchanged");
                }
                var entry = overtime.submit(requester.get(), OVERTIME_DAY, new BigDecimal("120"), "Demo plan: WE-02 two approved normal-day overtime hours");
                overtimeDecisions.decide(approver.get(), entry.id(), true, "Demo plan: approved");
                return new Step(name, Result.CREATED, "120 minutes on " + OVERTIME_DAY + ", approved");
            });
        } catch (RuntimeException e) {
            return new Step(name, Result.SKIPPED, "refused by the overtime rules and not forced (the 2026 calendar must be Complete); the whole case was rolled back: " + e.getMessage());
        }
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
