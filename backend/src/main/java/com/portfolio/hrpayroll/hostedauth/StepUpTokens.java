package com.portfolio.hrpayroll.hostedauth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The account holder's own provider tokens from an explicit step-up sign-in, held in this server's memory for a few minutes and bound to the
 * application session that sign-in created and to the account that asked for it. The ACCESS token exists for one purpose: letting the signed-in
 * holder confirm the code the provider sent to their NEW login address ({@link AccountProvider#confirmEmail}), which the provider accepts only
 * from the holder's own token. The REFRESH token is kept only so the access token can be ended: revoking a refresh token makes the provider
 * invalidate the access tokens issued from it, so it is revoked exactly when the access token is no longer needed, never earlier:
 * <ul>
 *   <li>after the confirmation succeeds or the change is cancelled ({@link #drop});</li>
 *   <li>when the token expires or too many wrong codes were tried (lazily, and by the sweeper);</li>
 *   <li>when the session ends or the account is suspended or revoked ({@link #drop}, {@link #dropForAccount}).</li>
 * </ul>
 * Nothing is stored, logged, audited or returned. A restart loses the held tokens, so their refresh tokens stay valid at the provider until
 * its own 60-minute expiry; that is the documented limit of in-memory holding. A plain class (not a bean).
 */
public class StepUpTokens implements AutoCloseable {
    public static final Duration TTL = Duration.ofMinutes(4);
    private static final int MAX_ATTEMPTS = 5;
    private static final Logger log = LoggerFactory.getLogger(StepUpTokens.class);

    private record Held(UUID accountId, String accessToken, String refreshToken, Instant expiresAt, int attempts) {}

    private final Map<UUID, Held> held = new ConcurrentHashMap<>();
    private final Clock clock;
    private final RefreshTokenRevoker revoker;
    private ScheduledExecutorService sweeper;

    public StepUpTokens(Clock clock) {
        this(clock, RefreshTokenRevoker.NONE);
    }

    public StepUpTokens(Clock clock, RefreshTokenRevoker revoker) {
        this.clock = clock;
        this.revoker = revoker;
    }

    /** Ends expired tokens at the provider promptly, not only when someone next touches this store. */
    public StepUpTokens startSweeper(Duration every) {
        sweeper = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "step-up-sweeper");
            t.setDaemon(true);
            return t;
        });
        sweeper.scheduleWithFixedDelay(this::sweep, every.toMillis(), every.toMillis(), TimeUnit.MILLISECONDS);
        return this;
    }

    /**
     * Graceful shutdown: stops the sweeper and ends every held token at the provider, so a normal stop or redeploy leaves nothing live. A crash or
     * kill cannot do this (the tokens exist only in memory), so their refresh tokens remain valid at the provider for up to its own refresh-token
     * lifetime (60 minutes in this deployment); that limit is documented, and the access tokens expire after 5 minutes regardless.
     */
    @Override
    public void close() {
        if (sweeper != null) sweeper.shutdownNow();
        new ArrayList<>(held.keySet()).forEach(this::drop);
    }

    public void hold(UUID sessionId, UUID accountId, String accessToken, String refreshToken) {
        if (accessToken == null || accessToken.isBlank()) {
            revoke(refreshToken);
            return;
        }
        sweep();
        Held previous = held.put(sessionId, new Held(accountId, accessToken, refreshToken, clock.instant().plus(TTL), 0));
        if (previous != null) revoke(previous.refreshToken());
    }

    /** Whether a usable token is held for this session (never the token itself). */
    public boolean ready(UUID sessionId) {
        Held h = held.get(sessionId);
        return h != null && h.expiresAt().isAfter(clock.instant());
    }

    /** Counts one use and returns the access token, or null if none, expired or too many attempts (then it is ended). */
    public String use(UUID sessionId) {
        Held[] out = new Held[1];
        Held[] ended = new Held[1];
        held.compute(sessionId, (k, h) -> {
            if (h == null) return null;
            if (!h.expiresAt().isAfter(clock.instant()) || h.attempts() >= MAX_ATTEMPTS) {
                ended[0] = h;
                return null;
            }
            out[0] = h;
            return new Held(h.accountId(), h.accessToken(), h.refreshToken(), h.expiresAt(), h.attempts() + 1);
        });
        if (ended[0] != null) revoke(ended[0].refreshToken());
        return out[0] == null ? null : out[0].accessToken();
    }

    /** The token is no longer needed (confirmed, cancelled or the session ended): end it at the provider and forget it. */
    public void drop(UUID sessionId) {
        Held h = held.remove(sessionId);
        if (h != null) revoke(h.refreshToken());
    }

    /** Every token held for this account (suspension, revocation, a closed account). */
    public void dropForAccount(UUID accountId) {
        List<UUID> sessions = new ArrayList<>();
        held.forEach((session, h) -> {
            if (h.accountId().equals(accountId)) sessions.add(session);
        });
        sessions.forEach(this::drop);
    }

    /** Ends and forgets everything past its expiry. */
    public void sweep() {
        Instant now = clock.instant();
        List<UUID> expired = new ArrayList<>();
        held.forEach((session, h) -> {
            if (!h.expiresAt().isAfter(now)) expired.add(session);
        });
        expired.forEach(this::drop);
    }

    int size() {
        return held.size();
    }

    private void revoke(String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) return;
        boolean ok;
        try {
            ok = revoker.revoke(refreshToken);
        } catch (RuntimeException e) {
            ok = false;
        }
        log.info(ok ? "step-up: provider tokens revoked" : "step-up: provider token revocation failed");
    }
}
