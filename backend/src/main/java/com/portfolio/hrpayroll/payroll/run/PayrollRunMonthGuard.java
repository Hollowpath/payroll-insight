package com.portfolio.hrpayroll.payroll.run;

import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.leave.PayrollMonthGuard;
import java.time.YearMonth;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The real payroll month guard (plan 5.3), replacing the placeholder. A source writer calls it inside its own
 * transaction, after its own calendar, employee and request locks, naming every payroll month it touches. The guard
 * takes the month advisory locks in ascending order (so it works before any run row exists, and never takes an
 * employee or calendar lock after a month lock), runs the missed-window check, and refuses the change when any named month
 * is SUBMITTED, APPROVED or PAID: a Submitted or Approved month must first be sent back or reopened, and a Paid month is
 * never rewritten (D-64). A month with no run or a DRAFT run is open: the Draft is simply recalculated.
 */
@Component
public class PayrollRunMonthGuard implements PayrollMonthGuard {
    private static final List<String> LOCKED = List.of("SUBMITTED", "APPROVED", "PAID");

    private final JdbcClient jdbc;
    private final MissedWindowService missedWindow;

    public PayrollRunMonthGuard(JdbcClient jdbc, MissedWindowService missedWindow) {
        this.jdbc = jdbc;
        this.missedWindow = missedWindow;
    }

    @Override
    public void assertMonthsOpen(Collection<YearMonth> months, Change change) {
        List<YearMonth> ordered = months.stream().distinct().sorted().toList();
        // The missed-window check commits on its own first, so a refusal below cannot roll the blocking back. It runs once per
        // month per transaction: it needs the month lock in its own transaction, and a second call after this transaction has
        // taken that lock below would wait on it for ever (a self-deadlock for any month whose window had already closed).
        List<YearMonth> unchecked = ordered.stream().filter((m) -> !checkedInThisTransaction().contains(m)).toList();
        if (!unchecked.isEmpty()) {
            missedWindow.check(unchecked);
            checkedInThisTransaction().addAll(unchecked);
        }
        PayrollLocks.lockMonths(jdbc, ordered);
        for (YearMonth m : ordered) {
            String status = jdbc.sql("select status from payroll_run where wage_month = :m").param("m", m.atDay(1))
                    .query(String.class).optional().orElse(null);
            if (status != null && LOCKED.contains(status)) {
                throw new ConflictException("The payroll for " + m + " is " + status + ", so this change (" + change
                        + ") is refused. "
                        + (status.equals("PAID") ? "A Paid month is never rewritten." : "Send it back or reopen it first."));
            }
        }
    }

    private static final Object CHECKED_KEY = new Object();

    /** The months already checked in the current transaction (bound to it and released when it ends); a fresh set outside one. */
    private static Set<YearMonth> checkedInThisTransaction() {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return new HashSet<>();
        }
        @SuppressWarnings("unchecked")
        Set<YearMonth> bound = (Set<YearMonth>) TransactionSynchronizationManager.getResource(CHECKED_KEY);
        if (bound == null) {
            bound = new HashSet<>();
            TransactionSynchronizationManager.bindResource(CHECKED_KEY, bound);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    TransactionSynchronizationManager.unbindResourceIfPossible(CHECKED_KEY);
                }
            });
        }
        return bound;
    }
}
