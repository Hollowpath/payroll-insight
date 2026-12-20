package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.payroll.web.ExplanationProvider;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/** A provider exists but the worker is off (the default): nothing may be accepted, so the state is UNAVAILABLE and the sample answer is unchanged. */
@TestPropertySource(properties = "hrpayroll.explanation.worker.enabled=false")
class ExplanationUnavailableIT extends ExplanationTestBase {
    @TestConfiguration
    static class ProviderConfig {
        @Bean
        Fake fakeExplanationProvider() {
            return new Fake();
        }
    }

    @Autowired Fake fake;

    @Test
    void withTheWorkerDisabledNothingIsQueuedAndTheSampleAnswerIsUnchanged() throws Exception {
        fake.reset();
        fake.answer = pick(new ExplanationProvider.Choice("CONTRIBUTION_BASIS", List.of("wage.epf")));
        paidJanuary();
        UUID runId = onlyRun();
        String path = explanationPath(runId);
        JsonNode got = get(path, employee, 200);
        assertThat(got.get("jobState").asText()).isEqualTo("UNAVAILABLE");
        assertThat(got.get("sample").asText()).isEqualTo("Sample explanation — no AI model called.");
        assertThat(got.has("statements")).isFalse();
        assertThat(got.get("explanation").asText()).contains("RM 4000.00").contains("RM 3482.35");
        JsonNode posted = post(path, employee, 200);                                                  // accepted nothing: not 202
        assertThat(posted).isEqualTo(got);
        assertThat(explanationRows()).isZero();
        assertThat(fake.calls).hasValue(0);
        post(explanationPath(UUID.randomUUID()), employee, 404);                                      // authorization still comes first
        post(path, admin, 403);
    }
}
