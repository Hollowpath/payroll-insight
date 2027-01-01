package com.portfolio.hrpayroll;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.OperationalClock;
import com.portfolio.hrpayroll.employee.MeService;
import com.portfolio.hrpayroll.hostedauth.AccountEmailChangeService;
import com.portfolio.hrpayroll.hostedauth.AccountEmailEndpoints;
import com.portfolio.hrpayroll.hostedauth.Attestation;
import com.portfolio.hrpayroll.hostedauth.EmployeeIdentityLinks;
import com.portfolio.hrpayroll.hostedauth.HostedAuthEndpoints;
import com.portfolio.hrpayroll.hostedauth.HostedAuthSettings;
import com.portfolio.hrpayroll.hostedauth.HostedLoginService;
import com.portfolio.hrpayroll.hostedauth.HostedProvisioning;
import com.portfolio.hrpayroll.hostedauth.HostedSessionEndpoints;
import com.portfolio.hrpayroll.hostedauth.HostedSessionFilter;
import com.portfolio.hrpayroll.hostedauth.HostedSessions;
import com.portfolio.hrpayroll.hostedauth.HttpProviderTokenClient;
import com.portfolio.hrpayroll.hostedauth.HttpRefreshTokenRevoker;
import com.portfolio.hrpayroll.hostedauth.IdTokenValidator;
import com.portfolio.hrpayroll.hostedauth.IdentityLinkEndpoints;
import com.portfolio.hrpayroll.hostedauth.IdentityLinkStore;
import com.portfolio.hrpayroll.hostedauth.LoginTransactionStore;
import com.portfolio.hrpayroll.hostedauth.RemoteKeySettings;
import com.portfolio.hrpayroll.hostedauth.RemoteKeySource;
import com.portfolio.hrpayroll.hostedauth.SessionStore;
import com.portfolio.hrpayroll.hostedauth.StepUpTokens;
import com.portfolio.hrpayroll.security.AuthMode;
import com.portfolio.hrpayroll.security.HostedSecurityChain;
import com.sun.net.httpserver.HttpExchange;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

/**
 * TEST-ONLY harness for the real-browser smoke test (smoke/README in docs/hosted-smoke-test.md). It is never part of a normal run: it
 * does nothing unless -Dsmoke.harness=true, and its name matches no surefire include. It starts the integrated hosted backend (a
 * 'local'-profile application, so the production startup guard is satisfied and untouched, with the AuthMode bean overridden to
 * HOSTED exactly as HostedEndToEndIT does) on a real port, against a disposable PostgreSQL container, together with a provider stub
 * that is the browser-visible "other site": /authorize (instant, no login page), /logout and loopback-only control endpoints.
 * The browser script drives everything over HTTPS through nginx. All data is synthetic; nothing here prints a secret.
 */
@EnabledIfSystemProperty(named = "smoke.harness", matches = "true")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = "server.port=18081")
@Import(HostedSmokeHarness.Wiring.class)
class HostedSmokeHarness extends IntegrationTestBase {
    static final String APP = System.getProperty("smoke.appOrigin", "https://app.localhost:8443");
    static final String IDP = System.getProperty("smoke.idpOrigin", "https://127.0.0.1:9443");
    static final String ISSUER = IDP + "/pool-1";
    static final String CLIENT_ID = "smoke-client-id";
    static final String CLIENT_SECRET = "smoke-" + UUID.randomUUID();
    static final Clock CLOCK = Clock.systemUTC();
    static final StubProvider STUB;
    static final RSAKey KEY;
    /** Synthetic provider subjects per role; they never leave this JVM except through the loopback control endpoint. */
    static final Map<String, String> SUBJECTS = Map.of("admin", "smoke-admin-" + UUID.randomUUID(), "officer", "smoke-officer-" + UUID.randomUUID(),
            "employee", "smoke-employee-" + UUID.randomUUID(), "unlinked", "smoke-unlinked-" + UUID.randomUUID());
    record Grant(HostedRehearsalStub.ProviderSessions.Session session, String nonce) {}
    static final HostedRehearsalStub.ProviderSessions PROVIDER_SESSIONS = new HostedRehearsalStub.ProviderSessions();
    static final Map<String, Grant> GRANTS = new ConcurrentHashMap<>();
    static volatile String currentRole = "admin";
    static volatile HostedProvisioning provisioning;
    /** When set, the next token exchanges wait (at most 9 s, inside both the client timeout and the 15 s issuing deadline). */
    static volatile CountDownLatch exchangeHold;
    static volatile boolean exchangeWaiting;

    static {
        try {
            STUB = new StubProvider(ISSUER, CLIENT_ID, CLIENT_SECRET);
            KEY = new RSAKeyGenerator(2048).keyID("smoke-k1").generate();
            STUB.servedKeys = List.of(KEY);
            STUB.idTokenForCode = HostedSmokeHarness::idTokenFor;
            STUB.refreshToken = "smoke-refresh-token";                 // a step-up is refused without one; an ordinary sign-in revokes it
            STUB.onExchange = HostedSmokeHarness::awaitExchangeRelease;
            STUB.context("/authorize", HostedSmokeHarness::authorize);
            STUB.context("/logout", HostedSmokeHarness::logout);
            STUB.context("/control", HostedSmokeHarness::control);
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    static void awaitExchangeRelease() {
        CountDownLatch hold = exchangeHold;
        if (hold == null) return;
        exchangeWaiting = true;
        try {
            hold.await(9, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- the provider's browser-facing side --------------------------------------------------------------------------------

    static Map<String, String> query(HttpExchange ex) {
        Map<String, String> m = new HashMap<>();
        String raw = ex.getRequestURI().getRawQuery();
        if (raw != null) for (String pair : raw.split("&")) {
            String[] kv = pair.split("=", 2);
            m.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8), kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
        }
        return m;
    }

    static void reply(HttpExchange ex, int status, String location, String body) throws java.io.IOException {
        ex.getResponseHeaders().add("Cache-Control", "no-store");
        if (location != null) ex.getResponseHeaders().add("Location", location);
        byte[] out = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, out.length == 0 ? -1 : out.length);
        if (out.length > 0) ex.getResponseBody().write(out);
        ex.close();
    }

    /** Signs the person in at once, minus the login page: as the role the script selected, or silently from a standing provider session. */
    static void authorize(HttpExchange ex) throws java.io.IOException {
        Map<String, String> q = query(ex);
        boolean valid = CLIENT_ID.equals(q.get("client_id")) && (APP + "/api/auth/hosted/callback").equals(q.get("redirect_uri"))
                && "code".equals(q.get("response_type")) && "S256".equals(q.get("code_challenge_method")) && q.get("state") != null
                && q.get("nonce") != null && q.get("code_challenge") != null;
        if (!valid) { reply(ex, 400, null, "bad authorization request"); return; }
        String code = "code-" + UUID.randomUUID();
        STUB.challengeByCode.put(code, q.get("code_challenge"));
        GRANTS.put(code, new Grant(PROVIDER_SESSIONS.authorize(ex, q.get("prompt"), SUBJECTS.get(currentRole), CLOCK.instant()), q.get("nonce")));
        reply(ex, 302, q.get("redirect_uri") + "?code=" + code + "&state=" + java.net.URLEncoder.encode(q.get("state"), StandardCharsets.UTF_8), "");
    }

    static void logout(HttpExchange ex) throws java.io.IOException {
        Map<String, String> q = query(ex);
        boolean valid = CLIENT_ID.equals(q.get("client_id")) && q.get("logout_uri") != null && q.get("logout_uri").startsWith(APP + "/");
        if (!valid) { reply(ex, 400, null, "bad logout request"); return; }
        PROVIDER_SESSIONS.logout(ex);
        reply(ex, 302, q.get("logout_uri"), "");
    }

    static String idTokenFor(String code) {
        try {
            Grant g = GRANTS.get(code);
            if (g == null) throw new IllegalStateException("unknown code");
            JWTClaimsSet.Builder builder = new JWTClaimsSet.Builder().issuer(ISSUER).audience(CLIENT_ID).subject(g.session().subject()).issueTime(Date.from(CLOCK.instant()))
                    .expirationTime(Date.from(CLOCK.instant().plusSeconds(300))).claim("nonce", g.nonce()).claim("token_use", "id");
            PROVIDER_SESSIONS.authTime(builder, g.session());
            JWTClaimsSet claims = builder.build();
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("smoke-k1").type(JOSEObjectType.JWT).build(), claims);
            jwt.sign(new RSASSASigner(KEY));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Loopback-only control surface for the script (the nginx proxy never forwards /control). Plain text answers, no secrets. */
    static void control(HttpExchange ex) throws java.io.IOException {
        String path = ex.getRequestURI().getPath();
        Map<String, String> q = query(ex);
        String answer;
        try {
            switch (path) {
                case "/control/as" -> {
                    if (!SUBJECTS.containsKey(q.get("role"))) throw new IllegalArgumentException("role");
                    currentRole = q.get("role");
                    answer = "ok";
                }
                case "/control/subject" -> answer = SUBJECTS.get(q.get("role"));
                case "/control/provision-admin" -> answer = provisioning.provisionAdmin(ISSUER, SUBJECTS.get("admin"), "admin@example.invalid", "Smoke Admin", att()).name();
                case "/control/link-officer" -> answer = provisioning.linkOfficer(ISSUER, SUBJECTS.get("officer"), att()).name();
                case "/control/health" -> answer = "ok";
                case "/control/expire-sessions" -> answer = "expired=" + expireSessions();
                case "/control/expire-newest-session" -> answer = "expired=" + expireNewestSession();
                case "/control/hold-exchange" -> {
                    exchangeWaiting = false;
                    exchangeHold = new CountDownLatch(1);
                    answer = "ok";
                }
                case "/control/exchange-waiting" -> answer = "waiting=" + exchangeWaiting;
                case "/control/release-exchange" -> {
                    CountDownLatch hold = exchangeHold;
                    exchangeHold = null;
                    if (hold != null) hold.countDown();
                    answer = "ok";
                }
                default -> {
                    answer = PROVIDER_SESSIONS.control(path, q);
                    if (answer == null) { reply(ex, 404, null, "unknown"); return; }
                }
            }
        } catch (RuntimeException e) {
            reply(ex, 409, null, e.getMessage() == null ? "refused" : e.getMessage());          // the refusal reason code only
            return;
        }
        reply(ex, 200, null, answer);
    }

    /**
     * Pushes every unrevoked session past its 30-minute idle limit by moving all three of its times back together (so the table's
     * constraints still hold). The database forbids this to the application, so it runs as the owner with the update guard off: only
     * ever against the disposable test database.
     */
    static int expireSessions() {
        return expire("revoked_at IS NULL");
    }

    /** The same, for only the unrevoked session whose sign-in started last; older ones stay live. */
    static int expireNewestSession() {
        return expire("id = (SELECT s.id FROM auth_session s JOIN auth_login_transaction t ON t.id = s.login_transaction_id "
                + "WHERE s.revoked_at IS NULL ORDER BY t.created_at DESC, s.created_at DESC, s.id DESC LIMIT 1)");
    }

    private static int expire(String where) {
        OWNER_JDBC.execute("ALTER TABLE auth_session DISABLE TRIGGER auth_session_update_guard");
        try {
            return OWNER_JDBC.update("UPDATE auth_session SET created_at = created_at - interval '31 minutes', "
                    + "last_seen_at = last_seen_at - interval '31 minutes', expires_at = expires_at - interval '31 minutes' WHERE " + where);
        } finally {
            OWNER_JDBC.execute("ALTER TABLE auth_session ENABLE TRIGGER auth_session_update_guard");
        }
    }

    static Attestation att() { return new Attestation("smoke-operator", "EVD_SMOKE", "SMOKE-RUN", true); }

    // ---- wiring: the same beans as HostedEndToEndIT, with real-site settings ---------------------------------------------------

    @TestConfiguration
    static class Wiring {
        @Bean @Primary AuthMode hostedAuthMode() { return AuthMode.HOSTED; }

        @Bean HostedAuthSettings hostedSettings() {
            SecureRandom r = new SecureRandom();
            byte[] pkce = new byte[32], csrf = new byte[32];
            r.nextBytes(pkce);
            r.nextBytes(csrf);
            return new HostedAuthSettings(ISSUER, CLIENT_ID, CLIENT_SECRET, URI.create(APP + "/api/auth/hosted/callback"), URI.create(IDP + "/authorize"),
                    URI.create(STUB.tokenEndpoint()), pkce, Duration.ofSeconds(10), Duration.ofSeconds(60), csrf, APP, URI.create(IDP + "/logout"), URI.create(APP + "/login"));
        }
        @Bean IdentityLinkStore hostedLinks(JdbcTemplate jdbc) { return new IdentityLinkStore(jdbc, new OperationalClock(CLOCK)); }
        @Bean LoginTransactionStore hostedTransactions(JdbcTemplate jdbc) { return new LoginTransactionStore(jdbc, new OperationalClock(CLOCK)); }
        @Bean SessionStore hostedSessionStore(JdbcTemplate jdbc) { return new SessionStore(jdbc, new OperationalClock(CLOCK)); }
        @Bean HostedSessions hostedSessions(SessionStore store, AuditService audit, PlatformTransactionManager tm, HostedAuthSettings s) {
            return new HostedSessions(store, audit, new TransactionTemplate(tm), s.issuer()).withStepUp(stepUpTokensHolder);
        }
        private final StepUpTokens stepUpTokensHolder = new StepUpTokens(CLOCK, token -> true);
        @Bean HostedLoginService hostedLogin(HostedAuthSettings s, LoginTransactionStore tx, HostedSessions sessions, IdentityLinkStore links) {
            RemoteKeySource keys = new RemoteKeySource(new RemoteKeySettings(ISSUER, URI.create(STUB.discoveryEndpoint()), URI.create(STUB.jwksEndpoint()),
                    Duration.ofSeconds(600), Duration.ofSeconds(300), Duration.ofSeconds(30), Duration.ofSeconds(3)), CLOCK);
            return new HostedLoginService(s, tx, sessions, links, new HttpProviderTokenClient(s), new IdTokenValidator(s, keys, CLOCK),
                    new HttpRefreshTokenRevoker(s, URI.create(STUB.revocationEndpoint()), Duration.ofSeconds(1))).withStepUp(stepUpTokensHolder);
        }
        /** Login-email endpoints, so a step-up can be started from the browser. No provider account client: no change is ever made. */
        @Bean TestEmailEndpoints hostedEmailEndpoints(JdbcTemplate jdbc, PlatformTransactionManager tm, AuditService audit, HostedLoginService login) {
            return new TestEmailEndpoints(new AccountEmailChangeService(jdbc, new TransactionTemplate(tm), audit, new OperationalClock(CLOCK), ISSUER, null, stepUpTokensHolder), login);
        }
        @Bean HostedProvisioning hostedProvisioning(JdbcTemplate jdbc, PlatformTransactionManager tm, AuditService audit, IdentityLinkStore links) {
            return new HostedProvisioning(jdbc, new TransactionTemplate(tm), audit, links, new OperationalClock(CLOCK), ISSUER, Set.of("EVD_SMOKE"));
        }
        @Bean EmployeeIdentityLinks employeeLinks(JdbcTemplate jdbc, PlatformTransactionManager tm, AuditService audit, IdentityLinkStore links) {
            return new EmployeeIdentityLinks(jdbc, new TransactionTemplate(tm), audit, links, ISSUER);
        }
        @Bean TestAuthEndpoints hostedAuthEndpoints(HostedLoginService service) { return new TestAuthEndpoints(service); }
        @Bean TestSessionEndpoints hostedSessionEndpoints(HostedSessions sessions, MeService me, HostedAuthSettings s) { return new TestSessionEndpoints(sessions, me, s); }
        @Bean TestLinkEndpoints hostedLinkEndpoints(EmployeeIdentityLinks links) { return new TestLinkEndpoints(links); }

        @Bean @Order(Ordered.HIGHEST_PRECEDENCE)
        SecurityFilterChain hostedFilterChain(HttpSecurity http, AuthMode mode, SessionStore sessions, HostedAuthSettings s, ObjectMapper mapper,
                                              AuthenticationEntryPoint entryPoint, AccessDeniedHandler denied) throws Exception {
            return HostedSecurityChain.build(http, mode, new HostedSessionFilter(sessions, s, mapper), entryPoint, denied);
        }
    }

    @RestController static class TestAuthEndpoints extends HostedAuthEndpoints {
        TestAuthEndpoints(HostedLoginService service) { super(service); }
    }
    @RestController static class TestSessionEndpoints extends HostedSessionEndpoints {
        TestSessionEndpoints(HostedSessions sessions, MeService me, HostedAuthSettings settings) { super(sessions, me, settings); }
    }
    @RestController static class TestEmailEndpoints extends AccountEmailEndpoints {
        TestEmailEndpoints(AccountEmailChangeService service, HostedLoginService login) { super(service, login); }
    }
    @RestController static class TestLinkEndpoints extends IdentityLinkEndpoints {
        TestLinkEndpoints(EmployeeIdentityLinks links) { super(links); }
    }

    @Autowired HostedProvisioning provisioningBean;

    /** Serves until the script creates the stop file (or 40 minutes pass). Writes the ready file (ports only) once everything listens. */
    @Test
    void serveForTheBrowserSmokeTest() throws Exception {
        provisioning = provisioningBean;
        Path dir = Path.of(System.getProperty("smoke.dir", ".local/smoke"));
        Files.createDirectories(dir);
        Files.deleteIfExists(dir.resolve("stop"));
        Files.writeString(dir.resolve("ready.json"), "{\"stubPort\":" + STUB.port() + ",\"backendPort\":18081}");
        long deadline = System.nanoTime() + Duration.ofMinutes(40).toNanos();
        while (!Files.exists(dir.resolve("stop")) && System.nanoTime() < deadline) Thread.sleep(500);
    }
}
