package com.portfolio.hrpayroll.payroll.web;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings for the optional SQS delivery mode ({@code hrpayroll.explanation.delivery-mode=sqs}). Nothing here is used in the default
 * {@code postgres} mode. There is deliberately no default queue or region: choosing SQS without both stops startup.
 *
 * @param relayEnabled     run the relay (sends a message for each due record). Independent of the consumer so a demo can hold messages in the queue
 * @param consumerEnabled  run the consumer (receives messages and processes the named record)
 * @param relayIntervalMs  pause between relay passes
 * @param batchSize        most records published per relay pass and most messages received per poll (1 to 10)
 * @param republishAfter   how long after a successful send the relay may send again for a record that is still unfinished (recovers a lost or
 *                         dead-lettered message); also what a duplicate costs at worst
 * @param waitSeconds      long-poll wait of one receive (0 to 20)
 */
@ConfigurationProperties(prefix = "hrpayroll.explanation.sqs")
public record ExplanationSqsProperties(String queueUrl, String region, @DefaultValue("true") boolean relayEnabled,
                                       @DefaultValue("true") boolean consumerEnabled, @DefaultValue("3000") long relayIntervalMs,
                                       @DefaultValue("5") int batchSize, @DefaultValue("5m") Duration republishAfter,
                                       @DefaultValue("20") int waitSeconds) {}
