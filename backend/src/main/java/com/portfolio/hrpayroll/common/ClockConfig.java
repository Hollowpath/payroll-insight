package com.portfolio.hrpayroll.common;

import java.time.Clock;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/**
 * The two clocks. The unqualified {@link Clock} is the <strong>business clock</strong>: it drives every business rule,
 * every audit timestamp and the payroll cutoffs. It follows real time, or, only for an explicit local demonstration, an
 * advancing offset from real time chosen at startup ({@link DemoTimeSettings}). The {@link OperationalClock} is always
 * real time and is for leases, backoff, janitors and file ages; it never carries the demo offset.
 */
@Configuration
class ClockConfig {
    @Bean
    Clock clock(Environment environment) {
        Duration offset = DemoTimeSettings.resolve(
                environment.getProperty("app.demo.time.enabled", Boolean.class, false),
                environment.getProperty("app.demo.time.offset"),
                environment.acceptsProfiles(Profiles.of("local")));
        Clock real = Clock.systemUTC();
        return offset == null ? real : Clock.offset(real, offset);
    }

    @Bean
    OperationalClock operationalClock() {
        return new OperationalClock(Clock.systemUTC());
    }
}
