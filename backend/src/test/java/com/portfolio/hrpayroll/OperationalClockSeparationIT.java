package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.common.OperationalClock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

/**
 * The controlled business clock is a local-only, disclosed, bounded offset from real time, and it never reaches the
 * operational clock that leases, backoff, janitors and file ages use. (Local-only and the 400-day bound are also covered by
 * {@code DemoTimeSettingsTest}.)
 */
@TestPropertySource(properties = {"app.demo.time.enabled=true", "app.demo.time.offset=-P320D"})
class OperationalClockSeparationIT extends IntegrationTestBase {
    @Autowired Clock business;
    @Autowired OperationalClock operational;

    @Test
    void theBusinessClockIsOffsetAndTheOperationalClockIsAlwaysRealTime() {
        Instant real = Instant.now();
        Duration gap = Duration.between(Instant.now(business), real);
        assertThat(gap.toDays()).isBetween(319L, 320L);                                  // an advancing offset, not a frozen date
        assertThat(Duration.between(Instant.now(operational.clock()), real).abs()).isLessThan(Duration.ofSeconds(5));
        assertThat(operational.clock()).isNotSameAs(business);
    }

    @Test
    void theOffsetIsDisclosedToEverySignedInUserWithoutRevealingTheOffsetItself() throws Exception {
        Accounts acc = seedAccounts();
        String token = bearer(login(acc.employeeAEmail(), acc.employeeAPassword()));
        JsonNode info = json.readTree(mvc.perform(MockMvcRequestBuilders.get("/api/system/info").header("Authorization", token))
                .andReturn().getResponse().getContentAsString());
        assertThat(info.get("demoTimeActive").asBoolean()).isTrue();
        assertThat(info.get("businessDate").asText()).isNotBlank();
        assertThat(info.has("offset")).isFalse();
        assertThat(info.toString()).doesNotContain("operational");
    }
}
