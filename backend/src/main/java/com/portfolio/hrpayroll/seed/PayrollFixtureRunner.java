package com.portfolio.hrpayroll.seed;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Runs {@link PayrollFixtureSeeder} at startup when {@code app.seed.payroll-fixtures=true} (the {@code local} profile only).
 * It is a separate switch from the base seed and is meant to run after it; if the base accounts do not exist yet the affected
 * steps are skipped and reported, and a second start completes them. Nothing here logs a password.
 */
@Component
@Profile("local")
@ConditionalOnProperty(name = "app.seed.payroll-fixtures", havingValue = "true")
class PayrollFixtureRunner {
    private static final Logger log = LoggerFactory.getLogger(PayrollFixtureRunner.class);

    private final PayrollFixtureSeeder seeder;

    PayrollFixtureRunner(PayrollFixtureSeeder seeder) {
        this.seeder = seeder;
    }

    /** After every ApplicationRunner, so the base seed has already run (a listener, not a runner, makes the order certain). */
    @EventListener(ApplicationReadyEvent.class)
    public void run() {
        PayrollFixtureSeeder.Report report = seeder.seed();
        report.steps().forEach((s) -> log.info("Payroll fixture [{}] {}: {}", s.result(), s.name(), s.detail()));
        log.info("Payroll fixtures: {} created, {} already present, {} skipped.", report.count(PayrollFixtureSeeder.Result.CREATED),
                report.count(PayrollFixtureSeeder.Result.PRESENT), report.count(PayrollFixtureSeeder.Result.SKIPPED));
    }
}
