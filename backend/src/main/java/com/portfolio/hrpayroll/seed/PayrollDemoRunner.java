package com.portfolio.hrpayroll.seed;

import java.io.IOException;
import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Runs {@link PayrollDemoPlan} at startup when {@code app.seed.payroll-demo=true} (local profile). The plan refuses to do
 * anything unless the connected database is exactly {@code hrpayroll_demo}; a refusal stops startup with that message. It runs
 * the base fixtures itself, so it does not depend on the order of the other runners. No password is logged.
 */
@Component
@Profile("local")
@ConditionalOnProperty(name = "app.seed.payroll-demo", havingValue = "true")
class PayrollDemoRunner {
    private static final Logger log = LoggerFactory.getLogger(PayrollDemoRunner.class);

    private final PayrollDemoPlan plan;
    private final Path credentialsFile;

    PayrollDemoRunner(PayrollDemoPlan plan, @Value("${app.seed.payroll-demo-credentials-file}") String credentialsFile) {
        this.plan = plan;
        this.credentialsFile = Path.of(credentialsFile);
    }

    /** After every ApplicationRunner, so the base seed has already run (a listener, not a runner, makes the order certain). */
    @EventListener(ApplicationReadyEvent.class)
    public void run() throws IOException {
        PayrollDemoPlan.Report report = plan.apply(credentialsFile);
        report.steps().forEach((s) -> log.info("Payroll demo [{}] {}: {}", s.result(), s.name(), s.detail()));
        log.info("Payroll demo plan: {} created, {} already present, {} skipped. Credentials file {} (passwords are not logged).",
                report.count(PayrollFixtureSeeder.Result.CREATED), report.count(PayrollFixtureSeeder.Result.PRESENT),
                report.count(PayrollFixtureSeeder.Result.SKIPPED), credentialsFile.toAbsolutePath());
    }
}
