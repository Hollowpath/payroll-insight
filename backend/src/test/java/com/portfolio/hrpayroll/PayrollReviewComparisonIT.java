package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Which two saved revisions an answer compares, on a February run displaying revision 3 (revision 2 raises the Officer's
 * salary, revision 3 Employee A's): follow-ups keep the exact pair, and a named target is honoured or asked about, never
 * dropped or substituted.
 */
class PayrollReviewComparisonIT extends PayrollReviewTestBase {

    void threeRevisions() throws Exception {
        arrangeSalaries();
        januaryPaid();
        februaryDraft();
        salaryVersion(acc.officerId(), "2026-02-01", "4100.00");
        calculate("2026-02", 201);
        salaryVersion(acc.employeeAId(), "2026-02-01", "3900.00");
        calculate("2026-02", 201);
    }

    static String pair(JsonNode a) {
        JsonNode c = a.get("comparison");
        if (c == null || c.isNull()) return a.get("status").asText() + ": " + a.get("headline").asText();
        return c.at("/selected/wageMonth").asText() + " r" + c.at("/selected/revisionNo").asInt() + " / "
                + c.at("/base/wageMonth").asText() + " r" + c.at("/base/revisionNo").asInt();
    }

    private JsonNode choose(String month, JsonNode answer, int i) throws Exception {
        assertThat(answer.get("status").asText()).as(answer.toString()).isEqualTo("NEEDS_CLARIFICATION");
        JsonNode choice = answer.at("/clarification/choices/" + i);
        return ask(month, choice.get("question").asText(), choice.get("context"));
    }

    @Test
    void followUpsKeepTheExactSelectedAndBaseRevisions() throws Exception {
        threeRevisions();
        JsonNode first = ask("2026-02", "Show what changed in revision 2 versus 1");
        assertThat(pair(first)).isEqualTo("2026-02 r2 / 2026-02 r1");
        JsonNode follow = ask("2026-02", "What about overtime?", first.get("context"));
        assertThat(pair(follow)).isEqualTo("2026-02 r2 / 2026-02 r1");
        assertThat(pair(ask("2026-02", "Who contributed most?", follow.get("context")))).isEqualTo("2026-02 r2 / 2026-02 r1");

        JsonNode which = ask("2026-02", "Why did that employee's net pay change?", follow.get("context"));
        assertThat(pair(choose("2026-02", which, 0))).isEqualTo("2026-02 r2 / 2026-02 r1");
    }

    @Test
    void aTypedComparisonReplacesTheDropdownChoiceForLaterTurns() throws Exception {
        threeRevisions();
        Map<String, Object> dropdown = Map.of("question", "Why did net pay change?", "revisionNo", 3, "compare",
                Map.of("kind", "REVISION", "revisionNo", 2));
        JsonNode chosen = call(post(review("2026-02")), officer, dropdown, null, 200);
        assertThat(pair(chosen)).isEqualTo("2026-02 r3 / 2026-02 r2");

        JsonNode typed = ask("2026-02", "Compare revision 3 with revision 1", chosen.get("context"));
        assertThat(pair(typed)).isEqualTo("2026-02 r3 / 2026-02 r1");
        JsonNode follow = ask("2026-02", "What about overtime?", typed.get("context"));
        assertThat(pair(follow)).isEqualTo("2026-02 r3 / 2026-02 r1");

        JsonNode which = ask("2026-02", "Why did that employee's net pay change?", follow.get("context"));
        assertThat(pair(choose("2026-02", which, 0))).isEqualTo("2026-02 r3 / 2026-02 r1");
        assertThat(pair(choose("2026-02", which, which.at("/clarification/choices").size() - 1)))
                .isEqualTo("2026-02 r3 / 2026-02 r1");
        JsonNode unclear = ask("2026-02", "What changed?", null);
        assertThat(unclear.get("status").asText()).isEqualTo("NEEDS_CLARIFICATION");
    }

    @Test
    void aNamedMonthKeepsTheRevisionFirstCompared() throws Exception {
        arrangeSalaries();
        januaryPaid();
        februaryDraft();
        JsonNode first = ask("2026-01", "Compare net pay with February");
        assertThat(pair(first)).isEqualTo("2026-01 r1 / 2026-02 r1");
        salaryVersion(acc.officerId(), "2026-02-01", "4100.00");
        calculate("2026-02", 201);
        assertThat(pair(ask("2026-01", "What about overtime?", first.get("context")))).isEqualTo("2026-01 r1 / 2026-02 r1");
    }

    @Test
    void everyTurnRevalidatesBothSidesAndTheEmployee() throws Exception {
        threeRevisions();
        JsonNode first = ask("2026-02", "Compare revision 2 with revision 1");
        for (String side : new String[] {"selectedRevisionNo", "baseRevisionNo"}) {
            ObjectNode tampered = (ObjectNode) first.get("context").deepCopy();
            tampered.put(side, 9);
            assertThat(ask("2026-02", "What about overtime?", tampered).get("status").asText()).as(side).isEqualTo("UNAVAILABLE");
        }
        ObjectNode stranger = (ObjectNode) first.get("context").deepCopy();
        stranger.put("focusEmployeeId", acc.employeeBId().toString());
        assertThat(ask("2026-02", "What about that employee?", stranger).get("status").asText()).isEqualTo("UNAVAILABLE");
    }

    @Test
    void supportedPairsAreHonouredExactly() throws Exception {
        threeRevisions();
        for (String[] q : new String[][] {
                {"Compare revision 2 versus 1", "r2 / 2026-02 r1"},
                {"Compare revisions 2 and 1", "r2 / 2026-02 r1"},
                {"What changed between revision 1 and revision 3?", "r3 / 2026-02 r1"},
                {"Compare revision 2 with the previous revision", "r2 / 2026-02 r1"},
                {"Compare with revision 1", "r3 / 2026-02 r1"},
                {"Bandingkan semakan 2 dengan 1", "r2 / 2026-02 r1"},
                {"Perbezaan semakan 3 berbanding semakan 1", "r3 / 2026-02 r1"}}) {
            assertThat(pair(ask("2026-02", q[0]))).as(q[0]).isEqualTo("2026-02 " + q[1]);
        }
        for (String q : new String[] {"Compare February with January", "Bandingkan gaji bersih Februari dengan Januari",
                "Why did net pay change compared with the previous month, January?"}) {
            assertThat(pair(ask("2026-02", q))).as(q).isEqualTo("2026-02 r3 / 2026-01 r1");
        }
    }

    @Test
    void targetsThatCannotBeHonouredAreAskedAbout() throws Exception {
        threeRevisions();
        for (String q : new String[] {
                // the revision or month being reviewed, as its own target
                "Compare with revision 3", "Bandingkan dengan semakan 3", "Compare net pay with February",
                "Bandingkan gaji bersih dengan Februari",
                // the same one twice
                "Compare revision 2 with revision 2", "Bandingkan semakan 2 dengan semakan 2", "Compare January with January",
                // three of them
                "Compare revisions 3, 2 and 1", "Bandingkan semakan 1, 2 dan 3",
                // two months, neither of them the open one
                "Compare net pay for January and March", "Bandingkan gaji bersih Januari dengan Mac",
                // a revision and a month
                "Compare revision 1 with January", "Bandingkan semakan 1 dengan bulan Januari",
                "Compare the previous revision with the previous month",
                "Bandingkan semakan sebelumnya dengan bulan sebelumnya", "Compare the previous month with March",
                // a revision that is not named by its number
                "Compare with the first revision", "Bandingkan dengan semakan pertama", "Compare net pay 2 versus 1"}) {
            JsonNode a = ask("2026-02", q);
            assertThat(a.get("status").asText()).as(q).isEqualTo("NEEDS_CLARIFICATION");
            assertThat(a.get("comparison").isNull()).as(q).isTrue();
        }
        for (String q : new String[] {"Compare with revision 7", "Compare revision 2 with revision 12345",
                "Compare revision 1 with the previous revision", "Compare net pay with December 2025",
                "Bandingkan gaji bersih dengan Disember 2025"}) {
            assertThat(ask("2026-02", q).get("status").asText()).as(q).isEqualTo("UNAVAILABLE");
        }
        // A choice offered for a clarification is then honoured as labelled.
        JsonNode self = ask("2026-02", "Compare with revision 3");
        assertThat(self.at("/clarification/choices/1/label").asText()).contains("Revision 3", "revision 1");
        assertThat(pair(choose("2026-02", self, 1))).isEqualTo("2026-02 r3 / 2026-02 r1");
    }
}
