package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.common.OperationalClock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The cleanup command's wiring and nothing else ('hosted' + 'maintenance': no web server, no chain, no endpoints, no provider
 * settings). The maintenance role can touch only the two session tables, so this profile also has no startup database checks.
 * Optional settings: {@code app.hosted.cleanup.batch-size} (default 500, 1-5000), {@code app.hosted.cleanup.max-batches}
 * (default 200, 1-10000). The 24-hour retention is fixed in code, not configurable.
 */
@Configuration
@Profile("hosted & maintenance")
class HostedMaintenanceConfiguration {

    @Bean
    HostedAuthCleanup hostedAuthCleanup(JdbcTemplate jdbc, OperationalClock clock, Environment env) {
        try {
            return new HostedAuthCleanup(jdbc, clock, env.getProperty("app.hosted.cleanup.batch-size", Integer.class, 500),
                    env.getProperty("app.hosted.cleanup.max-batches", Integer.class, 200));
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Refusing to start: invalid cleanup setting: " + e.getMessage(), e);
        }
    }

    @Bean
    HostedCleanupCommand hostedCleanupCommand(HostedAuthCleanup cleanup, JdbcTemplate jdbc) {
        return new HostedCleanupCommand(cleanup, jdbc);
    }
}
