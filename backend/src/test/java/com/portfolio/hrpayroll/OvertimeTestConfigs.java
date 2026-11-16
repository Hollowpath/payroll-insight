package com.portfolio.hrpayroll;

import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.leave.PayrollMonthGuard;
import com.portfolio.hrpayroll.overtime.OvertimePolicy;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/** Test-only replacements, imported explicitly by the overtime tests. Production wiring never sees these. */
final class OvertimeTestConfigs {
    private OvertimeTestConfigs() {}

    /** A clock a test can move. JWT handling does not use the application clock, so sign-in is unaffected. */
    static final class TestClock extends Clock {
        // Tuesday 2026-08-18, 12:00 in Kuala Lumpur.
        static final Instant DEFAULT = Instant.parse("2026-08-18T04:00:00Z");
        private volatile Instant now = DEFAULT;

        void set(Instant instant) {
            this.now = instant;
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }

    @TestConfiguration
    static class TestClockConfig {
        @Bean @Primary TestClock testClock() {
            return new TestClock();
        }
    }

    /** A lower monthly limit so enforcement and races are reachable (the production limit is not, through the API). */
    @TestConfiguration
    static class LowLimitPolicyConfig {
        @Bean @Primary OvertimePolicy lowOvertimePolicy() {
            return new OvertimePolicy(240, 480);
        }
    }

    /** Refuses chosen months, standing in for the payroll month locks that do not exist yet. */
    static final class ControllableMonthGuard implements PayrollMonthGuard {
        private final Set<YearMonth> locked = ConcurrentHashMap.newKeySet();
        private final Map<String, Integer> calls = new ConcurrentHashMap<>();

        void lock(YearMonth month) { locked.add(month); }
        void reset() { locked.clear(); calls.clear(); }
        int callsFor(Change change) { return calls.getOrDefault(change.name(), 0); }

        @Override
        public void assertMonthsOpen(Collection<YearMonth> months, Change change) {
            calls.merge(change.name(), 1, Integer::sum);
            for (YearMonth m : months) {
                if (locked.contains(m)) {
                    throw new ConflictException("The payroll for " + m + " is locked.");
                }
            }
        }
    }

    @TestConfiguration
    static class StubMonthGuardConfig {
        @Bean @Primary ControllableMonthGuard controllableMonthGuard() {
            return new ControllableMonthGuard();
        }
    }
}
