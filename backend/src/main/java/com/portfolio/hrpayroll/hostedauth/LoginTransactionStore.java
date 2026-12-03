package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.common.OperationalClock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** One-time login transactions. A plain class (not a bean); see {@link IdentityLinkStore}. */
public class LoginTransactionStore {
    public static final Duration LIFETIME = Duration.ofMinutes(10);

    /** The raw values go to the browser (state in the authorization URL, binder in a cookie); only hashes are stored. */
    public record Started(UUID id, String rawState, String rawBinder, String nonce) {}

    public record Consumed(UUID id, String nonce, String returnPath) {}

    private final JdbcTemplate jdbc;
    private final OperationalClock clock;

    public LoginTransactionStore(JdbcTemplate jdbc, OperationalClock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public Started start(String returnPath) {
        UUID id = UUID.randomUUID();
        String state = OpaqueValue.generate();
        String binder = OpaqueValue.generate();
        String nonce = OpaqueValue.generate();
        OffsetDateTime now = now();
        jdbc.update("INSERT INTO auth_login_transaction (id, state_hash, binder_hash, nonce, return_path, created_at, expires_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?)", id, OpaqueValue.hash(state), OpaqueValue.hash(binder), nonce, returnPath, now,
                now.plus(LIFETIME));
        return new Started(id, state, binder, nonce);
    }

    /**
     * Atomically claims the transaction: one statement that both checks (matching state and binder, unconsumed, unexpired) and
     * marks it consumed. The database serialises concurrent updates of the row, so at most one caller ever gets a result; every
     * other caller, concurrent or later, gets empty without learning which condition failed.
     */
    public Optional<Consumed> consume(String rawState, String rawBinder) {
        List<Consumed> rows = jdbc.query("""
                UPDATE auth_login_transaction SET consumed_at = ?
                WHERE state_hash = ? AND binder_hash = ? AND consumed_at IS NULL AND expires_at > ?
                RETURNING id, nonce, return_path""",
                (rs, n) -> new Consumed(rs.getObject("id", UUID.class), rs.getString("nonce"), rs.getString("return_path")),
                now(), OpaqueValue.hash(rawState), OpaqueValue.hash(rawBinder), now());
        return rows.stream().findFirst();
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.clock().instant(), ZoneOffset.UTC);
    }
}
