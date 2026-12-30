package com.portfolio.hrpayroll.payroll.review;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.YearMonth;
import java.util.List;
import org.junit.jupiter.api.Test;

/** A work date is never read as a month to compare with, or as revision numbers; a month still is. */
class ReviewDateReadingTest {
    private static ReviewQuestion read(String question) {
        return ReviewQuestion.read(question, List.of(), 2026);
    }

    @Test
    void aWorkDateNamesNoComparisonMonthAndNoRevision() {
        for (String q : new String[] {"Overtime on 2026-01-14?", "Overtime on 2026/01/14?", "Overtime on 14/01/2026?",
                "Overtime on 14.01.2026?", "Overtime on 14-01-2026?", "Overtime on 14/1?", "Overtime on 14 January?",
                "Overtime on 14th Jan 2026?", "Overtime on January 14, 2026?", "Overtime on the 14th of January?",
                "Overtime on 14 January 2025?", "Overtime on 2026-02-30?", "Overtime on 31 February?", "Overtime on 2026-13-01?",
                "Kerja lebih masa pada 14 Januari?", "Kerja lebih masa pada 14hb Januari?", "Kerja lebih masa pada 14 haribulan Mac?",
                "Overtime on 1 May?", "Overtime from 12 to 14 January?"}) {
            ReviewQuestion read = read(q);
            assertThat(read.months()).as(q).isEmpty();
            assertThat(read.revisionNos()).as(q).isEmpty();
        }
    }

    @Test
    void monthsAndRevisionsAreStillRead() {
        YearMonth january = YearMonth.of(2026, 1);
        for (String q : new String[] {"Compare with 2026-01", "Bandingkan dengan 2026-01", "Compare with January",
                "Compare with January 2026", "Bandingkan dengan Januari"}) {
            assertThat(read(q).months()).as(q).containsExactly(january);
        }
        assertThat(read("Compare revision 2 with revision 1").revisionNos()).containsExactly(2, 1);
        assertThat(read("In January, 2 may differ from before").months()).containsExactly(january);
    }

    @Test
    void theDateItselfIsRead() {
        assertThat(read("Overtime on 2026-01-14?").dates().days()).containsExactly(java.time.LocalDate.of(2026, 1, 14));
        assertThat(read("Kerja lebih masa pada 14 Januari?").dates().days()).containsExactly(java.time.LocalDate.of(2026, 1, 14));
        assertThat(read("Overtime on 31 February?").dates().invalid()).isTrue();
        assertThat(read("Overtime on the 14th?").dates().vague()).isTrue();
        assertThat(read("Overtime yesterday?").dates().vague()).isTrue();
        assertThat(read("Overtime from 12 to 14 January?").dates().range()).isTrue();
        assertThat(read("Compare revision 3 with revision 1").dated()).isFalse();
        assertThat(read("What may have changed in January 2026?").dated()).isFalse();
    }

    @Test
    void aWeekIsReadAsAWeekAndNamesNoDay() {
        for (String q : new String[] {"What about overtime last week?", "Overtime this week?", "Overtime the past week?",
                "Overtime in the previous week?", "Overtime next week?", "And the week before?", "The week before last?",
                "Last week's overtime?", "What was the week's overtime?", "Overtime two weeks ago?", "Overtime in the last 2 weeks?",
                "Overtime in the past few weeks?", "Overtime that week?", "Overtime last working week?",
                "Overtime in the first week of January?", "Overtime in the last week of January 2026?", "Overtime the week of the 14th?",
                "Overtime for the week of 14/1?", "Kerja lebih masa minggu lepas?", "Kerja lebih masa minggu lalu?",
                "Kerja lebih masa minggu ini?", "Kerja lebih masa minggu yang lalu?", "Macam mana minggu sebelumnya?",
                "Minggu sebelum itu?", "Kerja lebih masa minggu depan?", "Kerja lebih masa minggu ni?", "Seminggu yang lalu?",
                "Kerja lebih masa minggu kedua Januari?", "Kerja lebih masa minggu ke-2?"}) {
            ReviewDates dates = read(q).dates();
            assertThat(dates.week()).as(q).isTrue();
            assertThat(dates.days()).as(q).isEmpty();
            assertThat(dates.range()).as(q).isFalse();
        }
    }

    @Test
    void aDateThatOnlySaysWhichWeekIsStillAWeek() {
        for (String q : new String[] {"Overtime for the week of 10 February?", "Overtime in the week starting 2026-02-09?",
                "Week ending on 14/02/2026?", "Week beginning Monday, February 9?", "Week commencing 9th Feb?",
                "The week of 9 to 13 February?", "The week before 10 February?", "Kerja lebih masa minggu bermula 9 Februari?",
                "Kerja lebih masa minggu yang berakhir pada 13 Februari?", "Minggu sebelum 10 Februari?"}) {
            ReviewDates dates = read(q).dates();
            assertThat(dates.week()).as(q).isTrue();
            assertThat(dates.range()).as(q).isTrue();
            assertThat(read(q).months()).as(q).isEmpty();
        }
    }

    @Test
    void aDateGivenBesideAWeekStaysThatDay() {
        for (String q : new String[] {"Overtime last week, I mean 10 February?", "Last week, on 2026-02-10, was there overtime?",
                "Kerja lebih masa minggu lepas, iaitu pada 10 Februari?"}) {
            ReviewDates dates = read(q).dates();
            assertThat(dates.days()).as(q).containsExactly(java.time.LocalDate.of(2026, 2, 10));
            assertThat(dates.range()).as(q).isFalse();
        }
    }

    @Test
    void aWeekendOrSeveralDaysOrANumberedWeekNamesNoDay() {
        for (String q : new String[] {"Overtime last weekend?", "Overtime last week-end?", "Overtime this weekend?",
                "Overtime over the weekend?", "The weekend before last?", "Overtime the last few days?", "Overtime in the past 3 days?",
                "Overtime the previous two days?", "Overtime the last couple of working days?", "Overtime these few days?",
                "Overtime in week 3?", "Overtime in week three?", "Overtime in week 14?", "Overtime week 3 of January?", "Overtime in week 2 February?",
                "Kerja lebih masa minggu sudah?", "Kerja lebih masa minggu yang sudah?", "Kerja lebih masa minggu 3?",
                "Kerja lebih masa minggu ke 2 Januari?", "Kerja lebih masa hujung minggu lepas?",
                "Kerja lebih masa hujung minggu lalu?", "Kerja lebih masa hujung minggu ini?",
                "Kerja lebih masa beberapa hari lepas?", "Kerja lebih masa beberapa hari yang lalu?",
                "Kerja lebih masa 3 hari lepas?", "Kerja lebih masa beberapa hari kebelakangan ini?"}) {
            ReviewDates dates = read(q).dates();
            assertThat(dates.week()).as(q).isTrue();
            assertThat(dates.days()).as(q).isEmpty();
            assertThat(dates.range()).as(q).isFalse();
            assertThat(read(q).months()).as(q).isEmpty();
        }
    }

    @Test
    void aDateThatOnlySaysWhichWeekendOrDaysIsNotThatDay() {
        for (String q : new String[] {"Overtime the weekend of 10 February?", "The last few days before 10 February?",
                "Beberapa hari sebelum 10 Februari?"}) {
            ReviewDates dates = read(q).dates();
            assertThat(dates.week()).as(q).isTrue();
            assertThat(dates.range()).as(q).isTrue();
        }
    }

    @Test
    void daysAgoIsOneDayThatMustBeNamed() {
        ReviewDates dates = read("Overtime three days ago?").dates();
        assertThat(dates.vague()).isTrue();
        assertThat(dates.week()).isFalse();
    }

    @Test
    void otherWordingIsNotAWeek() {
        for (String q : new String[] {"What changed since last month?", "Bandingkan dengan bulan lepas", "Bandingkan dengan bulan lalu",
                "Is overtime paid weekly?", "How many hours per week?", "Is there one rest day every week?",
                "What day of the week was 10 February?", "What is the weekend overtime rate?", "Is overtime on weekends paid more?",
                "Berapa kadar lebih masa hujung minggu?", "How many days of unpaid leave?", "Why are deductions higher these days?",
                "Was there overtime on the last day of January?", "Is it 40 hours a week 5 days?",
                "Was a week of unpaid leave deducted?", "Overtime on Sunday 10 February?", "Kerja lebih masa pada hari Minggu?",
                "Kerja lebih masa hari Minggu ini?", "Hari Minggu sebelum 10 Februari?", "Kerja lebih masa pada Minggu, 10 Februari?",
                "Berapa jam seminggu?", "Adakah hari rehat setiap minggu?"}) {
            assertThat(read(q).dates().week()).as(q).isFalse();
        }
    }

    @Test
    void sundayWithoutADateAsksWhichDayAndAMonthBesideAWeekIsKeptOutOfTheDates() {
        assertThat(read("Kerja lebih masa hari Minggu ini?").dates().vague()).isTrue();
        ReviewQuestion q = read("Compare last week with January");
        assertThat(q.dates().week()).isTrue();
        assertThat(q.months()).containsExactly(YearMonth.of(2026, 1));
    }
}
