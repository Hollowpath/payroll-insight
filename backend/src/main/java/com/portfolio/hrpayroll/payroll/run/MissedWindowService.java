package com.portfolio.hrpayroll.payroll.run;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.CompanyTime;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.YearMonth;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Unsupported remediation for a missed payment window (D-56, D-77, D-81, D-84). Once a wage month has ended, a run that
 * is not Paid can no longer be approved, paid or have a register record created: it becomes BLOCKED_UNSUPPORTED with the
 * D-81 message, nothing is backdated, and later months stay blocked because an earlier month is not Paid. When the third
 * day after the wage period has also passed without an active wage-register record, an overdue failure is recorded once
 * ({@code register_overdue_at}). The check runs inside the caller's transaction on every guarded operation and every
 * lifecycle call, after the caller holds the month lock, and from {@link #sweepAll()} for a scheduled job. It writes only
 * state columns, an event row and an audit row, so a failed caller rolls all of it back and it is simply redone later.
 */
@Service
public class MissedWindowService {
    static final String SYSTEM = "PAYROLL";
    private final JdbcClient jdbc;
    private final AuditService audit;
    private final CompanyTime time;

    public MissedWindowService(JdbcClient jdbc, AuditService audit, CompanyTime time) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.time = time;
    }

    static String remediationMessage(YearMonth month) {
        return "The payment window for " + month + " closed before the run was Paid. Approval, payment and the wage-register "
                + "record cannot be backdated, and remediation is external and outside the first release (D-81, D-84). "
                + "Later payroll months stay blocked.";
    }

    /**
     * Runs in its own committed transaction and takes the month locks it needs, ascending. Call it before the caller's own
     * month locks so a caller that then refuses cannot roll the blocking back.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void check(Collection<YearMonth> months) {
        Instant now = time.now();
        List<YearMonth> closed = months.stream().distinct().sorted().filter(m -> !PayrollCutoff.windowOpen(m, now)).toList();
        PayrollLocks.lockMonths(jdbc, closed);
        for (YearMonth month : closed) {
            List<Object[]> rows = jdbc.sql("select id, status, register_overdue_at, "
                            + "(select count(*) from wage_register_record w where w.run_id = r.id and w.superseded_at is null) "
                            + "from payroll_run r where wage_month = :m for update")
                    .param("m", month.atDay(1))
                    .query((rs, n) -> new Object[] {rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, java.time.OffsetDateTime.class),
                            rs.getLong(4)})
                    .list();
            for (Object[] row : rows) {
                UUID runId = (UUID) row[0];
                String status = (String) row[1];
                if (status.equals("DRAFT") || status.equals("SUBMITTED") || status.equals("APPROVED")) {
                    String message = remediationMessage(month);
                    jdbc.sql("update payroll_run set status = 'BLOCKED_UNSUPPORTED', blocked_reason = :why, submitted_by = null, "
                                    + "submitted_at = null, approved_by = null, approved_at = null, approved_revision_id = null, "
                                    + "version = version + 1 where id = :id")
                            .param("why", message).param("id", runId).update();
                    PayrollLocks.event(jdbc, now, runId, "BLOCKED_UNSUPPORTED", status, "BLOCKED_UNSUPPORTED", null, message, null);
                    Map<String, Object> summary = new LinkedHashMap<>();
                    summary.put("wageMonth", month.toString());
                    summary.put("previousStatus", status);
                    audit.record(Actor.system(SYSTEM), "PAYROLL_BLOCKED_UNSUPPORTED", "PAYROLL_RUN", runId, summary);
                    status = "BLOCKED_UNSUPPORTED";
                }
                if (!status.equals("PAID") && row[2] == null && (Long) row[3] == 0L && PayrollCutoff.registerOverdue(month, now)) {
                    jdbc.sql("update payroll_run set register_overdue_at = :t where id = :id")
                            .param("t", Timestamp.from(now)).param("id", runId).update();
                    PayrollLocks.event(jdbc, now, runId, "REGISTER_OVERDUE", status, status, null,
                            "No complete wage-register record existed by " + PayrollCutoff.registerDeadline(month) + " (D-77)", null);
                    Map<String, Object> summary = new LinkedHashMap<>();
                    summary.put("wageMonth", month.toString());
                    summary.put("deadline", PayrollCutoff.registerDeadline(month).toString());
                    audit.record(Actor.system(SYSTEM), "PAYROLL_REGISTER_OVERDUE", "PAYROLL_RUN", runId, summary);
                }
            }
        }
    }

    /** The bounded scheduled job: every month of the payroll year whose window has closed. */
    @Transactional
    public void sweepAll() {
        List<YearMonth> months = PayrollLocks.wholeYear(com.portfolio.hrpayroll.payroll.PayrollSettingsService.PAYROLL_YEAR).stream()
                .filter(m -> !PayrollCutoff.windowOpen(m, time.now())).toList();
        PayrollLocks.lockMonths(jdbc, months);
        check(months);
    }
}
