package com.portfolio.hrpayroll.payroll.web;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class ExplanationMetricsTest {
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ExplanationMetrics metrics = new ExplanationMetrics(registry);

    private double publishes(String outcome) {
        return registry.get(ExplanationMetrics.PUBLISH).tag("outcome", outcome).counter().count();
    }

    private Timer completion(String delivery, String outcome) {
        return registry.get(ExplanationMetrics.COMPLETION).tag("delivery", delivery).tag("outcome", outcome).timer();
    }

    @Test
    void publishOutcomesAreCountedSeparately() {
        assertThat(publishes("success")).isZero();
        metrics.publishSucceeded();
        metrics.publishSucceeded();
        metrics.publishFailed();
        assertThat(publishes("success")).isEqualTo(2);
        assertThat(publishes("failure")).isEqualTo(1);
    }

    @Test
    void completionIsTimedPerDeliveryAndOutcome() {
        metrics.completed(PayslipExplanationWorker.VIA_SQS, true, Duration.ofSeconds(3));
        metrics.completed(PayslipExplanationWorker.VIA_SQS, false, Duration.ofSeconds(5));
        metrics.completed(PayslipExplanationWorker.VIA_POLL, true, Duration.ofSeconds(7));
        metrics.completed(PayslipExplanationWorker.VIA_POLL, true, Duration.ofSeconds(9));
        assertThat(completion("sqs", "succeeded").count()).isEqualTo(1);
        assertThat(completion("sqs", "succeeded").totalTime(TimeUnit.SECONDS)).isEqualTo(3);
        assertThat(completion("sqs", "fallback").totalTime(TimeUnit.SECONDS)).isEqualTo(5);
        assertThat(completion("poll", "succeeded").count()).isEqualTo(2);
        assertThat(completion("poll", "succeeded").totalTime(TimeUnit.SECONDS)).isEqualTo(16);
        assertThat(completion("poll", "fallback").count()).isZero();
    }

    @Test
    void anUnknownDeliveryValueNeverBecomesATagAndNegativeTimeIsZero() {
        metrics.completed("someone@example.com", true, Duration.ofSeconds(-4));
        assertThat(completion("poll", "succeeded").count()).isEqualTo(1);
        assertThat(completion("poll", "succeeded").totalTime(TimeUnit.NANOSECONDS)).isZero();
    }

    @Test
    void onlyFixedNamesAndTagValuesExist() {
        metrics.completed("junk-" + java.util.UUID.randomUUID(), false, Duration.ofSeconds(1));
        Set<String> names = registry.getMeters().stream().map(m -> m.getId().getName()).collect(Collectors.toSet());
        assertThat(names).containsExactlyInAnyOrder(ExplanationMetrics.PUBLISH, ExplanationMetrics.COMPLETION);
        Set<String> pairs = registry.getMeters().stream().flatMap(m -> m.getId().getTags().stream())
                .map(t -> t.getKey() + "=" + t.getValue()).collect(Collectors.toSet());
        assertThat(pairs).containsExactlyInAnyOrder("outcome=success", "outcome=failure", "delivery=poll", "delivery=sqs",
                "outcome=succeeded", "outcome=fallback");
    }
}
