package com.portfolio.hrpayroll.payroll.document;

import com.portfolio.hrpayroll.common.OperationalClock;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * The scheduled worker and janitor. Off unless {@code hrpayroll.documents.worker.enabled=true}, so tests and the default local
 * run never start a background thread. Production generation additionally stays blocked until a reviewed glossary is released.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "hrpayroll.documents.worker.enabled", havingValue = "true")
class DocumentWorkerJob {
    private final PayslipDocumentService service;
    private final Duration orphanMinAge;
    private final OperationalClock operational;

    DocumentWorkerJob(PayslipDocumentService service, OperationalClock operational,
                      @Value("${hrpayroll.documents.orphan-min-age-hours:24}") long hours) {
        this.service = service;
        this.operational = operational;
        this.orphanMinAge = Duration.ofHours(Math.max(hours, 1));
    }

    @Scheduled(fixedDelayString = "${hrpayroll.documents.worker.interval-ms:15000}", initialDelayString = "${hrpayroll.documents.worker.initial-delay-ms:30000}")
    void process() {
        service.processDue();
    }

    @Scheduled(fixedDelayString = "${hrpayroll.documents.janitor.interval-ms:3600000}", initialDelayString = "${hrpayroll.documents.janitor.initial-delay-ms:300000}")
    void sweep() throws java.io.IOException {
        service.sweepOrphans(Instant.now(operational.clock()), orphanMinAge);
    }
}
