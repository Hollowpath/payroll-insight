package com.portfolio.hrpayroll.payroll.web;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import org.springframework.stereotype.Component;

/**
 * The "Explain my pay" meters. Every tag value comes from a closed set defined here: no record, run, employee or message identifier, error text
 * or payslip figure ever becomes a tag or a name. Publishing counts SQS send outcomes; completion times a record from queueing to the committed
 * {@code SUCCEEDED} or {@code FALLBACK} result, per delivery mode. Meters are readable through the registry only: Actuator exposure is unchanged.
 */
@Component
public class ExplanationMetrics {
    public static final String PUBLISH = "hrpayroll.explanation.sqs.publish";
    public static final String COMPLETION = "hrpayroll.explanation.completion";

    private final Counter publishSuccess;
    private final Counter publishFailure;
    private final Timer[][] completion = new Timer[2][2];   // [delivery: poll, sqs][outcome: succeeded, fallback]

    public ExplanationMetrics(MeterRegistry registry) {
        publishSuccess = Counter.builder(PUBLISH).tag("outcome", "success").description("SQS explanation sends").register(registry);
        publishFailure = Counter.builder(PUBLISH).tag("outcome", "failure").description("SQS explanation sends").register(registry);
        String[] deliveries = {"poll", "sqs"};
        String[] outcomes = {"succeeded", "fallback"};
        for (int d = 0; d < 2; d++) {
            for (int o = 0; o < 2; o++) {
                completion[d][o] = Timer.builder(COMPLETION).tag("delivery", deliveries[d]).tag("outcome", outcomes[o])
                        .description("Time from queueing to a committed result").register(registry);
            }
        }
    }

    /** Metric recording never throws: a meter fault must not change a publish outcome, a committed result or an acknowledgement. */
    public void publishSucceeded() {
        try {
            publishSuccess.increment();
        } catch (RuntimeException e) {
            // ignored by design
        }
    }

    public void publishFailed() {
        try {
            publishFailure.increment();
        } catch (RuntimeException e) {
            // ignored by design
        }
    }

    /** Call only after the result transaction committed. {@code via} is {@link PayslipExplanationWorker#VIA_SQS} or anything else for polling. */
    public void completed(String via, boolean succeeded, Duration sinceQueued) {
        try {
            Duration d = sinceQueued == null || sinceQueued.isNegative() ? Duration.ZERO : sinceQueued;
            completion[PayslipExplanationWorker.VIA_SQS.equals(via) ? 1 : 0][succeeded ? 0 : 1].record(d);
        } catch (RuntimeException e) {
            // ignored by design
        }
    }
}
