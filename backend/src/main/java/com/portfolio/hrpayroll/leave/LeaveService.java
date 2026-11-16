package com.portfolio.hrpayroll.leave;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.notification.RequestNotifications;
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.common.ApiExceptions.NotFoundException;
import com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException;
import com.portfolio.hrpayroll.identity.Role;
import com.portfolio.hrpayroll.leave.LeaveViews.ApprovalsView;
import com.portfolio.hrpayroll.leave.LeaveViews.Balance;
import com.portfolio.hrpayroll.leave.LeaveViews.LeaveRequestView;
import com.portfolio.hrpayroll.leave.LeaveViews.MonthCount;
import com.portfolio.hrpayroll.leave.LeaveViews.Preview;
import com.portfolio.hrpayroll.security.AppPrincipal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Annual and unpaid leave requests, balances and decisions.
 *
 * <p>Concurrency: submissions take a SHARED calendar advisory lock (so a holiday edit cannot interleave) and then the
 * employee row lock (so overlap and balance checks are serialized per employee). Decisions and cancellations lock the
 * request row, check it is still PENDING and move it exactly once; a second actor sees the new status and gets a
 * "changed" conflict. Every business change and its audit row share one transaction.
 *
 * <p>Month-lock hooks ({@link PayrollMonthGuard}) are invoked at every month-affecting step; no payroll exists yet.
 */
@Service
public class LeaveService {
    /** Technical cap that keeps one request's day-walk bounded; not a product rule. */
    private static final int MAX_SPAN_DAYS = 370;

    private static final String SELECT = "select r.id, r.employee_id, e.employee_no, e.full_name, u.role, r.leave_type, "
            + "r.start_date, r.end_date, r.counted_days, r.reason, r.status, r.submitted_at, "
            + "coalesce(de.full_name, du.display_name), r.decided_at, r.decision_reason, r.cancelled_at, r.version "
            + "from leave_request r join employee e on e.id = r.employee_id "
            + "join user_identity u on u.employee_id = r.employee_id "
            + "left join user_identity du on du.id = r.decided_by left join employee de on de.id = du.employee_id ";

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final AllocationService allocations;
    private final PayrollMonthGuard monthGuard;
    private final PlatformTransactionManager txManager;
    private final Clock clock;
    private final RequestNotifications notifications;
    private final SubstituteHolidayService substitutes;

    public LeaveService(JdbcClient jdbc, AuditService audit, AllocationService allocations,
                        PayrollMonthGuard monthGuard, PlatformTransactionManager txManager, Clock clock,
                        RequestNotifications notifications, SubstituteHolidayService substitutes) {
        this.substitutes = substitutes;
        this.notifications = notifications;
        this.jdbc = jdbc;
        this.audit = audit;
        this.allocations = allocations;
        this.monthGuard = monthGuard;
        this.txManager = txManager;
        this.clock = clock;
    }

    // ---- reads ---------------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public List<LeaveRequestView> mine(AppPrincipal p) {
        return withMonths(jdbc.sql(SELECT + "where r.employee_id = :e order by r.start_date desc, r.submitted_at desc")
                .param("e", p.employeeId()).query(this::map).list());
    }

    /** Working-day count and balance effect for the form. Read-only: takes no locks and reserves nothing. */
    @Transactional(readOnly = true)
    public Preview preview(AppPrincipal p, LeaveType type, LocalDate start, LocalDate end) {
        validateRange(type, start, end);
        SortedMap<YearMonth, Integer> byMonth = LeaveCalendar.countByMonth(start, end,
                nonWorkingDates(p.employeeId(), start, end));
        int counted = LeaveCalendar.total(byMonth);
        Balance balance = allocations.computeBalance(p.employeeId(), start.getYear());
        Integer after = type == LeaveType.ANNUAL ? balance.available() - counted : null;
        return new Preview(counted, monthCounts(byMonth), type == LeaveType.ANNUAL ? balance : null, after);
    }

    /** Requests the caller may decide (approvals inbox) with the live pending count. status: null/PENDING or ALL. */
    @Transactional(readOnly = true)
    public ApprovalsView approvals(AppPrincipal p, LeaveStatus status) {
        Role requesterRole = requesterRoleDecidedBy(p.role());
        return new ApprovalsView(listByRequesterRole(requesterRole, status), pendingCount(requesterRole),
                overtimePendingCount(requesterRole));
    }

    /** Management listing: the Admin sees every request, the Payroll Officer sees Employees' requests. */
    @Transactional(readOnly = true)
    public List<LeaveRequestView> management(AppPrincipal p, LeaveStatus status) {
        return listByRequesterRole(p.role() == Role.ADMIN ? null : Role.EMPLOYEE, status);
    }

    private List<LeaveRequestView> listByRequesterRole(Role requesterRole, LeaveStatus status) {
        StringBuilder sql = new StringBuilder(SELECT).append("where 1 = 1 ");
        Map<String, Object> params = new LinkedHashMap<>();
        if (requesterRole != null) {
            sql.append("and u.role = :role ");
            params.put("role", requesterRole.name());
        }
        if (status != null) {
            sql.append("and r.status = :status ");
            params.put("status", status.name());
        }
        sql.append("order by r.submitted_at, r.id limit 500");
        return withMonths(jdbc.sql(sql.toString()).params(params).query(this::map).list());
    }

    private long pendingCount(Role requesterRole) {
        return jdbc.sql("select count(*) from leave_request r join user_identity u on u.employee_id = r.employee_id "
                + "where r.status = 'PENDING' and u.role = :role").param("role", requesterRole.name())
                .query(Long.class).single();
    }

    /** Pending overtime entries the caller may decide: kept separate so the leave count keeps its meaning. */
    private long overtimePendingCount(Role requesterRole) {
        return jdbc.sql("select count(*) from overtime_entry o join user_identity u on u.employee_id = o.employee_id "
                + "where o.status = 'PENDING' and u.role = :role").param("role", requesterRole.name())
                .query(Long.class).single();
    }

    /** Employee's requests are decided by the Payroll Officer; the Payroll Officer's by the Admin. */
    static Role requesterRoleDecidedBy(Role approver) {
        return switch (approver) {
            case PAYROLL_OFFICER -> Role.EMPLOYEE;
            case ADMIN -> Role.PAYROLL_OFFICER;
            default -> throw new AccessDeniedException("Not an approver.");
        };
    }

    // ---- submit --------------------------------------------------------------------------------------------

    @Transactional
    public LeaveRequestView submit(AppPrincipal p, LeaveType type, LocalDate start, LocalDate end, String reason) {
        validateRange(type, start, end);
        UUID employeeId = p.employeeId();
        lockCalendarShared();
        // Per-employee serialization point: overlap and balance checks below are race-free against other submissions
        // and against entitlement changes (which take the same lock).
        LocalDate[] employment = jdbc.sql("select join_date, last_working_day from employee where id = :id for update")
                .param("id", employeeId)
                .query((rs, n) -> new LocalDate[]{rs.getObject(1, LocalDate.class), rs.getObject(2, LocalDate.class)})
                .optional().orElseThrow(() -> new NotFoundException("Employee not found."));
        Map<String, String> errors = new LinkedHashMap<>();
        if (start.isBefore(employment[0])) {
            errors.put("startDate", "Leave cannot start before your join date (" + employment[0] + ").");
        }
        if (employment[1] != null && end.isAfter(employment[1])) {
            errors.put("endDate", "Leave cannot end after your last working day (" + employment[1] + ").");
        }
        if (!errors.isEmpty()) throw new ValidationFailedException(errors);

        SortedMap<YearMonth, Integer> byMonth = LeaveCalendar.countByMonth(start, end,
                nonWorkingDates(employeeId, start, end));
        int counted = LeaveCalendar.total(byMonth);
        if (counted == 0) {
            throw new ValidationFailedException("startDate",
                    "The selected dates contain no working days (Monday to Friday, excluding company holidays).");
        }
        monthGuard.assertMonthsOpen(byMonth.keySet(), PayrollMonthGuard.Change.SUBMIT_LEAVE);

        List<String> overlaps = jdbc.sql("select start_date, end_date from leave_request where employee_id = :e "
                        + "and status in ('PENDING','APPROVED') and start_date <= :end and end_date >= :start "
                        + "order by start_date")
                .param("e", employeeId).param("start", start).param("end", end)
                .query((rs, n) -> rs.getObject(1, LocalDate.class) + " to " + rs.getObject(2, LocalDate.class)).list();
        if (!overlaps.isEmpty()) {
            throw new ConflictException("These dates overlap your pending or approved leave: "
                    + String.join("; ", overlaps) + ".", Map.of("startDate", "Overlaps " + String.join("; ", overlaps) + "."));
        }
        if (type == LeaveType.ANNUAL) {
            Balance b = allocations.computeBalance(employeeId, start.getYear());
            if (counted > b.available()) {
                throw new ConflictException("This request needs " + counted + " day(s) but only " + b.available()
                        + " annual leave day(s) are available for " + start.getYear() + ".",
                        Map.of("endDate", "Only " + b.available() + " day(s) available."));
            }
        }

        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        String cleanReason = reason == null || reason.isBlank() ? null : reason.trim();
        try {
            jdbc.sql("insert into leave_request (id, employee_id, leave_type, start_date, end_date, counted_days, reason, "
                            + "status, submitted_by, submitted_at, version) values (:id, :e, :t, :s, :en, :c, :r, "
                            + "'PENDING', :by, :at, 0)")
                    .param("id", id).param("e", employeeId).param("t", type.name()).param("s", start).param("en", end)
                    .param("c", counted).param("r", cleanReason).param("by", p.userId()).param("at", now).update();
        } catch (DataIntegrityViolationException e) {
            // The exclusion constraint is the database backstop for the overlap check above.
            throw new ConflictException("These dates overlap your pending or approved leave.",
                    Map.of("startDate", "Overlaps existing leave."));
        }
        for (var entry : byMonth.entrySet()) {
            jdbc.sql("insert into leave_request_month (request_id, month_start, counted_days) values (:r, :m, :c)")
                    .param("r", id).param("m", entry.getKey().atDay(1)).param("c", entry.getValue()).update();
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("employeeId", employeeId.toString());
        summary.put("leaveType", type.name());
        summary.put("startDate", start.toString());
        summary.put("endDate", end.toString());
        summary.put("countedDays", counted);
        audit.record(p.asActor(), "LEAVE_SUBMITTED", "LEAVE_REQUEST", id, summary);
        notifications.submitted(RequestNotifications.Kind.LEAVE, p, id, leaveDetails(type, start, end, counted));
        return load(id);
    }

    // ---- cancel / decide -----------------------------------------------------------------------------------

    /**
     * Requester cancels their own PENDING request, releasing its reservation. Cancelling an approved request needs
     * the approver's consent under a still-unconfirmed policy ([P]) and is intentionally not supported yet.
     */
    @Transactional
    public LeaveRequestView cancel(AppPrincipal p, UUID id) {
        Row row = lockRow(id);
        if (!row.employeeId.equals(p.employeeId())) {
            throw new NotFoundException("Leave request not found."); // never reveal other people's requests
        }
        if (row.status != LeaveStatus.PENDING) {
            throw new ConflictException(row.status == LeaveStatus.APPROVED
                    ? "This request has already been approved. Cancelling an approved request is not supported yet."
                    : "This request has already been " + row.status.name().toLowerCase() + ".");
        }
        monthGuard.assertMonthsOpen(months(id), PayrollMonthGuard.Change.CANCEL_LEAVE);
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        int updated = jdbc.sql("update leave_request set status = 'CANCELLED', cancelled_at = :t, version = version + 1 "
                        + "where id = :id and status = 'PENDING'").param("t", now).param("id", id).update();
        if (updated != 1) throw new ConflictException("This request was changed by someone else.");
        audit.record(p.asActor(), "LEAVE_CANCELLED", "LEAVE_REQUEST", id, summary(row, null));
        notifications.cancelled(p, id, leaveDetails(row.type, row.start, row.end, row.counted));
        return load(id);
    }

    @Transactional
    public LeaveRequestView decide(AppPrincipal p, UUID id, boolean approve, String reason) {
        // Canonical order: shared calendar lock, the employee's row, then the request row. A binding holiday that recounts
        // this request holds the calendar lock exclusively, so a decision is serialized with it.
        UUID requesterEmployee = jdbc.sql("select employee_id from leave_request where id = :id").param("id", id)
                .query(UUID.class).optional().orElseThrow(() -> new NotFoundException("Leave request not found."));
        lockCalendarShared();
        jdbc.sql("select id from employee where id = :e for update").param("e", requesterEmployee).query(UUID.class)
                .optional().orElseThrow(() -> new NotFoundException("Employee not found."));
        Row row = lockRow(id);
        Role requesterRole = jdbc.sql("select role from user_identity where employee_id = :e")
                .param("e", row.employeeId).query(String.class).single().transform(Role::valueOf);
        boolean self = row.employeeId.equals(p.employeeId());
        Role required = requesterRole == Role.PAYROLL_OFFICER ? Role.ADMIN : Role.PAYROLL_OFFICER;
        if (self || p.role() != required) {
            refuse(p, row, self ? "SELF_DECISION" : "NOT_THE_APPROVER");
            throw new AccessDeniedException("You cannot decide this request.");
        }
        if (row.status != LeaveStatus.PENDING) {
            throw new ConflictException("This request has already been " + row.status.name().toLowerCase()
                    + ". Refresh the list.");
        }
        String cleanReason = reason == null || reason.isBlank() ? null : reason.trim();
        if (!approve && cleanReason == null) {
            // Every rejection needs a reason; checked before any write so nothing changes or is audited.
            throw new ValidationFailedException("reason", "A reason is required.");
        }
        if (approve) {
            monthGuard.assertMonthsOpen(months(id), PayrollMonthGuard.Change.APPROVE_LEAVE);
        }
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        int updated = jdbc.sql("update leave_request set status = :s, decided_by = :by, decided_at = :t, "
                        + "decision_reason = :r, version = version + 1 where id = :id and status = 'PENDING'")
                .param("s", approve ? "APPROVED" : "REJECTED").param("by", p.userId()).param("t", now)
                .param("r", cleanReason).param("id", id).update();
        if (updated != 1) throw new ConflictException("This request was changed by someone else. Refresh the list.");
        audit.record(p.asActor(), approve ? "LEAVE_APPROVED" : "LEAVE_REJECTED", "LEAVE_REQUEST", id,
                summary(row, cleanReason));
        if (approve && row.type == LeaveType.ANNUAL) {
            // D-62: a paid holiday inside approved annual leave creates the employee's substitute entitlement.
            substitutes.createForApprovedAnnualLeave(row.employeeId, id, row.start, row.end, p.asActor());
        }
        notifications.decided(RequestNotifications.Kind.LEAVE, p, row.employeeId, id, approve,
                leaveDetails(row.type, row.start, row.end, row.counted));
        return load(id);
    }

    /** The only leave facts a notification carries: no reason, decision note, sensitive or government identifier, or contact. */
    private static Map<String, Object> leaveDetails(LeaveType type, LocalDate start, LocalDate end, int counted) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("leaveType", type.name());
        m.put("startDate", start.toString());
        m.put("endDate", end.toString());
        m.put("countedDays", counted);
        return m;
    }

    /** Refused attempts are audited in their own transaction so the record survives the rollback of the attempt. */
    private void refuse(AppPrincipal p, Row row, String why) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.executeWithoutResult(s -> {
            Map<String, Object> summary = summary(row, null);
            summary.put("refusedBecause", why);
            audit.record(p.asActor(), "LEAVE_DECISION_REFUSED", "LEAVE_REQUEST", row.id, summary);
        });
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private record Row(UUID id, UUID employeeId, LeaveType type, LocalDate start, LocalDate end, int counted,
                       LeaveStatus status) {}

    private Row lockRow(UUID id) {
        return jdbc.sql("select id, employee_id, leave_type, start_date, end_date, counted_days, status "
                        + "from leave_request where id = :id for update").param("id", id)
                .query((rs, n) -> new Row(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        LeaveType.valueOf(rs.getString(3)), rs.getObject(4, LocalDate.class),
                        rs.getObject(5, LocalDate.class), rs.getInt(6), LeaveStatus.valueOf(rs.getString(7))))
                .optional().orElseThrow(() -> new NotFoundException("Leave request not found."));
    }

    private Map<String, Object> summary(Row r, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("employeeId", r.employeeId.toString());
        m.put("leaveType", r.type.name());
        m.put("startDate", r.start.toString());
        m.put("endDate", r.end.toString());
        m.put("countedDays", r.counted);
        m.put("previousStatus", r.status.name());
        if (reason != null) m.put("reason", reason);
        return m;
    }

    private void validateRange(LeaveType type, LocalDate start, LocalDate end) {
        Map<String, String> errors = new LinkedHashMap<>();
        if (start == null || end == null) {
            throw new ValidationFailedException(Map.of("startDate", "Start and end dates are required."));
        }
        if (end.isBefore(start)) {
            errors.put("endDate", "The end date cannot be before the start date.");
        } else if (ChronoUnit.DAYS.between(start, end) > MAX_SPAN_DAYS) {
            errors.put("endDate", "A request can span at most " + MAX_SPAN_DAYS + " days. Submit separate requests.");
        } else if (type == LeaveType.ANNUAL && start.getYear() != end.getYear()) {
            errors.put("endDate", "Annual leave cannot cross calendar years. Submit a separate request for each year.");
        }
        if (!errors.isEmpty()) throw new ValidationFailedException(errors);
    }

    private void lockCalendarShared() {
        jdbc.sql("select count(*) from (select pg_advisory_xact_lock_shared(:k)) s")
                .param("k", HolidayService.CALENDAR_LOCK_KEY).query(Long.class).single();
    }

    /** Company holidays plus this employee's scheduled substitute days: neither is a counted working day (D-62, D-66). */
    private Set<LocalDate> nonWorkingDates(UUID employeeId, LocalDate start, LocalDate end) {
        Set<LocalDate> dates = new HashSet<>(jdbc.sql("select holiday_date from holiday where holiday_date between :s and :e")
                .param("s", start).param("e", end).query((rs, n) -> rs.getObject(1, LocalDate.class)).list());
        if (employeeId != null) {
            dates.addAll(substitutes.scheduledDates(employeeId, start, end));
        }
        return dates;
    }

    private Set<YearMonth> months(UUID requestId) {
        return jdbc.sql("select month_start from leave_request_month where request_id = :r").param("r", requestId)
                .query((rs, n) -> YearMonth.from(rs.getObject(1, LocalDate.class))).list().stream()
                .collect(Collectors.toSet());
    }

    private static List<MonthCount> monthCounts(SortedMap<YearMonth, Integer> byMonth) {
        return byMonth.entrySet().stream().map(e -> new MonthCount(e.getKey().atDay(1), e.getValue())).toList();
    }

    private LeaveRequestView load(UUID id) {
        return withMonths(jdbc.sql(SELECT + "where r.id = :id").param("id", id).query(this::map).list()).get(0);
    }

    private LeaveRequestView map(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new LeaveRequestView(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                rs.getString(4), Role.valueOf(rs.getString(5)), LeaveType.valueOf(rs.getString(6)),
                rs.getObject(7, LocalDate.class), rs.getObject(8, LocalDate.class), rs.getInt(9), List.of(),
                rs.getString(10), LeaveStatus.valueOf(rs.getString(11)),
                rs.getObject(12, OffsetDateTime.class).toInstant(), rs.getString(13),
                instantOrNull(rs.getObject(14, OffsetDateTime.class)), rs.getString(15),
                instantOrNull(rs.getObject(16, OffsetDateTime.class)), rs.getLong(17));
    }

    private static java.time.Instant instantOrNull(OffsetDateTime t) {
        return t == null ? null : t.toInstant();
    }

    private List<LeaveRequestView> withMonths(List<LeaveRequestView> views) {
        if (views.isEmpty()) return views;
        Map<UUID, List<MonthCount>> byRequest = new LinkedHashMap<>();
        jdbc.sql("select request_id, month_start, counted_days from leave_request_month where request_id in (:ids) "
                        + "order by month_start")
                .param("ids", views.stream().map(LeaveRequestView::id).toList())
                .query((rs, i) -> {
                    byRequest.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>())
                            .add(new MonthCount(rs.getObject(2, LocalDate.class), rs.getInt(3)));
                    return 0;
                }).list();
        return views.stream().map(v -> v.withMonths(byRequest.getOrDefault(v.id(), List.of()))).toList();
    }
}
