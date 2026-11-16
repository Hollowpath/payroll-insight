package com.portfolio.hrpayroll.payroll.calc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.hrpayroll.payroll.calc.DayCounter.Input;
import com.portfolio.hrpayroll.payroll.calc.DayCounter.Result;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/** D-72 / D-79 day counts. Expected values are the published PS, HX and WE-P figures, typed by hand. */
class DayCounterTest {
    static final YearMonth AUG = YearMonth.of(2026, 8);
    static final YearMonth SEP = YearMonth.of(2026, 9);
    static final LocalDate NATIONAL_DAY = d(2026, 8, 31);
    static final LocalDate MALAYSIA_DAY = d(2026, 9, 16);
    static final LocalDate JOIN_EARLY = d(2020, 1, 1);

    static LocalDate d(int y, int m, int day) {
        return LocalDate.of(y, m, day);
    }

    static List<LocalDate> days(int y, int m, int... dayNumbers) {
        List<LocalDate> out = new ArrayList<>();
        for (int n : dayNumbers) {
            out.add(d(y, m, n));
        }
        return out;
    }

    static Input in(
            YearMonth month,
            LocalDate join,
            LocalDate last,
            Collection<LocalDate> holidays,
            Collection<LocalDate> subs,
            Collection<LocalDate> annual,
            Collection<LocalDate> unpaid) {
        return new Input(month, join, last, holidays, subs, annual, unpaid);
    }

    static Input simple(YearMonth month, LocalDate join, LocalDate last, Collection<LocalDate> holidays, Collection<LocalDate> unpaid) {
        return in(month, join, last, holidays, List.of(), List.of(), unpaid);
    }

    static void counts(Result r, int scheduled, int paid, int annual, int unpaid) {
        assertThat(r.scheduledNormalWorkingDays()).as("scheduled").isEqualTo(scheduled);
        assertThat(r.paidNormalWorkingDays()).as("paid").isEqualTo(paid);
        assertThat(r.approvedAnnualLeaveDays()).as("annual").isEqualTo(annual);
        assertThat(r.approvedUnpaidWorkingDays()).as("unpaid").isEqualTo(unpaid);
    }

    // ---- published fixtures

    @Test
    void ps03UnpaidLeaveAugust() {
        // WE-P02 / PR-4: two approved unpaid working days (Mon 17, Tue 18 Aug); 31 Aug National Day is a holiday.
        Result r = DayCounter.count(simple(AUG, JOIN_EARLY, null, List.of(NATIONAL_DAY), days(2026, 8, 17, 18)));
        counts(r, 20, 18, 0, 2);
        assertThat(r.calendarDaysInMonth()).isEqualTo(31);
        assertThat(r.employmentCalendarDays()).isEqualTo(31);
        assertThat(r.holidayDatesExcluded()).containsExactly(NATIONAL_DAY);
    }

    @Test
    void ps04JoinerAugust() {
        // WE-P01: joins Sun 16 Aug; weekdays 17-21, 24-28, 31 = 11, minus 31 Aug = scheduled 10.
        Result r = DayCounter.count(simple(AUG, d(2026, 8, 16), null, List.of(NATIONAL_DAY), List.of()));
        counts(r, 10, 10, 0, 0);
        assertThat(r.employmentStart()).contains(d(2026, 8, 16));
        assertThat(r.employmentEnd()).contains(d(2026, 8, 31));
        assertThat(r.employmentCalendarDays()).isEqualTo(16);
        assertThat(r.scheduledWorkingDates()).containsExactlyElementsOf(days(2026, 8, 17, 18, 19, 20, 21, 24, 25, 26, 27, 28));
    }

    @Test
    void ps04LeaverWeP03LastDaySunday16Aug() {
        // Weekdays 3-7 and 10-14 Aug = 10, no holiday inside employment.
        Result r = DayCounter.count(simple(AUG, JOIN_EARLY, d(2026, 8, 16), List.of(NATIONAL_DAY), List.of()));
        counts(r, 10, 10, 0, 0);
        assertThat(r.employmentCalendarDays()).isEqualTo(16);
        assertThat(r.holidayDatesExcluded()).isEmpty();
    }

    @Test
    void ps14EmployeeAWithAnnualLeaveAndSubstituteDay() {
        Collection<LocalDate> holidays = List.of(NATIONAL_DAY, MALAYSIA_DAY);
        Collection<LocalDate> subs = List.of(d(2026, 9, 7));
        // August: 21 weekdays minus 31 Aug = 20. The holiday is not annual leave, so none is charged in August.
        counts(DayCounter.count(in(AUG, JOIN_EARLY, null, holidays, subs, List.of(), List.of())), 20, 20, 0, 0);
        // September: 22 weekdays minus 16 Sep minus A's 7 Sep substitute = 20; annual leave 1-4 Sep stays paid.
        Result sep = DayCounter.count(in(SEP, JOIN_EARLY, null, holidays, subs, days(2026, 9, 1, 2, 3, 4), List.of()));
        counts(sep, 20, 20, 4, 0);
        assertThat(sep.substituteDatesExcluded()).containsExactly(d(2026, 9, 7));
        assertThat(sep.holidayDatesExcluded()).containsExactly(MALAYSIA_DAY);
        assertThat(sep.annualLeaveDates()).containsExactlyElementsOf(days(2026, 9, 1, 2, 3, 4));
        assertThat(sep.paidWorkingDates()).containsAll(sep.annualLeaveDates());
    }

    @Test
    void ps14EmployeeBHasNoSubstituteSoSeptemberIs21() {
        Result r = DayCounter.count(simple(SEP, JOIN_EARLY, null, List.of(NATIONAL_DAY, MALAYSIA_DAY), List.of()));
        counts(r, 21, 21, 0, 0);
    }

    @Test
    void hx5HolidayAndWeekendInsideUnpaidRangeDoNotReducePay() {
        // Unpaid leave Tue 25 Aug - Wed 2 Sep: working days are 25-28 Aug and 1-2 Sep only.
        List<LocalDate> unpaid = new ArrayList<>(days(2026, 8, 25, 26, 27, 28));
        unpaid.addAll(days(2026, 9, 1, 2));
        Result aug = DayCounter.count(simple(AUG, JOIN_EARLY, null, List.of(NATIONAL_DAY), unpaid));
        counts(aug, 20, 16, 0, 4);
        assertThat(aug.employmentCalendarDays()).isEqualTo(31);
        Result sep = DayCounter.count(simple(SEP, JOIN_EARLY, null, List.of(MALAYSIA_DAY), unpaid));
        counts(sep, 21, 19, 0, 2);
        assertThat(sep.unpaidWorkingDates()).containsExactlyElementsOf(days(2026, 9, 1, 2));
    }

    @Test
    void hx6JoinerWed26AugAndLeavers() {
        Result joiner = DayCounter.count(simple(AUG, d(2026, 8, 26), null, List.of(NATIONAL_DAY), List.of()));
        assertThat(joiner.employmentCalendarDays()).isEqualTo(6);
        counts(joiner, 3, 3, 0, 0); // 26, 27, 28 Aug; 31 Aug is the holiday
        Result leaver = DayCounter.count(simple(AUG, JOIN_EARLY, d(2026, 8, 28), List.of(NATIONAL_DAY), List.of()));
        assertThat(leaver.employmentCalendarDays()).isEqualTo(28);
        assertThat(leaver.holidayDatesExcluded()).isEmpty(); // 31 Aug is after the final date
        Result sepLeaver = DayCounter.count(simple(SEP, JOIN_EARLY, d(2026, 9, 1), List.of(MALAYSIA_DAY), List.of()));
        assertThat(sepLeaver.employmentCalendarDays()).isEqualTo(1);
        counts(sepLeaver, 1, 1, 0, 0);
    }

    @Test
    void hx8JoinAndFinalBoundariesAroundTheHoliday() {
        // (a) join on the holiday itself: one employment day, no scheduled working day.
        Result a = DayCounter.count(simple(AUG, NATIONAL_DAY, null, List.of(NATIONAL_DAY), List.of()));
        assertThat(a.employmentCalendarDays()).isEqualTo(1);
        counts(a, 0, 0, 0, 0);
        assertThat(a.holidayDatesExcluded()).containsExactly(NATIONAL_DAY);
        // (b) join Tue 1 Sep: nothing in August; the holiday before the join date does not matter.
        Result b = DayCounter.count(simple(AUG, d(2026, 9, 1), null, List.of(NATIONAL_DAY), List.of()));
        assertThat(b.employmentStart()).isEmpty();
        assertThat(b.employmentEnd()).isEmpty();
        assertThat(b.employmentCalendarDays()).isZero();
        counts(b, 0, 0, 0, 0);
        assertThat(DayCounter.count(simple(SEP, d(2026, 9, 1), null, List.of(MALAYSIA_DAY), List.of())).employmentCalendarDays())
                .isEqualTo(30);
        // (c) leave on the holiday: full month, holiday inside employment.
        Result c = DayCounter.count(simple(AUG, JOIN_EARLY, NATIONAL_DAY, List.of(NATIONAL_DAY), List.of()));
        assertThat(c.employmentCalendarDays()).isEqualTo(31);
        counts(c, 20, 20, 0, 0);
        // (d) final day Fri 28 Aug: the holiday is after employment.
        Result dd = DayCounter.count(simple(AUG, JOIN_EARLY, d(2026, 8, 28), List.of(NATIONAL_DAY), List.of()));
        assertThat(dd.employmentCalendarDays()).isEqualTo(28);
        counts(dd, 20, 20, 0, 0);
    }

    // ---- boundaries

    @Test
    void calendarDaysOfTheMonthAre28_29_30_31() {
        assertThat(DayCounter.count(simple(YearMonth.of(2026, 2), JOIN_EARLY, null, List.of(), List.of())).calendarDaysInMonth()).isEqualTo(28);
        assertThat(DayCounter.count(simple(YearMonth.of(2028, 2), JOIN_EARLY, null, List.of(), List.of())).calendarDaysInMonth()).isEqualTo(29);
        assertThat(DayCounter.count(simple(YearMonth.of(2026, 4), JOIN_EARLY, null, List.of(), List.of())).calendarDaysInMonth()).isEqualTo(30);
        assertThat(DayCounter.count(simple(YearMonth.of(2026, 1), JOIN_EARLY, null, List.of(), List.of())).calendarDaysInMonth()).isEqualTo(31);
        // Weekdays: Feb 2026 = 20, Feb 2028 = 21, Apr 2026 = 22, Jan 2026 = 22.
        assertThat(DayCounter.count(simple(YearMonth.of(2026, 2), JOIN_EARLY, null, List.of(), List.of())).scheduledNormalWorkingDays()).isEqualTo(20);
        assertThat(DayCounter.count(simple(YearMonth.of(2028, 2), JOIN_EARLY, null, List.of(), List.of())).scheduledNormalWorkingDays()).isEqualTo(21);
        assertThat(DayCounter.count(simple(YearMonth.of(2026, 4), JOIN_EARLY, null, List.of(), List.of())).scheduledNormalWorkingDays()).isEqualTo(22);
        assertThat(DayCounter.count(simple(YearMonth.of(2026, 1), JOIN_EARLY, null, List.of(), List.of())).scheduledNormalWorkingDays()).isEqualTo(22);
    }

    @Test
    void sameDayJoinAndFinalIsOneEmploymentDay() {
        Result weekday = DayCounter.count(simple(AUG, d(2026, 8, 3), d(2026, 8, 3), List.of(), List.of()));
        assertThat(weekday.employmentCalendarDays()).isEqualTo(1);
        counts(weekday, 1, 1, 0, 0);
        Result sunday = DayCounter.count(simple(AUG, d(2026, 8, 16), d(2026, 8, 16), List.of(), List.of()));
        assertThat(sunday.employmentCalendarDays()).isEqualTo(1);
        counts(sunday, 0, 0, 0, 0);
    }

    @Test
    void combinedJoinerPlusUnpaidLeave() {
        // WE-P05: joins Fri 16 Jan 2026, unpaid Tue 20 Jan.
        Result r = DayCounter.count(simple(YearMonth.of(2026, 1), d(2026, 1, 16), null, List.of(), days(2026, 1, 20)));
        assertThat(r.employmentCalendarDays()).isEqualTo(16);
        counts(r, 11, 10, 0, 1); // weekdays 16, 19-23, 26-30
    }

    @Test
    void crossMonthUnpaidLeaveIsSplitByDate() {
        // WE-P06: unpaid Fri 30 Jan and Mon 2 Feb 2026. Both months receive the whole list and keep only their own date.
        List<LocalDate> unpaid = List.of(d(2026, 1, 30), d(2026, 2, 2));
        Result jan = DayCounter.count(simple(YearMonth.of(2026, 1), JOIN_EARLY, null, List.of(), unpaid));
        Result feb = DayCounter.count(simple(YearMonth.of(2026, 2), JOIN_EARLY, null, List.of(), unpaid));
        assertThat(jan.unpaidWorkingDates()).containsExactly(d(2026, 1, 30));
        assertThat(feb.unpaidWorkingDates()).containsExactly(d(2026, 2, 2));
        assertThat(jan.employmentCalendarDays() - jan.approvedUnpaidWorkingDays()).isEqualTo(30);
        assertThat(feb.employmentCalendarDays() - feb.approvedUnpaidWorkingDays()).isEqualTo(27);
    }

    @Test
    void annualLeaveStaysPaid() {
        Result r = DayCounter.count(in(AUG, JOIN_EARLY, null, List.of(), List.of(), days(2026, 8, 5, 6), days(2026, 8, 7)));
        counts(r, 21, 20, 2, 1);
        assertThat(r.paidWorkingDates()).contains(d(2026, 8, 5), d(2026, 8, 6)).doesNotContain(d(2026, 8, 7));
    }

    @Test
    void duplicateHolidayRowsCountOnce() {
        Result r = DayCounter.count(simple(AUG, JOIN_EARLY, null, List.of(NATIONAL_DAY, NATIONAL_DAY, NATIONAL_DAY), List.of()));
        counts(r, 20, 20, 0, 0);
        assertThat(r.holidayDatesExcluded()).containsExactly(NATIONAL_DAY);
    }

    @Test
    void sundayHolidayRemovesNoWorkingDay() {
        counts(DayCounter.count(simple(AUG, JOIN_EARLY, null, List.of(NATIONAL_DAY, d(2026, 8, 16)), List.of())), 20, 20, 0, 0);
    }

    @Test
    void rejectsHolidaySubstituteOverlapInsideMonthAndEmployment() {
        // Same date in both lists, inside August and inside employment (D-66): contradictory, not counted once.
        assertThatThrownBy(() -> DayCounter.count(
                        in(AUG, JOIN_EARLY, null, List.of(NATIONAL_DAY), List.of(NATIONAL_DAY), List.of(), List.of())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("D-66");
        // Duplicate holiday rows do not hide it; boundaries of employment are inside employment.
        assertThatThrownBy(() -> DayCounter.count(in(AUG, d(2026, 8, 12), d(2026, 8, 12),
                        List.of(d(2026, 8, 12), d(2026, 8, 12)), List.of(d(2026, 8, 12)), List.of(), List.of())))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void holidaySubstituteOverlapOutsideTheMonthOrEmploymentIsIgnored() {
        Result base = DayCounter.count(simple(AUG, d(2026, 8, 10), d(2026, 8, 20), List.of(), List.of()));
        // Outside the wage month (July, September) and outside employment (before join 5 Aug, after final 25 Aug).
        Result noisy = DayCounter.count(in(AUG, d(2026, 8, 10), d(2026, 8, 20),
                List.of(d(2026, 7, 31), d(2026, 9, 7), d(2026, 8, 5), d(2026, 8, 25)),
                List.of(d(2026, 7, 31), d(2026, 9, 7), d(2026, 8, 5), d(2026, 8, 25)),
                List.of(), List.of()));
        assertThat(noisy).isEqualTo(base);
        // The same date is rejected as soon as it is inside employment (join 5 Aug is inclusive).
        assertThatThrownBy(() -> DayCounter.count(in(AUG, d(2026, 8, 5), d(2026, 8, 25),
                List.of(d(2026, 8, 5)), List.of(d(2026, 8, 5)), List.of(), List.of())))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void factsOutsideTheMonthOrEmploymentDoNotAffectTheMonth() {
        Result base = DayCounter.count(simple(AUG, d(2026, 8, 10), d(2026, 8, 20), List.of(), List.of()));
        Result noisy = DayCounter.count(in(AUG, d(2026, 8, 10), d(2026, 8, 20),
                List.of(d(2026, 7, 31), d(2026, 8, 5), d(2026, 8, 25), d(2026, 9, 1)),
                List.of(d(2026, 8, 3), d(2026, 9, 7), d(2025, 8, 14)),
                days(2026, 7, 6, 7),
                days(2026, 9, 2, 3)));
        assertThat(noisy).isEqualTo(base);
    }

    // ---- invalid and contradictory inputs

    @Test
    void rejectsNullsAndFinalBeforeJoin() {
        assertThatThrownBy(() -> new Input(null, JOIN_EARLY, null, List.of(), List.of(), List.of(), List.of())).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Input(AUG, null, null, List.of(), List.of(), List.of(), List.of())).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Input(AUG, JOIN_EARLY, null, null, List.of(), List.of(), List.of())).isInstanceOf(NullPointerException.class);
        List<LocalDate> withNull = new ArrayList<>();
        withNull.add(null);
        assertThatThrownBy(() -> simple(AUG, JOIN_EARLY, null, withNull, List.of())).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> DayCounter.count(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> simple(AUG, d(2026, 8, 10), d(2026, 8, 9), List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsUnpaidDateThatIsNotAScheduledWorkingDay() {
        for (LocalDate bad : List.of(
                d(2026, 8, 15), // Saturday
                d(2026, 8, 16), // Sunday
                NATIONAL_DAY)) { // company holiday
            assertThatThrownBy(() -> DayCounter.count(simple(AUG, JOIN_EARLY, null, List.of(NATIONAL_DAY), List.of(bad))))
                    .as(bad.toString()).isInstanceOf(IllegalArgumentException.class);
        }
        // An employee substitute day, before the join date and after the final date.
        assertThatThrownBy(() -> DayCounter.count(in(AUG, JOIN_EARLY, null, List.of(), List.of(d(2026, 8, 12)), List.of(), days(2026, 8, 12))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DayCounter.count(simple(AUG, d(2026, 8, 10), null, List.of(), days(2026, 8, 5))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DayCounter.count(simple(AUG, JOIN_EARLY, d(2026, 8, 10), List.of(), days(2026, 8, 11))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsAnnualLeaveThatIsNotAScheduledWorkingDay() {
        assertThatThrownBy(() -> DayCounter.count(in(AUG, JOIN_EARLY, null, List.of(NATIONAL_DAY), List.of(), days(2026, 8, 31), List.of())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DayCounter.count(in(AUG, JOIN_EARLY, null, List.of(), List.of(), days(2026, 8, 15), List.of())))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsOverlapsDuplicatesAndWeekendSubstitutes() {
        assertThatThrownBy(() -> in(AUG, JOIN_EARLY, null, List.of(), List.of(), days(2026, 8, 5), days(2026, 8, 5)))
                .isInstanceOf(IllegalArgumentException.class);
        // The overlap is contradictory even in a month other than the wage month.
        assertThatThrownBy(() -> in(AUG, JOIN_EARLY, null, List.of(), List.of(), days(2026, 7, 6), days(2026, 7, 6)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> simple(AUG, JOIN_EARLY, null, List.of(), days(2026, 8, 5, 5))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> in(AUG, JOIN_EARLY, null, List.of(), List.of(), days(2026, 8, 5, 5), List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> in(AUG, JOIN_EARLY, null, List.of(), days(2026, 8, 5, 5), List.of(), List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> in(AUG, JOIN_EARLY, null, List.of(), days(2026, 8, 15), List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void doesNotMutateOrRetainItsInputs() {
        List<LocalDate> holidays = new ArrayList<>(List.of(NATIONAL_DAY, NATIONAL_DAY));
        Set<LocalDate> subs = new HashSet<>(List.of(d(2026, 8, 12)));
        List<LocalDate> annual = new ArrayList<>(days(2026, 8, 5));
        List<LocalDate> unpaid = new ArrayList<>(days(2026, 8, 6, 7));
        Input input = in(AUG, JOIN_EARLY, null, holidays, subs, annual, unpaid);
        Result before = DayCounter.count(input);
        assertThat(holidays).containsExactly(NATIONAL_DAY, NATIONAL_DAY);
        assertThat(subs).containsExactly(d(2026, 8, 12));
        assertThat(annual).containsExactly(d(2026, 8, 5));
        assertThat(unpaid).containsExactly(d(2026, 8, 6), d(2026, 8, 7));
        holidays.clear();
        unpaid.clear();
        assertThat(DayCounter.count(input)).isEqualTo(before);
        assertThatThrownBy(() -> before.scheduledWorkingDates().add(d(2026, 8, 15))).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> input.companyHolidays().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    // ---- randomized, against a day-by-day oracle written independently of the production loop

    @Test
    void randomizedAgainstAnIndependentOracle() {
        long seed = 72_79L;
        Random rnd = new Random(seed);
        for (int i = 0; i < 3_000; i++) {
            YearMonth month = YearMonth.of(2020 + rnd.nextInt(11), 1 + rnd.nextInt(12));
            LocalDate monthStart = month.atDay(1);
            LocalDate join = monthStart.plusDays(rnd.nextInt(100) - 50);
            LocalDate last = rnd.nextInt(3) == 0 ? null : join.plusDays(rnd.nextInt(90));

            List<LocalDate> holidays = new ArrayList<>();
            for (int k = rnd.nextInt(6); k > 0; k--) {
                LocalDate h = monthStart.plusDays(rnd.nextInt(80) - 20);
                holidays.add(h);
                if (rnd.nextBoolean()) {
                    holidays.add(h); // duplicate rows
                }
            }
            Set<LocalDate> subs = new TreeSet<>();
            for (int k = rnd.nextInt(4); k > 0; k--) {
                LocalDate s = monthStart.plusDays(rnd.nextInt(80) - 20);
                boolean inPeriod = YearMonth.from(s).equals(month) && !s.isBefore(join) && (last == null || !s.isAfter(last));
                if (s.getDayOfWeek() != DayOfWeek.SATURDAY && s.getDayOfWeek() != DayOfWeek.SUNDAY
                        && !(inPeriod && holidays.contains(s))) { // D-66: forbidden overlap, never generated
                    subs.add(s);
                }
            }

            // Oracle: classify each calendar day of the month independently.
            int n = month.lengthOfMonth();
            int employed = 0, scheduled = 0;
            List<LocalDate> scheduledDates = new ArrayList<>();
            for (int day = 1; day <= n; day++) {
                LocalDate x = month.atDay(day);
                boolean inEmployment = !x.isBefore(join) && (last == null || !x.isAfter(last));
                if (!inEmployment) {
                    continue;
                }
                employed++;
                int dow = x.getDayOfWeek().getValue();
                if (dow <= 5 && !holidays.contains(x) && !subs.contains(x)) {
                    scheduled++;
                    scheduledDates.add(x);
                }
            }
            List<LocalDate> annual = new ArrayList<>();
            List<LocalDate> unpaid = new ArrayList<>();
            for (LocalDate x : scheduledDates) {
                int roll = rnd.nextInt(6);
                if (roll == 0) {
                    annual.add(x);
                } else if (roll == 1) {
                    unpaid.add(x);
                }
            }
            // Noise in other months only.
            unpaid.add(monthStart.minusDays(1 + rnd.nextInt(20)));
            annual.add(month.atEndOfMonth().plusDays(1 + rnd.nextInt(20)));

            Result r = DayCounter.count(in(month, join, last, holidays, subs, annual, unpaid));
            String ctx = "seed " + seed + " iteration " + i;
            assertThat(r.calendarDaysInMonth()).as(ctx).isEqualTo(n);
            assertThat(r.employmentCalendarDays()).as(ctx).isEqualTo(employed);
            assertThat(r.scheduledNormalWorkingDays()).as(ctx).isEqualTo(scheduled);
            assertThat(r.scheduledWorkingDates()).as(ctx).containsExactlyElementsOf(scheduledDates);
            long unpaidIn = unpaid.stream().filter(x -> YearMonth.from(x).equals(month)).count();
            long annualIn = annual.stream().filter(x -> YearMonth.from(x).equals(month)).count();
            assertThat(r.approvedUnpaidWorkingDays()).as(ctx).isEqualTo((int) unpaidIn);
            assertThat(r.approvedAnnualLeaveDays()).as(ctx).isEqualTo((int) annualIn);
            assertThat(r.paidNormalWorkingDays()).as(ctx).isEqualTo(scheduled - (int) unpaidIn);
        }
    }
}
