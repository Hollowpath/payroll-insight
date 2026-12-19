package com.portfolio.hrpayroll.hostedauth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The account holder's own provider access token, held in this server's memory for a few minutes and bound to the application session
 * that the same sign-in created. It exists for one purpose: letting the signed-in holder confirm the code the provider sent to their NEW
 * login address ({@link AccountProvider#confirmEmail}), which the provider only accepts from the holder's own token. It is never stored,
 * logged, audited or returned, is single-purpose (the sign-in that produced it asked for the extra scope on purpose), expires with the
 * provider's 5-minute token, and is dropped on success or after a few wrong codes.
 *
 * <p>A plain class (not a bean). The token is held per server process; a restart simply asks the holder to verify again.
 */
public class StepUpTokens {
    public static final Duration TTL = Duration.ofMinutes(4);
    private static final int MAX_ATTEMPTS = 5;

    private record Held(String token, Instant expiresAt, int attempts) {}

    private final Map<UUID, Held> held = new ConcurrentHashMap<>();
    private final Clock clock;

    public StepUpTokens(Clock clock) {
        this.clock = clock;
    }

    public void hold(UUID sessionId, String accessToken) {
        if (accessToken == null || accessToken.isBlank()) return;
        sweep();
        held.put(sessionId, new Held(accessToken, clock.instant().plus(TTL), 0));
    }

    /** Whether a usable token is held for this session (never the token itself). */
    public boolean ready(UUID sessionId) {
        Held h = held.get(sessionId);
        return h != null && h.expiresAt().isAfter(clock.instant());
    }

    /** Counts one use and returns the token, or null if none, expired or too many attempts (then it is dropped). */
    public String use(UUID sessionId) {
        Held[] out = new Held[1];
        held.compute(sessionId, (k, h) -> {
            if (h == null || !h.expiresAt().isAfter(clock.instant()) || h.attempts() >= MAX_ATTEMPTS) return null;
            out[0] = h;
            return new Held(h.token(), h.expiresAt(), h.attempts() + 1);
        });
        return out[0] == null ? null : out[0].token();
    }

    public void drop(UUID sessionId) {
        held.remove(sessionId);
    }

    private void sweep() {
        Instant now = clock.instant();
        held.entrySet().removeIf(e -> !e.getValue().expiresAt().isAfter(now));
    }
}
