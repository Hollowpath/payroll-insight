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
}
