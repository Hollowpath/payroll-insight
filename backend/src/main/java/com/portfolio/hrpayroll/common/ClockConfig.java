package com.portfolio.hrpayroll.common;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The two clocks. The unqualified {@link Clock} is the <strong>business clock</strong>: it drives every business rule,
 * every audit timestamp and the payroll cutoffs. It follows real time, or, only for an explicit local demonstration, an
 * advancing offset from real time chosen at startup ({@link DemoTimeSettings}), or, only for an isolated synthetic hosted
 * rehearsal that passes every gate of {@link RehearsalTime}, the {@link RehearsalClock}. The {@link OperationalClock} is always
 * real time and is for leases, backoff, sessions, tokens, the Bedrock budget, janitors and file ages; it never carries an offset.
 */
@Configuration
class ClockConfig {
    @Bean
    Clock clock(Environment environment, ObjectProvider<JdbcClient> jdbc) {
        Duration offset = DemoTimeSettings.resolve(
                environment.getProperty("app.demo.time.enabled", Boolean.class, false),
                environment.getProperty("app.demo.time.offset"),
                environment.acceptsProfiles(Profiles.of("local")));
        RehearsalTime.Settings rehearsal = RehearsalTime.resolve(
                environment.getProperty("app.rehearsal.time.enabled", Boolean.class, false),
                environment.getProperty("app.rehearsal.time.offset"),
                environment.getProperty("app.rehearsal.run-id"),
                environment.acceptsProfiles(Profiles.of("hosted")),
                environment.acceptsProfiles(Profiles.of("rehearsal")),
                environment.acceptsProfiles(Profiles.of("local")),
                environment.getProperty("app.hosted.app-origin"));
        if (rehearsal != null) {
            if (offset != null) {
                throw new RehearsalTime.Refused("Refusing to start: the rehearsal clock and the demonstration clock cannot both be enabled.");
            }
            return new RehearsalClock(Clock.systemUTC(), rehearsal.offset(), rehearsal.runId(), () -> markerFrom(jdbc.getObject()));
        }
        Clock real = Clock.systemUTC();
        return offset == null ? real : Clock.offset(real, offset);
    }

    private static RehearsalTime.Marker markerFrom(JdbcClient jdbc) {
        return jdbc.sql("select run_id, created_at, expires_at from rehearsal_marker where id = 1")
                .query((rs, n) -> new RehearsalTime.Marker(rs.getString(1), rs.getObject(2, OffsetDateTime.class).toInstant(),
                        rs.getObject(3, OffsetDateTime.class).toInstant()))
                .optional().orElse(null);
    }

    @Bean
    OperationalClock operationalClock() {
        return new OperationalClock(Clock.systemUTC());
    }
}
