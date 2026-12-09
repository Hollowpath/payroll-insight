package com.portfolio.hrpayroll.payroll.web;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * The scheduled "Explain my pay" worker. Off unless {@code hrpayroll.explanation.worker.enabled=true}, so tests and the default run never
 * start a background thread. It is separate from the payslip document worker. A provider bean must also exist (see
 * {@code hrpayroll.explanation.bedrock.enabled}); without one the worker claims nothing and the endpoints report UNAVAILABLE.
 * This poller exists only in the default {@code postgres} delivery mode; in {@code sqs} mode it is not created (see {@link ExplanationSqsConfig}).
 */
@Configuration
@EnableScheduling
@ConditionalOnExpression("'${hrpayroll.explanation.worker.enabled:false}' == 'true' and '${hrpayroll.explanation.delivery-mode:postgres}' == 'postgres'")
class ExplanationWorkerJob {
    private final PayslipExplanationWorker worker;

    ExplanationWorkerJob(PayslipExplanationWorker worker) {
        this.worker = worker;
    }

    @Scheduled(fixedDelayString = "${hrpayroll.explanation.worker.interval-ms:3000}",
            initialDelayString = "${hrpayroll.explanation.worker.initial-delay-ms:5000}")
    void process() {
        worker.processDue();
    }
}
