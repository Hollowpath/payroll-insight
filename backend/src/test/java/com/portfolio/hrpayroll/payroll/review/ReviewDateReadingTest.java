package com.portfolio.hrpayroll.payroll.review;

import java.time.LocalDate;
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

    private static java.time.LocalDate feb(int day) {
        return java.time.LocalDate.of(2026, 2, day);
    }

    @Test
    void daysSharingAMonthAreAllRead() {
        for (String q : new String[] {"Overtime on 9 and 10 February?", "Kerja lebih masa pada 9 dan 10 Februari?", "Overtime on 9 & 10 Feb?",
                "Overtime on 9&10 Feb?", "Overtime on 9 or 10 February?", "Kerja lebih masa pada 9 atau 10 Februari?",
                "Overtime on February 9 and 10?", "Overtime on February 9 or 10, 2026?", "Overtime on the 9th and 10th of February 2026?",
                "Overtime on the 9th and the 10th of February?", "Kerja lebih masa pada 9hb dan 10hb Februari?",
                "Compare revision 2 on 9 and 10 February", "9 and 10 February, was there overtime?"}) {
            ReviewQuestion read = read(q);
            assertThat(read.dates().days()).as(q).containsExactly(feb(9), feb(10));
            assertThat(read.dates().range()).as(q).isFalse();
            assertThat(read.dates().vague()).as(q).isFalse();
            assertThat(read.months()).as(q).isEmpty();
        }
        for (String q : new String[] {"Overtime on 9, 10 and 11 February?", "Overtime on 9, 10, and 11 February?",
                "Overtime on February 9, 10 and 11?", "Kerja lebih masa pada 9, 10 dan 11 Februari?"}) {
            assertThat(read(q).dates().days()).as(q).containsExactly(feb(9), feb(10), feb(11));
        }
        assertThat(read("Overtime on 1 and 2 May?").dates().days())
                .containsExactly(java.time.LocalDate.of(2026, 5, 1), java.time.LocalDate.of(2026, 5, 2));
    }

    @Test
    void aReplyThatIsOnlyADateInMayNeedsNoWordBeforeIt() {
        java.time.LocalDate ninth = java.time.LocalDate.of(2026, 5, 9);
        for (String q : new String[] {"9 May", "9 May.", "9 May?", " 9 may! ", "May 9", "May 9.", "May 9?", "9 may 2026", "May 9, 2026",
                "9 of May", "9 Mei"}) {
            ReviewQuestion read = read(q);
            assertThat(read.dates().days()).as(q).containsExactly(ninth);
            assertThat(read.dates().invalid()).as(q).isFalse();
            assertThat(read.months()).as(q).isEmpty();
            assertThat(read.revisionNos()).as(q).isEmpty();
        }
        for (String q : new String[] {"9 and 10 May", "9 and 10 May?", "May 9 and 10", "May 9 and 10."}) {
            assertThat(read(q).dates().days()).as(q).containsExactly(ninth, java.time.LocalDate.of(2026, 5, 10));
            assertThat(read(q).months()).as(q).isEmpty();
        }
        assertThat(read("May 32").dates().invalid()).isTrue();
        for (String q : new String[] {"2 may differ", "Revisions 1 and 2 may differ", "1 and 2 may differ", "May I see the pay?",
                "Revision 2 may 3 times differ"}) {
            assertThat(read(q).dates().any()).as(q).isFalse();
        }
    }

    @Test
    void anImpossibleDayInASharedMonthIsInvalid() {
        for (String q : new String[] {"Overtime on 30 and 31 February?", "Overtime on 28 and 30 February?", "Overtime on February 28 and 30?"}) {
            assertThat(read(q).dates().invalid()).as(q).isTrue();
        }
    }

    @Test
    void otherNumbersBesideADateAreNotDays() {
        for (String q : new String[] {"Compare revisions 1 and 2 on 10 February", "Revision 2 and 10 February", "Semakan 1 dan 10 Februari",
                "Compare revision 2 with 1 and 10 February", "Revisions 1, 2 and 10 February", "Was RM 50 and 10 February overtime right?",
                "Was it 2 and 3 days, or 10 February?", "Week 3 and 10 February"}) {
            assertThat(read(q).dates().days()).as(q).containsExactly(feb(10));
            assertThat(read(q).dates().invalid()).as(q).isFalse();
        }
        assertThat(read("Compare revisions 1 and 2 on 10 February").revisionNos()).containsExactly(1, 2);
        assertThat(read("Semakan 1 dan 10 Februari").revisionNos()).containsExactly(1);
        assertThat(read("Compare January and February").dates().any()).isFalse();
        assertThat(read("Revisions 1 and 2 may differ").dates().any()).isFalse();
        assertThat(read("1 and 2 may differ").dates().any()).isFalse();
        assertThat(read("Overtime on 9 February and 10 March?").dates().days())
                .containsExactly(feb(9), java.time.LocalDate.of(2026, 3, 10));
        assertThat(read("Overtime on February 9 and 10 March?").dates().days())
                .containsExactlyInAnyOrder(feb(9), java.time.LocalDate.of(2026, 3, 10));
        for (String q : new String[] {"Overtime from 9 to 10 February?", "Overtime between 9 and 10 February?"}) {
            assertThat(read(q).dates().range()).as(q).isTrue();
            assertThat(read(q).dates().days()).as(q).containsExactly(feb(10));
        }
    }

    @Test
    void looseWordsForAPeriodAreReadAsOne() {
        for (String q : new String[] {"Was there overtime on the weekend?", "Overtime at the weekend?", "Kerja lebih masa pada hujung minggu?",
                "Was a higher rate paid on the weekend?", "Was there overtime recently?", "Has overtime gone up lately?",
                "Overtime the other day?", "Kerja lebih masa baru-baru ini?", "Kerja lebih masa baru baru ini?",
                "Kerja lebih masa kebelakangan ini?", "Kerja lebih masa akhir-akhir ini?", "Kerja lebih masa tempoh hari?"}) {
            ReviewDates dates = read(q).dates();
            assertThat(dates.week()).as(q).isTrue();
            assertThat(dates.days()).as(q).isEmpty();
            assertThat(dates.range()).as(q).isFalse();
        }
    }

    @Test
    void questionsAboutRulesAreNotAPeriod() {
        for (String q : new String[] {"What is the weekend overtime rate?", "Is overtime paid at a higher rate on the weekend?",
                "Is overtime paid on the weekend?", "Apakah kadar kerja lebih masa pada hujung minggu?", "Weekend overtime rate",
                "Is overtime on weekends paid more?", "What is the most recently saved revision?",
                "Berapa hari dalam tempoh hari bekerja?"}) {
            assertThat(read(q).dates().week()).as(q).isFalse();
        }
    }

    @Test
    void aBareLoosePeriodIsAFollowUpAndOtherSubjectsAreNot() {
        for (String q : new String[] {"And recently?", "And on the weekend?", "What about lately?", "And the other day?",
                "Dan hujung minggu?", "Macam mana pula baru-baru ini?", "Kebelakangan ini pula?"}) {
            assertThat(read(q).dates().onlyAWeek()).as(q).isTrue();
        }
        for (String q : new String[] {"What did you do on the weekend?", "Any good films lately?", "Cuaca hujung minggu?",
                "Cuaca baru-baru ini?"}) {
            assertThat(read(q).dates().onlyAWeek()).as(q).isFalse();
        }
    }

    @Test
    void askingHowWeekendPayIsWorkedOutIsNotAPeriod() {
        for (String q : new String[] {"how is overtime on the weekend calculated?", "how much is overtime on the weekend?",
                "is overtime on the weekend double?", "macam mana nak kira ot hujung minggu?"}) {
            assertThat(ReviewDates.find(q, 2026).week()).as(q).isFalse();
        }
        assertThat(ReviewDates.find("how much was overtime on the weekend?", 2026).week()).isTrue();
    }

    @Test
    void listsFoundByTheReviewAreReadOrLeftAlone() {
        for (String q : new String[] {"did he work 1 and 2 may'", "overtime on 9 february and 10'", "overtime on 9,10 february'",
                "overtime 9 vs 10 february'", "overtime 9 and then 10 february'"}) {
            assertThat(ReviewDates.find(q, 2026).days()).as(q).hasSize(2);
        }
        assertThat(ReviewDates.find("overtime on 9-10 february'", 2026).range()).isTrue();
        // The second number is a count, not another day.
        assertThat(ReviewDates.find("in february 2 and 3 workers were blocked", 2026).days()).hasSize(1);
        for (String q : new String[] {"what changed the other week'", "why did pay change in recent weeks'", "overtime for the weekend'"}) {
            assertThat(ReviewDates.find(q, 2026).week()).as(q).isTrue();
        }
        for (String q : new String[] {"do we pay overtime on the weekend'", "how much do we pay for overtime on the weekend'",
                "berapa bayaran kerja lebih masa hujung minggu'", "who is the recently added employee'", "why was the recently reopened run changed'",
                "which employee joined recently'"}) {
            assertThat(ReviewDates.find(q, 2026).week()).as(q).isFalse();
        }
    }

    @Test
    void revisionNumbersAndDaysBesideEachOtherAreKeptApart() {
        for (String q : new String[] {"revision 2 compared with 1 and 10 february'", "revision 2 compared to 1 and 10 february'",
                "bandingkan semakan 2 berbanding 1 dan 10 februari'"}) {
            assertThat(ReviewDates.find(q, 2026).days()).as(q).containsExactly(LocalDate.of(2026, 2, 10));
        }
        for (String q : new String[] {"for revision 2, 9 and 10 february'", "compare revision 2 with 1, 9 and 10 february'",
                "compare revision 2 with 1 and 9 and 10 february'", "compare revisions 1 and 2 and 9 and 10 february'",
                "bandingkan semakan 2 dengan 1, 9 dan 10 februari'"}) {
            assertThat(ReviewDates.find(q, 2026).days()).as(q).containsExactlyInAnyOrder(LocalDate.of(2026, 2, 9), LocalDate.of(2026, 2, 10));
        }
    }

    @Test
    void repeatedAndAskedAboutMayDatesKeepEveryDay() {
        for (String q : new String[] {"9 may and 10 may", "9 may and 10", "may 9 and may 10", "9 may or 10 may", "9 may atau 10 may",
                "overtime on 9 may or 10 may'", "did he work 9 may and 10 may'", "did he work may 9 and may 10'"}) {
            assertThat(ReviewDates.find(q, 2026).days()).as(q).containsExactlyInAnyOrder(LocalDate.of(2026, 5, 9), LocalDate.of(2026, 5, 10));
        }
        for (String q : new String[] {"what about 9 may'", "and may 9'", "how about may 9th'", "9 may please", "9 may lah", "bagaimana dengan 9 may'"}) {
            assertThat(ReviewDates.find(q, 2026).days()).as(q).containsExactly(LocalDate.of(2026, 5, 9));
        }
        for (String q : new String[] {"what about may'", "what about revision 2 may'", "2 may differ", "what about 2 may differ'"}) {
            assertThat(ReviewDates.find(q, 2026).days()).as(q).isEmpty();
        }
    }
}
