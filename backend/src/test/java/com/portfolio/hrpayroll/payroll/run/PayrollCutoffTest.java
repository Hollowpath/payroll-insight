package com.portfolio.hrpayroll.payroll.run;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * D-56, D-77, D-81, D-84, D-85 and D-86 as pure functions. Expected dates and instants are typed literals: 30 January 2026
 * (a Friday) and 30 April 2026 (a Thursday) are the planning record's own final-working-day examples, and Saturday
 * 31 January 2026 is a non-working day.
 */
class PayrollCutoffTest {
    static LocalDate d(int y, int m, int day) {
        return LocalDate.of(y, m, day);
    }

    static Instant kl(String local) { // local time in Asia/Kuala_Lumpur (UTC+8) as an instant
        return java.time.LocalDateTime.parse(local).atZone(PayrollCutoff.ZONE).toInstant();
    }

    @Test
    void finalScheduledWorkingDayIsTheLastMondayToFridayThatIsNotACompanyHoliday() {
        assertThat(PayrollCutoff.finalScheduledWorkingDay(YearMonth.of(2026, 1), Set.of())).contains(d(2026, 1, 30)); // Fri; 31 Jan is Saturday
        assertThat(PayrollCutoff.finalScheduledWorkingDay(YearMonth.of(2026, 4), Set.of())).contains(d(2026, 4, 30)); // Thu: the last calendar day
        assertThat(PayrollCutoff.finalScheduledWorkingDay(YearMonth.of(2026, 2), Set.of())).contains(d(2026, 2, 27)); // 28 Feb is Saturday
        assertThat(PayrollCutoff.finalScheduledWorkingDay(YearMonth.of(2026, 8), Set.of())).contains(d(2026, 8, 31)); // Mon
        // A company holiday on the last working day moves it earlier; a weekend holiday changes nothing.
        assertThat(PayrollCutoff.finalScheduledWorkingDay(YearMonth.of(2026, 8), Set.of(d(2026, 8, 31)))).contains(d(2026, 8, 28));
        assertThat(PayrollCutoff.finalScheduledWorkingDay(YearMonth.of(2026, 1), Set.of(d(2026, 1, 31)))).contains(d(2026, 1, 30));
        assertThat(PayrollCutoff.finalScheduledWorkingDay(YearMonth.of(2026, 1), Set.of(d(2026, 1, 30)))).contains(d(2026, 1, 29));
        // A month whose every weekday is a holiday has none.
        Set<LocalDate> all = new java.util.HashSet<>();
        for (int day = 1; day <= 31; day++) all.add(d(2026, 1, day));
        assertThat(PayrollCutoff.finalScheduledWorkingDay(YearMonth.of(2026, 1), all)).isEmpty();
        assertThat(PayrollCutoff.submissionOpensAt(YearMonth.of(2026, 1), all)).isEmpty();
        assertThat(PayrollCutoff.submissionAllowed(YearMonth.of(2026, 1), all, kl("2026-01-30T19:00:00"))).isFalse();
    }

    @Test
    void submissionOpensAt1800OnTheFinalWorkingDayAndNotBefore() {
        YearMonth jan = YearMonth.of(2026, 1);
        assertThat(PayrollCutoff.submissionOpensAt(jan, Set.of())).contains(kl("2026-01-30T18:00:00"));
        assertThat(PayrollCutoff.submissionAllowed(jan, Set.of(), kl("2026-01-30T17:59:59"))).isFalse();
        assertThat(PayrollCutoff.submissionAllowed(jan, Set.of(), kl("2026-01-30T18:00:00"))).isTrue();
        assertThat(PayrollCutoff.submissionAllowed(jan, Set.of(), kl("2026-01-30T23:59:59"))).isTrue();
        assertThat(PayrollCutoff.submissionAllowed(jan, Set.of(), kl("2026-01-31T00:00:00"))).isTrue(); // Saturday, still inside the month
        assertThat(PayrollCutoff.submissionAllowed(jan, Set.of(), kl("2026-01-29T23:00:00"))).isFalse(); // an earlier date is refused
        assertThat(PayrollCutoff.submissionAllowed(jan, Set.of(), kl("2026-01-01T09:00:00"))).isFalse();
    }

    @Test
    void thirtyJanuaryAndThirtyAprilAreTheSameDayCompletionCases() {
        // 30 April 2026 is the last working day and the last calendar day: submission opens at 18:00 and the window closes at midnight.
        YearMonth apr = YearMonth.of(2026, 4);
        assertThat(PayrollCutoff.submissionOpensAt(apr, Set.of())).contains(kl("2026-04-30T18:00:00"));
        assertThat(PayrollCutoff.windowClosesAt(apr)).isEqualTo(kl("2026-05-01T00:00:00"));
        assertThat(PayrollCutoff.submissionAllowed(apr, Set.of(), kl("2026-04-30T18:00:00"))).isTrue();
        assertThat(PayrollCutoff.submissionAllowed(apr, Set.of(), kl("2026-04-30T23:59:59"))).isTrue();
        assertThat(PayrollCutoff.submissionAllowed(apr, Set.of(), kl("2026-05-01T00:00:00"))).isFalse();
        // 30 January 2026: working day Friday, 31 January Saturday is non-working (the PS-12 Case A clarification).
        assertThat(PayrollCutoff.windowClosesAt(YearMonth.of(2026, 1))).isEqualTo(kl("2026-02-01T00:00:00"));
    }

    @Test
    void theWindowIsTheWageMonthAndClosesAtMidnightKualaLumpur() {
        YearMonth jan = YearMonth.of(2026, 1);
        assertThat(PayrollCutoff.windowOpen(jan, kl("2026-01-31T23:59:59"))).isTrue();
        assertThat(PayrollCutoff.windowOpen(jan, kl("2026-02-01T00:00:00"))).isFalse();
        // The boundary is the company zone, not UTC: 2026-01-31T16:00Z is 2026-02-01 00:00 in Kuala Lumpur.
        assertThat(PayrollCutoff.windowOpen(jan, Instant.parse("2026-01-31T15:59:59Z"))).isTrue();
        assertThat(PayrollCutoff.windowOpen(jan, Instant.parse("2026-01-31T16:00:00Z"))).isFalse();
        // December rolls into the next year.
        assertThat(PayrollCutoff.windowClosesAt(YearMonth.of(2026, 12))).isEqualTo(kl("2027-01-01T00:00:00"));
    }

    @Test
    void theRegisterDeadlineIsTheThirdDayAfterTheWagePeriod() {
        assertThat(PayrollCutoff.registerDeadline(YearMonth.of(2026, 1))).isEqualTo(d(2026, 2, 3));
        assertThat(PayrollCutoff.registerDeadline(YearMonth.of(2026, 12))).isEqualTo(d(2027, 1, 3));
        YearMonth jan = YearMonth.of(2026, 1);
        assertThat(PayrollCutoff.registerOverdue(jan, kl("2026-02-03T23:59:59"))).isFalse(); // on the deadline day it is not yet overdue
        assertThat(PayrollCutoff.registerOverdue(jan, kl("2026-02-04T00:00:00"))).isTrue();
        assertThat(PayrollCutoff.registerOverdue(jan, kl("2026-01-30T18:00:00"))).isFalse();
    }
}
