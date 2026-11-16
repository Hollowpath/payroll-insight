package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.portfolio.hrpayroll.leave.HolidayService;
import com.portfolio.hrpayroll.leave.HolidayType;
import java.time.Duration;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Regression: with the real clock (now after the 2026 months above), adding a holiday in a month whose payment window has
 * already closed used to wait on its own month lock for ever, because the guard ran its committed missed-window check twice in
 * one transaction. It must complete.
 */
class ClosedWindowHolidayIT extends IntegrationTestBase {
    @Autowired HolidayService holidays;

    @Test
    void addingAHolidayInAMonthWhoseWindowHasClosedCompletes() {
        LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Kuala_Lumpur"));
        org.junit.jupiter.api.Assumptions.assumeTrue(today.isAfter(LocalDate.of(2026, 2, 28)), "needs a clock after February 2026");
        assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
            holidays.create(LocalDate.of(2026, 2, 2), "Closed Window Day", HolidayType.OPTIONAL_COMPANY_PAID, null, TEST_ACTOR);
            holidays.create(LocalDate.of(2026, 2, 3), "Second Day", HolidayType.OPTIONAL_COMPANY_PAID, null, TEST_ACTOR);
        });
        assertThat(OWNER_JDBC.queryForObject("select count(*) from holiday where name in ('Closed Window Day', 'Second Day')", Long.class)).isEqualTo(2);
    }
}
