package com.portfolio.hrpayroll.leave;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * What a newly binding holiday does to existing requests (D-63, D-64, D-69, AC-CAL-3/4), inside the caller's transaction:
 * pending and approved leave covering the new date is recounted (and its month rows rebuilt), the missing D-62
 * entitlements of approved annual leave are created, and conflicting pending or approved normal-day overtime is
 * administratively invalidated with a recorded reason. Rejected, cancelled and already invalidated history is never
 * touched, and nothing is cancelled.
 *
 * <p>Lock order (the calendar lock is already held exclusively by the caller): the affected employees' rows in ascending
 * id order, then the leave requests in ascending id order, then the overtime entries in ascending id order, then the
 * payroll-month guard. Rows are re-read after they are locked, so a decision that committed first is seen.
 */
@Service
public class HolidayImpactService {
    public record Impact(int leaveRecounted, int entitlementsCreated, int overtimeInvalidated, int substitutesDisplaced) {}

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final PayrollMonthGuard monthGuard;
    private final SubstituteHolidayService substitutes;
    private final Clock clock;

    public HolidayImpactService(JdbcClient jdbc, AuditService audit, PayrollMonthGuard monthGuard,
                                SubstituteHolidayService substitutes, Clock clock) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.monthGuard = monthGuard;
        this.substitutes = substitutes;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Impact apply(Set<LocalDate> newHolidayDates, Set<LocalDate> vacatedDates, String holidayName, Actor actor,
                        PayrollMonthGuard.Change change) {
        if (newHolidayDates.isEmpty()) {
            return new Impact(0, 0, 0, 0);
        }
        Set<LocalDate> workingDates = new TreeSet<>();
        for (LocalDate d : newHolidayDates) {
            if (LeaveCalendar.isWeekday(d)) workingDates.add(d);
        }
        boolean binding = change == PayrollMonthGuard.Change.BINDING_HOLIDAY;
        // An optional event may be refused when a substitute day is already scheduled on its date. A binding Federal holiday
        // may not be (D-63): the scheduled days are displaced below, in the same transaction.
        if (!binding) {
            for (LocalDate d : workingDates) {
                long n = jdbc.sql("select count(*) from employee_substitute_holiday where scheduled_date = :d").param("d", d)
                        .query(Long.class).single();
                if (n > 0) {
                    throw new ConflictException("The date " + d + " is already a scheduled substitute day for " + n
                            + " employee(s). Reschedule those days first. No change was made.");
                }
            }
        }
        // 1. employee rows, ascending id (the employees whose leave or overtime is affected).
        Set<UUID> employeeIds = new LinkedHashSet<>();
        for (LocalDate d : workingDates) {
            employeeIds.addAll(jdbc.sql("select employee_id from leave_request where status in ('PENDING','APPROVED') "
                    + "and start_date <= :d and end_date >= :d").param("d", d).query(UUID.class).list());
            employeeIds.addAll(jdbc.sql("select employee_id from overtime_entry where work_date = :d "
                    + "and status in ('PENDING','APPROVED')").param("d", d).query(UUID.class).list());
        }
        if (binding) {
            employeeIds.addAll(substitutes.employeesScheduledOn(workingDates));
        }
        if (!employeeIds.isEmpty()) {
            jdbc.sql("select id from employee where id in (:ids) order by id for update").param("ids", employeeIds)
                    .query(UUID.class).list();
        }
        // 2. leave requests, ascending id, re-read once locked.
        record Req(UUID id, UUID employeeId, LeaveType type, LocalDate start, LocalDate end, int counted, String status) {}
        Set<UUID> requestIds = new LinkedHashSet<>();
        for (LocalDate d : workingDates) {
            requestIds.addAll(jdbc.sql("select id from leave_request where status in ('PENDING','APPROVED') "
                    + "and start_date <= :d and end_date >= :d").param("d", d).query(UUID.class).list());
        }
        List<Req> requests = requestIds.isEmpty() ? List.of() : jdbc.sql("select id, employee_id, leave_type, start_date, "
                        + "end_date, counted_days, status from leave_request where id in (:ids) order by id for update")
                .param("ids", requestIds)
                .query((rs, n) -> new Req(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        LeaveType.valueOf(rs.getString(3)), rs.getObject(4, LocalDate.class),
                        rs.getObject(5, LocalDate.class), rs.getInt(6), rs.getString(7))).list();
        // 3. overtime entries, ascending id.
        record Ot(UUID id, UUID employeeId, LocalDate workDate, int minutes, String status) {}
        List<Ot> entries = new ArrayList<>();
        for (LocalDate d : workingDates) {
            entries.addAll(jdbc.sql("select id, employee_id, work_date, minutes, status from overtime_entry "
                            + "where work_date = :d and status in ('PENDING','APPROVED') order by id for update").param("d", d)
                    .query((rs, n) -> new Ot(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                            rs.getObject(3, LocalDate.class), rs.getInt(4), rs.getString(5))).list());
        }
        entries.sort(java.util.Comparator.comparing(Ot::id));
        // 3b. the scheduled substitute days on the new holiday dates, ascending id (binding Federal holidays only).
        List<SubstituteHolidayService.ScheduledRow> displaced = binding ? substitutes.lockScheduledOn(workingDates) : List.of();
        // 4. the payroll-month guard names every month a new holiday date touches, a displaced schedule's former month and
        //    the months a moved replacement leaves.
        Set<YearMonth> months = new LinkedHashSet<>();
        newHolidayDates.forEach(d -> months.add(YearMonth.from(d)));
        vacatedDates.forEach(d -> months.add(YearMonth.from(d)));
        displaced.forEach(r -> months.add(YearMonth.from(r.scheduledDate())));
        monthGuard.assertMonthsOpen(months, change);
        int displacedCount = substitutes.displace(displaced, actor);

        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        int recounted = 0, created = 0, invalidated = 0;
        for (Req r : requests) {
            Set<LocalDate> holidays = new LinkedHashSet<>(jdbc.sql("select holiday_date from holiday "
                            + "where holiday_date between :s and :e").param("s", r.start()).param("e", r.end())
                    .query((rs, n) -> rs.getObject(1, LocalDate.class)).list());
            holidays.addAll(substitutes.scheduledDates(r.employeeId(), r.start(), r.end()));
            SortedMap<YearMonth, Integer> byMonth = LeaveCalendar.countByMonth(r.start(), r.end(), holidays);
            int total = LeaveCalendar.total(byMonth);
            Map<LocalDate, Integer> stored = new LinkedHashMap<>();
            jdbc.sql("select month_start, counted_days from leave_request_month where request_id = :r order by month_start")
                    .param("r", r.id()).query((rs, n) -> {
                        stored.put(rs.getObject(1, LocalDate.class), rs.getInt(2));
                        return 0;
                    }).list();
            Map<LocalDate, Integer> wanted = new LinkedHashMap<>();
            byMonth.forEach((m, c) -> wanted.put(m.atDay(1), c));
            if (total != r.counted() || !wanted.equals(stored)) {
                jdbc.sql("update leave_request set counted_days = :c, version = version + 1 where id = :id")
                        .param("c", total).param("id", r.id()).update();
                jdbc.sql("delete from leave_request_month where request_id = :r").param("r", r.id()).update();
                for (var e : wanted.entrySet()) {
                    jdbc.sql("insert into leave_request_month (request_id, month_start, counted_days) values (:r, :m, :c)")
                            .param("r", r.id()).param("m", e.getKey()).param("c", e.getValue()).update();
                }
                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("employeeId", r.employeeId().toString());
                summary.put("leaveType", r.type().name());
                summary.put("status", r.status());
                summary.put("startDate", r.start().toString());
                summary.put("endDate", r.end().toString());
                summary.put("previousCountedDays", r.counted());
                summary.put("countedDays", total);
                summary.put("because", change.name());
                summary.put("holiday", holidayName);
                audit.record(actor, "LEAVE_RECOUNTED", "LEAVE_REQUEST", r.id(), summary);
                recounted++;
            }
            if ("APPROVED".equals(r.status()) && r.type() == LeaveType.ANNUAL) {
                created += substitutes.createForApprovedAnnualLeave(r.employeeId(), r.id(), r.start(), r.end(), actor);
            }
        }
        for (Ot o : entries) {
            String reason = "The date became a company holiday (" + holidayName + "), so normal-day overtime cannot "
                    + "stand. Administratively invalidated, not rejected.";
            int updated = jdbc.sql("update overtime_entry set status = 'INVALIDATED', invalidated_by = :by, "
                            + "invalidated_at = :t, invalidation_reason = :r, version = version + 1 "
                            + "where id = :id and status in ('PENDING','APPROVED')")
                    .param("by", actor.userId()).param("t", now).param("r", reason).param("id", o.id()).update();
            if (updated == 1) {
                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("employeeId", o.employeeId().toString());
                summary.put("workDate", o.workDate().toString());
                summary.put("minutes", o.minutes());
                summary.put("previousStatus", o.status());
                summary.put("reason", reason);
                summary.put("because", change.name());
                audit.record(actor, "OVERTIME_INVALIDATED", "OVERTIME_ENTRY", o.id(), summary);
                invalidated++;
            }
        }
        return new Impact(recounted, created, invalidated, displacedCount);
    }
}
