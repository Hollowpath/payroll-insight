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

    /** No May run is saved here, so the reply is read as a date and answered as one that no saved revision covers. */
    @Test
    void aReplyThatIsOnlyADateInMayIsReadAsADate() throws Exception {
        threeRevisions();
        JsonNode first = ask("2026-02", "Compare revision 3 with revision 1");
        JsonNode active = ask("2026-02", "Why did Test Employee A's net pay change?", first.get("context")).get("context");
        for (String[] talk : new String[][] {{"en", "What about overtime last week?", "9 May", "No saved payroll revision covers May 2026."},
                {"ms", "Bagaimana dengan kerja lebih masa minggu lepas?", "9 Mei",
                        "Tiada semakan gaji yang disimpan meliputi Mei 2026."}}) {
            String language = talk[0];
            JsonNode week = askIn(language, "2026-02", talk[1], active);
            assertSamePairAndEmployee(week.get("context"), active, talk[1]);
            JsonNode day = askIn(language, "2026-02", talk[2], week.get("context"));
            assertThat(day.get("status").asText()).as(day.toString()).isEqualTo("UNAVAILABLE");
            assertThat(day.get("headline").asText()).isEqualTo(talk[3]);
            assertThat(day.get("comparison").isNull()).isTrue();
        }
    }

    /** Revision 3 is displayed. Revision 2 against 1 changes only the Officer's salary; Employee A has no February overtime. */
    @Test
    void aTypedRevisionComparisonBesideTwoDatesIsKeptByEveryChoice() throws Exception {
        threeRevisions();
        JsonNode first = ask("2026-02", "Compare revision 3 with revision 1");
        JsonNode active = ask("2026-02", "Why did Test Employee A's net pay change?", first.get("context")).get("context");
        assertThat(active.get("selectedRevisionNo").asInt()).as(active.toString()).isEqualTo(3);

        for (String[] mixed : new String[][] {
                {"en", "Compare revision 2 with 1. Did Test Employee A work overtime on 9 and 10 February?"},
                {"ms", "Bandingkan semakan 2 dengan 1. Adakah Test Employee A kerja lebih masa pada 9 dan 10 Februari?"}}) {
            String language = mixed[0];
            String q = mixed[1];
            boolean ms = language.equals("ms");
            for (JsonNode context : new JsonNode[] {null, active}) {
                JsonNode which = askIn(language, "2026-02", q, context);
                assertThat(which.get("status").asText()).as(q + " " + which).isEqualTo("NEEDS_CLARIFICATION");
                assertThat(which.get("comparison").isNull()).as(q).isTrue();
                assertNamesEmployeeA(which, q);
                assertTwoVersusOne(which.get("context"), q);
                JsonNode choices = which.at("/clarification/choices");
                assertThat(choices).as(which.toString()).hasSize(3);
                assertThat(choices.get(0).get("label").asText()).as(q)
                        .isEqualTo(ms ? "Semakan 2 berbanding semakan 1" : "Revision 2 compared with revision 1");
                for (JsonNode c : choices) {
                    assertTwoVersusOne(c.get("context"), q);
                }

                JsonNode compared = askIn(language, "2026-02", choices.get(0).get("question").asText(), choices.get(0).get("context"));
                assertThat(compared.at("/comparison/selected/revisionNo").asInt()).as(q + " " + compared).isEqualTo(2);
                assertThat(compared.at("/comparison/base/revisionNo").asInt()).as(q).isEqualTo(1);
                assertNamesEmployeeA(compared, q);

                for (int day = 9; day <= 10; day++) {
                    JsonNode choice = choices.get(day - 8);
                    assertThat(choice.get("label").asText()).as(q).contains((day == 9 ? "9 " : "10 ") + "Februar", "2026");
                    JsonNode chosen = askIn(language, "2026-02", choice.get("question").asText(), choice.get("context"));
                    assertThat(chosen.get("status").asText()).as(q + " " + chosen).isEqualTo("ANSWERED");
                    assertThat(chosen.get("comparison").isNull()).as(q).isTrue();
                    assertThat(chosen.get("headline").asText()).as(q)
                            .contains("Test Employee A, " + day + (ms ? " Februari 2026" : " February 2026"));
                    assertThat(chosen.get("findings").toString()).as(q)
                            .contains(ms ? "(semakan 2" : "(revision 2", ms ? "(semakan 1" : "(revision 1")
                            .doesNotContain(ms ? "(semakan 3" : "(revision 3");
                    assertNamesEmployeeA(chosen, q);
                    assertTwoVersusOne(chosen.get("context"), q);

                    JsonNode follow = askIn(language, "2026-02",
                            ms ? "Kenapa gaji bersih pekerja itu berubah?" : "Why did that employee's net pay change?", chosen.get("context"));
                    assertThat(follow.at("/comparison/selected/revisionNo").asInt()).as(q + " " + follow).isEqualTo(2);
                    assertThat(follow.at("/comparison/base/revisionNo").asInt()).as(q).isEqualTo(1);
                    assertNamesEmployeeA(follow, q);
                }
            }
        }

        for (String q : new String[] {"Compare revision 7 with 1. Did Test Employee A work overtime on 9 and 10 February?",
                "Bandingkan semakan 7 dengan 1. Adakah Test Employee A kerja lebih masa pada 9 dan 10 Februari?",
                "Compare with May. Did Test Employee A work overtime on 9 and 10 February?"}) {
            JsonNode a = ask("2026-02", q, active);
            assertThat(a.get("status").asText()).as(q + " " + a).isEqualTo("UNAVAILABLE");
            assertThat(a.get("clarification").isNull()).as(q).isTrue();
            assertThat(a.get("comparison").isNull()).as(q).isTrue();
            assertThat(a.get("context").isNull()).as(q).isTrue();
        }
    }

    /** There is no weekend overtime rate: the answer says so, shows no figures and leaves the conversation where it was. */
    @Test
    void aWeekendRateQuestionIsAnsweredWithoutFiguresAndKeepsTheConversation() throws Exception {
        threeRevisions();
        JsonNode first = ask("2026-02", "Compare revision 3 with revision 1");
        JsonNode active = ask("2026-02", "Why did Test Employee A's net pay change?", first.get("context")).get("context");
        for (String[] asked : new String[][] {
                {"en", "What is the overtime rate on the weekend?", "This application supports overtime only on normal working days, "
                        + "Monday to Friday, so it has no weekend overtime rate."},
                {"ms", "Berapakah kadar kerja lebih masa pada hujung minggu?", "Aplikasi ini hanya menyokong kerja lebih masa pada hari "
                        + "bekerja biasa, Isnin hingga Jumaat, jadi tiada kadar kerja lebih masa hujung minggu."}}) {
            String language = asked[0];
            String q = asked[1];
            for (JsonNode context : new JsonNode[] {null, active}) {
                JsonNode a = askIn(language, "2026-02", q, context);
                assertThat(a.get("status").asText()).as(q + " " + a).isEqualTo("ANSWERED");
                assertThat(a.get("headline").asText()).as(q).isEqualTo(asked[2]);
                assertThat(a.get("comparison").isNull()).as(q).isTrue();
                assertThat(a.get("reconciliation").isNull()).as(q).isTrue();
                assertThat(a.get("findings")).as(q).isEmpty();
                assertThat(a.get("contributors")).as(q).isEmpty();
                assertThat(a.get("context").isNull()).as(q).isFalse();
            }
            assertSamePairAndEmployee(askIn(language, "2026-02", q, active).get("context"), active, q);
        }
    }

    private void assertTwoVersusOne(JsonNode context, String q) {
        assertThat(context.get("comparisonKind").asText()).as(q + " " + context).isEqualTo("REVISION");
        assertThat(context.get("selectedRevisionNo").asInt()).as(q + " " + context).isEqualTo(2);
        assertThat(context.get("baseRevisionNo").asInt()).as(q + " " + context).isEqualTo(1);
        assertThat(context.get("focusEmployeeId").asText()).as(q).isEqualTo(acc.employeeAId().toString());
    }
}
