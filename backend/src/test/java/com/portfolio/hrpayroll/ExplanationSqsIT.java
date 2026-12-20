package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.payroll.web.ExplanationConsumer;
import com.portfolio.hrpayroll.payroll.web.ExplanationConsumer.Decision;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider;
import com.portfolio.hrpayroll.payroll.web.ExplanationMetrics;
import com.portfolio.hrpayroll.payroll.web.ExplanationQueue;
import com.portfolio.hrpayroll.payroll.web.ExplanationQueue.Message;
import com.portfolio.hrpayroll.payroll.web.ExplanationRelay;
import com.portfolio.hrpayroll.payroll.web.ExplanationRelay.Result;
import com.portfolio.hrpayroll.payroll.web.PayslipExplanationWorker;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * SQS delivery mode against PostgreSQL and the real endpoints, with an in-memory queue and an in-process fake provider: no AWS call. The relay
 * and consumer threads are switched off; each test drives {@link ExplanationRelay} and {@link ExplanationConsumer} explicitly.
 */
@TestPropertySource(properties = {"hrpayroll.explanation.worker.enabled=true", "hrpayroll.explanation.delivery-mode=sqs",
        "hrpayroll.explanation.sqs.queue-url=https://sqs.invalid/000000000000/synthetic", "hrpayroll.explanation.sqs.region=eu-west-2",
        "hrpayroll.explanation.sqs.relay-enabled=false", "hrpayroll.explanation.sqs.consumer-enabled=false",
        "hrpayroll.explanation.worker.initial-delay-ms=3600000", "hrpayroll.explanation.worker.interval-ms=3600000"})
class ExplanationSqsIT extends ExplanationTestBase {
    /** A queue that keeps a message until it is deleted (so an unacknowledged one is "delivered again"), and can refuse sends. */
    static class FakeQueue implements ExplanationQueue {
        final List<Message> messages = new CopyOnWriteArrayList<>();
        final AtomicInteger sends = new AtomicInteger();
        volatile boolean failSends;

        void reset() {
            messages.clear();
            sends.set(0);
            failSends = false;
        }

        @Override
        public String send(String body) {
            sends.incrementAndGet();
            if (failSends) throw new IllegalStateException("synthetic queue outage");
            String id = "m-" + messages.size() + "-" + sends.get();
            messages.add(new Message(id, "rh-" + id, body));
            return id;
        }

        @Override
        public List<Message> receive(int max, int waitSeconds) {
            return new ArrayList<>(messages.subList(0, Math.min(max, messages.size())));
        }

        @Override
        public void delete(String receiptHandle) {
            messages.removeIf(m -> m.receiptHandle().equals(receiptHandle));
        }

        @Override
        public void verify() {}
    }

    @TestConfiguration
    static class SqsTestConfig {
        @Bean
        Fake fakeExplanationProvider() {
            return new Fake();
        }

        @Bean
        @org.springframework.context.annotation.Primary   // the real SQS bean is also registered (conditions run before test beans exist); it only builds a lazy client
        FakeQueue fakeExplanationQueue() {
            return new FakeQueue();
        }
    }

    @Autowired Fake fake;
    @Autowired FakeQueue queue;
    @Autowired ExplanationRelay relay;
    @Autowired ExplanationConsumer consumer;
    @Autowired PayslipExplanationWorker worker;
    @Autowired ApplicationContext context;
    @Autowired io.micrometer.core.instrument.MeterRegistry meters;

    double published(String outcome) {
        return meters.get(ExplanationMetrics.PUBLISH).tag("outcome", outcome).counter().count();
    }

    io.micrometer.core.instrument.Timer completion(String delivery, String outcome) {
        return meters.get(ExplanationMetrics.COMPLETION).tag("delivery", delivery).tag("outcome", outcome).timer();
    }

    /** Moves the business clock (which stamps {@code created_at}) forward, so the elapsed time the worker reads is exact. */
    void advance(long seconds) {
        clock.set(clock.instant().plusSeconds(seconds));
    }

    @BeforeEach
    void freshFakes() {
        fake.reset();
        queue.reset();
        fake.answer = pick(new ExplanationProvider.Choice("CONTRIBUTION_BASIS", List.of("wage.epf")));
    }

    String col(String column, UUID runId) {
        return OWNER_JDBC.queryForObject("select (" + column + ")::text from payslip_explanation where run_id = ?", String.class, runId);
    }

    Instant ts(String column, UUID runId) {
        return OWNER_JDBC.queryForObject("select " + column + " from payslip_explanation where run_id = ?", Timestamp.class, runId).toInstant();
    }

    UUID recordId(UUID runId) {
        return OWNER_JDBC.queryForObject("select id from payslip_explanation where run_id = ?", UUID.class, runId);
    }

    UUID queuedJanuary() throws Exception {
        paidJanuary();
        UUID runId = onlyRun();
        post(explanationPath(runId), employee, 202);
        return runId;
    }

    // ---- publish recovery

    @Test
    void aCommittedRequestIsPublishedLaterWhenSqsWasDownAndPostNeverTouchedTheQueue() throws Exception {
        queue.failSends = true;
        UUID runId = queuedJanuary();
        double okBefore = published("success"), failBefore = published("failure");
        assertThat(queue.sends).hasValue(0);                                          // POST is independent of SQS
        assertThat(col("status", runId)).isEqualTo("QUEUED");
        assertThat(col("next_publish_at is null", runId)).isEqualTo("true");

        Instant t0 = Instant.now();
        assertThat(relay.publishDue(t0)).isEqualTo(new Result(0, 1));
        assertThat(published("failure") - failBefore).isEqualTo(1);
        assertThat(published("success") - okBefore).isZero();
        assertThat(col("publish_attempts", runId)).isEqualTo("1");
        assertThat(col("status", runId)).isEqualTo("QUEUED");                         // nothing lost: the record is still queued
        assertThat(Duration.between(t0, ts("next_publish_at", runId))).isBetween(Duration.ofSeconds(4), Duration.ofSeconds(6));   // bounded backoff

        queue.failSends = false;
        assertThat(relay.publishDue(t0.plusSeconds(1))).isEqualTo(new Result(0, 0));  // still backing off
        assertThat(queue.sends).hasValue(1);
        assertThat(relay.publishDue(t0.plusSeconds(7))).isEqualTo(new Result(1, 0));  // recovered
        assertThat(published("success") - okBefore).isEqualTo(1);
        assertThat(published("failure") - failBefore).isEqualTo(1);
        assertThat(queue.messages).hasSize(1);
        assertThat(queue.messages.get(0).body()).isEqualTo("{\"v\":1,\"explanationId\":\"" + recordId(runId) + "\"}");   // version and id only
        assertThat(col("enqueued_at is not null", runId)).isEqualTo("true");
        assertThat(col("sqs_message_id", runId)).isEqualTo(queue.messages.get(0).messageId());
        assertThat(col("publish_attempts", runId)).isEqualTo("0");
        assertThat(relay.publishDue(t0.plusSeconds(8))).isEqualTo(new Result(0, 0));  // not re-sent before the republish interval
    }

    @Test
    void theSendBackoffIsCapped() throws Exception {
        queue.failSends = true;
        UUID runId = queuedJanuary();
        OWNER_JDBC.update("update payslip_explanation set publish_attempts = 40 where run_id = ?", runId);
        Instant t = Instant.now();
        relay.publishDue(t);
        assertThat(Duration.between(t, ts("next_publish_at", runId))).isBetween(Duration.ofSeconds(299), Duration.ofSeconds(301));
    }

    @Test
    void anExpiredLeaseIsRepublishedButALiveOneIsNot() throws Exception {
        UUID runId = queuedJanuary();
        assertThat(relay.publishDue(Instant.now())).isEqualTo(new Result(1, 0));
        OWNER_JDBC.update("update payslip_explanation set next_publish_at = now() - interval '1 second', lease_token = gen_random_uuid(), "
                + "lease_until = now() + interval '5 minutes' where run_id = ?", runId);
        assertThat(relay.publishDue(Instant.now())).isEqualTo(new Result(0, 0));      // a worker holds a live lease
        OWNER_JDBC.update("update payslip_explanation set lease_until = now() - interval '1 minute' where run_id = ?", runId);
        assertThat(relay.publishDue(Instant.now())).isEqualTo(new Result(1, 0));      // the lease expired: recovered, a duplicate message is fine
        assertThat(queue.messages).hasSize(2);
        assertThat(queue.messages.get(1).body()).isEqualTo(queue.messages.get(0).body());
    }

    // ---- duplicate delivery

    @Test
    void aDuplicateMessageIsAcknowledgedWithoutASecondProviderCall() throws Exception {
        UUID runId = queuedJanuary();
        relay.publishDue(Instant.now());
        Message first = queue.messages.get(0);
        queue.messages.add(new Message("dup", "rh-dup", first.body()));                // the queue delivers it twice
        long doneBefore = completion("sqs", "succeeded").count();
        double secondsBefore = completion("sqs", "succeeded").totalTime(java.util.concurrent.TimeUnit.SECONDS);
        long pollBefore = completion("poll", "succeeded").count();
        advance(90);                                                                    // created_at is read and subtracted on the business clock
        assertThat(consumer.pollOnce()).isEqualTo(2);
        assertThat(completion("sqs", "succeeded").count() - doneBefore).isEqualTo(1);   // the duplicate finds a finished record and records nothing
        assertThat(completion("sqs", "succeeded").totalTime(java.util.concurrent.TimeUnit.SECONDS) - secondsBefore).isEqualTo(90);
        assertThat(completion("poll", "succeeded").count()).isEqualTo(pollBefore);
        assertThat(queue.messages).isEmpty();                                           // both acknowledged
        assertThat(fake.calls).hasValue(1);
        assertThat(col("status", runId)).isEqualTo("SUCCEEDED");
        assertThat(col("processed_via", runId)).isEqualTo("SQS");
        assertThat(get(explanationPath(runId), employee, 200).get("jobState").asText()).isEqualTo("SUCCEEDED");
        assertThat(consumer.handle(first)).isEqualTo(Decision.ACK);                     // a late third copy
        assertThat(fake.calls).hasValue(1);
    }

    @Test
    void aMessageIsLeftWhenTheRecordIsLeasedOrNotDueOrTheMessageIsInvalidAndAcknowledgedWhenTheRecordIsMissing() throws Exception {
        UUID runId = queuedJanuary();
        relay.publishDue(Instant.now());
        Message m = queue.messages.get(0);
        PayslipExplanationWorker.Claim held = worker.claim(Instant.now()).orElseThrow();   // another worker holds a live lease
        assertThat(consumer.handle(m)).isEqualTo(Decision.LEAVE);
        assertThat(col("lease_token::text = '" + held.leaseToken() + "'", runId)).isEqualTo("true");
        OWNER_JDBC.update("update payslip_explanation set lease_until = null, lease_token = null, attempts = 0, next_attempt_at = now() + interval '1 hour' where run_id = ?", runId);
        assertThat(consumer.handle(m)).isEqualTo(Decision.LEAVE);                       // not due yet
        assertThat(fake.calls).hasValue(0);
        assertThat(consumer.handle(new Message("x", "rx", ExplanationQueue.encode(UUID.randomUUID())))).isEqualTo(Decision.ACK);   // no such record
        UUID id = recordId(runId);
        for (String bad : List.of("not json", "{}", "{\"v\":2,\"explanationId\":\"" + id + "\"}", "{\"v\":1}",
                "{\"v\":1,\"explanationId\":\"" + id + "\",\"employeeId\":\"" + id + "\"}", "{\"v\":1,\"explanationId\":\"" + id.toString().toUpperCase() + "\"}",
                "{\"v\":1,\"explanationId\":\"nope\"}")) {
            assertThat(consumer.handle(new Message("b", "rb", bad))).as(bad).isEqualTo(Decision.LEAVE);
        }
        assertThat(fake.calls).hasValue(0);
        assertThat(col("status", runId)).isEqualTo("QUEUED");
    }

    // ---- crashes and expired leases

    @Test
    void aMarkedRecordWhoseLeaseExpiredIsRecoveredFromTheMessageWithoutAProviderCall() throws Exception {
        UUID runId = queuedJanuary();
        OWNER_JDBC.update("update payslip_explanation set attempt_marked_at = now() - interval '10 minutes', attempts = 1, lease_token = gen_random_uuid(), "
                + "lease_until = now() - interval '5 minutes' where run_id = ?", runId);       // a crashed worker: marker, no result
        assertThat(relay.publishDue(Instant.now())).isEqualTo(new Result(1, 0));              // the expired lease is recovered by the relay
        long fallbackBefore = completion("sqs", "fallback").count();
        double secondsBefore = completion("sqs", "fallback").totalTime(java.util.concurrent.TimeUnit.SECONDS);
        advance(30);
        assertThat(consumer.pollOnce()).isEqualTo(1);
        assertThat(completion("sqs", "fallback").count() - fallbackBefore).isEqualTo(1);
        assertThat(completion("sqs", "fallback").totalTime(java.util.concurrent.TimeUnit.SECONDS) - secondsBefore).isEqualTo(30);
        assertThat(queue.messages).isEmpty();
        assertThat(fake.calls).hasValue(0);
        assertThat(col("status", runId)).isEqualTo("FALLBACK");
        assertThat(col("last_error_code", runId)).isEqualTo("ATTEMPT_UNFINISHED");
        assertThat(col("processed_via", runId)).isEqualTo("SQS");
    }

    @Test
    void aWorkerWhoseLeaseLapsedMidCallLeavesItsMessageAndTheRedeliveryRecoversWithoutASecondCall() throws Exception {
        UUID runId = queuedJanuary();
        relay.publishDue(Instant.now());
        Message m = queue.messages.get(0);
        Decision[] inner = new Decision[1];
        fake.onSuggest = () -> {
            OWNER_JDBC.update("update payslip_explanation set lease_until = now() - interval '1 minute' where run_id = ?", runId);
            inner[0] = consumer.handle(m);                                                       // the message is delivered again to another worker
            fake.onSuggest = () -> {};
        };
        assertThat(consumer.handle(m)).isEqualTo(Decision.LEAVE);                                // A lost its lease: not terminal, not acknowledged
        assertThat(inner[0]).isEqualTo(Decision.ACK);                                            // B recovered the record
        assertThat(fake.calls).hasValue(1);                                                      // one provider call for the record, ever
        assertThat(col("status", runId)).isEqualTo("FALLBACK");
        assertThat(col("last_error_code", runId)).isEqualTo("ATTEMPT_UNFINISHED");
        assertThat(consumer.handle(m)).isEqualTo(Decision.ACK);                                  // A's message, delivered again, finds it finished
        assertThat(fake.calls).hasValue(1);
    }

    // ---- SQS mode with no message

    @Test
    void sqsModeWithNoMessageProcessesNothingBecauseThePostgresPollerDoesNotExist() throws Exception {
        UUID runId = queuedJanuary();
        assertThat(context.containsBean("explanationWorkerJob")).isFalse();
        assertThat(context.getBeanNamesForType(ExplanationRelay.class)).hasSize(1);
        assertThat(consumer.pollOnce()).isZero();                                                // empty queue
        assertThat(fake.calls).hasValue(0);
        assertThat(col("status", runId)).isEqualTo("QUEUED");
        assertThat(col("attempts", runId)).isEqualTo("0");
        assertThat(col("processed_via is null", runId)).isEqualTo("true");
        JsonNode v = get(explanationPath(runId), employee, 200);
        assertThat(v.get("jobState").asText()).isEqualTo("QUEUED");
    }
}
