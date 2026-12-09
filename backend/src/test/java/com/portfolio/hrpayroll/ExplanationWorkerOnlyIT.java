package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/** The worker is on but there is no provider bean (Bedrock disabled): still nothing may be accepted. */
@TestPropertySource(properties = {"hrpayroll.explanation.worker.enabled=true", "hrpayroll.explanation.worker.initial-delay-ms=3600000",
        "hrpayroll.explanation.worker.interval-ms=3600000"})
class ExplanationWorkerOnlyIT extends ExplanationTestBase {
    @Test
    void withoutAProviderNothingIsQueuedEvenThoughTheWorkerIsEnabled() throws Exception {
        paidJanuary();
        UUID runId = onlyRun();
        JsonNode posted = post(explanationPath(runId), employee, 200);
        assertThat(posted.get("jobState").asText()).isEqualTo("UNAVAILABLE");
        assertThat(posted.get("sample").asText()).isEqualTo("Sample explanation — no AI model called.");
        assertThat(get(explanationPath(runId), employee, 200).get("jobState").asText()).isEqualTo("UNAVAILABLE");
        assertThat(explanationRows()).isZero();
    }
}
