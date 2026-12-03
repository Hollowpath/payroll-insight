package com.portfolio.hrpayroll.hostedauth;

import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.JSONObjectUtils;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The provider's signing keys, loaded from the configured discovery and key endpoints only (never from a token's jku, x5u or
 * embedded jwk, which are not consulted here at all), and cached. A plain class (not a bean).
 *
 * <p>Rules, in order:
 * <ol>
 *   <li><b>Fresh cache, known key id:</b> served with no network call.</li>
 *   <li><b>Unknown key id, or an expired cache:</b> one refresh attempt, but at most one per {@code minRefreshInterval}, and
 *       concurrent callers share the single attempt (no stampede from repeated or random key ids).</li>
 *   <li><b>A refresh</b> fetches discovery, requires its {@code issuer} and {@code jwks_uri} to equal the configured values exactly,
 *       then fetches the key set from the configured URL only. No redirect is followed.</li>
 *   <li><b>Provider unreachable</b> (timeout, connection error, non-200): an expired cache stays usable for known key ids for
 *       {@code maxStale} after its lifetime (stale-if-error), then not.</li>
 *   <li><b>Provider answers but is wrong</b> (discovery mismatch, unparsable or empty key set): fail closed and drop the cache; an
 *       expired cache is never used after this.</li>
 *   <li><b>Provider answers and a key is not listed:</b> that key is not usable (rotation or revocation of a key).</li>
 *   <li><b>No usable key:</b> {@link KeySourceException}; the token is rejected. Always fail closed.</li>
 * </ol>
 * Logs carry fixed event names only: never a key id from a token, a response body or a URL.
 */
public class RemoteKeySource implements JWKSource<SecurityContext> {
    private static final Logger log = LoggerFactory.getLogger(RemoteKeySource.class);
    private static final int MAX_BODY = 256 * 1024;

    private enum Outcome { NONE, OK, UNAVAILABLE, INVALID }

    private record Snapshot(JWKSet keys, Instant fetchedAt) {}

    private static final class Unavailable extends Exception {
        Unavailable() { super("unavailable", null, false, false); }
    }

    private static final class Invalid extends Exception {
        Invalid() { super("invalid", null, false, false); }
    }

    private final RemoteKeySettings settings;
    private final Clock clock;
    private final HttpClient http;
    private final Object lock = new Object();
    private final AtomicLong generation = new AtomicLong();
    private volatile Snapshot snapshot;
    private Instant lastAttempt;          // guarded by lock
    private volatile Outcome lastOutcome = Outcome.NONE;

    public RemoteKeySource(RemoteKeySettings settings, Clock clock) {
        this.settings = settings;
        this.clock = clock;
        this.http = HttpClient.newBuilder().connectTimeout(settings.fetchTimeout()).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @Override
    public List<JWK> get(JWKSelector selector, SecurityContext context) throws KeySourceException {
        Instant now = clock.instant();
        Snapshot s = snapshot;
        if (s != null && fresh(s, now)) {
            List<JWK> known = selector.select(s.keys());
            if (!known.isEmpty()) return known;                    // known key, fresh cache: no network call
        }
        long seen = generation.get();
        refresh(seen);
        s = snapshot;
        now = clock.instant();
        if (s == null) throw closed();
        if (fresh(s, now)) return selector.select(s.keys());      // possibly empty: an unlisted key is simply not usable
        boolean staleUsable = lastOutcome == Outcome.UNAVAILABLE
                && Duration.between(s.fetchedAt(), now).compareTo(settings.cacheTtl().plus(settings.maxStale())) <= 0;
        if (staleUsable) {
            log.warn("jwks: provider unreachable, using cached keys within the stale window");
            return selector.select(s.keys());
        }
        throw closed();
    }

    private boolean fresh(Snapshot s, Instant now) {
        Duration age = Duration.between(s.fetchedAt(), now);
        return age.compareTo(settings.cacheTtl()) <= 0;           // a negative age (clock stepped back) counts as fresh
    }

    /** One coalesced, rate-limited refresh attempt. {@code seen} is the generation the caller observed before deciding to refresh. */
    private void refresh(long seen) {
        synchronized (lock) {
            if (generation.get() != seen) return;                  // another caller already attempted while this one waited
            Instant t = clock.instant();
            if (lastAttempt != null) {
                Duration since = Duration.between(lastAttempt, t);
                if (!since.isNegative() && since.compareTo(settings.minRefreshInterval()) < 0) {
                    log.info("jwks: refresh rate-limited");
                    return;
                }
            }
            lastAttempt = t;
            generation.incrementAndGet();
            try {
                JWKSet keys = fetch();
                snapshot = new Snapshot(keys, t);
                lastOutcome = Outcome.OK;
                log.info("jwks: refreshed");
            } catch (Unavailable e) {
                lastOutcome = Outcome.UNAVAILABLE;
                log.warn("jwks: refresh failed, provider unavailable");
            } catch (Invalid e) {
                lastOutcome = Outcome.INVALID;
                snapshot = null;                                   // the provider's answer cannot be trusted: forget what was cached
                log.error("jwks: refresh refused, provider response failed validation");
            }
        }
    }

    private JWKSet fetch() throws Unavailable, Invalid {
        long deadline = System.nanoTime() + settings.fetchTimeout().toNanos();
        Map<String, Object> discovery;
        try {
            discovery = JSONObjectUtils.parse(new String(get(settings.discoveryUri(), deadline), StandardCharsets.UTF_8));
        } catch (java.text.ParseException e) {
            throw new Invalid();
        }
        if (!settings.issuer().equals(discovery.get("issuer")) || !settings.jwksUri().toString().equals(discovery.get("jwks_uri"))) {
            throw new Invalid();                                   // the key location is configured, never taken from the response
        }
        byte[] body = get(settings.jwksUri(), deadline);
        try {
            JWKSet set = JWKSet.parse(new String(body, StandardCharsets.UTF_8)).toPublicJWKSet();
            if (set.getKeys().isEmpty()) throw new Invalid();
            return set;
        } catch (java.text.ParseException | RuntimeException e) {
            throw new Invalid();
        }
    }

    private byte[] get(URI uri, long deadlineNanos) throws Unavailable {
        long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
        if (remainingMillis <= 0) throw new Unavailable();
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofMillis(remainingMillis)).header("Accept", "application/json").GET().build();
        try {
            byte[] body = http.sendAsync(request, java.net.http.HttpResponse.BodyHandlers.ofInputStream())
                    .thenApplyAsync(r -> {
                        try (InputStream in = r.body()) {
                            return r.statusCode() == 200 ? in.readNBytes(MAX_BODY) : null;   // a redirect is a non-200 and is never followed
                        } catch (IOException e) {
                            return null;
                        }
                    }).orTimeout(remainingMillis, TimeUnit.MILLISECONDS).get();
            if (body == null) throw new Unavailable();
            return body;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unavailable();
        } catch (Unavailable e) {
            throw e;
        } catch (Exception e) {
            throw new Unavailable();
        }
    }

    private static KeySourceException closed() {
        return new KeySourceException("no usable signing key");
    }
}
