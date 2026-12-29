package com.portfolio.hrpayroll.payroll.review;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.payroll.review.ReviewQuestion.Person;
import com.portfolio.hrpayroll.payroll.review.ReviewVocabulary.Concept;
import com.portfolio.hrpayroll.payroll.web.BedrockExplanationClient;
import java.time.Duration;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/** No database: the local reading of questions, the daily call cap and the Bedrock wrapper (with a fake client). */
class PayrollReviewPlanningTest {
    private static final Person JUNE = new Person(UUID.randomUUID(), "EMP-0007", "June Tan");
    private static final Person MAY = new Person(UUID.randomUUID(), "EMP-0008", "May Lim");

    private static ReviewQuestion read(String q) {
        return ReviewQuestion.read(q, List.of(JUNE, MAY), 2026);
    }

    @Test
    void namesAreResolvedBeforeMonthsAndUnknownWordsAreDropped() {
        ReviewQuestion q = read("Why did June Tan's net pay change since February, flibbertigibbet 12345?");
        assertThat(q.named()).containsExactly(JUNE.id());
        assertThat(q.months()).containsExactly(YearMonth.of(2026, 2));
        assertThat(q.tokens()).containsExactly(Concept.WHY, Concept.EMPLOYEE_REF, Concept.NET, Concept.CHANGE, Concept.MONTH_REF);
        assertThat(read("Why may it differ?").months()).isEmpty();
        assertThat(read("net pay in May").named()).containsExactly(MAY.id());
    }

    @Test
    void malayPhrasesMapToTheSameConcepts() {
        ReviewQuestion q = read("Kenapa potongan berubah walaupun gaji kasar sama?");
        assertThat(q.malay()).isTrue();
        assertThat(q.tokens()).containsExactly(Concept.WHY, Concept.DEDUCTION, Concept.CHANGE, Concept.GROSS, Concept.UNCHANGED);
        assertThat(read("Bagaimana pula dengan kerja lebih masa?").tokens()).containsExactly(Concept.WHAT_ABOUT, Concept.OVERTIME);
        assertThat(read("Tunjukkan perbezaan dengan semakan sebelumnya.").tokens())
                .containsExactly(Concept.SHOW, Concept.CHANGE, Concept.PREVIOUS_REVISION);
        assertThat(read("pegawai gaji").tokens()).containsExactly(Concept.OFFICER);
    }

    @Test
    void theTokenListIsCapped() {
        assertThat(read("net gross ".repeat(40)).tokens()).hasSize(ReviewQuestion.MAX_TOKENS);
    }

    private static ReviewPlanning planning(ReviewPlanner planner, int cap) {
        return new ReviewPlanning(new ObjectProvider<ReviewPlanner>() {
            @Override
            public ReviewPlanner getObject() {
                return planner;
            }

            @Override
            public ReviewPlanner getIfAvailable() {
                return planner;
            }
        }, Duration.ofSeconds(2), cap);
    }

    @Test
    void theDailyCapStopsFurtherCallsAndNoPlannerMeansNoAttempt() {
        List<String> calls = new ArrayList<>();
        ReviewPlanning capped = planning((s, u) -> {
            calls.add(u);
            return "{\"intent\":\"CLARIFY\",\"checks\":[],\"next\":[]}";
        }, 2);
        assertThat(capped.ask("a").plan()).isNotNull();
        assertThat(capped.ask("b").plan()).isNotNull();
        ReviewPlanning.Outcome third = capped.ask("c");
        assertThat(third.plan()).isNull();
        assertThat(third.attempted()).isTrue();
        assertThat(calls).containsExactly("a", "b");
        capped.shutdown();
        ReviewPlanning none = planning(null, 2);
        assertThat(none.ask("a").attempted()).isFalse();
        none.shutdown();
    }

    @Test
    void theBedrockPlannerPassesOnlyTheSystemAndUserStringsToTheExistingClient() throws Exception {
        List<String> seen = new ArrayList<>();
        BedrockExplanationClient fake = (system, user, max) -> {
            seen.add(system + "|" + user + "|" + max);
            return "reply";
        };
        assertThat(new BedrockReviewPlannerConfig().bedrockReviewPlanner(fake).reply("s", "u")).isEqualTo("reply");
        assertThat(seen).containsExactly("s|u|300");
    }
}
