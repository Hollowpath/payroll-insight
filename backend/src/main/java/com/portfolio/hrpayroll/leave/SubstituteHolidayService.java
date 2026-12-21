package com.portfolio.hrpayroll.leave;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.common.ApiExceptions.NotFoundException;
import com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException;
import com.portfolio.hrpayroll.notification.NotificationEvent;
import com.portfolio.hrpayroll.notification.NotificationService;
import java.time.Clock;
import java.time.Instant;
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
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Per-employee substitute holidays (D-62, D-66). A paid holiday inside an employee's approved annual leave is not charged
 * to the balance and creates one entitlement; only the Admin schedules or reschedules it on an ordinary working day.
 *
 * <p>Creation is idempotent (unique per leave request and holiday, and per leave request and date) and happens inside the
 * transaction that approves the leave or recounts it for a newly binding holiday. Scheduling follows the canonical lock
 * order: the shared calendar lock (a holiday edit cannot interleave), the employee row (serializes this employee's leave,
 * overtime and scheduling), the entitlement row, then the payroll-month guard. A scheduled date is a paid non-working
 * day for that employee only: leave counting excludes it and overtime refuses it.
 */
@Service
public class SubstituteHolidayService {
    /** The supported payroll year (D-66). */
    static final int SCHEDULE_YEAR = 2026;

    public record SubstituteView(UUID id, UUID employeeId, String employeeNo, String employeeName, UUID leaveRequestId,
                                 LocalDate leaveStartDate, LocalDate leaveEndDate, LocalDate originDate,
                                 String originHolidayType, String status, LocalDate scheduledDate, Instant scheduledAt,
                                 long version, int scheduleYear) {}

    private static final String SELECT = "select s.id, s.employee_id, e.employee_no, e.full_name, s.leave_request_id, "
            + "r.start_date, r.end_date, s.origin_date, s.origin_holiday_type, s.status, s.scheduled_date, "
            + "s.scheduled_at, s.version from employee_substitute_holiday s join employee e on e.id = s.employee_id "
            + "join leave_request r on r.id = s.leave_request_id ";

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final PayrollMonthGuard monthGuard;
    private final NotificationService notifications;
    private final Clock clock;

    public SubstituteHolidayService(JdbcClient jdbc, AuditService audit, PayrollMonthGuard monthGuard,
                                    NotificationService notifications, Clock clock) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.monthGuard = monthGuard;
        this.notifications = notifications;
        this.clock = clock;
    }

    // ---- reads ---------------------------------------------------------------------------------------------

    /** Every entitlement (Admin schedules, Payroll Officer reads), optionally for one employee or one status. */
    @Transactional(readOnly = true)
    public List<SubstituteView> list(UUID employeeId, String status) {
        if (status != null && !status.equals("ENTITLED") && !status.equals("SCHEDULED")) {
            throw new ValidationFailedException("status", "Use ENTITLED or SCHEDULED.");
        }
        StringBuilder sql = new StringBuilder(SELECT).append("where 1 = 1 ");
        if (employeeId != null) sql.append("and s.employee_id = :e ");
        if (status != null) sql.append("and s.status = :st ");
        sql.append("order by s.origin_date, e.employee_no, s.id limit 500");
        var q = jdbc.sql(sql.toString());
        if (employeeId != null) q = q.param("e", employeeId);
        if (status != null) q = q.param("st", status);
        return q.query(SubstituteHolidayService::map).list();
    }

    /** The caller's own entitlements only. */
    @Transactional(readOnly = true)
    public List<SubstituteView> listOwn(UUID employeeId) {
        return jdbc.sql(SELECT + "where s.employee_id = :e order by s.origin_date, s.id").param("e", employeeId)
                .query(SubstituteHolidayService::map).list();
    }

    /** The dates in the range that are this employee's scheduled substitute days (paid non-working days). */
    public Set<LocalDate> scheduledDates(UUID employeeId, LocalDate from, LocalDate to) {
        return new LinkedHashSet<>(jdbc.sql("select scheduled_date from employee_substitute_holiday where employee_id = :e "
                        + "and scheduled_date between :f and :t").param("e", employeeId).param("f", from).param("t", to)
                .query((rs, n) -> rs.getObject(1, LocalDate.class)).list());
    }

    public boolean isScheduled(UUID employeeId, LocalDate date) {
        return !scheduledDates(employeeId, date, date).isEmpty();
    }

    // ---- creation (inside the leave approval or recount transaction) -----------------------------------------

    /**
     * Creates the missing entitlements of one approved annual-leave request: one per distinct Monday-Friday date in the
     * request that is a paid holiday inside the employee's inclusive employment. UNCLASSIFIED rows are never paid holidays.
     * When several rows share a date the first by type order and id is the origin. Idempotent; returns how many were
     * created. The caller holds the locks for the request and its employee.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int createForApprovedAnnualLeave(UUID employeeId, UUID requestId, LocalDate start, LocalDate end, Actor actor) {
        record H(UUID id, LocalDate date, String type) {}
        LocalDate[] employment = jdbc.sql("select join_date, last_working_day from employee where id = :e")
                .param("e", employeeId)
                .query((rs, n) -> new LocalDate[]{rs.getObject(1, LocalDate.class), rs.getObject(2, LocalDate.class)})
                .single();
        List<H> holidays = jdbc.sql("select id, holiday_date, holiday_type from holiday where holiday_date between :s and :e "
                        + "and holiday_type <> 'UNCLASSIFIED' and extract(isodow from holiday_date) between 1 and 5 "
                        + "order by holiday_date, holiday_type, id")
                .param("s", start).param("e", end)
                .query((rs, n) -> new H(rs.getObject(1, UUID.class), rs.getObject(2, LocalDate.class), rs.getString(3)))
                .list();
        Set<LocalDate> seen = new LinkedHashSet<>();
        int created = 0;
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        for (H h : holidays) {
            if (!seen.add(h.date())) continue; // one entitlement per date
            if (h.date().isBefore(employment[0]) || (employment[1] != null && h.date().isAfter(employment[1]))) continue;
            // Already covered: an entitlement of this request whose origin holiday is (now) on this date. A replacement that
            // a binding holiday moved keeps its original snapshot, so the current date, not the snapshot, decides.
            boolean covered = jdbc.sql("select count(*) from employee_substitute_holiday e join holiday x on x.id = "
                            + "e.origin_holiday_id where e.leave_request_id = :r and x.holiday_date = :d")
                    .param("r", requestId).param("d", h.date()).query(Long.class).single() > 0;
            if (covered) continue;
            UUID id = UUID.randomUUID();
            int inserted = jdbc.sql("insert into employee_substitute_holiday (id, employee_id, leave_request_id, "
                            + "origin_holiday_id, origin_date, origin_holiday_type, origin_month_start, status, created_at, "
                            + "version) values (:id, :e, :r, :h, :d, :t, :m, 'ENTITLED', :now, 0) on conflict do nothing")
                    .param("id", id).param("e", employeeId).param("r", requestId).param("h", h.id())
                    .param("d", h.date()).param("t", h.type()).param("m", h.date().withDayOfMonth(1)).param("now", now)
                    .update();
            if (inserted == 1) {
                created++;
                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("employeeId", employeeId.toString());
                summary.put("leaveRequestId", requestId.toString());
                summary.put("originHolidayId", h.id().toString());
                summary.put("originDate", h.date().toString());
                summary.put("originHolidayType", h.type());
                audit.record(actor, "SUBSTITUTE_ENTITLEMENT_CREATED", "SUBSTITUTE_HOLIDAY", id, summary);
            }
        }
        return created;
    }

    // ---- scheduling (Admin only; the controller enforces the role) -------------------------------------------

    @Transactional
    public SubstituteView schedule(UUID id, LocalDate date, Long expectedVersion, Actor actor) {
        if (date == null) {
            throw new ValidationFailedException("scheduledDate", "Choose the date for the substitute day.");
        }
        UUID employeeId = jdbc.sql("select employee_id from employee_substitute_holiday where id = :id").param("id", id)
                .query(UUID.class).optional().orElseThrow(() -> new NotFoundException("Substitute holiday not found."));
        // 1. shared calendar lock, 2. the employee's row, 3. the entitlement row, 4. the payroll-month guard.
        jdbc.sql("select count(*) from (select pg_advisory_xact_lock_shared(:k)) s")
                .param("k", HolidayService.CALENDAR_LOCK_KEY).query(Long.class).single();
        LocalDate[] employment = jdbc.sql("select join_date, last_working_day from employee where id = :e for update")
                .param("e", employeeId)
                .query((rs, n) -> new LocalDate[]{rs.getObject(1, LocalDate.class), rs.getObject(2, LocalDate.class)})
                .optional().orElseThrow(() -> new NotFoundException("Employee not found."));
        record Cur(String status, LocalDate scheduled, LocalDate origin, long version) {}
        Cur cur = jdbc.sql("select status, scheduled_date, origin_date, version from employee_substitute_holiday "
                        + "where id = :id for update").param("id", id)
                .query((rs, n) -> new Cur(rs.getString(1), rs.getObject(2, LocalDate.class), rs.getObject(3, LocalDate.class),
                        rs.getLong(4))).optional().orElseThrow(() -> new NotFoundException("Substitute holiday not found."));
        if (expectedVersion != null && expectedVersion != cur.version()) {
            throw new ConflictException("The substitute holiday was changed by someone else. Reload and try again.");
        }

        // Dates the Admin can correct: one 400.
        Map<String, String> errors = new LinkedHashMap<>();
        if (date.getYear() != SCHEDULE_YEAR) {
            errors.put("scheduledDate", "Choose a date in " + SCHEDULE_YEAR + ".");
        } else if (!LeaveCalendar.isWeekday(date)) {
            errors.put("scheduledDate", "Choose a Monday to Friday working day.");
        } else if (date.isBefore(employment[0])) {
            errors.put("scheduledDate", "The date is before the employee's join date (" + employment[0] + ").");
        } else if (employment[1] != null && date.isAfter(employment[1])) {
            errors.put("scheduledDate", "The date is after the employee's last working day (" + employment[1] + ").");
        }
        if (!errors.isEmpty()) throw new ValidationFailedException(errors);

        // States that need someone else's action to change: 409.
        if (date.equals(cur.scheduled())) {
            throw conflict(date, "The substitute day is already scheduled for " + date + ".");
        }
        if (date.equals(cur.origin())) {
            throw conflict(date, "The substitute day cannot be the holiday it stands in for.");
        }
        if (count("select count(*) from holiday where holiday_date = :d", Map.of("d", date)) > 0) {
            throw conflict(date, "The date " + date + " is a company holiday.");
        }
        if (count("select count(*) from leave_request where employee_id = :e and status in ('PENDING','APPROVED') "
                + "and start_date <= :d and end_date >= :d", Map.of("e", employeeId, "d", date)) > 0) {
            throw conflict(date, "The employee has pending or approved leave on " + date + ".");
        }
        if (count("select count(*) from overtime_entry where employee_id = :e and work_date = :d "
                + "and status in ('PENDING','APPROVED')", Map.of("e", employeeId, "d", date)) > 0) {
            throw conflict(date, "The employee has pending or approved overtime on " + date + ".");
        }
        if (count("select count(*) from employee_substitute_holiday where employee_id = :e and scheduled_date = :d "
                + "and id <> :id", Map.of("e", employeeId, "d", date, "id", id)) > 0) {
            throw conflict(date, "Another substitute day is already scheduled for the employee on " + date + ".");
        }
        Set<YearMonth> months = new LinkedHashSet<>();
        months.add(YearMonth.from(date));
        if (cur.scheduled() != null) months.add(YearMonth.from(cur.scheduled()));
        monthGuard.assertMonthsOpen(months, PayrollMonthGuard.Change.SCHEDULE_SUBSTITUTE);

        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        try {
            int updated = jdbc.sql("update employee_substitute_holiday set status = 'SCHEDULED', scheduled_date = :d, "
                            + "scheduled_by = :by, scheduled_at = :t, version = version + 1 where id = :id and version = :v")
                    .param("d", date).param("by", actor.userId()).param("t", now).param("id", id).param("v", cur.version())
                    .update();
            if (updated != 1) throw new ConflictException("The substitute holiday was changed by someone else.");
        } catch (DataIntegrityViolationException e) {
            throw conflict(date, "Another substitute day is already scheduled for the employee on " + date + ".");
        }
        boolean reschedule = cur.scheduled() != null;
        jdbc.sql("insert into employee_substitute_holiday_event (id, substitute_id, employee_id, event_type, old_date, "
                        + "new_date, actor_user_id, created_at) values (:id, :s, :e, :type, :old, :new, :by, :t)")
                .param("id", UUID.randomUUID()).param("s", id).param("e", employeeId)
                .param("type", reschedule ? "RESCHEDULED" : "SCHEDULED")
                .param("old", cur.scheduled(), java.sql.Types.DATE).param("new", date).param("by", actor.userId())
                .param("t", now).update();
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("employeeId", employeeId.toString());
        summary.put("originDate", cur.origin().toString());
        summary.put("scheduledDate", date.toString());
        if (reschedule) summary.put("previousDate", cur.scheduled().toString());
        audit.record(actor, reschedule ? "SUBSTITUTE_RESCHEDULED" : "SUBSTITUTE_SCHEDULED", "SUBSTITUTE_HOLIDAY", id, summary);

        // Only the affected employee is told, with dates only (no reason, pay or identifier).
        UUID recipient = jdbc.sql("select id from user_identity where employee_id = :e and active").param("e", employeeId)
                .query(UUID.class).optional().orElse(null);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("originDate", cur.origin().toString());
        params.put("scheduledDate", date.toString());
        if (reschedule) params.put("previousDate", cur.scheduled().toString());
        notifications.create(recipient, actor.userId(), NotificationEvent.SUBSTITUTE_SCHEDULED, id, params,
                id + ":" + (cur.version() + 1));
        return jdbc.sql(SELECT + "where s.id = :id").param("id", id).query(SubstituteHolidayService::map).single();
    }

    private static ConflictException conflict(LocalDate date, String message) {
        return new ConflictException(message + " No change was made.", Map.of("scheduledDate", message));
    }

    private long count(String sql, Map<String, Object> params) {
        return jdbc.sql(sql).params(params).query(Long.class).single();
    }

    private static SubstituteView map(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        java.sql.Timestamp at = rs.getTimestamp(12);
        return new SubstituteView(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                rs.getString(4), rs.getObject(5, UUID.class), rs.getObject(6, LocalDate.class),
                rs.getObject(7, LocalDate.class), rs.getObject(8, LocalDate.class), rs.getString(9), rs.getString(10),
                rs.getObject(11, LocalDate.class), at == null ? null : at.toInstant(), rs.getLong(13), SCHEDULE_YEAR);
    }

    // ---- displacement by a binding Federal holiday (D-63: always recordable) ---------------------------------

    public record ScheduledRow(UUID id, UUID employeeId, LocalDate originDate, LocalDate scheduledDate, long version) {}

    /** The employees (any order; the caller locks them ascending) who have a substitute day scheduled on one of the dates. */
    public Set<UUID> employeesScheduledOn(Set<LocalDate> dates) {
        Set<UUID> ids = new LinkedHashSet<>();
        for (LocalDate d : dates) {
            ids.addAll(jdbc.sql("select employee_id from employee_substitute_holiday where scheduled_date = :d")
                    .param("d", d).query(UUID.class).list());
        }
        return ids;
    }

    /** Locks, in ascending id order, the entitlements scheduled on the given dates. The employees are already locked. */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<ScheduledRow> lockScheduledOn(Set<LocalDate> dates) {
        List<ScheduledRow> rows = new ArrayList<>();
        for (LocalDate d : dates) {
            rows.addAll(jdbc.sql("select id, employee_id, origin_date, scheduled_date, version from employee_substitute_holiday "
                            + "where scheduled_date = :d order by id for update").param("d", d)
                    .query((rs, n) -> new ScheduledRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                            rs.getObject(3, LocalDate.class), rs.getObject(4, LocalDate.class), rs.getLong(5))).list());
        }
        rows.sort(java.util.Comparator.comparing(ScheduledRow::id));
        return rows;
    }

    /**
     * Returns each locked entitlement to ENTITLED because its scheduled date became a company holiday: the schedule is
     * cleared, an immutable DISPLACED event records the old date, the displacement is audited and only the affected
     * employee is notified (dates only; the reserved SUBSTITUTE_SCHEDULED event is the only substitute event V6 allows, so
     * {@code displacedBy} distinguishes it). Never a schedule or a reschedule.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int displace(List<ScheduledRow> rows, Actor actor) {
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        int n = 0;
        for (ScheduledRow r : rows) {
            int updated = jdbc.sql("update employee_substitute_holiday set status = 'ENTITLED', scheduled_date = null, "
                            + "scheduled_by = null, scheduled_at = null, version = version + 1 "
                            + "where id = :id and status = 'SCHEDULED'").param("id", r.id()).update();
            if (updated != 1) continue;
            jdbc.sql("insert into employee_substitute_holiday_event (id, substitute_id, employee_id, event_type, old_date, "
                            + "new_date, cause, actor_user_id, created_at) values (:id, :s, :e, 'DISPLACED', :old, null, "
                            + "'BINDING_FEDERAL_HOLIDAY', :by, :t)")
                    .param("id", UUID.randomUUID()).param("s", r.id()).param("e", r.employeeId())
                    .param("old", r.scheduledDate()).param("by", actor.userId()).param("t", now).update();
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("employeeId", r.employeeId().toString());
            summary.put("originDate", r.originDate().toString());
            summary.put("previousDate", r.scheduledDate().toString());
            summary.put("cause", "BINDING_FEDERAL_HOLIDAY");
            audit.record(actor, "SUBSTITUTE_DISPLACED", "SUBSTITUTE_HOLIDAY", r.id(), summary);
            UUID recipient = jdbc.sql("select id from user_identity where employee_id = :e and active")
                    .param("e", r.employeeId()).query(UUID.class).optional().orElse(null);
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("originDate", r.originDate().toString());
            params.put("previousDate", r.scheduledDate().toString());
            params.put("displacedBy", "BINDING_FEDERAL_HOLIDAY");
            notifications.create(recipient, actor.userId(), NotificationEvent.SUBSTITUTE_SCHEDULED, r.id(), params,
                    r.id() + ":" + (r.version() + 1));
            n++;
        }
        return n;
    }

    // ---- legacy approved leave (V8 back-fills nothing) -------------------------------------------------------

    /**
     * Idempotently creates every missing entitlement of the year's approved annual leave against every typed paid weekday
     * holiday (called when legacy rows are classified and as a safety check before a year is completed). Lock order, with
     * the exclusive calendar lock held by the caller: employee rows ascending, then the leave rows ascending. A repeat
     * creates nothing and audits nothing. Counted days are never changed: a date that was already non-working (an
     * UNCLASSIFIED row) simply becomes typed.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int reconcileApprovedAnnualLeave(int year, Actor actor) {
        Set<UUID> requestIds = new LinkedHashSet<>(jdbc.sql("select r.id from leave_request r where r.leave_type = 'ANNUAL' "
                + "and r.status = 'APPROVED' and extract(year from r.start_date) = :y and exists (select 1 from holiday h "
                + "where h.holiday_date between r.start_date and r.end_date and h.holiday_type <> 'UNCLASSIFIED' "
                + "and extract(isodow from h.holiday_date) between 1 and 5) order by r.id")
                .param("y", year).query(UUID.class).list());
        if (requestIds.isEmpty()) {
            return 0;
        }
        Set<UUID> employeeIds = new LinkedHashSet<>(jdbc.sql("select distinct employee_id from leave_request "
                + "where id in (:ids)").param("ids", requestIds).query(UUID.class).list());
        jdbc.sql("select id from employee where id in (:ids) order by id for update").param("ids", employeeIds)
                .query(UUID.class).list();
        record Req(UUID id, UUID employeeId, LocalDate start, LocalDate end) {}
        List<Req> requests = jdbc.sql("select id, employee_id, start_date, end_date from leave_request where id in (:ids) "
                        + "and status = 'APPROVED' order by id for update").param("ids", requestIds)
                .query((rs, n) -> new Req(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getObject(3, LocalDate.class), rs.getObject(4, LocalDate.class))).list();
        int created = 0;
        for (Req r : requests) {
            created += createForApprovedAnnualLeave(r.employeeId(), r.id(), r.start(), r.end(), actor);
        }
        return created;
    }

    /** Entitlements referencing a holiday: it can be neither deleted nor removed as a derived replacement. */
    public boolean isReferencedByEntitlement(UUID holidayId) {
        return jdbc.sql("select count(*) from employee_substitute_holiday where origin_holiday_id = :h")
                .param("h", holidayId).query(Long.class).single() > 0;
    }
}
