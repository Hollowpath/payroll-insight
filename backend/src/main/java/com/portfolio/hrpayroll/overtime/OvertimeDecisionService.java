package com.portfolio.hrpayroll.overtime;

import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.leave.CalendarYearService;
import com.portfolio.hrpayroll.notification.RequestNotifications;
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.common.ApiExceptions.NotFoundException;
import com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException;
import com.portfolio.hrpayroll.employee.OccupationalClassification;
import com.portfolio.hrpayroll.identity.Role;
import com.portfolio.hrpayroll.leave.HolidayService;
import com.portfolio.hrpayroll.leave.LeaveCalendar;
import com.portfolio.hrpayroll.leave.PayrollMonthGuard;
import com.portfolio.hrpayroll.leave.SubstituteHolidayService;
import com.portfolio.hrpayroll.overtime.OvertimeViews.OvertimeApprovalView;
import com.portfolio.hrpayroll.overtime.OvertimeViews.OvertimeApprovalsView;
import com.portfolio.hrpayroll.security.AppPrincipal;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Overtime approval and rejection (D-35..D-48). Routing matches leave: the Payroll Officer decides Employees' entries
 * and the Admin decides the Officer's; nobody decides their own.
 *
 * <p>Both outcomes take the locks in the fixed order: shared calendar lock, then the entry's employee row, then the
 * overtime row. That serializes a decision with that employee's submissions, salary, classification and employment
 * changes, so a rejection racing a resubmission can never leave two live entries or a stale reservation. Only a
 * Pending entry can be decided, exactly once.
 *
 * <p>Approval rechecks, inside the same transaction, everything that must still hold for pay to be correct; rejection
 * needs none of that and stays possible while the calendar is Draft. Approval keeps the entry's reservation and date;
 * rejection releases both. Refused attempts are audited in their own transaction so the record survives the rollback.
 */
@Service
public class OvertimeDecisionService {
    private static final String SELECT = "select o.id, o.employee_id, e.employee_no, e.full_name, u.role, o.work_date, "
            + "o.minutes, o.reason, o.status, o.submitted_at, coalesce(de.full_name, du.display_name), o.decided_at, "
            + "o.decision_reason, o.version, o.invalidated_at, coalesce(ie.full_name, iu.display_name), o.invalidation_reason "
            + "from overtime_entry o join employee e on e.id = o.employee_id "
            + "join user_identity u on u.employee_id = o.employee_id "
            + "left join user_identity du on du.id = o.decided_by left join employee de on de.id = du.employee_id "
            + "left join user_identity iu on iu.id = o.invalidated_by left join employee ie on ie.id = iu.employee_id ";

    private record Row(UUID id, UUID employeeId, LocalDate workDate, int minutes, String status) {}

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final PayrollMonthGuard monthGuard;
    private final Clock clock;
    private final PlatformTransactionManager txManager;
    private final RequestNotifications notifications;
    private final CalendarYearService calendarYears;
    private final SubstituteHolidayService substitutes;

    public OvertimeDecisionService(JdbcClient jdbc, AuditService audit, PayrollMonthGuard monthGuard, Clock clock,
                                   PlatformTransactionManager txManager, RequestNotifications notifications,
                                   CalendarYearService calendarYears, SubstituteHolidayService substitutes) {
        this.substitutes = substitutes;
        this.notifications = notifications;
        this.calendarYears = calendarYears;
        this.jdbc = jdbc;
        this.audit = audit;
        this.monthGuard = monthGuard;
        this.clock = clock;
        this.txManager = txManager;
    }

    // ---- inbox ---------------------------------------------------------------------------------------------

    /** Entries the caller may decide (default PENDING, or ALL) with the live pending count. */
    @Transactional(readOnly = true)
    public OvertimeApprovalsView approvals(AppPrincipal p, boolean pendingOnly) {
        Role requesterRole = requesterRoleDecidedBy(p.role());
        String where = "where u.role = :role " + (pendingOnly ? "and o.status = 'PENDING' " : "");
        List<OvertimeApprovalView> items = jdbc.sql(SELECT + where + "order by o.submitted_at, o.id limit 500")
                .param("role", requesterRole.name()).query(OvertimeDecisionService::map).list();
        long pending = jdbc.sql("select count(*) from overtime_entry o join user_identity u on u.employee_id = o.employee_id "
                + "where o.status = 'PENDING' and u.role = :role").param("role", requesterRole.name())
                .query(Long.class).single();
        return new OvertimeApprovalsView(items, pending);
    }

    /** The Payroll Officer decides Employees' entries; the Admin decides the Payroll Officer's. */
    static Role requesterRoleDecidedBy(Role approver) {
        return switch (approver) {
            case PAYROLL_OFFICER -> Role.EMPLOYEE;
            case ADMIN -> Role.PAYROLL_OFFICER;
            default -> throw new AccessDeniedException("Not an approver.");
        };
    }

    // ---- decide --------------------------------------------------------------------------------------------

    @Transactional
    public OvertimeApprovalView decide(AppPrincipal p, UUID id, boolean approve, String noteInput) {
        // The employee id never changes, so it can be read before the locks that must be taken in a fixed order.
        UUID employeeId = jdbc.sql("select employee_id from overtime_entry where id = :id").param("id", id)
                .query(UUID.class).optional().orElseThrow(() -> new NotFoundException("Overtime entry not found."));
        // 1. shared calendar lock, 2. the employee's row, 3. the overtime row.
        jdbc.sql("select count(*) from (select pg_advisory_xact_lock_shared(:k)) s")
                .param("k", HolidayService.CALENDAR_LOCK_KEY).query(Long.class).single();
        jdbc.sql("select id from employee where id = :e for update").param("e", employeeId).query(UUID.class)
                .optional().orElseThrow(() -> new NotFoundException("Employee not found."));
        Row row = jdbc.sql("select id, employee_id, work_date, minutes, status from overtime_entry where id = :id for update")
                .param("id", id).query((rs, n) -> new Row(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getObject(3, LocalDate.class), rs.getInt(4), rs.getString(5)))
                .optional().orElseThrow(() -> new NotFoundException("Overtime entry not found."));

        Role requesterRole = jdbc.sql("select role from user_identity where employee_id = :e").param("e", employeeId)
                .query(String.class).single().transform(Role::valueOf);
        boolean self = employeeId.equals(p.employeeId());
        Role required = requesterRole == Role.PAYROLL_OFFICER ? Role.ADMIN : Role.PAYROLL_OFFICER;
        if (self || p.role() != required) {
            refuse(p, row, self ? "SELF_DECISION" : "NOT_THE_APPROVER");
            throw new AccessDeniedException("You cannot decide this overtime entry.");
        }
        if (!"PENDING".equals(row.status())) {
            refuse(p, row, "NOT_PENDING");
            throw new ConflictException("This overtime entry has already been " + row.status().toLowerCase()
                    + ". Refresh the list.");
        }

        String note = noteInput == null ? null : noteInput.trim();
        Map<String, String> errors = new LinkedHashMap<>();
        if (!approve && (note == null || note.isEmpty())) {
            errors.put("reason", "A reason is required.");
        } else if (note != null && note.length() > 500) {
            errors.put("reason", "Use at most 500 characters.");
        }
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }
        String cleanNote = note == null || note.isEmpty() ? null : note;

        if (approve) {
            recheck(p, row);
        }
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        int updated = jdbc.sql("update overtime_entry set status = :s, decided_by = :by, decided_at = :t, "
                        + "decision_reason = :r, version = version + 1 where id = :id and status = 'PENDING'")
                .param("s", approve ? "APPROVED" : "REJECTED").param("by", p.userId()).param("t", now)
                .param("r", cleanNote).param("id", id).update();
        if (updated != 1) {
            throw new ConflictException("This overtime entry was changed by someone else. Refresh the list.");
        }
        Map<String, Object> summary = summary(row);
        summary.put("previousStatus", "PENDING");
        if (cleanNote != null) summary.put("reason", cleanNote);
        audit.record(p.asActor(), approve ? "OVERTIME_APPROVED" : "OVERTIME_REJECTED", "OVERTIME_ENTRY", id, summary);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("workDate", row.workDate().toString());
        details.put("minutes", row.minutes());
        notifications.decided(RequestNotifications.Kind.OVERTIME, p, row.employeeId(), id, approve, details);
        return jdbc.sql(SELECT + "where o.id = :id").param("id", id).query(OvertimeDecisionService::map).single();
    }

    /**
     * Everything that must still be true for an approval: the calendar year Complete, the date inside inclusive
     * employment, a Monday-Friday that is not a configured holiday, an effective standard non-manual classification, an
     * effective salary at or below RM4,000, and an open payroll month. Each failure is a refused, audited 409.
     */
    private void recheck(AppPrincipal p, Row row) {
        LocalDate d = row.workDate();
        String status = jdbc.sql("select status from holiday_calendar_year where calendar_year = :y").param("y", d.getYear())
                .query(String.class).optional().orElse("DRAFT");
        if (!"COMPLETE".equals(status)) {
            fail(p, row, "CALENDAR_NOT_COMPLETE", "The " + d.getYear() + " holiday calendar is not Complete, so this entry "
                    + "cannot be approved until the Admin marks it Complete. It can still be rejected.");
        }
        String legacy = calendarYears.overtimeBlockedReason(d.getYear());
        if (legacy != null) {
            fail(p, row, "CALENDAR_NEEDS_RECOMPLETION", legacy);
        }
        LocalDate[] employment = jdbc.sql("select join_date, last_working_day from employee where id = :e")
                .param("e", row.employeeId())
                .query((rs, n) -> new LocalDate[]{rs.getObject(1, LocalDate.class), rs.getObject(2, LocalDate.class)}).single();
        if (d.isBefore(employment[0]) || (employment[1] != null && d.isAfter(employment[1]))) {
            fail(p, row, "OUTSIDE_EMPLOYMENT", "The overtime date " + d + " is outside the employee's employment dates.");
        }
        if (!LeaveCalendar.isWeekday(d)) {
            fail(p, row, "NOT_A_WORKING_DAY", "The overtime date " + d + " is not a Monday to Friday working day.");
        }
        if (jdbc.sql("select count(*) from holiday where holiday_date = :d").param("d", d).query(Long.class).single() > 0) {
            fail(p, row, "COMPANY_HOLIDAY", "The overtime date " + d + " is now a company holiday.");
        }
        if (substitutes.isScheduled(row.employeeId(), d)) {
            fail(p, row, "SUBSTITUTE_HOLIDAY", "The overtime date " + d + " is the employee's scheduled substitute holiday.");
        }
        OccupationalClassification classification = jdbc.sql("select classification from employee_classification "
                        + "where employee_id = :e and effective_from <= :d order by effective_from desc limit 1")
                .param("e", row.employeeId()).param("d", d)
                .query((rs, n) -> OccupationalClassification.valueOf(rs.getString(1))).optional().orElse(null);
        if (classification == null) {
            fail(p, row, "CLASSIFICATION_UNDECLARED", "No occupational classification is declared for " + d + ".");
        }
        if (classification != OccupationalClassification.STANDARD_NON_MANUAL) {
            fail(p, row, "CLASSIFICATION_UNSUPPORTED", "Overtime is not supported for the employee's classification on " + d + ".");
        }
        BigDecimal salary = jdbc.sql("select monthly_basic_salary from salary_version where employee_id = :e "
                        + "and effective_from <= :d order by effective_from desc limit 1")
                .param("e", row.employeeId()).param("d", d).query(BigDecimal.class).optional().orElse(null);
        if (salary == null) {
            fail(p, row, "SALARY_MISSING", "No monthly basic salary is in effect on " + d + ".");
        }
        if (!OvertimeSupportRule.supported(classification, salary)) {
            fail(p, row, "SALARY_ABOVE_THRESHOLD", "The monthly basic salary on " + d + " is above RM"
                    + OvertimeSupportRule.SALARY_THRESHOLD.toPlainString() + ", so overtime is not supported.");
        }
        try {
            monthGuard.assertMonthsOpen(Set.of(YearMonth.from(d)), PayrollMonthGuard.Change.APPROVE_OVERTIME);
        } catch (ConflictException e) {
            refuse(p, row, "PAYROLL_MONTH_LOCKED");
            throw e;
        }
    }

    private void fail(AppPrincipal p, Row row, String code, String message) {
        refuse(p, row, code);
        throw new ConflictException(message, Map.of("workDate", "Cannot be approved: " + code.toLowerCase().replace('_', ' ') + "."));
    }

    /** Refused attempts are audited in their own transaction so the record survives the rollback of the attempt. */
    private void refuse(AppPrincipal p, Row row, String why) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.executeWithoutResult(s -> {
            Map<String, Object> summary = summary(row);
            summary.put("previousStatus", row.status());
            summary.put("refusedBecause", why);
            audit.record(p.asActor(), "OVERTIME_DECISION_REFUSED", "OVERTIME_ENTRY", row.id(), summary);
        });
    }

    private static Map<String, Object> summary(Row row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("employeeId", row.employeeId().toString());
        m.put("workDate", row.workDate().toString());
        m.put("minutes", row.minutes());
        return m;
    }

    private static OvertimeApprovalView map(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        java.sql.Timestamp decided = rs.getTimestamp(12);
        return new OvertimeApprovalView(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                rs.getString(4), Role.valueOf(rs.getString(5)), rs.getObject(6, LocalDate.class), rs.getInt(7),
                rs.getString(8), rs.getString(9), rs.getTimestamp(10).toInstant(), rs.getString(11),
                decided == null ? null : decided.toInstant(), rs.getString(13), rs.getLong(14),
                rs.getTimestamp(15) == null ? null : rs.getTimestamp(15).toInstant(), rs.getString(16), rs.getString(17));
    }
}
