package com.portfolio.hrpayroll.employee;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditEvent;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.CompanyTime;
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.common.ApiExceptions.NotFoundException;
import com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException;
import com.portfolio.hrpayroll.employee.Declarations.TaxDeclarations;
import com.portfolio.hrpayroll.employee.EmployeeRequests.AddSalaryVersionRequest;
import com.portfolio.hrpayroll.employee.EmployeeRequests.CreateEmployeeRequest;
import com.portfolio.hrpayroll.employee.EmployeeRequests.UpdateEmployeeRequest;
import com.portfolio.hrpayroll.employee.EmployeeViews.AdminEmployeeSummary;
import com.portfolio.hrpayroll.employee.EmployeeViews.AdminEmployeeView;
import com.portfolio.hrpayroll.employee.EmployeeViews.AuditEntryView;
import com.portfolio.hrpayroll.employee.EmployeeViews.CreatedEmployeeView;
import com.portfolio.hrpayroll.employee.EmployeeViews.OfficerEmployeeSummary;
import com.portfolio.hrpayroll.employee.EmployeeViews.OfficerEmployeeView;
import com.portfolio.hrpayroll.employee.EmployeeViews.PageView;
import com.portfolio.hrpayroll.employee.EmployeeViews.SalaryVersionView;
import com.portfolio.hrpayroll.employee.EmployeeViews.SelfProfileView;
import com.portfolio.hrpayroll.identity.IdentityService;
import com.portfolio.hrpayroll.identity.PasswordGenerator;
import com.portfolio.hrpayroll.identity.Role;
import com.portfolio.hrpayroll.identity.UserIdentity;
import com.portfolio.hrpayroll.identity.UserIdentityRepository;
import com.portfolio.hrpayroll.leave.PayrollMonthGuard;
import com.portfolio.hrpayroll.overtime.OvertimeRevalidation;
import com.portfolio.hrpayroll.overtime.OvertimeRevalidation.SalaryChange;
import com.portfolio.hrpayroll.payroll.run.PayrollMonths;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Employee records. Every mutation writes its audit row in the same transaction (AuditService is MANDATORY),
 * so a failed audit rolls the change back and a failed change leaves no audit row.
 */
@Service
public class EmployeeService {
    private static final String TARGET = "EMPLOYEE";

    private final EmployeeRepository employees;
    private final SalaryVersionRepository salaries;
    private final UserIdentityRepository identities;
    private final PasswordEncoder encoder;
    private final AuditService audit;
    private final Clock clock;
    private final CompanyTime companyTime;
    private final JdbcClient jdbc;
    private final OvertimeRevalidation revalidation;
    private final PayrollMonthGuard monthGuard;

    public EmployeeService(EmployeeRepository employees, SalaryVersionRepository salaries,
                           UserIdentityRepository identities, PasswordEncoder encoder, AuditService audit,
                           Clock clock, JdbcClient jdbc, OvertimeRevalidation revalidation, CompanyTime companyTime,
                           PayrollMonthGuard monthGuard) {
        this.monthGuard = monthGuard;
        this.companyTime = companyTime;
        this.jdbc = jdbc;
        this.revalidation = revalidation;
        this.employees = employees;
        this.salaries = salaries;
        this.identities = identities;
        this.encoder = encoder;
        this.audit = audit;
        this.clock = clock;
    }

    // ---- writes (Admin only; callers enforce the role) ---------------------------------------------------

    @Transactional
    public CreatedEmployeeView create(CreateEmployeeRequest r, Actor actor) {
        return create(r, actor, PasswordGenerator.generate());
    }

    /**
     * Same as {@link #create(CreateEmployeeRequest, Actor)} with a caller-supplied first password. Used by local
     * seeding so that a resumed setup creates the remaining accounts with the passwords already recorded for them.
     */
    @Transactional
    public CreatedEmployeeView create(CreateEmployeeRequest r, Actor actor, String rawPassword) {
        return createAccount(r, actor, rawPassword);
    }

    /**
     * Hosted mode: the account is created with no password (sign-in is by a provider identity linked afterwards) and nothing is
     * generated or returned. Everything else is identical to {@link #create(CreateEmployeeRequest, Actor)}.
     */
    @Transactional
    public CreatedEmployeeView createPasswordless(CreateEmployeeRequest r, Actor actor) {
        return createAccount(r, actor, null);
    }

    private CreatedEmployeeView createAccount(CreateEmployeeRequest r, Actor actor, String rawPassword) {
        Map<String, String> errors = new LinkedHashMap<>();
        if (r.role() == Role.ADMIN) {
            errors.put("role", "The Admin account cannot be created here.");
        }
        if (!"MALAYSIAN".equals(r.citizenship())) {
            errors.put("citizenship", "Only Malaysian citizens are supported.");
        }
        String identityNumber = EligibilityRules.normalizeIdentityNumber(r.identityNumber());
        if (identityNumber == null) {
            errors.put("identityNumber", "Must be 12 digits (hyphens allowed).");
        }
        String phone = EligibilityRules.normalizePhone(r.phone());
        if ("INVALID".equals(phone)) {
            errors.put("phone", "Enter a valid phone number.");
        }
        if (r.dateOfBirth() != null && r.joinDate() != null) {
            errors.putAll(EligibilityRules.validateEmployment(r.dateOfBirth(), r.joinDate(), null, today()));
        }
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }
        if (r.role() == Role.PAYROLL_OFFICER && identities.existsByRoleAndActiveTrue(Role.PAYROLL_OFFICER)) {
            throw new ConflictException("A Payroll Officer already exists.",
                    Map.of("role", "Only one Payroll Officer is allowed."));
        }

        Instant now = Instant.now(clock);
        Employee e = new Employee(UUID.randomUUID(), "EMP-%04d".formatted(employees.nextEmployeeSequence()), now);
        e.fullName = r.fullName().trim();
        e.identityNumber = identityNumber;
        e.dateOfBirth = r.dateOfBirth();
        e.phone = phone;
        e.joinDate = r.joinDate();
        e.applyDeclarations(new TaxDeclarations(r.taxResidency(), r.maritalStatus(), r.dependants()));

        UserIdentity identity = new UserIdentity(UUID.randomUUID(), r.loginEmail().trim().toLowerCase(Locale.ROOT),
                rawPassword == null ? null : encoder.encode(rawPassword), r.role(), e.id, null, now);
        SalaryVersion initial = new SalaryVersion(e.id, startOfMonth(r.joinDate()), r.monthlyBasicSalary(),
                "Initial salary", now, actor.userId());
        try {
            employees.saveAndFlush(e);
            identities.saveAndFlush(identity);
            salaries.saveAndFlush(initial);
        } catch (DataIntegrityViolationException ex) {
            throw IdentityService.toConflict(ex);
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("employeeNo", e.employeeNo);
        summary.put("fullName", e.fullName);
        summary.put("role", r.role().name());
        summary.put("joinDate", e.joinDate.toString());
        summary.put("identityNumber", Masking.identityNumber(e.identityNumber));
        summary.put("declarations", declarationMap(e.declarations()));
        summary.put("initialSalaryEffectiveFrom", initial.effectiveFrom.toString());
        summary.put("initialMonthlyBasicSalary", initial.monthlyBasicSalary.toPlainString());
        audit.record(actor, "EMPLOYEE_CREATED", TARGET, e.id, summary);

        return new CreatedEmployeeView(adminView(e, identity, List.of(initial)), rawPassword);
    }

    /**
     * A changed join date or last working day must not leave PENDING or APPROVED leave outside employment.
     * Rejected and cancelled requests are history and are ignored. Runs under the employee row lock.
     */
    private void assertLeaveStaysWithinEmployment(UUID id, Employee e, LocalDate newJoin, LocalDate newLast) {
        Map<String, String> conflicts = new LinkedHashMap<>();
        if (!Objects.equals(e.joinDate, newJoin)) {
            List<String> before = jdbc.sql("select start_date || ' to ' || end_date from leave_request where employee_id = :e "
                            + "and status in ('PENDING','APPROVED') and start_date < :j order by start_date")
                    .param("e", id).param("j", newJoin).query(String.class).list();
            if (!before.isEmpty()) {
                conflicts.put("joinDate", "Pending or approved leave starts before this join date: "
                        + String.join("; ", before) + ". Reject or resolve it first.");
            }
        }
        if (newLast != null && !Objects.equals(e.lastWorkingDay, newLast)) {
            List<String> after = jdbc.sql("select start_date || ' to ' || end_date from leave_request where employee_id = :e "
                            + "and status in ('PENDING','APPROVED') and end_date > :l order by start_date")
                    .param("e", id).param("l", newLast).query(String.class).list();
            if (!after.isEmpty()) {
                conflicts.put("lastWorkingDay", "Pending or approved leave ends after this last working day: "
                        + String.join("; ", after) + ". Reject or resolve it first.");
            }
        }
        if (!conflicts.isEmpty()) {
            throw new ConflictException("The employment dates conflict with existing leave. No change was made.", conflicts);
        }
    }

    /**
     * A changed join date or last working day must not put a scheduled substitute day (D-66) outside inclusive employment:
     * a day equal to the new boundary is valid, one day outside is refused. Runs under the employee row lock that
     * scheduling also takes, so a scheduling and a date correction can never both commit an invalid state.
     */
    private void assertSubstituteDaysStayWithinEmployment(UUID id, Employee e, LocalDate newJoin, LocalDate newLast) {
        Map<String, String> conflicts = new LinkedHashMap<>();
        if (!Objects.equals(e.joinDate, newJoin)) {
            List<String> before = jdbc.sql("select scheduled_date::text from employee_substitute_holiday where employee_id = :e "
                            + "and scheduled_date < :j order by scheduled_date")
                    .param("e", id).param("j", newJoin).query(String.class).list();
            if (!before.isEmpty()) {
                conflicts.put("joinDate", "A scheduled substitute holiday falls before this join date: "
                        + String.join("; ", before) + ". Reschedule it first.");
            }
        }
        if (newLast != null && !Objects.equals(e.lastWorkingDay, newLast)) {
            List<String> after = jdbc.sql("select scheduled_date::text from employee_substitute_holiday where employee_id = :e "
                            + "and scheduled_date > :l order by scheduled_date")
                    .param("e", id).param("l", newLast).query(String.class).list();
            if (!after.isEmpty()) {
                conflicts.put("lastWorkingDay", "A scheduled substitute holiday falls after this last working day: "
                        + String.join("; ", after) + ". Reschedule it first.");
            }
        }
        if (!conflicts.isEmpty()) {
            throw new ConflictException("The employment dates conflict with a scheduled substitute holiday. No change was "
                    + "made.", conflicts);
        }
    }

    @Transactional
    public AdminEmployeeView update(UUID id, UpdateEmployeeRequest r, Actor actor) {
        // Row lock first: leave submissions lock the same row, so a date edit and a submission cannot interleave.
        Employee e = employees.findForUpdate(id).orElseThrow(() -> new NotFoundException("Employee not found."));
        UserIdentity identity = identities.findByEmployeeId(id)
                .orElseThrow(() -> new IllegalStateException("Employee without a login identity"));
        if (r.version() != e.version) {
            throw new ConflictException("The record was changed by someone else. Reload it and try again.");
        }

        Map<String, String> errors = new LinkedHashMap<>();
        String identityNumber = EligibilityRules.normalizeIdentityNumber(r.identityNumber());
        if (identityNumber == null) {
            errors.put("identityNumber", "Must be 12 digits (hyphens allowed).");
        }
        String phone = EligibilityRules.normalizePhone(r.phone());
        if ("INVALID".equals(phone)) {
            errors.put("phone", "Enter a valid phone number.");
        }
        errors.putAll(EligibilityRules.validateEmployment(r.dateOfBirth(), r.joinDate(), r.lastWorkingDay(), today()));
        List<SalaryVersion> history = salaries.findByEmployeeIdOrderByEffectiveFromDesc(id);
        LocalDate earliest = history.stream().map(s -> s.effectiveFrom).min(LocalDate::compareTo).orElse(null);
        // Moving the join date into a month before the first salary needs a salary from that month. It is supplied
        // with the correction and added in the same transaction, so the record is never inconsistent. Ordinary salary
        // additions (addSalaryVersion) still cannot start before the join month.
        boolean needsJoinMonthSalary = earliest != null && earliest.isAfter(startOfMonth(r.joinDate()));
        if (!errors.containsKey("joinDate") && !errors.containsKey("dateOfBirth")) {
            if (needsJoinMonthSalary && r.joinMonthSalary() == null) {
                errors.put("joinDate", "Salary history starts after this join month. Enter the salary that applies "
                        + "from the new join month to correct the join date.");
                errors.put("joinMonthSalary", "Required when the join date moves into a month before the first salary.");
            } else if (!needsJoinMonthSalary && r.joinMonthSalary() != null) {
                errors.put("joinMonthSalary", "Only allowed when the join date moves into a month before the first salary.");
            }
        } else if (r.joinMonthSalary() != null && !needsJoinMonthSalary) {
            errors.put("joinMonthSalary", "Only allowed when the join date moves into a month before the first salary.");
        }
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }
        assertLeaveStaysWithinEmployment(id, e, r.joinDate(), r.lastWorkingDay());
        assertSubstituteDaysStayWithinEmployment(id, e, r.joinDate(), r.lastWorkingDay());
        revalidation.assertOvertimeStaysWithinEmployment(id, e.employeeNo, e.joinDate, r.joinDate(), e.lastWorkingDay,
                r.lastWorkingDay(), actor);
        // The payroll month guard, after the employee lock and the revalidation (plan 5.3): a change to employment dates or
        // the date of birth (age) touches every month from the earliest changed date to December.
        LocalDate changedFrom = null;
        if (!Objects.equals(e.joinDate, r.joinDate())) changedFrom = earliest(changedFrom, e.joinDate, r.joinDate());
        if (!Objects.equals(e.lastWorkingDay, r.lastWorkingDay())) changedFrom = earliest(changedFrom, e.lastWorkingDay, r.lastWorkingDay());
        if (!Objects.equals(e.dateOfBirth, r.dateOfBirth())) changedFrom = LocalDate.of(2026, 1, 1);
        if (changedFrom != null) {
            monthGuard.assertMonthsOpen(PayrollMonths.from(changedFrom), PayrollMonthGuard.Change.EMPLOYMENT_DATES);
        }

        TaxDeclarations newDecl = new TaxDeclarations(r.taxResidency(), r.maritalStatus(), r.dependants());
        Map<String, Object> changes = new LinkedHashMap<>();
        List<String> sensitiveChanged = new ArrayList<>();
        diff(changes, "fullName", e.fullName, r.fullName().trim());
        diff(changes, "joinDate", e.joinDate, r.joinDate());
        diff(changes, "lastWorkingDay", e.lastWorkingDay, r.lastWorkingDay());
        diff(changes, "taxResidency", e.taxResidency, newDecl.taxResidency());
        diff(changes, "maritalStatus", e.maritalStatus, newDecl.maritalStatus());
        diff(changes, "dependants", e.dependants, newDecl.dependants());
        String newEmail = r.loginEmail().trim().toLowerCase(Locale.ROOT);
        if (!Objects.equals(e.identityNumber, identityNumber)) sensitiveChanged.add("identityNumber");
        if (!Objects.equals(e.dateOfBirth, r.dateOfBirth())) sensitiveChanged.add("dateOfBirth");
        if (!Objects.equals(e.phone, phone)) sensitiveChanged.add("phone");
        if (!Objects.equals(identity.email, newEmail)) {
            // A person who signs in through the identity provider (an active link exists) has their login email held there too. Editing only this
            // application's copy would leave the two disagreeing, so it goes through the verified "Change login email" flow instead.
            Integer linked = jdbc.sql("SELECT count(*) FROM identity_link WHERE user_identity_id = ? AND status = 'ACTIVE'").param(identity.id).query(Integer.class).single();
            if (linked != null && linked > 0) {
                throw new ValidationFailedException("loginEmail", "This person signs in through the identity provider. Use “Change login email” in their sign-in access section, which verifies the new address.");
            }
            sensitiveChanged.add("loginEmail");
        }
        if (changes.isEmpty() && sensitiveChanged.isEmpty()) {
            return adminView(e, identity, history);
        }

        e.fullName = r.fullName().trim();
        e.identityNumber = identityNumber;
        e.dateOfBirth = r.dateOfBirth();
        e.phone = phone;
        e.joinDate = r.joinDate();
        e.lastWorkingDay = r.lastWorkingDay();
        e.applyDeclarations(newDecl);
        e.updatedAt = Instant.now(clock);
        identity.email = newEmail;
        SalaryVersion correction = null;
        if (needsJoinMonthSalary) {
            correction = new SalaryVersion(id, startOfMonth(r.joinDate()), r.joinMonthSalary(),
                    "Join date corrected", Instant.now(clock), actor.userId());
        }
        try {
            employees.saveAndFlush(e);
            identities.saveAndFlush(identity);
            if (correction != null) {
                salaries.saveAndFlush(correction);
            }
        } catch (DataIntegrityViolationException ex) {
            throw IdentityService.toConflict(ex);
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("employeeNo", e.employeeNo);
        summary.put("changed", changes);
        if (!sensitiveChanged.isEmpty()) {
            summary.put("sensitiveFieldsChanged", sensitiveChanged); // names only; values are never audited
        }
        if (correction != null) {
            summary.put("salaryVersionAdded", Map.of("effectiveFrom", correction.effectiveFrom.toString(),
                    "monthlyBasicSalary", correction.monthlyBasicSalary.toPlainString()));
        }
        audit.record(actor, "EMPLOYEE_UPDATED", TARGET, e.id, summary);
        if (correction != null) {
            Map<String, Object> salarySummary = new LinkedHashMap<>();
            salarySummary.put("employeeNo", e.employeeNo);
            salarySummary.put("effectiveFrom", correction.effectiveFrom.toString());
            salarySummary.put("monthlyBasicSalary", correction.monthlyBasicSalary.toPlainString());
            salarySummary.put("reason", correction.reason);
            audit.record(actor, "SALARY_VERSION_ADDED", TARGET, e.id, salarySummary);
        }
        return adminView(e, identity, salaries.findByEmployeeIdOrderByEffectiveFromDesc(id));
    }

    private static LocalDate earliest(LocalDate current, LocalDate a, LocalDate b) {
        LocalDate best = current;
        for (LocalDate d : new LocalDate[] {a, b}) {
            if (d != null && (best == null || d.isBefore(best))) best = d;
        }
        return best;
    }

    @Transactional
    public AdminEmployeeView addSalaryVersion(UUID id, AddSalaryVersionRequest r, Actor actor) {
        // Row lock first (as in update): the overtime revalidation below must not interleave with an overtime
        // submission or decision for the same employee.
        Employee e = employees.findForUpdate(id).orElseThrow(() -> new NotFoundException("Employee not found."));
        UserIdentity identity = identities.findByEmployeeId(id)
                .orElseThrow(() -> new IllegalStateException("Employee without a login identity"));
        Map<String, String> errors = new LinkedHashMap<>();
        if (r.effectiveFrom().getDayOfMonth() != 1) {
            errors.put("effectiveFrom", "Must be the first day of a month.");
        } else if (r.effectiveFrom().isBefore(startOfMonth(e.joinDate))) {
            errors.put("effectiveFrom", "Cannot start before the employee's join month.");
        }
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }
        // A salary applies only from its effective month until the next salary; refuse it if that would make a pending
        // or approved overtime entry unsupported (D-42, D-45). Nothing is written or audited as a success in that case.
        revalidation.assertNoLiveEntryBecomesUnsupported(id, e.employeeNo,
                new SalaryChange(r.effectiveFrom(), r.monthlyBasicSalary()), actor);
        monthGuard.assertMonthsOpen(PayrollMonths.from(r.effectiveFrom()), PayrollMonthGuard.Change.SALARY_CHANGE);
        SalaryVersion version = new SalaryVersion(id, r.effectiveFrom(), r.monthlyBasicSalary(), r.reason().trim(),
                Instant.now(clock), actor.userId());
        try {
            salaries.saveAndFlush(version);
        } catch (DataIntegrityViolationException ex) {
            throw IdentityService.toConflict(ex);
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("employeeNo", e.employeeNo);
        summary.put("effectiveFrom", version.effectiveFrom.toString());
        summary.put("monthlyBasicSalary", version.monthlyBasicSalary.toPlainString());
        summary.put("reason", version.reason);
        audit.record(actor, "SALARY_VERSION_ADDED", TARGET, id, summary);
        return adminView(e, identity, salaries.findByEmployeeIdOrderByEffectiveFromDesc(id));
    }

    // ---- reads: one method per projection -------------------------------------------------------------

    @Transactional(readOnly = true)
    public PageView<AdminEmployeeSummary> listForAdmin(String query, int page, int size) {
        Page<Employee> result = search(query, page, size);
        Map<UUID, UserIdentity> byEmployee = identitiesFor(result);
        return toPage(result, e -> {
            UserIdentity i = byEmployee.get(e.id);
            return new AdminEmployeeSummary(e.id, e.employeeNo, e.fullName, i == null ? null : i.email,
                    i == null ? null : i.role, e.joinDate, e.lastWorkingDay,
                    Declarations.assess(e.declarations()).status());
        });
    }

    @Transactional(readOnly = true)
    public PageView<OfficerEmployeeSummary> listForOfficer(String query, int page, int size) {
        Page<Employee> result = search(query, page, size);
        Map<UUID, UserIdentity> byEmployee = identitiesFor(result);
        return toPage(result, e -> {
            UserIdentity i = byEmployee.get(e.id);
            return new OfficerEmployeeSummary(e.id, e.employeeNo, e.fullName, i == null ? null : i.role,
                    e.joinDate, e.lastWorkingDay, Declarations.assess(e.declarations()).status());
        });
    }

    @Transactional(readOnly = true)
    public AdminEmployeeView getForAdmin(UUID id) {
        Employee e = employees.findById(id).orElseThrow(() -> new NotFoundException("Employee not found."));
        return adminView(e, identityOf(id), salaries.findByEmployeeIdOrderByEffectiveFromDesc(id));
    }

    @Transactional(readOnly = true)
    public OfficerEmployeeView getForOfficer(UUID id) {
        Employee e = employees.findById(id).orElseThrow(() -> new NotFoundException("Employee not found."));
        UserIdentity identity = identityOf(id);
        return new OfficerEmployeeView("OFFICER", e.id, e.employeeNo, e.fullName,
                Masking.identityNumber(e.identityNumber), identity.role, e.joinDate, e.lastWorkingDay,
                e.declarations(), Declarations.assess(e.declarations()), salaryViews(id));
    }

    @Transactional(readOnly = true)
    public SelfProfileView selfProfile(UUID employeeId) {
        if (employeeId == null) {
            throw new NotFoundException("No employee profile for this account.");
        }
        Employee e = employees.findById(employeeId).orElseThrow(() -> new NotFoundException("Profile not found."));
        UserIdentity identity = identityOf(employeeId);
        return new SelfProfileView("SELF", e.id, e.employeeNo, e.fullName, Masking.identityNumber(e.identityNumber),
                e.dateOfBirth, identity.email, e.phone, identity.role, e.joinDate, e.lastWorkingDay,
                e.declarations());
    }

    @Transactional(readOnly = true)
    public List<AuditEntryView> auditFor(UUID employeeId, int limit) {
        if (!employees.existsById(employeeId)) {
            throw new NotFoundException("Employee not found.");
        }
        List<AuditEvent> events = audit.recentFor(TARGET, employeeId, limit);
        return events.stream()
                .map(a -> new AuditEntryView(a.id, a.occurredAt, a.actorLabel, a.action, a.summary))
                .toList();
    }

    // ---- helpers ----------------------------------------------------------------------------------------

    private Page<Employee> search(String query, int page, int size) {
        PageRequest pr = PageRequest.of(page, size, Sort.by("employeeNo").ascending());
        if (query == null || query.isBlank()) {
            return employees.findAll(pr);
        }
        String escaped = query.trim().toLowerCase(Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%")
                .replace("_", "\\_");
        return employees.search("%" + escaped + "%", pr);
    }

    private Map<UUID, UserIdentity> identitiesFor(Page<Employee> page) {
        List<UUID> ids = page.getContent().stream().map(e -> e.id).toList();
        return identities.findByEmployeeIdIn(ids).stream()
                .collect(Collectors.toMap(i -> i.employeeId, Function.identity()));
    }

    private static <T, R> PageView<R> toPage(Page<T> page, Function<T, R> mapper) {
        return new PageView<>(page.getContent().stream().map(mapper).toList(), page.getNumber(), page.getSize(),
                page.getTotalElements(), page.getTotalPages());
    }

    private UserIdentity identityOf(UUID employeeId) {
        return identities.findByEmployeeId(employeeId)
                .orElseThrow(() -> new IllegalStateException("Employee without a login identity"));
    }

    private List<SalaryVersionView> salaryViews(UUID employeeId) {
        return salaries.findByEmployeeIdOrderByEffectiveFromDesc(employeeId).stream()
                .map(s -> new SalaryVersionView(s.id, s.effectiveFrom, s.monthlyBasicSalary, s.reason)).toList();
    }

    private AdminEmployeeView adminView(Employee e, UserIdentity identity, List<SalaryVersion> history) {
        List<SalaryVersionView> salary = history.stream()
                .sorted((a, b) -> b.effectiveFrom.compareTo(a.effectiveFrom))
                .map(s -> new SalaryVersionView(s.id, s.effectiveFrom, s.monthlyBasicSalary, s.reason)).toList();
        return new AdminEmployeeView("ADMIN", e.id, e.employeeNo, e.fullName, e.identityNumber, e.dateOfBirth,
                e.citizenship, identity.email, e.phone, identity.role, e.joinDate, e.lastWorkingDay,
                e.declarations(), Declarations.assess(e.declarations()), salary, e.version, e.createdAt, e.updatedAt);
    }

    private static Map<String, Object> declarationMap(TaxDeclarations d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("taxResidency", d.taxResidency().name());
        m.put("maritalStatus", d.maritalStatus().name());
        m.put("dependants", d.dependants().name());
        return m;
    }

    private static void diff(Map<String, Object> changes, String field, Object from, Object to) {
        if (!Objects.equals(from, to)) {
            Map<String, Object> pair = new LinkedHashMap<>();
            pair.put("from", from == null ? null : from.toString());
            pair.put("to", to == null ? null : to.toString());
            changes.put(field, pair);
        }
    }

    private LocalDate today() {
        return companyTime.today();
    }

    static LocalDate startOfMonth(LocalDate d) {
        return d.withDayOfMonth(1);
    }

    static Set<Role> creatableRoles() {
        return Set.of(Role.EMPLOYEE, Role.PAYROLL_OFFICER);
    }
}
