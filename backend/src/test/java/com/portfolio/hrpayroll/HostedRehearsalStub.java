package com.portfolio.hrpayroll;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/**
 * TEST-ONLY provider stub for the container rehearsal of the hosted stack (docs/hosted-containers.md). It is the existing
 * {@link StubProvider} (token, revocation, discovery and key endpoints) plus the browser-facing /authorize and /logout and a small
 * loopback /control surface, with NO application, database or Spring context: the application under test is the real hosted jar in its
 * own container. It does nothing unless -Drehearsal.stub=true and matches no surefire include.
 *
 * <p>Configuration arrives in environment variables so no secret sits on a command line: REHEARSAL_APP_ORIGIN, REHEARSAL_IDP_ORIGIN,
 * REHEARSAL_CLIENT_ID, REHEARSAL_CLIENT_SECRET and REHEARSAL_DIR (where ready.json and the stop file live). Subjects are random and
 * synthetic. /control (role selection, subject lookup, the {@link ProviderSessions} switches) is only reachable on the loopback port;
 * the proxy never forwards it.
 */
@EnabledIfSystemProperty(named = "rehearsal.stub", matches = "true")
class HostedRehearsalStub {
    private static String env(String name) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) throw new IllegalStateException(name + " is required");
        return v;
    }

    private final String app = env("REHEARSAL_APP_ORIGIN");
    private final String idp = env("REHEARSAL_IDP_ORIGIN");
    private final String clientId = env("REHEARSAL_CLIENT_ID");
    private final Clock clock = Clock.systemUTC();
    private final String issuer = idp + "/pool-1";
    private final Map<String, String> subjects = Map.of("admin", "rehearsal-admin-" + UUID.randomUUID(), "officer", "rehearsal-officer-" + UUID.randomUUID(),
            "employee", "rehearsal-employee-" + UUID.randomUUID(), "unlinked", "rehearsal-unlinked-" + UUID.randomUUID());
    private record Grant(ProviderSessions.Session session, String nonce) {}
    private final ProviderSessions providerSessions = new ProviderSessions();
    private final Map<String, Grant> grants = new ConcurrentHashMap<>();
    private volatile String currentRole = "admin";
    private StubProvider stub;
    private RSAKey key;

    @Test
    void serveForTheContainerRehearsal() throws Exception {
        key = new RSAKeyGenerator(2048).keyID("rehearsal-k1").generate();
        stub = new StubProvider(issuer, clientId, env("REHEARSAL_CLIENT_SECRET"));
        stub.servedKeys = List.of(key);
        stub.discoveryJwksUri = issuer + "/jwks";                  // the address the backend is configured with, not the stub's loopback one
        stub.idTokenForCode = this::idTokenFor;
        stub.refreshToken = "rehearsal-refresh-token";           // a step-up is refused without one; an ordinary sign-in revokes it
        stub.context("/authorize", this::authorize);
        stub.context("/logout", this::logout);
        stub.context("/control", this::control);
        Path dir = Path.of(env("REHEARSAL_DIR"));
        Files.createDirectories(dir);
        Files.deleteIfExists(dir.resolve("stub-stop"));
        Files.writeString(dir.resolve("stub-ready.json"), "{\"stubPort\":" + stub.port() + "}");
        long deadline = System.nanoTime() + Duration.ofMinutes(40).toNanos();
        try {
            while (!Files.exists(dir.resolve("stub-stop")) && System.nanoTime() < deadline) Thread.sleep(500);
        } finally {
            stub.close();
        }
    }

    private static Map<String, String> query(HttpExchange ex) {
        Map<String, String> m = new HashMap<>();
        String raw = ex.getRequestURI().getRawQuery();
        if (raw != null) for (String pair : raw.split("&")) {
            String[] kv = pair.split("=", 2);
            m.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8), kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
        }
        return m;
    }

    private static void reply(HttpExchange ex, int status, String location, String body) throws java.io.IOException {
        ex.getResponseHeaders().add("Cache-Control", "no-store");
        if (location != null) ex.getResponseHeaders().add("Location", location);
        byte[] out = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, out.length == 0 ? -1 : out.length);
        if (out.length > 0) ex.getResponseBody().write(out);
        ex.close();
    }

    /**
     * The provider's own browser session, shared with {@link HostedSmokeHarness}. /authorize sets a cookie on the provider site; while it
     * stands, a request without prompt=login signs in silently as that person with the ORIGINAL auth_time. prompt=login, or no session,
     * authenticates again (auth_time = now) as the currently selected role; /logout ends the session. Loopback switches model a provider
     * that ignores prompt=login or leaves auth_time out.
     */
    static final class ProviderSessions {
        static final String COOKIE = "stub_provider_session";
        record Session(String subject, Instant authTime) {}

        private final Map<String, Session> sessions = new ConcurrentHashMap<>();
        private final AtomicInteger authenticated = new AtomicInteger();
        private final AtomicInteger silent = new AtomicInteger();
        private final AtomicInteger loggedOut = new AtomicInteger();
        private volatile boolean ignorePromptLogin;
        private volatile boolean omitAuthTime;

        private static String cookieOf(HttpExchange ex) {
            for (String header : ex.getRequestHeaders().getOrDefault("Cookie", List.of())) {
                for (String part : header.split(";")) {
                    String[] kv = part.trim().split("=", 2);
                    if (kv.length == 2 && kv[0].equals(COOKIE)) return kv[1];
                }
            }
            return null;
        }

        private static void setCookie(HttpExchange ex, String value, String extra) {
            ex.getResponseHeaders().add("Set-Cookie", COOKIE + "=" + value + "; Path=/; Secure; HttpOnly; SameSite=Lax" + extra);
        }

        Session authorize(HttpExchange ex, String prompt, String selectedSubject, Instant now) {
            String id = cookieOf(ex);
            Session existing = id == null ? null : sessions.get(id);
            if (existing != null && (!"login".equals(prompt) || ignorePromptLogin)) {
                silent.incrementAndGet();
                return existing;
            }
            if (id != null) sessions.remove(id);
            String fresh = UUID.randomUUID().toString();
            Session session = new Session(selectedSubject, now);
            sessions.put(fresh, session);
            authenticated.incrementAndGet();
            setCookie(ex, fresh, "");
            return session;
        }

        void logout(HttpExchange ex) {
            String id = cookieOf(ex);
            if (id != null && sessions.remove(id) != null) loggedOut.incrementAndGet();
            setCookie(ex, "", "; Max-Age=0");
        }

        void authTime(JWTClaimsSet.Builder claims, Session session) {
            if (!omitAuthTime) claims.claim("auth_time", session.authTime().getEpochSecond());
        }

        /** The answer to a /control/idp-* path, or null if the path is not one of them. */
        String control(String path, Map<String, String> q) {
            switch (path) {
                case "/control/idp-ignore-prompt" -> ignorePromptLogin = "true".equals(q.get("on"));
                case "/control/idp-omit-auth-time" -> omitAuthTime = "true".equals(q.get("on"));
                // every standing provider session now looks an hour old: far outside any permitted clock skew
                case "/control/idp-age" -> sessions.replaceAll((id, s) -> new Session(s.subject(), s.authTime().minus(Duration.ofHours(1))));
                case "/control/idp-state" -> { return "authenticated=" + authenticated.get() + " silent=" + silent.get() + " loggedOut=" + loggedOut.get(); }
                default -> { return null; }
            }
            return "ok";
        }
    }

    /** Signs the person in at once: an authorization endpoint without the login page (see {@link ProviderSessions} for who and when). */
    private void authorize(HttpExchange ex) throws java.io.IOException {
        Map<String, String> q = query(ex);
        boolean valid = clientId.equals(q.get("client_id")) && (app + "/api/auth/hosted/callback").equals(q.get("redirect_uri"))
                && "code".equals(q.get("response_type")) && "S256".equals(q.get("code_challenge_method")) && q.get("state") != null
                && q.get("nonce") != null && q.get("code_challenge") != null;
        if (!valid) { reply(ex, 400, null, "bad authorization request"); return; }
        String code = "code-" + UUID.randomUUID();
        stub.challengeByCode.put(code, q.get("code_challenge"));
        grants.put(code, new Grant(providerSessions.authorize(ex, q.get("prompt"), subjects.get(currentRole), clock.instant()), q.get("nonce")));
        reply(ex, 302, q.get("redirect_uri") + "?code=" + code + "&state=" + java.net.URLEncoder.encode(q.get("state"), StandardCharsets.UTF_8), "");
    }

    private void logout(HttpExchange ex) throws java.io.IOException {
        Map<String, String> q = query(ex);
        boolean valid = clientId.equals(q.get("client_id")) && q.get("logout_uri") != null && q.get("logout_uri").startsWith(app + "/");
        if (!valid) { reply(ex, 400, null, "bad logout request"); return; }
        providerSessions.logout(ex);
        reply(ex, 302, q.get("logout_uri"), "");
    }

    private String idTokenFor(String code) {
        try {
            Grant g = grants.get(code);
            if (g == null) throw new IllegalStateException("unknown code");
            JWTClaimsSet.Builder builder = new JWTClaimsSet.Builder().issuer(issuer).audience(clientId).subject(g.session().subject()).issueTime(Date.from(clock.instant()))
                    .expirationTime(Date.from(clock.instant().plusSeconds(300))).claim("nonce", g.nonce()).claim("token_use", "id");
            providerSessions.authTime(builder, g.session());
            JWTClaimsSet claims = builder.build();
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("rehearsal-k1").type(JOSEObjectType.JWT).build(), claims);
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Loopback-only: which synthetic person the next sign-in is, and their provider subject (the operator command needs it). */
    private void control(HttpExchange ex) throws java.io.IOException {
        Map<String, String> q = query(ex);
        String answer = providerSessions.control(ex.getRequestURI().getPath(), q);
        if (answer != null) { reply(ex, 200, null, answer); return; }
        String role = q.get("role");
        if (role == null || !subjects.containsKey(role)) { reply(ex, 404, null, "unknown"); return; }
        switch (ex.getRequestURI().getPath()) {
            case "/control/as" -> { currentRole = role; reply(ex, 200, null, "ok"); }
            case "/control/subject" -> reply(ex, 200, null, subjects.get(role));
            default -> reply(ex, 404, null, "unknown");
        }
    }
}
