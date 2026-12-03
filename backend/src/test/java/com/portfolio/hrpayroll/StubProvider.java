package com.portfolio.hrpayroll;

import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * A local stand-in for the provider (loopback only, synthetic): token endpoint, discovery, key set and revocation endpoint, plus a
 * separate "attacker" key endpoint that must never be contacted. Records what the backend sent; never calls out.
 */
final class StubProvider implements AutoCloseable {
    // token endpoint
    final AtomicInteger exchanges = new AtomicInteger();
    final AtomicInteger badClientAuth = new AtomicInteger();
    final AtomicInteger badVerifier = new AtomicInteger();
    final List<String> verifiersSeen = new CopyOnWriteArrayList<>();
    final Map<String, String> challengeByCode = new ConcurrentHashMap<>();
    volatile Supplier<String> idToken = () -> "";
    volatile java.util.function.Function<String, String> idTokenForCode = null;   // when set: the ID token for the exchanged code (browser smoke harness)
    volatile String refreshToken = null;                      // null: the provider issues no refresh token
    volatile long delayMillis = 0;
    volatile Runnable onExchange = () -> {};
    // discovery and keys
    final AtomicInteger discoveryHits = new AtomicInteger();
    final AtomicInteger jwksHits = new AtomicInteger();
    final AtomicInteger attackerHits = new AtomicInteger();
    volatile List<JWK> servedKeys = List.of();
    volatile int discoveryStatus = 200;
    volatile int jwksStatus = 200;
    volatile long jwksDelayMillis = 0;
    volatile String discoveryIssuer;
    volatile String discoveryJwksUri;                         // null: the real one
    volatile String jwksBody = null;                          // null: serve servedKeys
    volatile boolean jwksRedirectsToAttacker = false;
    // revocation
    final AtomicInteger revokeHits = new AtomicInteger();
    final AtomicInteger badRevokeAuth = new AtomicInteger();
    final List<String> revokedTokens = new CopyOnWriteArrayList<>();
    volatile int revokeStatus = 200;
    volatile long revokeDelayMillis = 0;
    volatile Runnable onRevoke = () -> {};

    private final String issuer;
    private final String expectedBasic;
    private final HttpServer server;

    StubProvider(String issuer, String clientId, String clientSecret) throws Exception {
        this.issuer = issuer;
        this.discoveryIssuer = issuer;
        expectedBasic = "Basic " + Base64.getEncoder().encodeToString((clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/token", this::token);
        server.createContext("/revoke", this::revoke);
        server.createContext("/.well-known/openid-configuration", this::discovery);
        server.createContext("/jwks", this::jwks);
        server.createContext("/attacker-jwks", ex -> {
            attackerHits.incrementAndGet();
            respond(ex, 200, "{\"keys\":[]}");
        });
        server.start();
    }

    private void token(HttpExchange ex) {
        try {
            exchanges.incrementAndGet();
            Map<String, String> form = form(ex);
            if (!expectedBasic.equals(ex.getRequestHeaders().getFirst("Authorization"))) badClientAuth.incrementAndGet();
            String verifier = form.getOrDefault("code_verifier", "");
            verifiersSeen.add(verifier);
            String challenge = challengeByCode.get(form.get("code"));
            String actual = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
            if (challenge == null || !challenge.equals(actual) || !"authorization_code".equals(form.get("grant_type"))) badVerifier.incrementAndGet();
            onExchange.run();
            if (delayMillis > 0) Thread.sleep(delayMillis);
            String refresh = refreshToken == null ? "" : ",\"refresh_token\":\"" + refreshToken + "\"";
            respond(ex, 200, "{\"id_token\":\"" + (idTokenForCode != null ? idTokenForCode.apply(form.get("code")) : idToken.get()) + "\",\"access_token\":\"stub-access\"" + refresh + ",\"token_type\":\"Bearer\"}");
        } catch (Exception e) {
            fail(ex);
        }
    }

    private void revoke(HttpExchange ex) {
        try {
            revokeHits.incrementAndGet();
            if (!expectedBasic.equals(ex.getRequestHeaders().getFirst("Authorization"))) badRevokeAuth.incrementAndGet();
            revokedTokens.add(form(ex).getOrDefault("token", ""));
            onRevoke.run();
            if (revokeDelayMillis > 0) Thread.sleep(revokeDelayMillis);
            respond(ex, revokeStatus, "{}");
        } catch (Exception e) {
            fail(ex);
        }
    }

    private void discovery(HttpExchange ex) {
        try {
            discoveryHits.incrementAndGet();
            String jwks = discoveryJwksUri != null ? discoveryJwksUri : jwksEndpoint();
            respond(ex, discoveryStatus, "{\"issuer\":\"" + discoveryIssuer + "\",\"jwks_uri\":\"" + jwks + "\"}");
        } catch (Exception e) {
            fail(ex);
        }
    }

    private void jwks(HttpExchange ex) {
        try {
            jwksHits.incrementAndGet();
            if (jwksDelayMillis > 0) Thread.sleep(jwksDelayMillis);
            if (jwksRedirectsToAttacker) {
                ex.getResponseHeaders().add("Location", baseUrl() + "/attacker-jwks");
                respond(ex, 302, "");
                return;
            }
            respond(ex, jwksStatus, jwksBody != null ? jwksBody : new JWKSet(servedKeys).toPublicJWKSet().toString());
        } catch (Exception e) {
            fail(ex);
        }
    }

    private static Map<String, String> form(HttpExchange ex) throws Exception {
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Map<String, String> form = new ConcurrentHashMap<>();
        for (String pair : body.split("&")) {
            String[] kv = pair.split("=", 2);
            form.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8), kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
        }
        return form;
    }

    private static void respond(HttpExchange ex, int status, String body) throws java.io.IOException {
        byte[] out = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, out.length == 0 ? -1 : out.length);
        if (out.length > 0) ex.getResponseBody().write(out);
        ex.close();
    }

    private static void fail(HttpExchange ex) {
        try { ex.sendResponseHeaders(500, -1); } catch (Exception ignored) { /* client already gone */ }
        ex.close();
    }

    /** Registers one more endpoint (the browser smoke harness adds authorize, logout and control endpoints). */
    void context(String path, com.sun.net.httpserver.HttpHandler handler) { server.createContext(path, handler); }

    int port() { return server.getAddress().getPort(); }

    String baseUrl() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
    String tokenEndpoint() { return baseUrl() + "/token"; }
    String revocationEndpoint() { return baseUrl() + "/revoke"; }
    String discoveryEndpoint() { return baseUrl() + "/.well-known/openid-configuration"; }
    String jwksEndpoint() { return baseUrl() + "/jwks"; }
    String attackerEndpoint() { return baseUrl() + "/attacker-jwks"; }
    String issuer() { return issuer; }

    void reset() {
        exchanges.set(0); badClientAuth.set(0); badVerifier.set(0); verifiersSeen.clear(); challengeByCode.clear();
        refreshToken = null; idTokenForCode = null; delayMillis = 0; onExchange = () -> {};
        discoveryHits.set(0); jwksHits.set(0); attackerHits.set(0);
        discoveryStatus = 200; jwksStatus = 200; jwksDelayMillis = 0; discoveryIssuer = issuer; discoveryJwksUri = null; jwksBody = null;
        jwksRedirectsToAttacker = false;
        revokeHits.set(0); badRevokeAuth.set(0); revokedTokens.clear(); revokeStatus = 200; revokeDelayMillis = 0; onRevoke = () -> {};
    }

    @Override public void close() {
        server.stop(0);
    }
}
