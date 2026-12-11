package com.portfolio.hrpayroll.payroll.web;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Publishes a wake-up message for each queued record. The record itself is the outbox: POST only inserts it, so a committed request exists
 * whether or not SQS is reachable, and this relay (re)sends until the record is finished.
 *
 * <p>Three short transactions, and <b>no transaction or row lock is open while the network call runs</b>: (1) reserve the due records by moving
 * their {@code next_publish_at} a short way forward, so a crash during or after the send is retried and two relays do not send the same record
 * together; (2) send; (3) record the outcome. A failed send backs off exponentially up to a cap; a successful one schedules the next possible
 * send {@code republishAfter} later, which is how a lost or dead-lettered message is recovered. A record is due for publishing only while it is
 * QUEUED, due, and not under an unexpired lease (an expired lease is recovered); the relay never processes anything. A duplicate message is
 * harmless: the lease and the attempt marker decide who works.
 */
public class ExplanationRelay {
    private static final Logger log = LoggerFactory.getLogger(ExplanationRelay.class);
    static final Duration RESERVE = Duration.ofSeconds(60);
    static final Duration BACKOFF_BASE = Duration.ofSeconds(5);
    static final Duration MAX_BACKOFF = Duration.ofMinutes(5);

    public record Result(int sent, int failed) {}

    private record Reserved(UUID id, int failures) {}

    private final JdbcClient jdbc;
    private final ExplanationQueue queue;
    private final TransactionTemplate tx;
    private final int batch;
    private final Duration republishAfter;
    private final ExplanationMetrics metrics;

    public ExplanationRelay(JdbcClient jdbc, ExplanationQueue queue, PlatformTransactionManager txManager, int batch, Duration republishAfter,
                            ExplanationMetrics metrics) {
        this.jdbc = jdbc;
        this.queue = queue;
        TransactionTemplate t = new TransactionTemplate(txManager);
        t.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        this.tx = t;
        this.batch = batch;
        this.republishAfter = republishAfter;
        this.metrics = metrics;
    }

    /** One pass: publishes up to {@code batch} due records. Never throws for a send or a bookkeeping failure. */
    public Result publishDue(Instant now) {
        List<Reserved> due;
        try {
            due = tx.execute(s -> reserve(now));
        } catch (RuntimeException e) {
            log.warn("Explanation relay could not reserve records: {}", e.getClass().getSimpleName());
            return new Result(0, 0);
        }
        int sent = 0, failed = 0;
        for (Reserved r : due) {
            String sentId = null;
            try {
                sentId = queue.send(ExplanationQueue.encode(r.id()));
            } catch (RuntimeException e) {
                metrics.publishFailed();
                log.warn("Explanation message could not be sent ({}); it will be retried with backoff.", e.getClass().getSimpleName());
            }
            if (sentId != null) metrics.publishSucceeded();
            final String messageId = sentId;
            try {
                if (messageId != null) {
                    tx.executeWithoutResult(s -> jdbc.sql("update payslip_explanation set enqueued_at = :n, sqs_message_id = :m, publish_attempts = 0, "
                                    + "next_publish_at = :next where id = :i and status = 'QUEUED'")
                            .param("n", Timestamp.from(now)).param("m", messageId).param("next", Timestamp.from(now.plus(republishAfter))).param("i", r.id()).update());
                    sent++;
                } else {
                    long seconds = Math.min(BACKOFF_BASE.toSeconds() << Math.min(r.failures(), 10), MAX_BACKOFF.toSeconds());
                    tx.executeWithoutResult(s -> jdbc.sql("update payslip_explanation set publish_attempts = publish_attempts + 1, next_publish_at = :next "
                                    + "where id = :i and status = 'QUEUED'")
                            .param("next", Timestamp.from(now.plusSeconds(seconds))).param("i", r.id()).update());
                    failed++;
                }
            } catch (RuntimeException e) {
                log.error("Explanation relay could not record a publish outcome; the reservation will lapse and the record will be sent again.");
                if (messageId == null) failed++;
            }
        }
        return new Result(sent, failed);
    }

    private List<Reserved> reserve(Instant now) {
        List<Reserved> due = jdbc.sql("select id, publish_attempts from payslip_explanation where status = 'QUEUED' and next_attempt_at <= :now "
                        + "and (lease_until is null or lease_until < :now) and (next_publish_at is null or next_publish_at <= :now) "
                        + "order by coalesce(next_publish_at, created_at), id for update skip locked limit :n")
                .param("now", Timestamp.from(now)).param("n", batch)
                .query((rs, n) -> new Reserved(rs.getObject(1, UUID.class), rs.getInt(2))).list();
        List<Reserved> out = new ArrayList<>(due);
        for (Reserved r : out) {
            jdbc.sql("update payslip_explanation set next_publish_at = :next where id = :i").param("next", Timestamp.from(now.plus(RESERVE))).param("i", r.id()).update();
        }
        return out;
    }
}
