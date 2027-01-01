package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.common.OperationalClock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** One-time login transactions. A plain class (not a bean); see {@link IdentityLinkStore}. */
public class LoginTransactionStore {
    public static final Duration LIFETIME = Duration.ofMinutes(10);

    /** The raw values go to the browser (state in the authorization URL, binder in a cookie); only hashes are stored. */
    public record Started(UUID id, String rawState, String rawBinder, String nonce) {}

    /** {@code stepUpAccountId} is non-null only for an explicit step-up transaction (see {@link #startStepUp}). */
    public record Consumed(UUID id, String nonce, String returnPath, UUID stepUpAccountId, UUID stepUpSessionId, java.time.Instant startedAt) {
        public Consumed(UUID id, String nonce, String returnPath) {
            this(id, nonce, returnPath, null, null, null);
        }
        public boolean stepUp() { return stepUpAccountId != null; }
    }

    private final JdbcTemplate jdbc;
    private final OperationalClock clock;

    public LoginTransactionStore(JdbcTemplate jdbc, OperationalClock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * {@code rawBinder} is derived from the browser's sign-in secret and {@code attempt} is the browser's marker for this click (see
     * {@link SessionCookies}); the marker ends the raw state, so the stored state hash covers it.
     */
    public Started start(String returnPath, String rawBinder, String attempt) {
        return insert(returnPath, null, null, rawBinder, attempt);
    }

    /** An explicit step-up: bound to the account and application session that asked for it. */
    public Started startStepUp(String returnPath, UUID accountId, UUID sessionId, String rawBinder, String attempt) {
        return insert(returnPath, accountId, sessionId, rawBinder, attempt);
    }

    private Started insert(String returnPath, UUID accountId, UUID sessionId, String binder, String attempt) {
        UUID id = UUID.randomUUID();
        String state = OpaqueValue.generate() + "." + attempt;
        String nonce = OpaqueValue.generate();
        OffsetDateTime now = now();
        jdbc.update("INSERT INTO auth_login_transaction (id, state_hash, binder_hash, nonce, return_path, created_at, expires_at, step_up_account_id, step_up_session_id) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", id, OpaqueValue.hash(state), OpaqueValue.hash(binder), nonce, returnPath, now,
                now.plus(LIFETIME), accountId, sessionId);
        return new Started(id, state, binder, nonce);
    }

    /**
     * Atomically claims the transaction: one statement that both checks (matching state and binder, unconsumed, unexpired) and
     * marks it consumed. A cancelled transaction is never claimed. The database serialises concurrent updates of the row, so at most one caller ever gets a result; every
     * other caller, concurrent or later, gets empty without learning which condition failed.
     */
    public Optional<Consumed> consume(String rawState, String rawBinder) {
        List<Consumed> rows = jdbc.query("""
                UPDATE auth_login_transaction SET consumed_at = ?
                WHERE state_hash = ? AND binder_hash = ? AND consumed_at IS NULL AND cancelled_at IS NULL AND expires_at > ?
                RETURNING id, nonce, return_path, step_up_account_id, step_up_session_id, created_at""",
                (rs, n) -> new Consumed(rs.getObject("id", UUID.class), rs.getString("nonce"), rs.getString("return_path"),
                        rs.getObject("step_up_account_id", UUID.class), rs.getObject("step_up_session_id", UUID.class),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()),
                now(), OpaqueValue.hash(rawState), OpaqueValue.hash(rawBinder), now());
        return rows.stream().findFirst();
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.clock().instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
    }
}
