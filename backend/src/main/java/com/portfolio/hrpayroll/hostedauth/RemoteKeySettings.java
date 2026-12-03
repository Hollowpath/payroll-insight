package com.portfolio.hrpayroll.hostedauth;

import java.net.URI;
import java.time.Duration;

/**
 * Where and how long the provider's signing keys are trusted. Keys are fetched ONLY from {@code jwksUri}, which comes from hosted
 * configuration, never from a token. For a real provider both endpoints must be https on the issuer's own host with the issuer
 * as the path prefix (Cognito: {issuer}/.well-known/jwks.json); plain http is allowed only for a loopback stub.
 *
 * <ul>
 *   <li>{@code cacheTtl}: how long a fetched key set is used without any network call (known key ids validate offline).</li>
 *   <li>{@code maxStale}: how long AFTER the ttl an expired key set may still be used, and only while the provider is unreachable
 *       (stale-if-error). A provider that answers and no longer lists a key never leaves that key usable.</li>
 *   <li>{@code minRefreshInterval}: at most one refresh attempt per interval, however many unknown key ids arrive.</li>
 *   <li>{@code fetchTimeout}: one budget for the discovery and key requests of a refresh together. With the 10-second maximum
 *       token-exchange timeout it keeps a first-time callback inside the 15-second session issuance deadline.</li>
 * </ul>
 */
public record RemoteKeySettings(String issuer, URI discoveryUri, URI jwksUri, Duration cacheTtl, Duration maxStale,
                                Duration minRefreshInterval, Duration fetchTimeout) {
    public static final Duration MAX_FETCH_TIMEOUT = Duration.ofSeconds(4);
    public static final Duration MAX_CACHE_TTL = Duration.ofHours(1);
    public static final Duration MAX_STALE_LIMIT = Duration.ofHours(24);

    public RemoteKeySettings {
        require(issuer != null && !issuer.isBlank() && discoveryUri != null && jwksUri != null, "issuer, discovery and key endpoints are required");
        URI iss = URI.create(issuer);
        for (URI u : new URI[] {discoveryUri, jwksUri}) {
            require(u.getHost() != null && u.getFragment() == null && u.getUserInfo() == null, "key endpoints must be absolute URIs without credentials");
            boolean loopbackHttp = "http".equals(u.getScheme()) && isLoopback(u.getHost());
            require("https".equals(u.getScheme()) || loopbackHttp, "key endpoints must use https (plain http only for a loopback stub)");
            if (!loopbackHttp) {
                require(u.getHost().equalsIgnoreCase(iss.getHost()) && u.toString().startsWith(issuer.endsWith("/") ? issuer : issuer + "/"),
                        "key endpoints must be on the issuer's host and under the issuer path");
            }
        }
        require(cacheTtl != null && positive(cacheTtl) && cacheTtl.compareTo(MAX_CACHE_TTL) <= 0, "the key cache lifetime must be positive and at most 1 hour");
        require(maxStale != null && !maxStale.isNegative() && maxStale.compareTo(MAX_STALE_LIMIT) <= 0, "the stale-if-error window must be 0-24 hours");
        require(minRefreshInterval != null && positive(minRefreshInterval) && minRefreshInterval.compareTo(cacheTtl) <= 0
                && minRefreshInterval.compareTo(Duration.ofMinutes(10)) <= 0, "the refresh interval must be positive, within the cache lifetime and at most 10 minutes");
        require(fetchTimeout != null && positive(fetchTimeout) && fetchTimeout.compareTo(MAX_FETCH_TIMEOUT) <= 0, "the key fetch timeout must be positive and at most 4 seconds");
    }

    private static boolean positive(Duration d) {
        return !d.isNegative() && !d.isZero();
    }

    private static boolean isLoopback(String host) {
        return host.equals("localhost") || host.equals("127.0.0.1") || host.equals("[::1]");
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new IllegalArgumentException(message);
    }
}
