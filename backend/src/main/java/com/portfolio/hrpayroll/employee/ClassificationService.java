package com.portfolio.hrpayroll.employee;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.common.CompanyTime;
import com.portfolio.hrpayroll.common.ApiExceptions.NotFoundException;
import com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException;
import com.portfolio.hrpayroll.employee.ClassificationViews.ClassificationEntry;
import com.portfolio.hrpayroll.employee.ClassificationViews.ClassificationView;
import com.portfolio.hrpayroll.employee.EmployeeRequests.DeclareClassificationRequest;
import com.portfolio.hrpayroll.leave.PayrollMonthGuard;
import com.portfolio.hrpayroll.overtime.OvertimeRevalidation;
import com.portfolio.hrpayroll.overtime.OvertimeRevalidation.ClassificationChange;
import com.portfolio.hrpayroll.payroll.run.PayrollMonths;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Effective-dated occupational classification (D-41, D-48). Declarations are append-only: a new one applies from its
 * effective date until the next declaration replaces it. "No declaration in force" is reported as NOT_DECLARED, never as
 * a classification. Authorization is enforced by the callers (the controllers).
 */
@Service
public class ClassificationService {
    private static final String TARGET = "EMPLOYEE";

    private final EmployeeRepository employees;
    private final EmployeeClassificationRepository classifications;
    private final OvertimeRevalidation revalidation;
    private final AuditService audit;
    private final Clock clock;
    private final CompanyTime companyTime;
    private final PayrollMonthGuard monthGuard;

    public ClassificationService(EmployeeRepository employees, EmployeeClassificationRepository classifications,
                                 OvertimeRevalidation revalidation, AuditService audit, Clock clock,
                                 CompanyTime companyTime, PayrollMonthGuard monthGuard) {
        this.monthGuard = monthGuard;
        this.companyTime = companyTime;
        this.employees = employees;
        this.classifications = classifications;
        this.revalidation = revalidation;
        this.audit = audit;
        this.clock = clock;
    }

    /** The declaration in force on {@code date}: the latest one effective on or before it, if any. */
    @Transactional(readOnly = true)
    public Optional<EmployeeClassification> effectiveOn(UUID employeeId, LocalDate date) {
        return classifications.findFirstByEmployeeIdAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(employeeId, date);
    }

    @Transactional(readOnly = true)
    public ClassificationView view(UUID employeeId) {
        if (employeeId == null || !employees.existsById(employeeId)) {
            throw new NotFoundException("Employee not found.");
        }
        return build(employeeId);
    }

    @Transactional
    public ClassificationView declare(UUID employeeId, DeclareClassificationRequest r, Actor actor) {
        // The employee row lock comes first, as for every other employee-scoped change: it serializes this declaration
        // and its revalidation with overtime submissions, salary changes and employment-date edits for the same person.
        Employee e = employees.findForUpdate(employeeId).orElseThrow(() -> new NotFoundException("Employee not found."));
        Map<String, String> errors = new LinkedHashMap<>();
        if (r.effectiveFrom().isBefore(e.joinDate)) {
            errors.put("effectiveFrom", "Cannot be before the join date (" + e.joinDate + ").");
        } else if (r.effectiveFrom().getYear() > 2100) {
            errors.put("effectiveFrom", "Enter a date no later than 2100.");
        }
        String reason = r.reason().trim();
        if (reason.isEmpty()) {
            errors.put("reason", "A reason is required.");
        }
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }
        if (classifications.existsByEmployeeIdAndEffectiveFrom(employeeId, r.effectiveFrom())) {
            throw new ConflictException("A classification is already declared effective from " + r.effectiveFrom()
                    + ". Declarations are never edited; choose a later effective date.",
                    Map.of("effectiveFrom", "Already declared for this date."));
        }
        revalidation.assertNoLiveEntryBecomesUnsupported(employeeId, e.employeeNo,
                new ClassificationChange(r.effectiveFrom(), r.classification()), actor);
        monthGuard.assertMonthsOpen(PayrollMonths.from(r.effectiveFrom()), PayrollMonthGuard.Change.CLASSIFICATION_CHANGE);

        Optional<EmployeeClassification> previous = effectiveOn(employeeId, r.effectiveFrom());
        EmployeeClassification declared = new EmployeeClassification(employeeId, r.effectiveFrom(), r.classification(),
                reason, Instant.now(clock), actor.userId());
        try {
            classifications.saveAndFlush(declared);
        } catch (DataIntegrityViolationException ex) {
            throw new ConflictException("A classification is already declared effective from " + r.effectiveFrom() + ".",
                    Map.of("effectiveFrom", "Already declared for this date."));
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("employeeNo", e.employeeNo);
        summary.put("classification", r.classification().name());
        summary.put("effectiveFrom", r.effectiveFrom().toString());
        summary.put("reason", reason);
        summary.put("previous", previous.map(p -> p.classification().name()).orElse("NOT_DECLARED"));
        audit.record(actor, "EMPLOYEE_CLASSIFICATION_DECLARED", TARGET, employeeId, summary);
        return build(employeeId);
    }

    private ClassificationView build(UUID employeeId) {
        List<ClassificationEntry> history = classifications.findByEmployeeIdOrderByEffectiveFromDesc(employeeId).stream()
                .map(c -> new ClassificationEntry(c.id(), c.effectiveFrom(), c.classification(), c.reason(), c.createdAt))
                .toList();
        Optional<EmployeeClassification> current = effectiveOn(employeeId, companyTime.today());
        return current
                .map(c -> new ClassificationView(employeeId, "DECLARED", c.classification(), c.effectiveFrom(), history))
                .orElseGet(() -> new ClassificationView(employeeId, "NOT_DECLARED", null, null, history));
    }
}
