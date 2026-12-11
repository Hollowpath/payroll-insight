package com.portfolio.hrpayroll.payroll.web;

import com.portfolio.hrpayroll.common.OperationalClock;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.Choice;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.FailureCategory;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.Suggestion;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.OwnPayslipView;
import com.portfolio.hrpayroll.payroll.web.PayslipExplanationService.Fact;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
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
    /** Shown with the saved breakdown when the shared daily provider cap was already used up: no provider was asked and nothing is retried. */
    public static final String DAILY_LIMIT_LABEL = "Saved breakdown — the daily limit for provider-assisted explanations was reached, so no provider was asked.";
    public static final String DAILY_LIMIT_CODE = "DAILY_LIMIT";

    /** {@code leaseToken} is the claim's private proof of ownership. */
    public record Claim(UUID id, UUID runId, UUID employeeId, int attempts, UUID leaseToken) {}

    public enum Outcome { NOTHING_DUE, SUCCEEDED, FALLBACK, RECOVERED_FALLBACK, LEASE_LOST, RETRY_LATER, UNRECORDED }

    /** Which path finished a record (stored as {@code processed_via}). */
    public static final String VIA_POLL = "POLL";
    public static final String VIA_SQS = "SQS";

    /** What a claim by id found. Only {@code CLAIMED} carries a claim; the others tell the SQS consumer whether the message may be acknowledged. */
    public enum Found { CLAIMED, MISSING, FINISHED, NOT_CLAIMABLE }

    public record IdClaim(Found found, Claim claim) {}

    private final JdbcClient jdbc;
    private final PayslipExplanationService explanations;
    private final PayrollManagementService management;
    private final ObjectProvider<ExplanationProvider> provider;
    private final OperationalClock operational;
    private final TransactionTemplate tx;
    private final ExplanationMetrics metrics;
    /** {@code created_at} is stamped by the business clock, so elapsed time is measured on that same clock (never mixed with the operational one). */
    private final Clock businessClock;
    /** Provider attempts allowed per UTC day, shared by every worker and both delivery paths (the budget lives in PostgreSQL). Below 1 means none. */
    private final int dailyAttemptCap;

    public PayslipExplanationWorker(JdbcClient jdbc, PayslipExplanationService explanations, PayrollManagementService management,
                                    ObjectProvider<ExplanationProvider> provider, OperationalClock operational, PlatformTransactionManager txManager,
                                    ExplanationMetrics metrics, Clock businessClock,
                                    @Value("${hrpayroll.explanation.bedrock.daily-attempt-cap:10}") int dailyAttemptCap) {
        this.dailyAttemptCap = Math.max(0, dailyAttemptCap);
        this.jdbc = jdbc;
        this.explanations = explanations;
        this.management = management;
        this.provider = provider;
        this.operational = operational;
        this.metrics = metrics;
        this.businessClock = businessClock;
        TransactionTemplate t = new TransactionTemplate(txManager);
        t.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        this.tx = t;
    }

    /** The configured shared cap of provider attempts per UTC day. */
    public int dailyAttemptCap() {
        return dailyAttemptCap;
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
        return tx.execute(s -> claimWhere(now, null));
    }

    /**
     * Claims one specific record under exactly the rules of {@link #claim}: still QUEUED, due, and not under an unexpired lease (an expired lease
     * is claimable). When it cannot be claimed it says why, so the SQS consumer knows whether the message may be acknowledged: a missing or
     * finished record needs no more work; a leased or not-yet-due one still does.
     */
    public IdClaim claimById(UUID id, Instant now) {
        IdClaim r = tx.execute(s -> {
            Optional<Claim> c = claimWhere(now, id);
            if (c.isPresent()) return new IdClaim(Found.CLAIMED, c.get());
            Optional<String> status = jdbc.sql("select status from payslip_explanation where id = :i").param("i", id).query(String.class).optional();
            if (status.isEmpty()) return new IdClaim(Found.MISSING, null);
            return new IdClaim("QUEUED".equals(status.get()) ? Found.NOT_CLAIMABLE : Found.FINISHED, null);
        });
        return r;
    }

    /** The one claim statement, for the poller ({@code id == null}: the next due record) and for a claim by id. Runs inside the caller's transaction. */
    private Optional<Claim> claimWhere(Instant now, UUID id) {
        String sql = "select id, run_id, employee_id, attempts from payslip_explanation where status = 'QUEUED' "
                + "and next_attempt_at <= :now and (lease_until is null or lease_until < :now) " + (id == null ? "" : "and id = :id ")
                + "order by next_attempt_at, id for update skip locked limit 1";
        JdbcClient.StatementSpec spec = jdbc.sql(sql).param("now", Timestamp.from(now));
        if (id != null) spec = spec.param("id", id);
        Optional<Claim> c = spec
                .query((rs, n) -> new Claim(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                        rs.getInt(4) + 1, UUID.randomUUID())).optional();
        c.ifPresent(cl -> jdbc.sql("update payslip_explanation set lease_until = :l, lease_token = :t, attempts = attempts + 1 where id = :i")
                .param("l", Timestamp.from(now.plus(LEASE))).param("t", cl.leaseToken()).param("i", cl.id()).update());
        return c;
    }

    private enum Step { ASK, RECOVERED, EXHAUSTED, BUDGET_EXHAUSTED, LEASE_LOST }

    /** Filled inside the result transaction with the time since queueing; read only after that transaction committed. */
    private static final class Elapsed {
        Duration sinceQueued;
    }

    /** One attempt for a claimed record. Never throws: a failure is recorded, or the lease simply expires and the record is recovered. */
    public Outcome attempt(Claim claim, ExplanationProvider configured) {
        return attempt(claim, configured, VIA_POLL);
    }

    /** As {@link #attempt(Claim, ExplanationProvider)}; {@code via} is recorded with the result ({@link #VIA_POLL} or {@link #VIA_SQS}). */
    public Outcome attempt(Claim claim, ExplanationProvider configured, String via) {
        Step step;
        Elapsed elapsed = new Elapsed();
        try {
            step = tx.execute(s -> mark(s, claim, configured, via, elapsed));
        } catch (RuntimeException e) {
            log.warn("Explanation attempt could not be prepared for record {}: {}", claim.id(), e.getClass().getSimpleName());
            return retryLater(claim, "DB_ERROR");
        }
        switch (step) {
            case LEASE_LOST:
                return Outcome.LEASE_LOST;
            case RECOVERED:
                timed(via, false, elapsed);
                return Outcome.RECOVERED_FALLBACK;
            case EXHAUSTED:
            case BUDGET_EXHAUSTED:
                timed(via, false, elapsed);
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
                    choices == null ? configured.fallbackLabel() : configured.acceptedLabel(), code, via, elapsed));
            if (o == Outcome.SUCCEEDED || o == Outcome.FALLBACK) timed(via, o == Outcome.SUCCEEDED, elapsed);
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
    private Step mark(TransactionStatus status, Claim claim, ExplanationProvider configured, String via, Elapsed elapsed) {
        Instant current = Instant.now(operational.clock());
        Object[] row = jdbc.sql("select attempt_marked_at is not null from payslip_explanation where id = :i and status = 'QUEUED' "
                        + "and lease_token = :t and lease_until > :now for update")
                .param("i", claim.id()).param("t", claim.leaseToken()).param("now", Timestamp.from(current))
                .query((rs, n) -> new Object[] {rs.getBoolean(1)}).optional().orElse(null);
        if (row == null) return Step.LEASE_LOST;
        if ((Boolean) row[0]) {
            return finalizeRecord(claim, null, configured.fallbackLabel(), "ATTEMPT_UNFINISHED", via, elapsed) == Outcome.LEASE_LOST
                    ? Step.LEASE_LOST : Step.RECOVERED;
        }
        if (claim.attempts() > MAX_PRE_MARKER_ATTEMPTS) {
            return finalizeRecord(claim, null, configured.fallbackLabel(), "RETRIES_EXHAUSTED", via, elapsed) == Outcome.LEASE_LOST
                    ? Step.LEASE_LOST : Step.EXHAUSTED;
        }
        // Reserve one unit of today's (UTC, operational time) shared budget in this same transaction as the marker. No unit left: no marker, no
        // provider call and no retry; the record is finished now as the saved breakdown with a label that says why.
        boolean reserved = reserveBudget(current);
        if (!reserved) {
            return finalizeRecord(claim, null, DAILY_LIMIT_LABEL, DAILY_LIMIT_CODE, via, elapsed) == Outcome.LEASE_LOST
                    ? Step.LEASE_LOST : Step.BUDGET_EXHAUSTED;
        }
        // The reservation may have waited on the day's row behind other workers, so the lease is checked again at the real current time. An
        // expired lease means another worker may own the record: undo the reservation, write no marker and let the caller ask nothing.
        Instant afterWait = Instant.now(operational.clock());
        Boolean stillOwned = jdbc.sql("select count(*) = 1 from payslip_explanation where id = :i and status = 'QUEUED' and lease_token = :t and lease_until > :now")
                .param("i", claim.id()).param("t", claim.leaseToken()).param("now", Timestamp.from(afterWait)).query(Boolean.class).single();
        if (!stillOwned) {
            status.setRollbackOnly();
            return Step.LEASE_LOST;
        }
        jdbc.sql("update payslip_explanation set attempt_marked_at = :n where id = :i and lease_token = :t")
                .param("n", Timestamp.from(afterWait)).param("i", claim.id()).param("t", claim.leaseToken()).update();
        return Step.ASK;
    }

    /**
     * Takes one unit from the UTC day's budget, atomically: the upsert's WHERE runs under the row lock, so concurrent workers cannot pass the cap.
     * Runs inside the marker transaction; the caller's rollback releases the unit together with the marker.
     */
    private boolean reserveBudget(Instant current) {
        if (dailyAttemptCap < 1) return false;
        LocalDate day = LocalDate.ofInstant(current, ZoneOffset.UTC);
        return jdbc.sql("insert into explanation_provider_budget as b (usage_day, attempts) values (:d, 1) "
                        + "on conflict (usage_day) do update set attempts = b.attempts + 1 where b.attempts < :cap returning attempts")
                .param("d", day).param("cap", dailyAttemptCap).query(Integer.class).optional().isPresent();
    }

    /** Step 3, inside a transaction, only while this worker still owns an unexpired lease. {@code choicesJson} null means the fallback. */
    private Outcome finalizeRecord(Claim claim, String choicesJson, String label, String errorCode, String via, Elapsed elapsed) {
        Instant current = Instant.now(operational.clock());
        Timestamp created = jdbc.sql("select created_at from payslip_explanation where id = :i and status = 'QUEUED' and lease_token = :t and lease_until > :now for update")
                .param("i", claim.id()).param("t", claim.leaseToken()).param("now", Timestamp.from(current)).query(Timestamp.class).optional().orElse(null);
        if (created == null) return Outcome.LEASE_LOST;
        elapsed.sinceQueued = Duration.between(created.toInstant(), Instant.now(businessClock));
        boolean success = choicesJson != null;
        jdbc.sql("update payslip_explanation set status = :s, result_choices = cast(:c as jsonb), result_label = :l, completed_at = :n, "
                        + "lease_until = null, lease_token = null, last_error_code = :e, processed_via = :v where id = :i and status = 'QUEUED' and lease_token = :t")
                .param("s", success ? PayslipExplanationService.SUCCEEDED : PayslipExplanationService.FALLBACK).param("c", choicesJson)
                .param("l", label).param("n", Timestamp.from(current)).param("e", errorCode).param("v", via).param("i", claim.id()).param("t", claim.leaseToken()).update();
        return success ? Outcome.SUCCEEDED : Outcome.FALLBACK;
    }

    /** Records the queueing-to-result time; called only after the result transaction committed. */
    private void timed(String via, boolean succeeded, Elapsed elapsed) {
        if (elapsed.sinceQueued != null) metrics.completed(via, succeeded, elapsed.sinceQueued);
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
