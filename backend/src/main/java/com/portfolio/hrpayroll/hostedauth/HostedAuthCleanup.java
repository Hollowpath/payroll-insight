package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.common.OperationalClock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Deletes finished hosted-authentication rows (design section 16). Rules:
 * <ul>
 *   <li>Retention is {@link #RETENTION} (24 hours) after a session's expiry or revocation, whichever happened first. A row exactly
 *       24 hours past that moment is eligible; one second earlier is not. A live (unexpired, unrevoked) session is never eligible.</li>
 *   <li>Order: sessions first; then login transactions that are 24 hours past their own expiry AND that no remaining session
 *       references (the session's foreign key has no cascade). An unconsumed, unexpired transaction is never eligible.</li>
 *   <li>Time is the operational clock (real time), passed in as a parameter, not read from the database.</li>
 *   <li>Bounded: at most {@code batchSize} rows per statement and {@code maxBatches} statements per table per run; a run that hits
 *       the bound reports {@code complete=false} and the next run continues.</li>
 *   <li>Identity links and audit rows are not touched (the maintenance role has no privilege on them).</li>
 * </ul>
 */
public class HostedAuthCleanup {
    public static final Duration RETENTION = Duration.ofHours(24);

    /** What one run did. */
    public record Result(int sessionsDeleted, int transactionsDeleted, int batches, boolean complete) {}

    private final JdbcTemplate jdbc;
    private final OperationalClock clock;
    private final int batchSize;
    private final int maxBatches;

    public HostedAuthCleanup(JdbcTemplate jdbc, OperationalClock clock, int batchSize, int maxBatches) {
        if (batchSize < 1 || batchSize > 5000) throw new IllegalArgumentException("batch size must be between 1 and 5000");
        if (maxBatches < 1 || maxBatches > 10000) throw new IllegalArgumentException("max batches must be between 1 and 10000");
        this.jdbc = jdbc;
        this.clock = clock;
        this.batchSize = batchSize;
        this.maxBatches = maxBatches;
    }

    public Result run() {
        OffsetDateTime cutoff = OffsetDateTime.ofInstant(clock.clock().instant().minus(RETENTION), ZoneOffset.UTC);
        int batches = 0;
        int sessions = 0;
        boolean sessionsDone = false;
        for (int i = 0; i < maxBatches; i++) {
            int n = jdbc.update("DELETE FROM auth_session WHERE id IN (SELECT id FROM auth_session "
                    + "WHERE least(expires_at, coalesce(revoked_at, expires_at)) <= ? ORDER BY expires_at LIMIT ?)", cutoff, batchSize);
            if (n > 0) batches++;
            sessions += n;
            if (n < batchSize) {
                sessionsDone = true;
                break;
            }
        }
        // Transactions only after the session pass has finished: a transaction still referenced by a session is never deleted.
        int transactions = 0;
        boolean transactionsDone = false;
        if (sessionsDone) {
            for (int i = 0; i < maxBatches; i++) {
                int n = jdbc.update("DELETE FROM auth_login_transaction WHERE id IN (SELECT t.id FROM auth_login_transaction t "
                        + "WHERE t.expires_at <= ? AND NOT EXISTS (SELECT 1 FROM auth_session s WHERE s.login_transaction_id = t.id) "
                        + "ORDER BY t.expires_at LIMIT ?)", cutoff, batchSize);
                if (n > 0) batches++;
                transactions += n;
                if (n < batchSize) {
                    transactionsDone = true;
                    break;
                }
            }
        }
        return new Result(sessions, transactions, batches, sessionsDone && transactionsDone);
    }
}
