package com.portfolio.hrpayroll.payroll.run;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.common.ApiExceptions.NotFoundException;
import com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException;
import com.portfolio.hrpayroll.common.CompanyTime;
import com.portfolio.hrpayroll.notification.NotificationEvent;
import com.portfolio.hrpayroll.payroll.run.PayrollLifecycleViews.Check;
import com.portfolio.hrpayroll.payroll.run.PayrollLifecycleViews.ReadinessView;
import com.portfolio.hrpayroll.payroll.run.PayrollRunViews.RunActionView;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The payroll run lifecycle (plan 5.2): declarations, submit, send-back, approve, reopen and record payment. The Officer
 * submits and declares the month-end inputs; the Admin declares unsupported wage items, sends back, approves, reopens and
 * records payment (the controller and the security rules enforce the actors).
 *
 * <p>Every transition runs in one transaction in the canonical lock order (plan 5.1): the missed-window check commits on
 * its own first; then the calendar advisory lock (shared), the settings row FOR SHARE, the included employee rows
 * FOR UPDATE ascending, the month advisory lock and the run row FOR UPDATE. After the run lock the idempotency record is
 * looked up (a repeated request replays, a different hash is 409), then the preconditions are checked and the change, its
 * event row and its audit row are written together: an audit failure rolls the transition back. A refused transition is
 * audited in its own transaction ({@code PAYROLL_TRANSITION_REFUSED}). The Idempotency-Key header is required on submit,
 * send-back, approve, reopen and record-payment.
 *
 * <p>Not here: notifications for lifecycle events and payslip document jobs (Steps 11 and 12).
 */
@Service
public class PayrollLifecycleService {
    private final JdbcClient jdbc;
    private final AuditService audit;
    private final CompanyTime time;
    private final PayrollReadinessService readiness;
    private final PayrollRunService runs;
    private final IdempotencyService idempotency;
    private final MissedWindowService missedWindow;
    private final PlatformTransactionManager txManager;
    private final PayrollNotifications notifications;
    private final com.portfolio.hrpayroll.payroll.document.PayslipDocumentService documents;

    public PayrollLifecycleService(JdbcClient jdbc, AuditService audit, CompanyTime time, PayrollReadinessService readiness,
                                   PayrollRunService runs, IdempotencyService idempotency, MissedWindowService missedWindow,
                                   PlatformTransactionManager txManager, PayrollNotifications notifications,
                                   com.portfolio.hrpayroll.payroll.document.PayslipDocumentService documents) {
        this.notifications = notifications;
        this.documents = documents;
        this.jdbc = jdbc;
        this.audit = audit;
        this.time = time;
        this.readiness = readiness;
        this.runs = runs;
        this.idempotency = idempotency;
        this.missedWindow = missedWindow;
        this.txManager = txManager;
    }

    record Locked(UUID id, String status, long version, UUID currentRevisionId, UUID approvedRevisionId, LocalDate intended,
                  String blockedReason, OffsetDateTime approvedAt) {}

    // ---- reads

    @Transactional(readOnly = true)
    public ReadinessView readiness(String monthText) {
        return readiness.evaluate(PayrollRunService.month(monthText));
    }

    // ---- declarations

    @Transactional
    public PayrollLifecycleViews.DeclarationView declare(String monthText, String kind, UUID userId, String role, Actor actor) {
        YearMonth month = PayrollRunService.month(monthText);
        missedWindow.check(List.of(month));
        Locked run = lock(month);
        try {
            if (run.status().equals("BLOCKED_UNSUPPORTED")) {
                throw new ConflictException(run.blockedReason());
            }
            if (!run.status().equals("DRAFT") || run.currentRevisionId() == null) {
                throw new ConflictException("A declaration is made for the current revision of a DRAFT run; the run is "
                        + run.status() + (run.currentRevisionId() == null ? " and has no calculated revision." : "."));
            }
            Instant now = time.now();
            try {
                jdbc.sql("insert into payroll_month_declaration (id, run_id, revision_id, kind, declared_role, declared_by, declared_at) "
                                + "values (:id, :r, :v, :k, :role, :u, :t)")
                        .param("id", UUID.randomUUID()).param("r", run.id()).param("v", run.currentRevisionId()).param("k", kind)
                        .param("role", role).param("u", userId).param("t", Timestamp.from(now)).update();
            } catch (DataIntegrityViolationException e) {
                throw new ConflictException("This declaration was already made for the current revision.");
            }
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("wageMonth", month.toString());
            summary.put("kind", kind);
            summary.put("revisionId", run.currentRevisionId().toString());
            audit.record(actor, "DECLARATION_RECORDED", "PAYROLL_RUN", run.id(), summary);
            return new PayrollLifecycleViews.DeclarationView(kind, role, run.currentRevisionId(), now);
        } catch (ConflictException e) {
            refuse(actor, "DECLARE_" + kind, month, run.id(), e.getMessage());
            throw e;
        }
    }

    // ---- transitions

    @Transactional
    public RunActionView submit(String monthText, UUID userId, Actor actor, String key) {
        return transition(monthText, "SUBMIT", userId, actor, key, "SUBMIT|", (month, run) -> {
            requireStatus(run, "DRAFT");
            ReadinessView r = readiness.evaluate(month);
            if (!r.ready()) {
                Map<String, String> failing = new LinkedHashMap<>();
                for (Check c : r.checks()) {
                    if (!c.ok()) failing.put(c.code(), c.message());
                }
                throw new ConflictException("The " + month + " run is not ready to submit: " + String.join(", ", failing.keySet()) + ".", failing);
            }
            Instant now = time.now();
            update(run, "status = 'SUBMITTED', submitted_by = :u, submitted_at = :t", Map.of("u", userId, "t", Timestamp.from(now)));
            UUID ev = PayrollLocks.event(jdbc, now, run.id(), "SUBMITTED", "DRAFT", "SUBMITTED", userId, null, run.currentRevisionId());
            auditTransition(actor, "PAYROLL_SUBMITTED", month, run, "DRAFT", "SUBMITTED", null);
            notifications.submitted(month, run.id(), ev, userId);
        });
    }

    @Transactional
    public RunActionView sendBack(String monthText, String reason, UUID userId, Actor actor, String key) {
        String why = reason(reason);
        return transition(monthText, "SEND_BACK", userId, actor, key, "SEND_BACK|" + why + "|", (month, run) -> {
            requireStatus(run, "SUBMITTED");
            requireWindowOpen(month);
            Instant now = time.now();
            update(run, "status = 'DRAFT', submitted_by = null, submitted_at = null", Map.of());
            UUID ev = PayrollLocks.event(jdbc, now, run.id(), "SENT_BACK", "SUBMITTED", "DRAFT", userId, why, run.currentRevisionId());
            auditTransition(actor, "PAYROLL_SENT_BACK", month, run, "SUBMITTED", "DRAFT", why);
            notifications.toOfficer(NotificationEvent.PAYROLL_SENT_BACK, month, run.id(), ev, userId);
        });
    }

    @Transactional
    @SuppressWarnings("unchecked")
    public RunActionView approve(String monthText, Integer reviewedRevisionNo, UUID userId, Actor actor, String key) {
        if (reviewedRevisionNo == null) {
            throw new ValidationFailedException("reviewedRevisionNo", "State the revision number you reviewed.");
        }
        return transition(monthText, "APPROVE", userId, actor, key, "APPROVE|" + reviewedRevisionNo + "|", (month, run) -> {
            requireStatus(run, "SUBMITTED");
            requireWindowOpen(month);
            Object[] rev = jdbc.sql("select revision_no, source_fingerprint, payload_checksum, canonical_payload from payroll_revision where id = :v")
                    .param("v", run.currentRevisionId())
                    .query((rs, n) -> new Object[] {rs.getInt(1), rs.getString(2), rs.getString(3), rs.getString(4)}).single();
            if (!reviewedRevisionNo.equals(rev[0])) {
                throw new ConflictException("The revision you reviewed (" + reviewedRevisionNo + ") is not the current one (" + rev[0] + ").");
            }
            String fresh = runs.currentSourceFingerprint(month.toString());
            if (!fresh.equals(rev[1])) {
                throw new ConflictException("An input changed since revision " + rev[0] + " was calculated: it is stale and cannot be approved. "
                        + "Send the run back and recalculate.");
            }
            Instant now = time.now();
            Map<String, Object> payload = (Map<String, Object>) CanonicalJson.parse((String) rev[3]);
            Map<String, Object> source = (Map<String, Object>) payload.get("source");
            String employer = (String) ((Map<String, Object>) source.get("company")).get("employerName");
            List<WageRegisterBuilder.Declaration> decls = jdbc.sql("select kind, declared_role, declared_by, declared_at from payroll_month_declaration "
                            + "where run_id = :r and revision_id = :v order by kind")
                    .param("r", run.id()).param("v", run.currentRevisionId())
                    .query((rs, n) -> new WageRegisterBuilder.Declaration(rs.getString(1), rs.getString(2), rs.getObject(3, UUID.class),
                            rs.getObject(4, OffsetDateTime.class).toInstant())).list();
            LocalDate deadline = PayrollCutoff.registerDeadline(month);
            WageRegisterBuilder.Result built = WageRegisterBuilder.build(payload, new WageRegisterBuilder.Context(month, run.intended(), employer,
                    run.currentRevisionId(), (Integer) rev[0], (String) rev[2], (String) rev[1], decls, userId, now, deadline));
            if (!built.missing().isEmpty()) {
                throw new ConflictException("The wage-register record is incomplete, so the run cannot be approved (D-78): "
                        + String.join("; ", built.missing()) + ".");
            }
            String registerPayload = CanonicalJson.write(built.register());
            jdbc.sql("insert into wage_register_record (id, run_id, revision_id, register_payload, payload_checksum, finalized_at, deadline_date) "
                            + "values (:id, :r, :v, :p, :c, :t, :d)")
                    .param("id", UUID.randomUUID()).param("r", run.id()).param("v", run.currentRevisionId()).param("p", registerPayload)
                    .param("c", IdempotencyService.hash(registerPayload)).param("t", Timestamp.from(now)).param("d", deadline).update();
            update(run, "status = 'APPROVED', approved_revision_id = current_revision_id, approved_by = :u, approved_at = :t",
                    Map.of("u", userId, "t", Timestamp.from(now)));
            UUID ev = PayrollLocks.event(jdbc, now, run.id(), "APPROVED", "SUBMITTED", "APPROVED", userId, null, run.currentRevisionId());
            auditTransition(actor, "PAYROLL_APPROVED", month, run, "SUBMITTED", "APPROVED", null);
            notifications.toOfficer(NotificationEvent.PAYROLL_APPROVED, month, run.id(), ev, userId);
        });
    }

    @Transactional
    public RunActionView reopen(String monthText, String reason, UUID userId, Actor actor, String key) {
        String why = reason(reason);
        return transition(monthText, "REOPEN", userId, actor, key, "REOPEN|" + why + "|", (month, run) -> {
            requireStatus(run, "APPROVED");
            requireWindowOpen(month);
            Instant now = time.now();
            // The approval is withdrawn completely: the active register record and the approved revision are both superseded
            // (kept, never edited), and the run has no current revision. It cannot be resubmitted until a new revision is
            // calculated and both declarations, which bind to a revision, are made again.
            jdbc.sql("update wage_register_record set superseded_at = :t where run_id = :r and superseded_at is null")
                    .param("t", Timestamp.from(now)).param("r", run.id()).update();
            jdbc.sql("update payroll_revision set superseded_at = :t where run_id = :r and superseded_at is null")
                    .param("t", Timestamp.from(now)).param("r", run.id()).update();
            update(run, "status = 'DRAFT', approved_revision_id = null, approved_by = null, approved_at = null, "
                    + "current_revision_id = null, submitted_by = null, submitted_at = null", Map.of());
            UUID ev = PayrollLocks.event(jdbc, now, run.id(), "REOPENED", "APPROVED", "DRAFT", userId, why, run.approvedRevisionId());
            auditTransition(actor, "PAYROLL_REOPENED", month, run, "APPROVED", "DRAFT", why);
            notifications.toOfficer(NotificationEvent.PAYROLL_REOPENED, month, run.id(), ev, userId);
        });
    }

    @Transactional
    public RunActionView recordPayment(String monthText, LocalDate actualPaymentDate, String reference, UUID userId, Actor actor, String key) {
        Map<String, String> errors = new LinkedHashMap<>();
        if (actualPaymentDate == null) {
            errors.put("actualPaymentDate", "The actual payment date is required.");
        }
        String ref = reference == null || reference.isBlank() ? null : reference.trim();
        if (ref != null && ref.length() > 60) {
            errors.put("reference", "Use at most 60 characters.");
        }
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }
        return transition(monthText, "RECORD_PAYMENT", userId, actor, key, "PAY|" + actualPaymentDate + "|" + ref + "|", (month, run) -> {
            requireStatus(run, "APPROVED");
            requireWindowOpen(month);
            long active = jdbc.sql("select count(*) from wage_register_record where run_id = :r and superseded_at is null")
                    .param("r", run.id()).query(Long.class).single();
            if (active == 0) {
                throw new ConflictException("A run can never be Paid without a complete wage-register record (D-78).");
            }
            if (!YearMonth.from(actualPaymentDate).equals(month)) {
                throw new ConflictException("The actual payment date " + actualPaymentDate + " must fall within the wage month " + month + " (D-56).");
            }
            Instant now = time.now();
            LocalDate today = now.atZone(PayrollCutoff.ZONE).toLocalDate();
            if (actualPaymentDate.isAfter(today)) {
                throw new ConflictException("The actual payment date cannot be in the future.");
            }
            LocalDate approvedOn = run.approvedAt().toInstant().atZone(PayrollCutoff.ZONE).toLocalDate();
            if (actualPaymentDate.isBefore(approvedOn)) {
                throw new ConflictException("The actual payment date cannot be backdated to before the approval date " + approvedOn + " (D-81).");
            }
            jdbc.sql("insert into payment_record (id, run_id, actual_payment_date, reference, recorded_by, recorded_at) "
                            + "values (:id, :r, :d, :ref, :u, :t)")
                    .param("id", UUID.randomUUID()).param("r", run.id()).param("d", actualPaymentDate)
                    .param("ref", ref, java.sql.Types.VARCHAR).param("u", userId).param("t", Timestamp.from(now)).update();
            update(run, "status = 'PAID', paid_at = :t", Map.of("t", Timestamp.from(now)));
            UUID ev = PayrollLocks.event(jdbc, now, run.id(), "PAID", "APPROVED", "PAID", userId, null, run.approvedRevisionId());
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("actualPaymentDate", actualPaymentDate.toString());
            auditTransition(actor, "PAYROLL_PAID", month, run, "APPROVED", "PAID", null, extra);
            notifications.toOfficer(NotificationEvent.PAYROLL_PAID, month, run.id(), ev, userId);
            // The payslip documents are queued in this same transaction: a Paid run always has its document work (D-73, D-78).
            documents.enqueueForRun(run.id(), run.approvedRevisionId());
        });
    }

    // ---- shared machinery

    @FunctionalInterface
    private interface Body {
        void run(YearMonth month, Locked run);
    }

    /** The common transaction shape: key, missed-window, canonical locks, idempotent replay, preconditions, change. */
    private RunActionView transition(String monthText, String action, UUID userId, Actor actor, String key, String hashPrefix, Body body) {
        YearMonth month = PayrollRunService.month(monthText);
        if (key == null || key.isBlank()) {
            throw new ValidationFailedException("Idempotency-Key", "The Idempotency-Key header is required.");
        }
        String k = IdempotencyService.validKey(key);
        missedWindow.check(List.of(month));
        Locked run = lock(month);
        try {
            String scope = "PAYROLL_" + action + ":" + month;
            String requestHash = IdempotencyService.hash(hashPrefix + month);
            Optional<IdempotencyService.Stored> replay = idempotency.replay(userId, scope, k, requestHash);
            if (replay.isPresent()) {
                return idempotency.read(replay.get(), RunActionView.class);
            }
            if (run.status().equals("BLOCKED_UNSUPPORTED")) {
                throw new ConflictException(run.blockedReason());
            }
            body.run(month, run);
            RunActionView view = new RunActionView(runs.runView(run.id()), revisionNo(run.id()), checksum(run.id()));
            idempotency.store(userId, scope, k, requestHash, 200, view);
            return view;
        } catch (ConflictException e) {
            refuse(actor, action, month, run.id(), e.getMessage());
            throw e;
        }
    }

    private Locked lock(YearMonth month) {
        PayrollLocks.lockCalendarShared(jdbc);
        if (jdbc.sql("select employer_name from company_payroll_settings where id = 1 for share").query(String.class).optional().isEmpty()) {
            throw new ConflictException("The company payroll settings are not recorded (employer name and jurisdiction).");
        }
        jdbc.sql(PayrollRunService.EMPLOYEES_SQL + " for update").param("f", month.atDay(1)).param("l", month.atEndOfMonth())
                .query((rs, n) -> rs.getObject(1, UUID.class)).list();
        PayrollLocks.lockMonths(jdbc, List.of(month));
        return jdbc.sql("select id, status, version, current_revision_id, approved_revision_id, intended_payment_date, blocked_reason, approved_at "
                        + "from payroll_run where wage_month = :m for update").param("m", month.atDay(1))
                .query((rs, n) -> new Locked(rs.getObject(1, UUID.class), rs.getString(2), rs.getLong(3), rs.getObject(4, UUID.class),
                        rs.getObject(5, UUID.class), rs.getObject(6, LocalDate.class), rs.getString(7), rs.getObject(8, OffsetDateTime.class)))
                .optional().orElseThrow(() -> new NotFoundException("There is no payroll run for " + month + "."));
    }

    private static void requireStatus(Locked run, String expected) {
        if (!run.status().equals(expected)) {
            throw new ConflictException("The run is " + run.status() + "; this action needs " + expected + ".");
        }
    }

    private void requireWindowOpen(YearMonth month) {
        if (!PayrollCutoff.windowOpen(month, time.now())) {
            throw new ConflictException(MissedWindowService.remediationMessage(month));
        }
    }

    private static String reason(String reason) {
        String r = reason == null ? "" : reason.trim();
        if (r.isEmpty() || r.length() > 300) {
            throw new ValidationFailedException("reason", "A reason of 1 to 300 characters is required.");
        }
        return r;
    }

    private void update(Locked run, String assignments, Map<String, Object> params) {
        var spec = jdbc.sql("update payroll_run set " + assignments + ", version = version + 1 where id = :id and version = :v")
                .param("id", run.id()).param("v", run.version());
        for (Map.Entry<String, Object> e : params.entrySet()) {
            spec = spec.param(e.getKey(), e.getValue());
        }
        if (spec.update() != 1) {
            throw new ConflictException("The run changed while the action was being processed. Refresh and try again.");
        }
    }

    private Integer revisionNo(UUID runId) {
        return jdbc.sql("select v.revision_no from payroll_run r join payroll_revision v on v.id = r.current_revision_id where r.id = :id")
                .param("id", runId).query(Integer.class).optional().orElse(null);
    }

    private String checksum(UUID runId) {
        return jdbc.sql("select v.payload_checksum from payroll_run r join payroll_revision v on v.id = r.current_revision_id where r.id = :id")
                .param("id", runId).query(String.class).optional().orElse(null);
    }

    private void auditTransition(Actor actor, String action, YearMonth month, Locked run, String from, String to, String reason) {
        auditTransition(actor, action, month, run, from, to, reason, Map.of());
    }

    private void auditTransition(Actor actor, String action, YearMonth month, Locked run, String from, String to, String reason,
                                 Map<String, Object> extra) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("wageMonth", month.toString());
        summary.put("from", from);
        summary.put("to", to);
        if (run.currentRevisionId() != null) summary.put("revisionId", run.currentRevisionId().toString());
        if (reason != null) summary.put("reason", reason);
        summary.putAll(extra);
        audit.record(actor, action, "PAYROLL_RUN", run.id(), summary);
    }

    /** A refused transition is audited in its own transaction so the record survives the rollback of the attempt. */
    private void refuse(Actor actor, String action, YearMonth month, UUID runId, String why) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.executeWithoutResult(s -> {
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("action", action);
            summary.put("wageMonth", month.toString());
            summary.put("refusedBecause", why == null ? "" : (why.length() > 280 ? why.substring(0, 280) : why));
            audit.record(actor, "PAYROLL_TRANSITION_REFUSED", "PAYROLL_RUN", runId, summary);
        });
    }
}
