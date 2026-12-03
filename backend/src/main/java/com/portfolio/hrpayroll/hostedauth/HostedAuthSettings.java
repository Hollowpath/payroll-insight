package com.portfolio.hrpayroll.hostedauth;

import java.net.URI;
import java.time.Duration;

/**
 * Configuration for the hosted login flow. The client secret and PKCE key are secrets: they are never part of toString and
 * never logged. {@code exchangeTimeout} is bounded so a slow provider cannot hold a callback open past the issuance deadline.
 */
public record HostedAuthSettings(String issuer, String clientId, String clientSecret, URI redirectUri, URI authorizeEndpoint,
                                 URI tokenEndpoint, byte[] pkceKey, Duration exchangeTimeout, Duration clockSkew,
                                 byte[] csrfKey, String appOrigin, URI providerLogoutEndpoint, URI signedOutUri) {
    public static final Duration MAX_EXCHANGE_TIMEOUT = Duration.ofSeconds(10);

    public HostedAuthSettings {
        require(issuer != null && !issuer.isBlank() && clientId != null && !clientId.isBlank() && clientSecret != null && !clientSecret.isBlank(),
                "issuer, client id and client secret are required");
        require(pkceKey != null && pkceKey.length >= 32, "the PKCE derivation key must be at least 32 bytes");
        require(exchangeTimeout != null && !exchangeTimeout.isNegative() && !exchangeTimeout.isZero()
                && exchangeTimeout.compareTo(MAX_EXCHANGE_TIMEOUT) <= 0, "the exchange timeout must be positive and at most 10 seconds");
        require(csrfKey != null && csrfKey.length >= 32, "the CSRF key must be at least 32 bytes");
        require(appOrigin != null && appOrigin.matches("^https://[a-z0-9.-]+(:[0-9]{1,5})?$|^http://(localhost|127\\.0\\.0\\.1)(:[0-9]{1,5})?$"),
                "the application origin must be a bare https origin (plain http only for loopback)");
        require(providerLogoutEndpoint != null && signedOutUri != null && providerLogoutEndpoint.getHost() != null && signedOutUri.getHost() != null,
                "the provider logout endpoint and the signed-out URI are required");
        require(clockSkew != null && !clockSkew.isNegative() && clockSkew.compareTo(Duration.ofSeconds(120)) <= 0, "clock skew must be within 0-120 seconds");
        for (URI u : new URI[] {URI.create(issuer), redirectUri, authorizeEndpoint, tokenEndpoint}) {
            require(u != null && u.getHost() != null, "endpoints must be absolute URIs");
            require("https".equals(u.getScheme()) || ("http".equals(u.getScheme()) && isLoopback(u.getHost())),
                    "endpoints must use https (plain http only for a loopback stub)");
        }
        require(redirectUri.getFragment() == null, "the redirect URI must not contain a fragment");
        pkceKey = pkceKey.clone();
        csrfKey = csrfKey.clone();
    }

    private static boolean isLoopback(String host) {
        return host.equals("localhost") || host.equals("127.0.0.1") || host.equals("[::1]");
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new IllegalArgumentException(message);
    }

    @Override public byte[] pkceKey() { return pkceKey.clone(); }

    @Override public byte[] csrfKey() { return csrfKey.clone(); }

    /** The configured provider logout URL: the only form that redirects back to the app (R-5). Built from configuration only. */
    public String logoutUrl() {
        return providerLogoutEndpoint + (providerLogoutEndpoint.getQuery() == null ? "?" : "&") + "client_id="
                + java.net.URLEncoder.encode(clientId, java.nio.charset.StandardCharsets.UTF_8) + "&logout_uri="
                + java.net.URLEncoder.encode(signedOutUri.toString(), java.nio.charset.StandardCharsets.UTF_8);
    }

    @Override public String toString() {
        return "HostedAuthSettings[issuer=" + issuer + ", clientId=" + clientId + ", secrets=<redacted>]";
    }
}
