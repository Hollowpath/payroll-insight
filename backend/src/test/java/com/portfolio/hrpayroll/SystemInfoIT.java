package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/** Step 3: the business-clock disclosure with the default real-time clock. */
class SystemInfoIT extends PayrollTestBase {
    @Test
    void needsSignInAndShowsNoDemoTimeByDefault() throws Exception {
        call(get("/api/system/info"), null, null, 401);
        JsonNode info = call(get("/api/system/info"), empA, null, 200);
        assertThat(info.get("timeZone").asText()).isEqualTo("Asia/Kuala_Lumpur");
        assertThat(info.get("demoTimeActive").asBoolean()).isFalse();
        assertThat(info.has("offset")).isFalse();
        assertThat(info.toString()).doesNotContain("operational");
    }

    /** A separate Spring context where the business clock is an advancing -100 day offset from real time. */
    @TestPropertySource(properties = {"app.demo.time.enabled=true", "app.demo.time.offset=-P100D"})
    static class WithDemoOffset extends PayrollTestBase {
        @Test
        void reportsAnAdvancingBusinessDateNotTheRealOne() throws Exception {
            JsonNode info = call(get("/api/system/info"), empA, null, 200);
            assertThat(info.get("demoTimeActive").asBoolean()).isTrue();
            LocalDate business = LocalDate.parse(info.get("businessDate").asText());
            LocalDate real = LocalDate.now(java.time.ZoneId.of("Asia/Kuala_Lumpur"));
            assertThat(java.time.temporal.ChronoUnit.DAYS.between(business, real)).isBetween(99L, 101L);
            assertThat(info.has("offset")).isFalse();
        }
    }
}
