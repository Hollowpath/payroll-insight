package com.portfolio.hrpayroll.payroll.run;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * The bounded scheduled job behind {@link MissedWindowService#sweepAll()} (plan 5.2): it only runs when
 * {@code hrpayroll.payroll.sweep.enabled=true}, every {@code hrpayroll.payroll.sweep.interval-ms} (default one hour), so it
 * is off by default and tests are never affected by a background thread. The same check also runs on every guarded
 * operation and every lifecycle call, so the job is a backstop for months nobody touches.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "hrpayroll.payroll.sweep.enabled", havingValue = "true")
class MissedWindowJob {
    private final MissedWindowService service;

    MissedWindowJob(MissedWindowService service) {
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${hrpayroll.payroll.sweep.interval-ms:3600000}", initialDelayString = "${hrpayroll.payroll.sweep.initial-delay-ms:60000}")
    void sweep() {
        service.sweepAll();
    }
}
