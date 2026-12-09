package com.portfolio.hrpayroll.payroll.web;

import com.portfolio.hrpayroll.common.OperationalClock;
import com.portfolio.hrpayroll.payroll.web.PayslipExplanationWorker.IdClaim;
import com.portfolio.hrpayroll.payroll.web.PayslipExplanationWorker.Outcome;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Processes the record a message names, with exactly the claim, lease, attempt-marker and fallback rules of the PostgreSQL poller
 * ({@link PayslipExplanationWorker#claimById}, then {@link PayslipExplanationWorker#attempt}). A message is acknowledged only when the work
 * for its record is finished: this consumer reached a terminal result, the record was already terminal, or the record does not exist. Anything
 * else (a record under another worker's lease, not yet due, a database error, a lost lease, an unreadable message) leaves the message in the
 * queue to be delivered again, and the queue's dead-letter policy bounds that. A duplicate message therefore finds a finished record and is
 * acknowledged without any provider call.
 */
public class ExplanationConsumer {
    private static final Logger log = LoggerFactory.getLogger(ExplanationConsumer.class);

    public enum Decision { ACK, LEAVE }

    private final ExplanationQueue queue;
    private final PayslipExplanationWorker worker;
    private final ObjectProvider<ExplanationProvider> provider;
    private final OperationalClock operational;
    private final int batch;
    private final int waitSeconds;

    public ExplanationConsumer(ExplanationQueue queue, PayslipExplanationWorker worker, ObjectProvider<ExplanationProvider> provider,
                               OperationalClock operational, int batch, int waitSeconds) {
        this.queue = queue;
        this.worker = worker;
        this.provider = provider;
        this.operational = operational;
        this.batch = batch;
        this.waitSeconds = waitSeconds;
    }

    /** False when no provider exists: nothing can be processed, so nothing is received (a message must not be consumed or its receive count spent). */
    public boolean ready() {
        try {
            return provider.getIfAvailable() != null;
        } catch (RuntimeException | LinkageError e) {
            return false;
        }
    }

    /** One long poll and the handling of what it returned. Returns the number of messages received. Queue errors propagate to the caller's loop. */
    public int pollOnce() {
        if (!ready()) return 0;
        List<ExplanationQueue.Message> messages = queue.receive(batch, waitSeconds);
        for (ExplanationQueue.Message m : messages) {
            if (handle(m) == Decision.ACK) acknowledge(m);
        }
        return messages.size();
    }

    /** Decides what to do with one message and does the work; the caller acknowledges on {@link Decision#ACK}. */
    public Decision handle(ExplanationQueue.Message message) {
        Optional<UUID> id = ExplanationQueue.decode(message.body());
        if (id.isEmpty()) {
            log.warn("Ignoring an invalid explanation message; it stays in the queue for the dead-letter policy.");
            return Decision.LEAVE;
        }
        try {
            ExplanationProvider configured = provider.getIfAvailable();
            if (configured == null) return Decision.LEAVE;
            IdClaim c = worker.claimById(id.get(), Instant.now(operational.clock()));
            return switch (c.found()) {
                case MISSING, FINISHED -> Decision.ACK;
                case NOT_CLAIMABLE -> Decision.LEAVE;
                case CLAIMED -> {
                    Outcome o = worker.attempt(c.claim(), configured, PayslipExplanationWorker.VIA_SQS);
                    yield o == Outcome.SUCCEEDED || o == Outcome.FALLBACK || o == Outcome.RECOVERED_FALLBACK ? Decision.ACK : Decision.LEAVE;
                }
            };
        } catch (RuntimeException | LinkageError e) {
            log.warn("Explanation message could not be processed ({}); it will be delivered again.", e.getClass().getSimpleName());
            return Decision.LEAVE;
        }
    }

    private void acknowledge(ExplanationQueue.Message m) {
        try {
            queue.delete(m.receiptHandle());
        } catch (RuntimeException e) {
            log.warn("Explanation message could not be deleted ({}); it will be delivered again and found finished.", e.getClass().getSimpleName());
        }
    }
}
