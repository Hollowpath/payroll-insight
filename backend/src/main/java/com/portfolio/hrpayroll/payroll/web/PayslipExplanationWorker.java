package com.portfolio.hrpayroll.payroll.web;

import com.portfolio.hrpayroll.common.OperationalClock;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.Choice;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.FailureCategory;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.Suggestion;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.OwnPayslipView;
import com.portfolio.hrpayroll.payroll.web.PayslipExplanationService.Fact;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Processes queued "Explain my pay" records. The lease works as it does for payslip documents: a claim takes the row with
 * {@code FOR UPDATE SKIP LOCKED} and sets a lease and a private token, and every later change must present that token while the lease is
 * unexpired by the operational clock.
 *
 * <p>An attempt has three steps. (1) In one short transaction, under the lease, the attempt marker is persisted. (2) With no transaction
 * open, the provider is asked once. (3) In a second short transaction, under the same lease, the result is finalized: validated choices when
 * accepted, otherwise the saved-breakdown fallback. A worker that finds a marker but no result (an earlier worker died or lost its lease
 * somewhere after step 1) finishes the record with the fallback and never asks a provider again: one provider call per record, ever.
 */
@Service
public class PayslipExplanationWorker {
    private static final Logger log = LoggerFactory.getLogger(PayslipExplanationWorker.class);
    /** Longer than the provider's own bound (8 s by default) so a healthy attempt always finishes inside its lease. */
    static final Duration LEASE = Duration.ofMinutes(2);
    static final Duration MAX_BACKOFF = Duration.ofMinutes(10);
    /** Attempts that fail before any provider was asked (a database error) are retried this often, then the record falls back. */
    static final int MAX_PRE_MARKER_ATTEMPTS = 5;

    /** {@code leaseToken} is the claim's private proof of ownership. */
    public record Claim(UUID id, UUID runId, UUID employeeId, int attempts, UUID leaseToken) {}

    public enum Outcome { NOTHING_DUE, SUCCEEDED, FALLBACK, RECOVERED_FALLBACK, LEASE_LOST, RETRY_LATER, UNRECORDED }

    private final JdbcClient jdbc;
    private final PayslipExplanationService explanations;
    private final PayrollManagementService management;
    private final ObjectProvider<ExplanationProvider> provider;
    private final OperationalClock operational;
    private final TransactionTemplate tx;

    public PayslipExplanationWorker(JdbcClient jdbc, PayslipExplanationService explanations, PayrollManagementService management,
                                    ObjectProvider<ExplanationProvider> provider, OperationalClock operational, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.explanations = explanations;
        this.management = management;
        this.provider = provider;
        this.operational = operational;
        TransactionTemplate t = new TransactionTemplate(txManager);
        t.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        this.tx = t;
    }

    /** Processes due records until none is due (at most {@code max}). Without a provider nothing is claimed. */
    public Map<Outcome, Integer> processDue(Instant now, int max) {
        Map<Outcome, Integer> counts = new EnumMap<>(Outcome.class);
        for (int i = 0; i < max; i++) {
            ExplanationProvider configured = provider.getIfAvailable();
            if (configured == null) break;
            Optional<Claim> claim = claim(now);
            if (claim.isEmpty()) break;
            counts.merge(attempt(claim.get(), configured), 1, Integer::sum);
        }
        return counts;
    }

    public Map<Outcome, Integer> processDue() {
        return processDue(Instant.now(operational.clock()), 20);
    }

    /** Claims the next due record: still QUEUED, due, and not under an unexpired lease; sets a new lease and counts the attempt. */
    public Optional<Claim> claim(Instant now) {
        return tx.execute(s -> {
            Optional<Claim> c = jdbc.sql("select id, run_id, employee_id, attempts from payslip_explanation where status = 'QUEUED' "
                            + "and next_attempt_at <= :now and (lease_until is null or lease_until < :now) "
                            + "order by next_attempt_at, id for update skip locked limit 1")
                    .param("now", Timestamp.from(now))
                    .query((rs, n) -> new Claim(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                            rs.getInt(4) + 1, UUID.randomUUID())).optional();
            c.ifPresent(cl -> jdbc.sql("update payslip_explanation set lease_until = :l, lease_token = :t, attempts = attempts + 1 where id = :i")
                    .param("l", Timestamp.from(now.plus(LEASE))).param("t", cl.leaseToken()).param("i", cl.id()).update());
            return c;
        });
    }

    private enum Step { ASK, RECOVERED, EXHAUSTED, LEASE_LOST }

    /** One attempt for a claimed record. Never throws: a failure is recorded, or the lease simply expires and the record is recovered. */
    public Outcome attempt(Claim claim, ExplanationProvider configured) {
        Step step;
        try {
            step = tx.execute(s -> mark(claim, configured));
        } catch (RuntimeException e) {
            log.warn("Explanation attempt could not be prepared for record {}: {}", claim.id(), e.getClass().getSimpleName());
            return retryLater(claim, "DB_ERROR");
        }
        switch (step) {
            case LEASE_LOST:
                return Outcome.LEASE_LOST;
            case RECOVERED:
                return Outcome.RECOVERED_FALLBACK;
            case EXHAUSTED:
                return Outcome.FALLBACK;
            default:
                break;
        }
        // The marker is committed. From here the provider may be asked exactly once; nothing below can cause a second call.
        Suggestion suggestion = null;
        List<Choice> accepted = null;
        String errorCode = null;
        try {
            OwnPayslipView p = management.ownPayslip(claim.employeeId(), claim.runId());
            Map<String, Fact> facts = PayslipExplanationService.facts(p);
            try {
                suggestion = configured.suggest(PayslipExplanationService.input(p, facts));
            } catch (Exception | LinkageError e) {
                log.warn("Explanation provider failed ({}); using the saved breakdown.", PayslipExplanationService.describe(e));   // a fixed category only
                errorCode = category(e);
            }
            if (errorCode == null) {
                accepted = explanations.validate(suggestion, facts);
                if (accepted == null) {
                    log.warn("Explanation provider failed ({}); using the saved breakdown.", "category=" + FailureCategory.REJECTED_EVIDENCE);
                    errorCode = FailureCategory.REJECTED_EVIDENCE.name();
                }
            }
        } catch (RuntimeException e) {
            log.warn("Explanation could not be prepared for record {}: {}", claim.id(), e.getClass().getSimpleName());
            errorCode = "PAYSLIP_UNREADABLE";
        }
        try {
            final List<Choice> choices = accepted;
            final String code = errorCode;
            Outcome o = tx.execute(s -> finalizeRecord(claim, choices == null ? null : explanations.toJson(choices),
                    choices == null ? configured.fallbackLabel() : configured.acceptedLabel(), code));
            return o;
        } catch (RuntimeException e) {
            log.error("Could not record the result of explanation {}; its lease will expire and it will finish as the saved breakdown.", claim.id());
            return Outcome.UNRECORDED;
        }
    }

    /**
     * Step 1, inside a transaction: locks the record and proves this worker still owns an unexpired lease. A record that already carries a
     * marker was asked about before and has no result: it is finished here as the fallback, so the provider is not called again.
     */
    private Step mark(Claim claim, ExplanationProvider configured) {
        Instant current = Instant.now(operational.clock());
        Object[] row = jdbc.sql("select attempt_marked_at is not null from payslip_explanation where id = :i and status = 'QUEUED' "
                        + "and lease_token = :t and lease_until > :now for update")
                .param("i", claim.id()).param("t", claim.leaseToken()).param("now", Timestamp.from(current))
                .query((rs, n) -> new Object[] {rs.getBoolean(1)}).optional().orElse(null);
        if (row == null) return Step.LEASE_LOST;
        if ((Boolean) row[0]) {
            finalizeRecord(claim, null, configured.fallbackLabel(), "ATTEMPT_UNFINISHED");
            return Step.RECOVERED;
        }
        if (claim.attempts() > MAX_PRE_MARKER_ATTEMPTS) {
            finalizeRecord(claim, null, configured.fallbackLabel(), "RETRIES_EXHAUSTED");
            return Step.EXHAUSTED;
        }
        jdbc.sql("update payslip_explanation set attempt_marked_at = :n where id = :i and lease_token = :t")
                .param("n", Timestamp.from(current)).param("i", claim.id()).param("t", claim.leaseToken()).update();
        return Step.ASK;
    }

    /** Step 3, inside a transaction, only while this worker still owns an unexpired lease. {@code choicesJson} null means the fallback. */
    private Outcome finalizeRecord(Claim claim, String choicesJson, String label, String errorCode) {
        Instant current = Instant.now(operational.clock());
        boolean owns = jdbc.sql("select 1 from payslip_explanation where id = :i and status = 'QUEUED' and lease_token = :t and lease_until > :now for update")
                .param("i", claim.id()).param("t", claim.leaseToken()).param("now", Timestamp.from(current)).query(Integer.class).optional().isPresent();
        if (!owns) return Outcome.LEASE_LOST;
        boolean success = choicesJson != null;
        jdbc.sql("update payslip_explanation set status = :s, result_choices = cast(:c as jsonb), result_label = :l, completed_at = :n, "
                        + "lease_until = null, lease_token = null, last_error_code = :e where id = :i and status = 'QUEUED' and lease_token = :t")
                .param("s", success ? PayslipExplanationService.SUCCEEDED : PayslipExplanationService.FALLBACK).param("c", choicesJson)
                .param("l", label).param("n", Timestamp.from(current)).param("e", errorCode).param("i", claim.id()).param("t", claim.leaseToken()).update();
        return success ? Outcome.SUCCEEDED : Outcome.FALLBACK;
    }

    /** Releases the lease with a bounded backoff, only while this worker still owns it (nothing was asked of a provider yet). */
    private Outcome retryLater(Claim claim, String code) {
        try {
            Instant current = Instant.now(operational.clock());
            long seconds = Math.min(30L * (1L << Math.min(claim.attempts() - 1, 10)), MAX_BACKOFF.toSeconds());
            Integer n = tx.execute(s -> jdbc.sql("update payslip_explanation set lease_until = null, lease_token = null, next_attempt_at = :n, last_error_code = :c "
                            + "where id = :i and status = 'QUEUED' and lease_token = :t and lease_until > :now")
                    .param("n", Timestamp.from(current.plusSeconds(seconds))).param("c", code).param("i", claim.id())
                    .param("t", claim.leaseToken()).param("now", Timestamp.from(current)).update());
            return n != null && n == 1 ? Outcome.RETRY_LATER : Outcome.LEASE_LOST;
        } catch (RuntimeException e) {
            log.error("Could not release explanation {}; its lease will expire.", claim.id());
            return Outcome.UNRECORDED;
        }
    }

    private static String category(Throwable e) {
        return e instanceof ExplanationProvider.ProviderException pe ? pe.category().name() : FailureCategory.UNCLASSIFIED.name();
    }
}
