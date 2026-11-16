package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.portfolio.hrpayroll.common.CompanyTime;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/** The default year follows the advancing demo business clock through the same CompanyTime path. */
@TestPropertySource(properties = {"app.demo.time.enabled=true", "app.demo.time.offset=P60D"})
class DemoOffsetDefaultYearIT extends PayrollTestBase {
    @Test
    void theDefaultYearIsTheBusinessYearNotTheRealYear() throws Exception {
        int expected = Instant.now().plus(Duration.ofDays(60)).atZone(CompanyTime.ZONE).getYear();
        assertThat(call(get("/api/leave/my/balance"), empA, null, 200).get("year").asInt()).isEqualTo(expected);
        assertThat(call(get("/api/leave/allocations"), admin, null, 200).get(0).get("balance").get("year").asInt())
                .isEqualTo(expected);
    }
}
