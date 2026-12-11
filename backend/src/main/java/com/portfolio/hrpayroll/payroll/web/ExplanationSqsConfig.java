package com.portfolio.hrpayroll.payroll.web;

import com.portfolio.hrpayroll.common.OperationalClock;
import java.time.Instant;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * SQS delivery mode: {@code hrpayroll.explanation.delivery-mode=sqs} together with {@code hrpayroll.explanation.worker.enabled=true}. In this mode
 * the PostgreSQL poller ({@link ExplanationWorkerJob}) is not created, so a record is processed only when a message names it: a broken queue
 * shows as work that does not happen, never as work the poller quietly did. The default ({@code postgres}) builds none of this and no AWS client.
 * The relay and the consumer each run on their own thread and can be switched off independently (for a demo that holds messages in the queue).
 */
@Configuration
@ConditionalOnExpression("'${hrpayroll.explanation.delivery-mode:postgres}' == 'sqs' and '${hrpayroll.explanation.worker.enabled:false}' == 'true'")
class ExplanationSqsConfig {
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(ExplanationQueue.class)
    SqsExplanationQueue sqsExplanationQueue(ExplanationSqsProperties p) {
        require(p);
        return new SqsExplanationQueue(p.region(), p.queueUrl());
    }

    @Bean
    ExplanationRelay explanationRelay(JdbcClient jdbc, ExplanationQueue queue, PlatformTransactionManager tx, ExplanationSqsProperties p,
                              ExplanationMetrics metrics) {
        require(p);
        return new ExplanationRelay(jdbc, queue, tx, p.batchSize(), p.republishAfter(), metrics);
    }

    @Bean
    ExplanationConsumer explanationConsumer(ExplanationQueue queue, PayslipExplanationWorker worker, ObjectProvider<ExplanationProvider> provider,
                                            OperationalClock operational, ExplanationSqsProperties p) {
        require(p);
        return new ExplanationConsumer(queue, worker, provider, operational, p.batchSize(), p.waitSeconds());
    }

    @Bean
    @ConditionalOnProperty(name = "hrpayroll.explanation.sqs.relay-enabled", havingValue = "true", matchIfMissing = true)
    ExplanationLoop explanationRelayLoop(ExplanationRelay relay, ExplanationQueue queue, OperationalClock operational, ExplanationSqsProperties p) {
        return new ExplanationLoop("explanation-relay", () -> {
            relay.publishDue(Instant.now(operational.clock()));
            return p.relayIntervalMs();
        }, queue::verify);
    }

    @Bean
    @ConditionalOnProperty(name = "hrpayroll.explanation.sqs.consumer-enabled", havingValue = "true", matchIfMissing = true)
    ExplanationLoop explanationConsumerLoop(ExplanationConsumer consumer, ExplanationQueue queue) {
        return new ExplanationLoop("explanation-consumer", () -> {
            if (!consumer.ready()) return 5000;                 // no provider: receive nothing
            consumer.pollOnce();
            return 0;
        }, queue::verify);
    }

    private static void require(ExplanationSqsProperties p) {
        if (p.queueUrl() == null || p.queueUrl().isBlank() || p.region() == null || p.region().isBlank()) {
            throw new IllegalStateException("hrpayroll.explanation.sqs.queue-url and .region must both be set when the explanation delivery mode is sqs.");
        }
        if (p.batchSize() < 1 || p.batchSize() > 10 || p.waitSeconds() < 0 || p.waitSeconds() > 20 || p.relayIntervalMs() < 100
                || p.republishAfter().compareTo(ExplanationRelay.RESERVE) < 0) {
            throw new IllegalStateException("hrpayroll.explanation.sqs bounds are invalid (batch-size 1-10, wait-seconds 0-20, relay-interval-ms >= 100, republish-after >= 1m).");
        }
    }
}

/** The delivery mode is a closed choice: a typo must stop startup, not silently select the default. */
@Configuration
class ExplanationDeliveryModeCheck {
    ExplanationDeliveryModeCheck(@Value("${hrpayroll.explanation.delivery-mode:postgres}") String mode) {
        if (!"postgres".equals(mode) && !"sqs".equals(mode)) {
            throw new IllegalStateException("hrpayroll.explanation.delivery-mode must be 'postgres' (default) or 'sqs'.");
        }
    }
}
