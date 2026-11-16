package com.portfolio.hrpayroll.payroll.run;

import com.portfolio.hrpayroll.leave.HolidayService;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.YearMonth;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The advisory locks and small shared statements of the payroll lifecycle. The canonical order (plan 5.1) is: the calendar
 * advisory lock, the settings row, employee rows ascending, request rows ascending, the payroll month advisory locks
 * ascending, then the payroll_run row. Nothing here ever takes a lock earlier in that order than one already held.
 */
final class PayrollLocks {
    private PayrollLocks() {}

    /** Distinct from the calendar lock key (7_201_100_001). One key per payroll month. */
    static final long MONTH_LOCK_BASE = 7_201_300_000L;

    static long key(YearMonth month) {
        return MONTH_LOCK_BASE + month.getYear() * 100L + month.getMonthValue();
    }

    /** Takes the month advisory locks in ascending month order (transaction scope). */
    static void lockMonths(JdbcClient jdbc, Collection<YearMonth> months) {
        for (YearMonth m : months.stream().distinct().sorted().toList()) {
            jdbc.sql("select count(*) from (select pg_advisory_xact_lock(:k)) s").param("k", key(m)).query(Long.class).single();
        }
    }

    static void lockCalendarShared(JdbcClient jdbc) {
        jdbc.sql("select count(*) from (select pg_advisory_xact_lock_shared(:k)) s")
                .param("k", HolidayService.CALENDAR_LOCK_KEY).query(Long.class).single();
    }

    /** The months from the month of {@code from} to December of its year, inclusive (an effective-dated source change). */
    static List<YearMonth> monthsFrom(java.time.LocalDate from) {
        YearMonth start = YearMonth.from(from);
        return Stream.iterate(start, m -> !m.isAfter(YearMonth.of(start.getYear(), 12)), m -> m.plusMonths(1)).toList();
    }

    static List<YearMonth> wholeYear(int year) {
        return Stream.iterate(YearMonth.of(year, 1), m -> !m.isAfter(YearMonth.of(year, 12)), m -> m.plusMonths(1)).toList();
    }

    /** Inserts the append-only event row and returns its id (the dedupe key of the transition's notification). */
    static UUID event(JdbcClient jdbc, Instant now, UUID runId, String type, String from, String to, UUID actorUserId,
                      String reason, UUID revisionId) {
        UUID id = UUID.randomUUID();
        jdbc.sql("insert into payroll_run_event (id, run_id, event_type, from_status, to_status, actor_user_id, reason, "
                        + "revision_id, occurred_at) values (:id, :r, :t, :f, :s, :a, :why, :rev, :at)")
                .param("id", id).param("r", runId).param("t", type).param("f", from, java.sql.Types.VARCHAR)
                .param("s", to).param("a", actorUserId, java.sql.Types.OTHER).param("why", reason, java.sql.Types.VARCHAR)
                .param("rev", revisionId, java.sql.Types.OTHER)
                .param("at", Timestamp.from(now)).update();
        return id;
    }
}
