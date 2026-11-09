package com.portfolio.hrpayroll.leave;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.common.ApiExceptions.NotFoundException;
import com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException;
import com.portfolio.hrpayroll.leave.LeaveViews.HolidayView;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Company holiday calendar (Admin only).
 *
 * <p>Policy for edits against existing requests (not settled by the specifications, so deliberately conservative):
 * counted days are fixed on each request at submission and are never recomputed. A holiday add, move or removal on a
 * Monday-Friday date that falls inside any PENDING or APPROVED leave request is therefore REFUSED, naming the number
 * of requests, rather than silently changing counted days or reservations. Rejected/cancelled requests are ignored.
 * Name-only edits and weekend dates are always allowed.
 */
@Service
public class HolidayService {
    /** Shared by leave submission, exclusive here: a calendar edit and a submission can never interleave. */
    static final long CALENDAR_LOCK_KEY = 7_201_100_001L;

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final PayrollMonthGuard monthGuard;
    private final Clock clock;

    public HolidayService(JdbcClient jdbc, AuditService audit, PayrollMonthGuard monthGuard, Clock clock) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.monthGuard = monthGuard;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public List<HolidayView> list(Integer year) {
        String sql = "select id, holiday_date, name, version from holiday "
                + (year != null ? "where extract(year from holiday_date) = :y " : "") + "order by holiday_date";
        var q = jdbc.sql(sql);
        if (year != null) q = q.param("y", year);
        return q.query((rs, n) -> new HolidayView(rs.getObject(1, UUID.class), rs.getObject(2, LocalDate.class),
                rs.getString(3), rs.getLong(4))).list();
    }

    @Transactional
    public HolidayView create(LocalDate date, String name, Actor actor) {
        validate(date, name);
        lockCalendar();
        if (exists(date, null)) {
            throw new ConflictException("A holiday is already set for " + date + ".", Map.of("date", "Already a holiday."));
        }
        assertNoLiveRequestsOn(Set.of(date));
        monthGuard.assertMonthsOpen(Set.of(YearMonth.from(date)), PayrollMonthGuard.Change.CALENDAR_EDIT);
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        jdbc.sql("insert into holiday (id, holiday_date, name, version, created_at, updated_at) "
                        + "values (:id, :d, :n, 0, :t, :t)")
                .param("id", id).param("d", date).param("n", name.trim()).param("t", now).update();
        audit.record(actor, "HOLIDAY_ADDED", "HOLIDAY", id, Map.of("date", date.toString(), "name", name.trim()));
        return new HolidayView(id, date, name.trim(), 0);
    }

    @Transactional
    public HolidayView update(UUID id, LocalDate date, String name, Long expectedVersion, Actor actor) {
        validate(date, name);
        lockCalendar();
        HolidayView current = lockHoliday(id);
        if (expectedVersion != null && expectedVersion != current.version()) {
            throw new ConflictException("The holiday was changed by someone else. Reload and try again.");
        }
        Set<LocalDate> affected = new LinkedHashSet<>();
        if (!date.equals(current.date())) {
            if (exists(date, id)) {
                throw new ConflictException("A holiday is already set for " + date + ".", Map.of("date", "Already a holiday."));
            }
            affected.add(current.date());
            affected.add(date);
            assertNoLiveRequestsOn(affected);
            monthGuard.assertMonthsOpen(affected.stream().map(YearMonth::from).collect(Collectors.toSet()),
                    PayrollMonthGuard.Change.CALENDAR_EDIT);
        }
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        jdbc.sql("update holiday set holiday_date = :d, name = :n, version = version + 1, updated_at = :t where id = :id")
                .param("d", date).param("n", name.trim()).param("t", now).param("id", id).update();
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("previousDate", current.date().toString());
        summary.put("previousName", current.name());
        summary.put("date", date.toString());
        summary.put("name", name.trim());
        audit.record(actor, "HOLIDAY_CHANGED", "HOLIDAY", id, summary);
        return new HolidayView(id, date, name.trim(), current.version() + 1);
    }

    @Transactional
    public void delete(UUID id, Long expectedVersion, Actor actor) {
        lockCalendar();
        HolidayView current = lockHoliday(id);
        if (expectedVersion != null && expectedVersion != current.version()) {
            throw new ConflictException("The holiday was changed by someone else. Reload and try again.");
        }
        assertNoLiveRequestsOn(Set.of(current.date()));
        monthGuard.assertMonthsOpen(Set.of(YearMonth.from(current.date())), PayrollMonthGuard.Change.CALENDAR_EDIT);
        jdbc.sql("delete from holiday where id = :id").param("id", id).update();
        audit.record(actor, "HOLIDAY_REMOVED", "HOLIDAY", id,
                Map.of("date", current.date().toString(), "name", current.name()));
    }

    private void validate(LocalDate date, String name) {
        Map<String, String> errors = new LinkedHashMap<>();
        if (date == null || date.getYear() < 2000 || date.getYear() > 2100) errors.put("date", "Enter a date between 2000 and 2100.");
        if (name == null || name.isBlank()) errors.put("name", "A name is required.");
        if (!errors.isEmpty()) throw new ValidationFailedException(errors);
    }

    private void lockCalendar() {
        jdbc.sql("select count(*) from (select pg_advisory_xact_lock(:k)) s").param("k", CALENDAR_LOCK_KEY)
                .query(Long.class).single();
    }

    private boolean exists(LocalDate date, UUID exceptId) {
        return jdbc.sql("select count(*) from holiday where holiday_date = :d and (cast(:x as uuid) is null or id <> :x)")
                .param("d", date).param("x", exceptId, java.sql.Types.OTHER).query(Integer.class).single() > 0;
    }

    private HolidayView lockHoliday(UUID id) {
        return jdbc.sql("select id, holiday_date, name, version from holiday where id = :id for update").param("id", id)
                .query((rs, n) -> new HolidayView(rs.getObject(1, UUID.class), rs.getObject(2, LocalDate.class),
                        rs.getString(3), rs.getLong(4))).optional()
                .orElseThrow(() -> new NotFoundException("Holiday not found."));
    }

    private void assertNoLiveRequestsOn(Set<LocalDate> dates) {
        for (LocalDate d : dates) {
            if (!LeaveCalendar.isWeekday(d)) continue; // weekends are never counted, so nothing can change
            int n = jdbc.sql("select count(*) from leave_request where status in ('PENDING','APPROVED') "
                            + "and start_date <= :d and end_date >= :d")
                    .param("d", d).query(Integer.class).single();
            if (n > 0) {
                throw new ConflictException("The calendar cannot change for " + d + ": " + n + " pending or approved leave "
                        + "request(s) already cover it, and their counted days are fixed at submission. "
                        + "No change was made.", Map.of("date", n + " existing request(s) cover this date."));
            }
        }
    }
}
