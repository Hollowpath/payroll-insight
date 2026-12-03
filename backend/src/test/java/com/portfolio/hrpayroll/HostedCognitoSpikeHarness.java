package com.portfolio.hrpayroll;

import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.OperationalClock;
import com.portfolio.hrpayroll.employee.MeService;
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
import com.portfolio.hrpayroll.hostedauth.ProviderTokenClient;
import com.portfolio.hrpayroll.hostedauth.RefreshTokenRevoker;
import com.portfolio.hrpayroll.hostedauth.RemoteKeySettings;
import com.portfolio.hrpayroll.hostedauth.RemoteKeySource;
import com.portfolio.hrpayroll.hostedauth.SessionStore;
import com.portfolio.hrpayroll.security.AuthMode;
import com.portfolio.hrpayroll.security.HostedSecurityChain;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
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
 * TEST-ONLY harness for the Cognito confidential-client spike (R-12 and BT-1, docs/hosted-cognito-spike.md). It does nothing unless
 * -Dspike.harness=true and its name matches no surefire include. Like HostedSmokeHarness it is a 'local'-profile application with the
 * AuthMode bean overridden to HOSTED (so the production startup guard is satisfied and untouched), on a real port, against a
 * disposable PostgreSQL container, but the provider is a REAL Cognito pool: nothing is stubbed. Configuration comes from the
 * environment (SPIKE_ISSUER, SPIKE_DOMAIN_HOST, SPIKE_CLIENT_ID, SPIKE_SECRET_FILE, SPIKE_DIR); the client secret is read from a
 * private file and is never printed or passed on a command line.
 *
 * <p>The token client and the revoker are wrapped by counting decorators so the script can prove "exactly one token request" and
 * whether a refresh token was issued and revoked. The loopback control port returns plain-text counts and booleans only: no token,
 * code, subject, cookie or secret ever leaves this JVM through it.
 */
@EnabledIfSystemProperty(named = "spike.harness", matches = "true")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = "server.port=18081")
@Import(HostedCognitoSpikeHarness.Wiring.class)
class HostedCognitoSpikeHarness extends IntegrationTestBase {
    static final String APP = System.getProperty("smoke.appOrigin", "https://app.localhost:8443");
    static final Clock CLOCK = Clock.systemUTC();
    static final AtomicInteger TOKEN_REQUESTS = new AtomicInteger(), TOKEN_FAILURES = new AtomicInteger(), REFRESH_ISSUED = new AtomicInteger(),
            REVOKE_CALLS = new AtomicInteger(), REVOKE_CONFIRMED = new AtomicInteger();
    static volatile HostedProvisioning provisioning;
    static volatile JdbcTemplate jdbc;

    static String env(String name) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) throw new IllegalStateException("missing environment variable " + name);
        return v;
    }
    static String issuer() { return env("SPIKE_ISSUER"); }
    static String domain() { return "https://" + env("SPIKE_DOMAIN_HOST"); }

    static Attestation att() { return new Attestation("spike-operator", "EVD_SPIKE", "COGNITO-SPIKE", true); }

    static Map<String, String> query(HttpExchange ex) {
        Map<String, String> m = new HashMap<>();
        String raw = ex.getRequestURI().getRawQuery();
        if (raw != null) for (String pair : raw.split("&")) {
            String[] kv = pair.split("=", 2);
            m.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8), kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
        }
        return m;
    }

    static void reply(HttpExchange ex, int status, String body) throws java.io.IOException {
        byte[] out = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, out.length == 0 ? -1 : out.length);
        if (out.length > 0) ex.getResponseBody().write(out);
        ex.close();
    }

    /** Loopback control: counts and booleans only. */
    static void control(HttpExchange ex) throws java.io.IOException {
        String path = ex.getRequestURI().getPath();
        Map<String, String> q = query(ex);
        String answer;
        try {
            switch (path) {
                case "/control/provision-admin" -> answer = provisioning.provisionAdmin(issuer(), q.get("sub"), "admin@example.invalid", "Spike Admin", att()).name();
                case "/control/counters" -> answer = "tokenRequests=" + TOKEN_REQUESTS.get() + " tokenFailures=" + TOKEN_FAILURES.get()
                        + " refreshIssued=" + REFRESH_ISSUED.get() + " revokeCalls=" + REVOKE_CALLS.get() + " revokeConfirmed=" + REVOKE_CONFIRMED.get();
                case "/control/counters/reset" -> {
                    for (AtomicInteger c : new AtomicInteger[] {TOKEN_REQUESTS, TOKEN_FAILURES, REFRESH_ISSUED, REVOKE_CALLS, REVOKE_CONFIRMED}) c.set(0);
                    answer = "ok";
                }
                case "/control/db" -> answer = "sessions=" + count("SELECT count(*) FROM auth_session")
                        + " revoked=" + count("SELECT count(*) FROM auth_session WHERE revoked_at IS NOT NULL")
                        + " logoutRevoked=" + count("SELECT count(*) FROM auth_session WHERE revoked_reason = 'LOGOUT'")
                        + " transactions=" + count("SELECT count(*) FROM auth_login_transaction")
                        + " consumed=" + count("SELECT count(*) FROM auth_login_transaction WHERE consumed_at IS NOT NULL")
                        + " hashesOnly=" + count("SELECT count(*) FROM auth_session WHERE token_hash ~ '^[0-9a-f]{64}$'");
                /* The most recent login transaction: was it consumed, and how many sessions did it produce? (BT-1 step 7) */
                case "/control/last-transaction" -> answer = "consumed=" + count("SELECT count(*) FROM (SELECT id, consumed_at FROM auth_login_transaction ORDER BY created_at DESC LIMIT 1) t WHERE consumed_at IS NOT NULL")
                        + " sessions=" + count("SELECT count(*) FROM auth_session s WHERE s.login_transaction_id = (SELECT id FROM auth_login_transaction ORDER BY created_at DESC LIMIT 1)");
                case "/control/health" -> answer = "ok";
                default -> { reply(ex, 404, "unknown"); return; }
            }
        } catch (RuntimeException e) {
            reply(ex, 409, e.getMessage() == null ? "refused" : e.getMessage().replaceAll("\\s+", " "));          // the refusal reason code only
            return;
        }
        reply(ex, 200, answer);
    }

    static long count(String sql) {
        Long n = jdbc.queryForObject(sql, Long.class);
        return n == null ? 0 : n;
    }

    @TestConfiguration
    static class Wiring {
        @Bean @Primary AuthMode hostedAuthMode() { return AuthMode.HOSTED; }

        @Bean HostedAuthSettings hostedSettings() throws Exception {
            SecureRandom r = new SecureRandom();
            byte[] pkce = new byte[32], csrf = new byte[32];
            r.nextBytes(pkce);
            r.nextBytes(csrf);
            String secret = Files.readString(Path.of(env("SPIKE_SECRET_FILE")), StandardCharsets.UTF_8).trim();
            return new HostedAuthSettings(issuer(), env("SPIKE_CLIENT_ID"), secret, URI.create(APP + "/api/auth/hosted/callback"),
                    URI.create(domain() + "/oauth2/authorize"), URI.create(domain() + "/oauth2/token"), pkce, Duration.ofSeconds(8), Duration.ofSeconds(60),
                    csrf, APP, URI.create(domain() + "/logout"), URI.create(APP + "/login"));
        }
        @Bean IdentityLinkStore hostedLinks(JdbcTemplate jdbc) { return new IdentityLinkStore(jdbc, new OperationalClock(CLOCK)); }
        @Bean LoginTransactionStore hostedTransactions(JdbcTemplate jdbc) { return new LoginTransactionStore(jdbc, new OperationalClock(CLOCK)); }
        @Bean SessionStore hostedSessionStore(JdbcTemplate jdbc) { return new SessionStore(jdbc, new OperationalClock(CLOCK)); }
        @Bean HostedSessions hostedSessions(SessionStore store, AuditService audit, PlatformTransactionManager tm, HostedAuthSettings s) {
            return new HostedSessions(store, audit, new TransactionTemplate(tm), s.issuer());
        }
        @Bean HostedLoginService hostedLogin(HostedAuthSettings s, LoginTransactionStore tx, HostedSessions sessions, IdentityLinkStore links) {
            // Real discovery and JWKS: the issuer is https://cognito-idp.<region>.amazonaws.com/<pool>, both documents live under it.
            RemoteKeySource keys = new RemoteKeySource(new RemoteKeySettings(s.issuer(), URI.create(s.issuer() + "/.well-known/openid-configuration"),
                    URI.create(s.issuer() + "/.well-known/jwks.json"), Duration.ofSeconds(600), Duration.ofSeconds(300), Duration.ofSeconds(30),
                    Duration.ofSeconds(4)), CLOCK);
            ProviderTokenClient real = new HttpProviderTokenClient(s);
            ProviderTokenClient counted = (code, verifier) -> {
                TOKEN_REQUESTS.incrementAndGet();
                try {
                    ProviderTokenClient.ProviderTokens t = real.exchange(code, verifier);
                    if (t.refreshToken() != null) REFRESH_ISSUED.incrementAndGet();
                    return t;
                } catch (ProviderTokenClient.ProviderException e) {
                    TOKEN_FAILURES.incrementAndGet();
                    throw e;
                }
            };
            RefreshTokenRevoker realRevoker = new HttpRefreshTokenRevoker(s, URI.create(domain() + "/oauth2/revoke"), Duration.ofSeconds(5));
            RefreshTokenRevoker countedRevoker = token -> {
                REVOKE_CALLS.incrementAndGet();
                boolean ok = realRevoker.revoke(token);
                if (ok) REVOKE_CONFIRMED.incrementAndGet();
                return ok;
            };
            return new HostedLoginService(s, tx, sessions, links, counted, new IdTokenValidator(s, keys, CLOCK), countedRevoker);
        }
        @Bean HostedProvisioning hostedProvisioning(JdbcTemplate jdbc, PlatformTransactionManager tm, AuditService audit, IdentityLinkStore links) {
            return new HostedProvisioning(jdbc, new TransactionTemplate(tm), audit, links, new OperationalClock(CLOCK), issuer(), Set.of("EVD_SPIKE"));
        }
        @Bean EmployeeIdentityLinks employeeLinks(JdbcTemplate jdbc, PlatformTransactionManager tm, AuditService audit, IdentityLinkStore links) {
            return new EmployeeIdentityLinks(jdbc, new TransactionTemplate(tm), audit, links, issuer());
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
    @RestController static class TestLinkEndpoints extends IdentityLinkEndpoints {
        TestLinkEndpoints(EmployeeIdentityLinks links) { super(links); }
    }

    @Autowired HostedProvisioning provisioningBean;
    @Autowired JdbcTemplate jdbcBean;

    /** Serves until the script creates the stop file (or 40 minutes pass). Writes the ready file (ports only) once everything listens. */
    @Test
    void serveForTheCognitoSpike() throws Exception {
        provisioning = provisioningBean;
        jdbc = jdbcBean;
        HttpServer control = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        control.createContext("/control", HostedCognitoSpikeHarness::control);
        control.start();
        Path dir = Path.of(env("SPIKE_DIR"));
        Files.createDirectories(dir);
        Files.deleteIfExists(dir.resolve("stop"));
        Files.writeString(dir.resolve("ready.json"), "{\"controlPort\":" + control.getAddress().getPort() + ",\"backendPort\":18081}");
        try {
            long deadline = System.nanoTime() + Duration.ofMinutes(40).toNanos();
            while (!Files.exists(dir.resolve("stop")) && System.nanoTime() < deadline) Thread.sleep(500);
        } finally {
            control.stop(0);
        }
    }
}
