package com.portfolio.hrpayroll.overtime;

import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.CompanyTime;
import com.portfolio.hrpayroll.leave.CalendarYearService;
import com.portfolio.hrpayroll.notification.RequestNotifications;
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.common.ApiExceptions.NotFoundException;
import com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException;
import com.portfolio.hrpayroll.employee.OccupationalClassification;
import com.portfolio.hrpayroll.leave.HolidayService;
import com.portfolio.hrpayroll.leave.LeaveCalendar;
import com.portfolio.hrpayroll.leave.PayrollMonthGuard;
import com.portfolio.hrpayroll.leave.SubstituteHolidayService;
import com.portfolio.hrpayroll.overtime.OvertimeViews.OvertimeEntryView;
import com.portfolio.hrpayroll.security.AppPrincipal;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Normal-day overtime submission and an employee's own listing (D-35..D-48).
 *
 * <p>Locking, in this fixed order: the shared calendar advisory lock (a holiday edit or calendar-year change cannot
 * interleave), then the employee row lock (serializes this employee's submissions, salary, classification and
 * employment-date changes and the reservation sum), then validate and insert. Nothing is written before every rule has
 * passed, and the audit row is written in the same transaction, so an audit failure rolls the submission back.
 *
 * <p>Refusals: a problem with the submitted values or date (future, outside employment, not Monday to Friday, a
 * configured holiday, minutes, reason) is a 400 with field errors; a state the employee cannot fix by editing the form
 * (calendar year not Complete, classification, salary, duplicate, locked month, monthly limit) is a 409.
 */
@Service
public class OvertimeService {
    private final JdbcClient jdbc;
    private final AuditService audit;
    private final PayrollMonthGuard monthGuard;
    private final OvertimePolicy policy;
    private final Clock clock;
    private final RequestNotifications notifications;
    private final CalendarYearService calendarYears;
    private final CompanyTime companyTime;
    private final SubstituteHolidayService substitutes;

    public OvertimeService(JdbcClient jdbc, AuditService audit, PayrollMonthGuard monthGuard, OvertimePolicy policy,
                           Clock clock, RequestNotifications notifications, CalendarYearService calendarYears,
                           CompanyTime companyTime, SubstituteHolidayService substitutes) {
        this.substitutes = substitutes;
        this.companyTime = companyTime;
        this.notifications = notifications;
        this.calendarYears = calendarYears;
        this.jdbc = jdbc;
        this.audit = audit;
        this.monthGuard = monthGuard;
        this.policy = policy;
        this.clock = clock;
    }

    @Transactional
    public OvertimeEntryView submit(AppPrincipal p, LocalDate workDate, BigDecimal minutesInput, String reasonInput) {
        UUID employeeId = p.employeeId();
        if (employeeId == null) {
            throw new NotFoundException("Employee not found.");
        }
        // 1. shared calendar lock, 2. employee row lock, 3. validate and insert.
        jdbc.sql("select count(*) from (select pg_advisory_xact_lock_shared(:k)) s")
                .param("k", HolidayService.CALENDAR_LOCK_KEY).query(Long.class).single();
        LocalDate[] employment = jdbc.sql("select join_date, last_working_day from employee where id = :id for update")
                .param("id", employeeId)
                .query((rs, n) -> new LocalDate[]{rs.getObject(1, LocalDate.class), rs.getObject(2, LocalDate.class)})
                .optional().orElseThrow(() -> new NotFoundException("Employee not found."));

        // Values and dates the employee can correct: one 400 listing every problem.
        Map<String, String> errors = new LinkedHashMap<>();
        LocalDate today = companyTime.today();
        if (workDate.isAfter(today)) {
            errors.put("workDate", "Overtime cannot be dated in the future (today is " + today + ").");
        } else if (workDate.isBefore(employment[0])) {
            errors.put("workDate", "Overtime cannot be dated before your join date (" + employment[0] + ").");
        } else if (employment[1] != null && workDate.isAfter(employment[1])) {
            errors.put("workDate", "Overtime cannot be dated after your last working day (" + employment[1] + ").");
        } else if (!LeaveCalendar.isWeekday(workDate)) {
            errors.put("workDate", "Overtime is only for normal working days, Monday to Friday.");
        } else if (jdbc.sql("select count(*) from holiday where holiday_date = :d").param("d", workDate)
                .query(Long.class).single() > 0) {
            errors.put("workDate", "That date is a company holiday, so overtime cannot be entered for it.");
        } else if (substitutes.isScheduled(employeeId, workDate)) {
            errors.put("workDate", "That date is your scheduled substitute holiday, so overtime cannot be entered for it.");
        }
        Integer minutes = wholeMinutes(minutesInput);
        if (minutes == null || minutes < 1 || minutes > policy.dailyLimitMinutes()) {
            errors.put("minutes", "Enter whole minutes between 1 and " + policy.dailyLimitMinutes() + ".");
        }
        String reason = reasonInput == null ? "" : reasonInput.trim();
        if (reason.isEmpty()) {
            errors.put("reason", "A reason is required.");
        } else if (reason.length() > 500) {
            errors.put("reason", "Use at most 500 characters.");
        }
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }

        // States that need someone else's action (or the clock) to change: 409, checked in a fixed order.
        int year = workDate.getYear();
        String status = jdbc.sql("select status from holiday_calendar_year where calendar_year = :y").param("y", year)
                .query(String.class).optional().orElse("DRAFT");
        if (!"COMPLETE".equals(status)) {
            throw new ConflictException("The " + year + " holiday calendar has not been marked Complete by the Admin, so "
                    + "overtime for " + year + " cannot be submitted yet.",
                    Map.of("workDate", "The " + year + " holiday calendar is not Complete."));
        }
        String legacy = calendarYears.overtimeBlockedReason(year);
        if (legacy != null) {
            throw new ConflictException(legacy, Map.of("workDate", "The " + year + " holiday calendar needs the Admin to "
                    + "reopen, classify and complete it again."));
        }
        OccupationalClassification classification = jdbc.sql("select classification from employee_classification "
                        + "where employee_id = :e and effective_from <= :d order by effective_from desc limit 1")
                .param("e", employeeId).param("d", workDate)
                .query((rs, n) -> OccupationalClassification.valueOf(rs.getString(1))).optional().orElse(null);
        if (classification == null) {
            throw new ConflictException("Your occupational classification has not been declared for " + workDate
                    + ", so overtime cannot be submitted. Ask the Admin to declare it.",
                    Map.of("workDate", "No classification is declared for this date."));
        }
        if (classification != OccupationalClassification.STANDARD_NON_MANUAL) {
            throw new ConflictException("Overtime is not supported for your occupational classification on " + workDate + ".",
                    Map.of("workDate", "Unsupported classification on this date."));
        }
        BigDecimal salary = jdbc.sql("select monthly_basic_salary from salary_version where employee_id = :e "
                        + "and effective_from <= :d order by effective_from desc limit 1")
                .param("e", employeeId).param("d", workDate).query(BigDecimal.class).optional().orElse(null);
        if (salary == null) {
            throw new ConflictException("No monthly basic salary is in effect on " + workDate + ", so overtime cannot be "
                    + "submitted.", Map.of("workDate", "No salary is in effect on this date."));
        }
        if (!OvertimeSupportRule.supported(classification, salary)) {
            throw new ConflictException("Overtime is not supported for a monthly basic salary above RM"
                    + OvertimeSupportRule.SALARY_THRESHOLD.toPlainString() + " on " + workDate + ".",
                    Map.of("workDate", "Unsupported salary level on this date."));
        }
        if (jdbc.sql("select count(*) from overtime_entry where employee_id = :e and work_date = :d "
                        + "and status in ('PENDING','APPROVED')").param("e", employeeId).param("d", workDate)
                .query(Long.class).single() > 0) {
            throw new ConflictException("You already have a pending or approved overtime entry for " + workDate + ".",
                    Map.of("workDate", "Already has a pending or approved entry."));
        }
        LocalDate monthStart = workDate.withDayOfMonth(1);
        monthGuard.assertMonthsOpen(Set.of(YearMonth.from(workDate)), PayrollMonthGuard.Change.SUBMIT_OVERTIME);
        long reserved = jdbc.sql("select coalesce(sum(minutes), 0) from overtime_entry where employee_id = :e "
                        + "and month_start = :m and status in ('PENDING','APPROVED')")
                .param("e", employeeId).param("m", monthStart).query(Long.class).single();
        if (reserved + minutes > policy.monthlyLimitMinutes()) {
            long remaining = Math.max(0, policy.monthlyLimitMinutes() - reserved);
            throw new ConflictException("This would exceed the monthly overtime limit of " + policy.monthlyLimitMinutes()
                    + " minutes (" + reserved + " already reserved by pending and approved entries; " + remaining
                    + " minutes remain).", Map.of("minutes", "Only " + remaining + " minutes remain this month."));
        }

        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        try {
            jdbc.sql("insert into overtime_entry (id, employee_id, work_date, minutes, reason, status, month_start, "
                            + "submitted_by, submitted_at, version) values (:id, :e, :d, :m, :r, 'PENDING', :ms, :by, :at, 0)")
                    .param("id", id).param("e", employeeId).param("d", workDate).param("m", minutes).param("r", reason)
                    .param("ms", monthStart).param("by", p.userId()).param("at", now).update();
        } catch (DuplicateKeyException e) {
            // The partial unique index is the database backstop for the duplicate check above.
            throw new ConflictException("You already have a pending or approved overtime entry for " + workDate + ".",
                    Map.of("workDate", "Already has a pending or approved entry."));
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("employeeId", employeeId.toString());
        summary.put("workDate", workDate.toString());
        summary.put("minutes", minutes);
        audit.record(p.asActor(), "OVERTIME_SUBMITTED", "OVERTIME_ENTRY", id, summary);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("workDate", workDate.toString());
        details.put("minutes", minutes);
        notifications.submitted(RequestNotifications.Kind.OVERTIME, p, id, details);
        return load(id);
    }

    @Transactional(readOnly = true)
    public List<OvertimeEntryView> listOwn(UUID employeeId) {
        return jdbc.sql("select id, work_date, minutes, reason, status, submitted_at, decided_at, decision_reason, "
                        + "invalidated_at, invalidation_reason "
                        + "from overtime_entry where employee_id = :e order by work_date desc, submitted_at desc limit 500")
                .param("e", employeeId).query(OvertimeService::map).list();
    }

    private OvertimeEntryView load(UUID id) {
        return jdbc.sql("select id, work_date, minutes, reason, status, submitted_at, decided_at, decision_reason, "
                        + "invalidated_at, invalidation_reason from overtime_entry where id = :id").param("id", id).query(OvertimeService::map).single();
    }

    private static OvertimeEntryView map(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        java.sql.Timestamp decided = rs.getTimestamp(7);
        return new OvertimeEntryView(rs.getObject(1, UUID.class), rs.getObject(2, LocalDate.class), rs.getInt(3),
                rs.getString(4), rs.getString(5), rs.getTimestamp(6).toInstant(),
                decided == null ? null : decided.toInstant(), rs.getString(8),
                rs.getTimestamp(9) == null ? null : rs.getTimestamp(9).toInstant(), rs.getString(10));
    }

    /** Whole minutes only: null for a missing, fractional or out-of-range value (callers then report the field). */
    private static Integer wholeMinutes(BigDecimal value) {
        if (value == null) return null;
        try {
            return value.intValueExact();
        } catch (ArithmeticException e) {
            return null;
        }
    }

}
