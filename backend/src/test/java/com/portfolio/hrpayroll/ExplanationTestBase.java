package com.portfolio.hrpayroll;

import com.portfolio.hrpayroll.payroll.web.ExplanationProvider;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

/** Shared arrangement for the async "Explain my pay" integration tests: a Paid January (its PDF still PENDING) and an in-process fake provider. */
abstract class ExplanationTestBase extends PayrollLifecycleTestBase {
    /** A controllable provider that counts every call. {@code onSuggest} runs while the call is "in flight" (the attempt marker is committed by then). */
    static class Fake implements ExplanationProvider {
        final AtomicInteger calls = new AtomicInteger();
        volatile Input lastInput;
        volatile Suggestion answer;
        volatile boolean fail;
        volatile Runnable onSuggest = () -> {};

        void reset() {
            calls.set(0);
            lastInput = null;
            answer = null;
            fail = false;
            onSuggest = () -> {};
        }

        @Override
        public Suggestion suggest(Input input) throws ProviderException {
            calls.incrementAndGet();
            lastInput = input;
            onSuggest.run();
            if (fail) throw new ProviderException("synthetic provider outage");
            return answer;
        }
    }

    @BeforeEach
    void freshExplanationTable() {
        OWNER_JDBC.execute("TRUNCATE explanation_provider_budget");   // the daily budget is shared state: every test starts with a full day
        OWNER_JDBC.execute("TRUNCATE payslip_explanation");      // row-level guards do not fire on TRUNCATE; the table is never truncated by the application
    }

    JsonNode get(String path, String token, int expected) throws Exception {
        return call(MockMvcRequestBuilders.get(path), token, null, null, expected);
    }

    JsonNode post(String path, String token, int expected) throws Exception {
        return call(MockMvcRequestBuilders.post(path), token, null, null, expected);
    }

    static ExplanationProvider.Suggestion pick(ExplanationProvider.Choice... c) {
        return new ExplanationProvider.Suggestion(List.of(c));
    }

    void paidJanuary() throws Exception {
        januaryReadyToSubmit();
        submit("2026-01", "q1", 200);
        clock.set(JAN_30_1830);
        approve("2026-01", 1, "q2", 200);
        pay("2026-01", "2026-01-30", "q3", 200);
    }

    UUID onlyRun() {
        return OWNER_JDBC.queryForObject("select id from payroll_run", UUID.class);
    }

    static String explanationPath(UUID runId) {
        return "/api/me/payslips/" + runId + "/explanation";
    }

    long explanationRows() {
        return count("select count(*) from payslip_explanation");
    }
}
