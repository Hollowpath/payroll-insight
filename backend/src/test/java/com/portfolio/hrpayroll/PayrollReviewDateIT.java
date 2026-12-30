package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Questions about one work date, during a February revision 3 versus 1 comparison about Employee A, who had 90 minutes of
 * approved overtime on 14 January. A date never chooses what is compared, and a day is never answered with month figures.
 */
class PayrollReviewDateIT extends PayrollReviewTestBase {
    private JsonNode active;

    @BeforeEach
    void compareRevisionThreeWithOneAboutEmployeeA() throws Exception {
        threeRevisions();
        JsonNode first = ask("2026-02", "Compare revision 3 with revision 1");
        active = ask("2026-02", "Why did Test Employee A's net pay change?", first.get("context")).get("context");
    }

    private void assertPairAndEmployeeKept(JsonNode context, String question) {
        for (String field : new String[] {"comparisonKind", "baseMonth", "baseRevisionNo", "selectedRevisionNo", "focusEmployeeId"}) {
            assertThat(context.get(field).asText()).as(question + ": " + field).isEqualTo(active.get(field).asText());
        }
    }

    /** A day answer: no month comparison, totals, contributors or money change is offered with it. */
    private void assertNoMonthFigures(JsonNode a, String question) {
        assertThat(a.get("comparison").isNull()).as(question + ": " + a).isTrue();
        assertThat(a.get("reconciliation").isNull()).as(question).isTrue();
        assertThat(a.get("contributors")).as(question).isEmpty();
        assertThat(a.get("headline").asText()).as(question).doesNotContain("+RM", "-RM", "rose by", "fell by", "meningkat", "menurun");
    }

    private static String details(JsonNode a) {
        List<String> out = new ArrayList<>();
        a.get("findings").forEach(f -> out.add(f.get("detail").asText()));
        return String.join("\n", out);
    }

    @Test
    void aWorkDateInAnotherMonthIsAnsweredFromThatMonthsSavedRecordsWithoutChangingThePair() throws Exception {
        for (String q : new String[] {"What about overtime on 2026-01-14?", "Any overtime on 14 January 2026?",
                "What about overtime on January 14, 2026?", "Overtime on 14/01/2026?", "What about overtime on 14th Jan?",
                "Bagaimana pula dengan kerja lebih masa pada 14 Januari 2026?", "Kerja lebih masa pada 14hb Januari?"}) {
            JsonNode a = ask("2026-02", q, active);
            assertThat(a.get("status").asText()).as(q + " " + a).isEqualTo("ANSWERED");
            assertNoMonthFigures(a, q);
            assertThat(a.get("headline").asText()).as(q).contains("Test Employee A", "90", "14 ", "2026");
            assertThat(details(a)).as(q).containsAnyOf("January 2026 (revision 1", "Januari 2026 (semakan 1");
            assertPairAndEmployeeKept(a.get("context"), q);

            JsonNode follow = ask("2026-02", q.contains("Kerja") || q.contains("kerja") ? "Bagaimana pula dengan cuti?" : "What about leave?",
                    a.get("context"));
            assertThat(follow.at("/comparison/selected/revisionNo").asInt()).as(q).isEqualTo(3);
            assertThat(follow.at("/comparison/base/revisionNo").asInt()).as(q).isEqualTo(1);
            assertPairAndEmployeeKept(follow.get("context"), q);
        }
    }

    @Test
    void aDateInsideTheComparisonIsAnsweredFromBothRevisions() throws Exception {
        JsonNode a = ask("2026-02", "Did they work overtime on 10 February 2026?", active);
        assertThat(a.get("status").asText()).as(a.toString()).isEqualTo("ANSWERED");
        assertNoMonthFigures(a, "10 February");
        assertThat(a.get("headline").asText()).contains("Test Employee A", "10 February 2026", "no approved overtime", "paid working day");
        assertThat(details(a)).contains("February 2026 (revision 3", "February 2026 (revision 1");
        assertPairAndEmployeeKept(a.get("context"), "10 February");

        JsonNode money = ask("2026-02", "Why did net pay change on 2026-02-10?", active);
        assertNoMonthFigures(money, "net pay on a day");
        assertThat(money.get("headline").asText()).contains("no amount for a single day");
        assertThat(money.toString()).doesNotContain("+RM");
    }

    @Test
    void datesThatCannotBeAnsweredAreSaidToBeSoAndLeaveThePairAlone() throws Exception {
        for (String q : new String[] {"Overtime on 2026-02-30?", "Overtime on 2026-13-01?", "Kerja lebih masa pada 31 Februari 2026?",
                "Overtime on 4 May 2026?", "Overtime on 14 January 2025?"}) {
            JsonNode a = ask("2026-02", q, active);
            assertThat(a.get("status").asText()).as(q + " " + a).isEqualTo("UNAVAILABLE");
            assertNoMonthFigures(a, q);
            assertThat(a.get("context").isNull()).as(q).isTrue();
        }
        for (String q : new String[] {"What about overtime on the 14th?", "What about overtime that day?", "Bagaimana dengan hari itu?",
                "Overtime yesterday?", "Overtime from 12 to 14 January?", "Compare overtime on 14 January and 10 February"}) {
            JsonNode a = ask("2026-02", q, active);
            assertThat(a.get("status").asText()).as(q + " " + a).isEqualTo("NEEDS_CLARIFICATION");
            assertNoMonthFigures(a, q);
        }
    }

    @Test
    void aWorkDateWithAComparisonMonthIsAskedAbout() throws Exception {
        for (String q : new String[] {"Compare with January. What about overtime on 10 February 2026?",
                "Bandingkan dengan Januari. Kerja lebih masa pada 10 Februari 2026?",
                "What about overtime on 14 January compared with the previous month?"}) {
            JsonNode a = ask("2026-02", q, active);
            assertThat(a.get("status").asText()).as(q + " " + a).isEqualTo("NEEDS_CLARIFICATION");
            assertNoMonthFigures(a, q);
            JsonNode month = a.at("/clarification/choices/0");
            JsonNode compared = ask("2026-02", month.get("question").asText(), month.get("context"));
            assertThat(compared.at("/comparison/base/wageMonth").asText()).as(q).isEqualTo("2026-01");
            JsonNode day = a.at("/clarification/choices/1");
            JsonNode dayAnswer = ask("2026-02", day.get("question").asText(), day.get("context"));
            assertThat(dayAnswer.get("status").asText()).as(q + " " + dayAnswer).isEqualTo("ANSWERED");
            assertNoMonthFigures(dayAnswer, q);
            assertPairAndEmployeeKept(dayAnswer.get("context"), q);
        }
    }

    @Test
    void aMixedQuestionReturnsExactlyTheNamedRevisions() throws Exception {
        for (String q : new String[] {"Compare revision 2 with 1. What about overtime on 10 February?",
                "Bandingkan semakan 2 dengan 1. Bagaimana dengan kerja lebih masa pada 10 Februari?"}) {
            JsonNode a = ask("2026-02", q);
            assertThat(a.get("status").asText()).as(q + " " + a).isEqualTo("NEEDS_CLARIFICATION");
            JsonNode choice = a.at("/clarification/choices/0");
            JsonNode chosen = ask("2026-02", choice.get("question").asText(), choice.get("context"));
            assertThat(chosen.at("/comparison/selected/revisionNo").asInt()).as(q).isEqualTo(2);
            assertThat(chosen.at("/comparison/base/revisionNo").asInt()).as(q).isEqualTo(1);
        }
    }

    @Test
    void onAFirstRunTheChosenEmployeesDayIsAnsweredWithoutAComparison() throws Exception {
        for (String q : new String[] {"Did that employee work overtime on 14 January?",
                "Adakah pekerja itu kerja lebih masa pada 14 Januari?"}) {
            JsonNode which = ask("2026-01", q);
            assertThat(which.get("status").asText()).as(q + " " + which).isEqualTo("NEEDS_CLARIFICATION");
            JsonNode chosen = null;
            for (JsonNode c : which.at("/clarification/choices")) {
                if (c.get("label").asText().startsWith("Test Employee A")) chosen = c;
            }
            JsonNode day = ask("2026-01", chosen.get("question").asText(), chosen.get("context"));
            assertThat(day.get("status").asText()).as(q + " " + day).isEqualTo("ANSWERED");
            assertThat(day.get("headline").asText()).as(q).contains("Test Employee A", "90");
            assertThat(day.get("comparison").isNull()).as(q).isTrue();
            assertThat(day.at("/context/focusEmployeeId").asText()).as(q).isEqualTo(chosen.at("/context/focusEmployeeId").asText());
        }
    }

    @Test
    void aMonthWrittenAsNumbersStillCompares() throws Exception {
        for (String q : new String[] {"Compare with 2026-01", "Bandingkan dengan 2026-01"}) {
            JsonNode a = ask("2026-02", q);
            assertThat(a.at("/comparison/kind").asText()).as(q).isEqualTo("MONTH");
            assertThat(a.at("/comparison/base/wageMonth").asText()).as(q).isEqualTo("2026-01");
        }
    }
}
