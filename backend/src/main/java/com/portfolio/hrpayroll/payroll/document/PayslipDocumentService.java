package com.portfolio.hrpayroll.payroll.document;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.common.ApiExceptions.NotFoundException;
import com.portfolio.hrpayroll.common.OperationalClock;
import com.portfolio.hrpayroll.notification.NotificationEvent;
import com.portfolio.hrpayroll.notification.NotificationService;
import com.portfolio.hrpayroll.payroll.document.GlossaryService.Glossary;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementService;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.OwnPayslipView;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Payslip document work (plan section 9, D-73 to D-76, D-80 to D-83). Payment enqueues one PENDING document and one durable
 * job per included employee in the payment transaction. A worker claims a job with {@code FOR UPDATE SKIP LOCKED} and a lease
 * (operational clock), then runs the crash-safe attempt: store a candidate (a fresh attempt token, the glossary version, the
 * business-clock issue time, the attempt-specific key and an expiry), render in memory from the immutable snapshot, write
 * durably and atomically, read the stored bytes back and verify checksum and size, and finally one conditional update makes
 * the document READY only if the candidate still matches. An overlapping or expired-lease attempt that lost simply leaves an
 * orphan file for the janitor and never touches the row. No reviewed glossary, no document.
 */
@Service
public class PayslipDocumentService {
    private static final Logger log = LoggerFactory.getLogger(PayslipDocumentService.class);
    public static final Duration LEASE = Duration.ofMinutes(5);
    static final Duration ATTEMPT_WINDOW = Duration.ofMinutes(15);
    static final Duration MAX_BACKOFF = Duration.ofHours(1);
    static final String NOT_AVAILABLE = "This payslip is not available.";

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final NotificationService notifications;
    private final GlossaryService glossaries;
    private final PayslipRenderer renderer;
    private final DocumentStore store;
    private final PayrollManagementService management;
    private final Clock businessClock;
    private final OperationalClock operational;
    private final TransactionTemplate tx;

    public PayslipDocumentService(JdbcClient jdbc, AuditService audit, NotificationService notifications, GlossaryService glossaries,
                                  PayslipRenderer renderer, DocumentStore store, PayrollManagementService management, Clock businessClock,
                                  OperationalClock operational, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.notifications = notifications;
        this.glossaries = glossaries;
        this.renderer = renderer;
        this.store = store;
        this.management = management;
        this.businessClock = businessClock;
        this.operational = operational;
        TransactionTemplate t = new TransactionTemplate(txManager);
        t.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        this.tx = t;
    }

    // ---- enqueue (inside the payment transaction)

    /** One PENDING document and one job per INCLUDED employee of the approved revision. Called in the payment transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueueForRun(UUID runId, UUID approvedRevisionId) {
        Instant created = Instant.now(businessClock);
        Instant due = Instant.now(operational.clock());
        jdbc.sql("insert into payslip_document (id, run_id, employee_id, status, created_at) "
                        + "select gen_random_uuid(), :r, x.employee_id, 'PENDING', :t from payroll_employee_result x "
                        + "where x.revision_id = :v and x.status = 'INCLUDED'")
                .param("r", runId).param("v", approvedRevisionId).param("t", Timestamp.from(created)).update();
        jdbc.sql("insert into document_job (id, job_type, subject_id, status, attempts, next_attempt_at, created_at) "
                        + "select gen_random_uuid(), 'PAYSLIP_RENDER', d.id, 'PENDING', 0, :due, :t from payslip_document d where d.run_id = :r")
                .param("r", runId).param("due", Timestamp.from(due)).param("t", Timestamp.from(created)).update();
    }

    // ---- worker

    /** {@code leaseToken} is the claim's private proof of ownership: every later change to the job must present it. */
    public record Claim(UUID jobId, UUID documentId, int attempts, UUID leaseToken) {}

    public enum Outcome { NOTHING_DUE, READY, ALREADY_READY, BLOCKED_NO_GLOSSARY, ORPHANED, LEASE_LOST, FAILED, UNRECORDED }

    /** Processes due jobs until none is due (at most {@code max}); returns how many ended in each outcome. */
    public Map<Outcome, Integer> processDue(Instant now, int max) {
        Map<Outcome, Integer> counts = new java.util.EnumMap<>(Outcome.class);
        for (int i = 0; i < max; i++) {
            Optional<Claim> claim = claim(now);
            if (claim.isEmpty()) break;
            counts.merge(attempt(claim.get(), now), 1, Integer::sum);
        }
        return counts;
    }

    public Map<Outcome, Integer> processDue() {
        return processDue(Instant.now(operational.clock()), 50);
    }

    /** Claims the next due job: not DONE, due, and not under an unexpired lease; sets a new lease and counts the attempt. */
    public Optional<Claim> claim(Instant now) {
        return tx.execute(s -> {
            Optional<Claim> c = jdbc.sql("select j.id, j.subject_id, j.attempts from document_job j where j.status = 'PENDING' "
                            + "and j.next_attempt_at <= :now and (j.lease_until is null or j.lease_until < :now) "
                            + "order by j.next_attempt_at, j.id for update skip locked limit 1")
                    .param("now", Timestamp.from(now))
                    .query((rs, n) -> new Claim(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getInt(3) + 1, UUID.randomUUID())).optional();
            c.ifPresent(cl -> jdbc.sql("update document_job set lease_until = :l, lease_token = :t, attempts = attempts + 1 where id = :j")
                    .param("l", Timestamp.from(now.plus(LEASE))).param("t", cl.leaseToken()).param("j", cl.jobId()).update());
            return c;
        });
    }

    private record Candidate(UUID token, String glossaryId, Instant issueAt, String key, UUID employeeId, UUID runId) {}

    /** One crash-safe generation attempt for a claimed job. */
    public Outcome attempt(Claim claim, Instant now) {
        String stage = "CANDIDATE";
        try {
            Outcome[] early = new Outcome[1];
            Candidate cand = tx.execute(s -> {
                if (!ownsLease(claim)) {
                    early[0] = Outcome.LEASE_LOST;
                    return null;
                }
                Object[] row = jdbc.sql("select status, run_id, employee_id from payslip_document where id = :d for update")
                        .param("d", claim.documentId())
                        .query((rs, n) -> new Object[] {rs.getString(1), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class)}).single();
                if ("READY".equals(row[0])) {
                    jdbc.sql("update document_job set status = 'DONE', lease_until = null, lease_token = null where id = :j and status = 'PENDING' and lease_token = :t")
                            .param("j", claim.jobId()).param("t", claim.leaseToken()).update();
                    early[0] = Outcome.ALREADY_READY;
                    return null;
                }
                Optional<Glossary> g = glossaries.newestReleased();
                if (g.isEmpty()) {
                    release(claim, "GLOSSARY_NOT_RELEASED");
                    early[0] = Outcome.BLOCKED_NO_GLOSSARY;
                    return null;
                }
                UUID token = UUID.randomUUID();
                String key = claim.documentId() + "/" + token + ".pdf";
                Instant issueAt = Instant.now(businessClock).truncatedTo(ChronoUnit.MICROS);
                jdbc.sql("update payslip_document set candidate_attempt_token = :t, candidate_glossary_version_id = :g, candidate_issue_at = :i, "
                                + "candidate_storage_key = :k, candidate_expires_at = :e where id = :d")
                        .param("t", token).param("g", g.get().versionId()).param("i", Timestamp.from(issueAt)).param("k", key)
                        .param("e", Timestamp.from(now.plus(ATTEMPT_WINDOW))).param("d", claim.documentId()).update();
                return new Candidate(token, g.get().versionId(), issueAt, key, (UUID) row[2], (UUID) row[1]);
            });
            if (cand == null) return early[0];

            stage = "RENDER";
            Glossary glossary = glossaries.released(cand.glossaryId()).orElseThrow(() -> new IllegalStateException("glossary no longer verifies"));
            OwnPayslipView view = management.ownPayslip(cand.employeeId(), cand.runId());
            byte[] pdf = renderer.render(view, glossary, cand.issueAt());
            String checksum = sha256(pdf);

            stage = "STORE_WRITE";
            store.write(cand.key(), pdf);

            stage = "VERIFY";
            byte[] back = store.read(cand.key());
            if (back.length != pdf.length || !sha256(back).equals(checksum)) {
                throw new IllegalStateException("read-back mismatch");
            }

            stage = "FINALIZE";
            return tx.execute(s -> finalizeCandidate(claim, cand, glossary, checksum, pdf.length, view.wageMonth()));
        } catch (Exception e) {
            log.warn("Payslip document attempt failed at {} for job {}: {}", stage, claim.jobId(), e.getClass().getSimpleName());
            return fail(claim, stage);
        }
    }

    /**
     * Locks the job row and proves, in this same transaction, that this worker still owns an unexpired lease (its token, judged
     * against the operational clock now, not the claim-time timestamp). Nothing else is written unless this holds.
     */
    private boolean ownsLease(Claim claim) {
        return jdbc.sql("select 1 from document_job where id = :j and status = 'PENDING' and lease_token = :t and lease_until > :now for update")
                .param("j", claim.jobId()).param("t", claim.leaseToken()).param("now", Timestamp.from(Instant.now(operational.clock())))
                .query(Integer.class).optional().isPresent();
    }

    private Outcome finalizeCandidate(Claim claim, Candidate c, Glossary g, String checksum, long size, String wageMonth) {
        if (!ownsLease(claim)) {
            return Outcome.LEASE_LOST; // expired or reclaimed: this worker must not complete anything
        }
        int n = jdbc.sql("update payslip_document set status = 'READY', issued_at = candidate_issue_at, checksum = :cs, size_bytes = :sz, "
                        + "storage_key = candidate_storage_key, glossary_version_id = candidate_glossary_version_id, glossary_checksum = :gc, "
                        + "retention_until = candidate_issue_at + interval '6 years' "
                        + "where id = :d and status = 'PENDING' and candidate_attempt_token = :t and candidate_glossary_version_id = :g "
                        + "and candidate_issue_at = :i and candidate_storage_key = :k")
                .param("cs", checksum).param("sz", size).param("gc", g.checksum()).param("d", claim.documentId())
                .param("t", c.token()).param("g", c.glossaryId()).param("i", Timestamp.from(c.issueAt())).param("k", c.key()).update();
        if (n == 0) {
            return Outcome.ORPHANED; // already READY or a later attempt replaced the candidate: this file is an orphan
        }
        Optional<UUID> user = jdbc.sql("select id from user_identity where employee_id = :e").param("e", c.employeeId())
                .query(UUID.class).optional();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("wageMonth", wageMonth);
        user.ifPresent(u -> notifications.create(u, null, NotificationEvent.PAYSLIP_AVAILABLE, claim.documentId(), params, claim.documentId().toString()));
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("wageMonth", wageMonth);
        summary.put("glossaryVersion", c.glossaryId());
        summary.put("sizeBytes", size);
        audit.record(Actor.system("document-worker"), "PAYSLIP_ISSUED", "PAYSLIP_DOCUMENT", claim.documentId(), summary);
        jdbc.sql("update document_job set status = 'DONE', lease_until = null, lease_token = null, last_error_code = null "
                        + "where id = :j and status = 'PENDING' and lease_token = :t")
                .param("j", claim.jobId()).param("t", claim.leaseToken()).update();
        return Outcome.READY;
    }

    /**
     * Releases the lease and schedules a bounded exponential backoff, only if this worker still owns an unexpired lease: the
     * matching token AND {@code lease_until} later than the operational clock now. The backoff counts from that same current
     * time, not from the claim time. Returns whether anything changed (false: the lease was lost or lapsed, nothing is touched).
     */
    private boolean release(Claim claim, String code) {
        Instant current = Instant.now(operational.clock());
        long seconds = Math.min(30L * (1L << Math.min(claim.attempts() - 1, 10)), MAX_BACKOFF.toSeconds());
        return jdbc.sql("update document_job set lease_until = null, lease_token = null, next_attempt_at = :n, last_error_code = :c "
                        + "where id = :j and status = 'PENDING' and lease_token = :t and lease_until > :now")
                .param("n", Timestamp.from(current.plusSeconds(seconds))).param("c", code).param("j", claim.jobId())
                .param("t", claim.leaseToken()).param("now", Timestamp.from(current)).update() == 1;
    }

    /** FAILED only when the failure was actually recorded; LEASE_LOST when the guarded update changed nothing. */
    private Outcome fail(Claim claim, String code) {
        try {
            Boolean recorded = tx.execute(s -> release(claim, code));
            return Boolean.TRUE.equals(recorded) ? Outcome.FAILED : Outcome.LEASE_LOST;
        } catch (RuntimeException e) {
            log.error("Could not record the failure of job {}; its lease will expire.", claim.jobId());
            return Outcome.UNRECORDED;
        }
    }

    // ---- janitor

    /** Deletes only orphaned files older than {@code minAge}; never a READY key, an unexpired candidate or a leased job's file. */
    public int sweepOrphans(Instant now, Duration minAge) throws java.io.IOException {
        int deleted = 0;
        for (DocumentStore.StoredFile f : store.list()) {
            if (f.lastModified().isAfter(now.minus(minAge))) continue;
            String documentId = f.key().substring(0, 36);
            boolean referenced = Boolean.TRUE.equals(jdbc.sql("select exists (select 1 from payslip_document d where d.storage_key = :k "
                            + "or (d.candidate_storage_key = :k and d.candidate_expires_at > :now)) "
                            + "or exists (select 1 from document_job j join payslip_document d2 on d2.id = j.subject_id "
                            + "where d2.id::text = :doc and j.lease_until is not null and j.lease_until > :now)")
                    .param("k", f.key()).param("now", Timestamp.from(now)).param("doc", documentId).query(Boolean.class).single());
            if (!referenced) {
                store.delete(f.key());
                deleted++;
            }
        }
        return deleted;
    }

    // ---- download

    public record Download(byte[] bytes, String wageMonth) {}

    /** The caller's own Paid payslip PDF; anything else is the same neutral 404 as an unknown id. */
    @Transactional
    public Download download(UUID employeeId, UUID runId, Actor actor) {
        Object[] d = jdbc.sql("select d.id, d.status, d.storage_key, d.checksum, r.wage_month from payslip_document d "
                        + "join payroll_run r on r.id = d.run_id where d.run_id = :r and d.employee_id = :e and r.status = 'PAID'")
                .param("r", runId).param("e", employeeId)
                .query((rs, n) -> new Object[] {rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4),
                        java.time.YearMonth.from(rs.getObject(5, java.time.LocalDate.class)).toString()})
                .optional().orElseThrow(() -> new NotFoundException(NOT_AVAILABLE));
        if (!"READY".equals(d[1])) {
            throw new ConflictException("Your payslip document is still being prepared. Try again later.");
        }
        byte[] bytes;
        try {
            bytes = store.read((String) d[2]);
        } catch (java.io.IOException e) {
            throw new ConflictException("Your payslip document cannot be read right now. Contact payroll.");
        }
        if (!sha256(bytes).equals(d[3])) {
            log.error("Stored payslip {} failed its integrity check.", d[0]);
            throw new ConflictException("Your payslip document failed its integrity check. Contact payroll.");
        }
        int first = jdbc.sql("update payslip_document set first_viewed_at = :t where id = :d and first_viewed_at is null")
                .param("t", Timestamp.from(Instant.now(businessClock))).param("d", d[0]).update();
        if (first == 1) {
            audit.record(actor, "PAYSLIP_FIRST_VIEWED", "PAYSLIP_DOCUMENT", (UUID) d[0], Map.of("wageMonth", d[4]));
        }
        return new Download(bytes, (String) d[4]);
    }

    static String sha256(byte[] bytes) {
        try {
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
