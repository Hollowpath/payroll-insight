package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * A weekly question is answered by asking for one work date: no figures, and the comparison and employee stay for a reply that
 * contains only the date.
 */
class PayrollReviewWeekIT extends PayrollReviewTestBase {
    private static final String[][] WEEKLY = {
            {"en", "What about overtime last week?"}, {"en", "What about overtime this week?"},
            {"ms", "Bagaimana dengan kerja lebih masa minggu lepas?"}, {"ms", "Bagaimana dengan kerja lebih masa minggu lalu?"},
            {"ms", "Bagaimana dengan kerja lebih masa minggu ini?"}};

    private static final String[] PAIR_AND_EMPLOYEE = {"comparisonKind", "baseMonth", "baseRevisionNo", "selectedRevisionNo",
            "focusEmployeeId"};

    private JsonNode askIn(String language, String month, String question, JsonNode context) throws Exception {
        Map<String, Object> body = body(question, context);
        body.put("language", language);
        return call(post(review(month)), officer, body, null, 200);
    }

    private static void assertAsksForOneDate(JsonNode a, String language, String q) {
        assertThat(a.get("status").asText()).as(q + " " + a).isEqualTo("NEEDS_CLARIFICATION");
        assertThat(a.get("language").asText()).as(q).isEqualTo(language);
        assertThat(a.get("headline").asText()).as(q)
                .contains(language.equals("ms") ? "satu hari pada satu masa" : "one day at a time")
                .doesNotContain("RM");
        assertThat(a.get("comparison").isNull()).as(q + " " + a).isTrue();
        assertThat(a.get("reconciliation").isNull()).as(q).isTrue();
        assertThat(a.get("clarification").isNull()).as(q).isTrue();
        assertThat(a.get("contributors")).as(q).isEmpty();
        assertThat(a.get("findings")).as(q).isEmpty();
        assertThat(a.get("context").isNull()).as(q).isFalse();
    }

    private static void assertSamePairAndEmployee(JsonNode context, JsonNode active, String q) {
        for (String field : PAIR_AND_EMPLOYEE) {
            assertThat(context.get(field).asText()).as(q + ": " + field).isEqualTo(active.get(field).asText());
        }
    }

    private void assertNamesEmployeeA(JsonNode a, String q) {
        assertThat(a.at("/focus/employeeId").asText()).as(q + " " + a).isEqualTo(acc.employeeAId().toString());
        assertThat(a.at("/focus/fullName").asText()).as(q).isEqualTo("Test Employee A");
        assertThat(a.at("/focus/employeeNo").asText()).as(q).isNotBlank();
    }

    /** Weekly question, date-only reply, then an ordinary follow-up that must return to the same two revisions. */
    private void assertWeekThenDay(JsonNode active, int selected, int base) throws Exception {
        assertThat(active.get("selectedRevisionNo").asInt()).as(active.toString()).isEqualTo(selected);
        assertThat(active.get("baseRevisionNo").asInt()).as(active.toString()).isEqualTo(base);
        assertThat(active.get("focusEmployeeId").asText()).isEqualTo(acc.employeeAId().toString());
        for (String[] weekly : WEEKLY) {
            String language = weekly[0];
            String q = weekly[1];
            JsonNode week = askIn(language, "2026-02", q, active);
            assertAsksForOneDate(week, language, q);
            assertSamePairAndEmployee(week.get("context"), active, q);
            assertNamesEmployeeA(week, q);

            JsonNode day = askIn(language, "2026-02", language.equals("ms") ? "10 Februari" : "10 February", week.get("context"));
            assertThat(day.get("status").asText()).as(q + " " + day).isEqualTo("ANSWERED");
            assertThat(day.get("comparison").isNull()).as(q).isTrue();
            assertThat(day.get("reconciliation").isNull()).as(q).isTrue();
            assertThat(day.get("contributors")).as(q).isEmpty();
            assertThat(day.get("headline").asText()).as(q)
                    .contains("Test Employee A", language.equals("ms") ? "10 Februari 2026" : "10 February 2026");
            assertSamePairAndEmployee(day.get("context"), active, q);
            assertNamesEmployeeA(day, q);

            JsonNode follow = askIn(language, "2026-02", language.equals("ms") ? "Bagaimana pula dengan cuti?" : "What about leave?",
                    day.get("context"));
            assertThat(follow.at("/comparison/selected/revisionNo").asInt()).as(q + " " + follow).isEqualTo(selected);
            assertThat(follow.at("/comparison/base/revisionNo").asInt()).as(q).isEqualTo(base);
        }
    }

    @Test
    void anEmployeeConversationKeepsBothSelectedRevisionsThroughAWeeklyQuestion() throws Exception {
        threeRevisions();
        for (int selected : new int[] {3, 2}) {
            JsonNode first = ask("2026-02", "Compare revision " + selected + " with revision 1");
            JsonNode active = ask("2026-02", "Why did Test Employee A's net pay change?", first.get("context")).get("context");
            assertWeekThenDay(active, selected, 1);
        }
    }

    @Test
    void aWeeklyFirstQuestionKeepsTheComparisonChosenInTheControls() throws Exception {
        threeRevisions();
        Map<String, Object> dropdown = Map.of("question", "What about overtime last week?", "language", "en", "revisionNo", 3,
                "compare", Map.of("kind", "REVISION", "revisionNo", 2));
        JsonNode week = call(post(review("2026-02")), officer, dropdown, null, 200);
        assertAsksForOneDate(week, "en", "dropdown");
        assertThat(week.at("/context/comparisonKind").asText()).isEqualTo("REVISION");
        assertThat(week.at("/context/baseRevisionNo").asInt()).isEqualTo(2);
        assertThat(week.at("/context/selectedRevisionNo").asInt()).isEqualTo(3);

        JsonNode day = ask("2026-02", "10 February", week.get("context"));
        assertThat(day.get("status").asText()).as(day.toString()).isEqualTo("ANSWERED");
        assertThat(day.get("comparison").isNull()).isTrue();
        assertSamePairAndEmployee(day.get("context"), week.get("context"), "dropdown");
    }

    @Test
    void aFirstRunWithNoEarlierComparisonAsksForADateAndAnswersTheReply() throws Exception {
        arrangeSalaries();
        januaryPaid();
        for (String[] weekly : new String[][] {{"en", "Did Test Employee A work overtime last week?", "14 January"},
                {"ms", "Adakah Test Employee A kerja lebih masa minggu lepas?", "14 Januari"}}) {
            String language = weekly[0];
            String q = weekly[1];
            JsonNode week = askIn(language, "2026-01", q, null);
            assertAsksForOneDate(week, language, q);
            assertNamesEmployeeA(week, q);
            assertThat(week.at("/context/comparisonKind").isNull()).as(q + " " + week).isTrue();
            assertThat(week.at("/context/focusEmployeeId").asText()).as(q).isEqualTo(acc.employeeAId().toString());

            JsonNode day = askIn(language, "2026-01", weekly[2], week.get("context"));
            assertThat(day.get("status").asText()).as(q + " " + day).isEqualTo("ANSWERED");
            assertThat(day.get("comparison").isNull()).as(q).isTrue();
            assertThat(day.get("headline").asText()).as(q).contains("Test Employee A", "90");
            assertThat(day.at("/context/focusEmployeeId").asText()).as(q).isEqualTo(acc.employeeAId().toString());
            assertNamesEmployeeA(day, q);
        }

        JsonNode nobody = ask("2026-01", "What about overtime last week?");
        assertAsksForOneDate(nobody, "en", "no employee named");
        assertThat(nobody.at("/context/focusEmployeeId").isNull()).isTrue();
        assertThat(nobody.get("focus").isNull()).isTrue();
        JsonNode day = ask("2026-01", "14 January", nobody.get("context"));
        assertThat(day.get("status").asText()).as(day.toString()).isEqualTo("ANSWERED");
        assertThat(day.get("comparison").isNull()).isTrue();
    }
}
