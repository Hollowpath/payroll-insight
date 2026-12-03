package com.portfolio.hrpayroll.hostedauth;

import java.net.URI;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import org.springframework.core.env.Environment;

/**
 * The explicit configuration of the hosted runtime, read once at startup from {@code app.hosted.*}. Every provider coordinate and
 * every secret is REQUIRED: there is no default issuer, no default endpoint, and no generated key (a key generated per process would
 * break a login that crosses a restart or a second instance). Anything missing or invalid fails startup. A refusal names the setting
 * and the rule, never a value; decoding problems never echo the secret's text.
 *
 * <p>Provider and application addresses are checked against a {@link HostedEndpointPolicy} first. The running application wires the
 * strict policy (https only, no loopback); only a test may substitute another.
 */
public record HostedRuntimeSettings(HostedAuthSettings auth, RemoteKeySettings keys, URI revocationEndpoint, Duration revocationTimeout) {
    public static final String PREFIX = "app.hosted.";
    public static final String CALLBACK_PATH = "/api/auth/hosted/callback";
    /** Required, no default. The three secrets are the client secret, the PKCE derivation key and the CSRF key. */
    public static final List<String> REQUIRED = List.of("issuer", "client-id", "client-secret", "app-origin", "redirect-uri", "authorize-endpoint",
            "token-endpoint", "revocation-endpoint", "logout-endpoint", "signed-out-uri", "discovery-uri", "jwks-uri", "pkce-key", "csrf-key");

    public static HostedRuntimeSettings from(Environment env, HostedEndpointPolicy policy) {
        List<String> missing = new ArrayList<>();
        for (String name : REQUIRED) if (value(env, name).isEmpty()) missing.add(PREFIX + name);
        if (!missing.isEmpty()) {
            throw new IllegalStateException("Refusing to start: required hosted settings are missing or blank: " + String.join(", ", missing)
                    + ". Hosted mode has no defaults for provider settings or secrets.");
        }
        try {
            String issuer = value(env, "issuer");
            String origin = value(env, "app-origin");
            URI authorize = uri(env, "authorize-endpoint"), token = uri(env, "token-endpoint"), revoke = uri(env, "revocation-endpoint");
            URI logout = uri(env, "logout-endpoint"), discovery = uri(env, "discovery-uri"), jwks = uri(env, "jwks-uri");
            URI redirect = uri(env, "redirect-uri"), signedOut = uri(env, "signed-out-uri");

            policy.requireProviderEndpoint(PREFIX + "issuer", URI.create(issuer));
            policy.requireProviderEndpoint(PREFIX + "authorize-endpoint", authorize);
            policy.requireProviderEndpoint(PREFIX + "token-endpoint", token);
            policy.requireProviderEndpoint(PREFIX + "revocation-endpoint", revoke);
            policy.requireProviderEndpoint(PREFIX + "logout-endpoint", logout);
            policy.requireProviderEndpoint(PREFIX + "discovery-uri", discovery);
            policy.requireProviderEndpoint(PREFIX + "jwks-uri", jwks);
            policy.requireApplicationAddress(PREFIX + "app-origin", URI.create(origin));
            policy.requireApplicationAddress(PREFIX + "redirect-uri", redirect);
            policy.requireApplicationAddress(PREFIX + "signed-out-uri", signedOut);

            // The callback route is fixed in the application, and the signed-out page must be ours: a mismatch is a configuration mistake.
            if (!redirect.toString().equals(origin + CALLBACK_PATH)) {
                throw new IllegalArgumentException(PREFIX + "redirect-uri must be exactly app-origin + " + CALLBACK_PATH);
            }
            if (!signedOut.toString().startsWith(origin + "/")) {
                throw new IllegalArgumentException(PREFIX + "signed-out-uri must be an address on app-origin");
            }
            if (revoke.getHost() == null || !revoke.getHost().equalsIgnoreCase(token.getHost())) {
                throw new IllegalArgumentException(PREFIX + "revocation-endpoint must be on the same host as token-endpoint");
            }

            byte[] pkce = key(env, "pkce-key");
            byte[] csrf = key(env, "csrf-key");
            if (Arrays.equals(pkce, csrf)) throw new IllegalArgumentException(PREFIX + "pkce-key and csrf-key must be different keys");

            Duration exchange = duration(env, "exchange-timeout", "PT5S");
            Duration skew = duration(env, "clock-skew", "PT60S");
            Duration cacheTtl = duration(env, "key-cache-ttl", "PT10M");
            Duration maxStale = duration(env, "key-max-stale", "PT5M");
            Duration minRefresh = duration(env, "key-min-refresh", "PT30S");
            Duration fetchTimeout = duration(env, "key-fetch-timeout", "PT4S");
            Duration revocationTimeout = duration(env, "revocation-timeout", "PT3S");
            if (revocationTimeout.compareTo(HttpRefreshTokenRevoker.MAX_TIMEOUT) > 0 || revocationTimeout.isNegative() || revocationTimeout.isZero()) {
                throw new IllegalArgumentException(PREFIX + "revocation-timeout must be positive and at most 5 seconds");
            }

            HostedAuthSettings auth = new HostedAuthSettings(issuer, value(env, "client-id"), value(env, "client-secret"), redirect, authorize, token,
                    pkce, exchange, skew, csrf, origin, logout, signedOut);
            RemoteKeySettings keys = new RemoteKeySettings(issuer, discovery, jwks, cacheTtl, maxStale, minRefresh, fetchTimeout);
            return new HostedRuntimeSettings(auth, keys, revoke, revocationTimeout);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Refusing to start: invalid hosted setting: " + e.getMessage(), e);
        }
    }

    private static String value(Environment env, String name) {
        String v = env.getProperty(PREFIX + name);
        return v == null ? "" : v.trim();
    }

    private static URI uri(Environment env, String name) {
        try {
            return URI.create(value(env, name));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(PREFIX + name + " is not a valid address");
        }
    }

    /** Standard or URL-safe base64 of at least 32 bytes. The message never carries any part of the value. */
    private static byte[] key(Environment env, String name) {
        String v = value(env, name);
        byte[] bytes = null;
        try {
            bytes = Base64.getDecoder().decode(v);
        } catch (IllegalArgumentException standard) {
            try {
                bytes = Base64.getUrlDecoder().decode(v);
            } catch (IllegalArgumentException url) {
                bytes = null;
            }
        }
        if (bytes == null || bytes.length < 32) throw new IllegalArgumentException(PREFIX + name + " must be base64 of at least 32 bytes");
        return bytes;
    }

    private static Duration duration(Environment env, String name, String fallback) {
        String v = value(env, name);
        try {
            return Duration.parse(v.isEmpty() ? fallback : v);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(PREFIX + name + " is not an ISO-8601 duration");
        }
    }
}
