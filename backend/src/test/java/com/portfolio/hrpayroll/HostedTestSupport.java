package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.hostedauth.HostedEndpointPolicy;
import com.portfolio.hrpayroll.hostedauth.HostedSessions;
import com.portfolio.hrpayroll.hostedauth.LoginTransactionStore;
import com.portfolio.hrpayroll.hostedauth.OpaqueValue;
import com.portfolio.hrpayroll.hostedauth.SessionCookies;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MvcResult;

/**
 * Shared test plumbing for starting the application in hosted mode against the disposable PostgreSQL (as the restricted runtime role,
 * exactly as a deployment would) with synthetic settings. TEST-ONLY. The loopback policy below is the one deliberate test exception;
 * it lives here, in test sources, and is never part of the application.
 */
final class HostedTestSupport {
    static final String ISSUER = "https://idp.example.invalid/pool-1";
    static final String ORIGIN = "https://app.example.invalid";
    static final String CLIENT_ID = "synthetic-client-id";
    static final String CLIENT_SECRET = "synthetic-" + UUID.randomUUID();
    static final String PKCE_KEY = randomKey();
    static final String CSRF_KEY = randomKey();

    /** The sign-in marker these tests' browser wrote (the application writes a fresh one per click). */
    static final String ATTEMPT = OpaqueValue.generate();

    private HostedTestSupport() {}

    static Cookie attemptCookie() {
        return new Cookie(SessionCookies.ATTEMPT, ATTEMPT);
    }

    /** What a signed-in browser holds: the sign-in secret and the proof of one transaction (the marker is {@link #ATTEMPT}). */
    record Credential(String secret, String proofName, String proof) {
        Cookie[] cookies() {
            return new Cookie[] {new Cookie(SessionCookies.SECRET, secret), new Cookie(proofName, proof), attemptCookie()};
        }

        /** As a Cookie request header. */
        String header() {
            return SessionCookies.SECRET + "=" + secret + "; " + proofName + "=" + proof + "; " + SessionCookies.ATTEMPT + "=" + ATTEMPT;
        }

        String binder(byte[] csrfKey) {
            return SessionCookies.binderFor(csrfKey, secret);
        }
    }

    /** The value this answer set under this name, or null (also when it only expired it). */
    static String cookieValue(MvcResult r, String name) {
        return r.getResponse().getHeaders(HttpHeaders.SET_COOKIE).stream().filter(c -> c.startsWith(name + "="))
                .map(c -> c.substring(name.length() + 1, c.indexOf(';'))).filter(v -> !v.isEmpty()).findFirst().orElse(null);
    }

    /** The proof cookie this answer issued, or null. */
    static Cookie issuedProof(MvcResult r) {
        return r.getResponse().getHeaders(HttpHeaders.SET_COOKIE).stream().filter(c -> c.startsWith(SessionCookies.PROOF_PREFIX))
                .map(c -> new Cookie(c.substring(0, c.indexOf('=')), c.substring(c.indexOf('=') + 1, c.indexOf(';'))))
                .filter(c -> !c.getValue().isEmpty()).findFirst().orElse(null);
    }

    /** The browser after a start and a successful callback, or null if the callback issued nothing. */
    static Credential credential(MvcResult start, MvcResult callback) {
        Cookie proof = issuedProof(callback);
        return proof == null ? null : new Credential(cookieValue(start, SessionCookies.SECRET), proof.getName(), proof.getValue());
    }

    /** A session made through the real transaction consume and the audited, atomic sign-in, without HTTP. */
    static Credential signIn(LoginTransactionStore transactions, HostedSessions sessions, byte[] csrfKey, UUID link) {
        String secret = OpaqueValue.generate();
        String binder = SessionCookies.binderFor(csrfKey, secret);
        LoginTransactionStore.Started s = transactions.start("/home", binder, ATTEMPT);
        UUID tx = transactions.consume(s.rawState(), binder).orElseThrow().id();
        return new Credential(secret, SessionCookies.proofName(tx), sessions.signIn(tx, link, binder, ATTEMPT).orElseThrow().proof());
    }

    /** The login transaction a proof cookie belongs to. */
    static UUID transactionOf(String proofName) {
        String hex = proofName.substring(SessionCookies.PROOF_PREFIX.length());
        return UUID.fromString(hex.replaceFirst("(.{8})(.{4})(.{4})(.{4})(.{12})", "$1-$2-$3-$4-$5"));
    }

    /** Asserts that the answer only expires proofs, and in particular never touches the secret or the binder. */
    static void assertOnlyExpiresProofs(MvcResult r) {
        assertThat(r.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).allSatisfy(c ->
                assertThat(c).startsWith(SessionCookies.PROOF_PREFIX).contains("=;").contains("Max-Age=0"));
    }

    static String randomKey() {
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        return Base64.getEncoder().encodeToString(b);
    }

    /** The test-only exception: plain http to 127.0.0.1 (the provider stub). Never available to the application. */
    @TestConfiguration
    static class LoopbackStubPolicy {
        @Bean @Primary HostedEndpointPolicy loopbackStubPolicy() {
            return new HostedEndpointPolicy() {
                @Override public void requireProviderEndpoint(String setting, URI uri) {
                    boolean ok = "https".equals(uri.getScheme()) || ("http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost()));
                    if (!ok) throw new IllegalArgumentException(setting + " must be https or the loopback stub");
                }
                @Override public void requireApplicationAddress(String setting, URI uri) {
                    if (!"https".equals(uri.getScheme())) throw new IllegalArgumentException(setting + " must be https");
                }
            };
        }
    }

    /** All required hosted settings. With a stub, the endpoints the backend actually calls point at it; otherwise they are inert https names. */
    static Map<String, String> settings(StubProvider stub) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("app.hosted.issuer", ISSUER);
        m.put("app.hosted.client-id", CLIENT_ID);
        m.put("app.hosted.client-secret", CLIENT_SECRET);
        m.put("app.hosted.app-origin", ORIGIN);
        m.put("app.hosted.redirect-uri", ORIGIN + "/api/auth/hosted/callback");
        m.put("app.hosted.authorize-endpoint", "https://idp.example.invalid/oauth2/authorize");
        m.put("app.hosted.token-endpoint", stub == null ? "https://auth.example.invalid/oauth2/token" : stub.tokenEndpoint());
        m.put("app.hosted.revocation-endpoint", stub == null ? "https://auth.example.invalid/oauth2/revoke" : stub.revocationEndpoint());
        m.put("app.hosted.logout-endpoint", "https://idp.example.invalid/logout");
        m.put("app.hosted.signed-out-uri", ORIGIN + "/login");
        m.put("app.hosted.discovery-uri", stub == null ? ISSUER + "/.well-known/openid-configuration" : stub.discoveryEndpoint());
        m.put("app.hosted.jwks-uri", stub == null ? ISSUER + "/.well-known/jwks.json" : stub.jwksEndpoint());
        m.put("app.hosted.pkce-key", PKCE_KEY);
        m.put("app.hosted.csrf-key", CSRF_KEY);
        return m;
    }

    /** The restricted runtime role, never the owner. */
    static Map<String, String> database() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("spring.datasource.url", IntegrationTestBase.POSTGRES.getJdbcUrl());
        m.put("spring.datasource.username", IntegrationTestBase.RUNTIME_ROLE);
        m.put("spring.datasource.password", IntegrationTestBase.RUNTIME_PASSWORD);
        return m;
    }

    /** The same truncation the integration tests use between tests: a clean schema with no accounts, audit rows or links. */
    static void cleanDatabase() {
        IntegrationTestBase.OWNER_JDBC.execute("TRUNCATE payslip_glossary_version, audit_event, salary_version, user_identity, employee, holiday, "
                + "holiday_calendar_year, company_payroll_settings, company_forfeiture_policy, payroll_run, idempotency_record, auth_login_transaction "
                + "RESTART IDENTITY CASCADE");
        IntegrationTestBase.OWNER_JDBC.execute("ALTER SEQUENCE employee_no_seq RESTART WITH 1");
    }

    static String[] args(Map<String, String> properties) {
        return properties.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new);
    }

    /** Starts the whole application in a servlet context on a random port (as a hosted server needs a web context). */
    static ConfigurableApplicationContext startServer(List<String> profiles, Map<String, String> properties) {
        return startServer(profiles, properties, new Class<?>[0]);
    }

    static ConfigurableApplicationContext startServer(List<String> profiles, Map<String, String> properties, Class<?>... extraSources) {
        Map<String, String> all = new LinkedHashMap<>(database());
        all.put("server.port", "0");
        all.putAll(properties);
        return new SpringApplicationBuilder(HrPayrollApplication.class).sources(extraSources).web(WebApplicationType.SERVLET)
                .profiles(profiles.toArray(new String[0])).run(args(all));
    }

    /** The one-shot cleanup run, as the given database role: no web setting here, application-maintenance.yml alone decides. */
    static ConfigurableApplicationContext startMaintenance(String user, String password, Map<String, String> properties, String... profiles) {
        Map<String, String> all = new LinkedHashMap<>(database());
        all.put("spring.datasource.username", user);
        all.put("spring.datasource.password", password);
        all.putAll(properties);
        return new SpringApplicationBuilder(HrPayrollApplication.class).profiles(profiles).run(args(all));
    }

    /** The one-shot operator run: no web setting here, so application-operator.yml alone decides (it must give no web server). */
    static ConfigurableApplicationContext startOperator(Map<String, String> properties) {
        Map<String, String> all = new LinkedHashMap<>(database());
        all.putAll(properties);
        return new SpringApplicationBuilder(HrPayrollApplication.class).profiles("hosted", "operator").run(args(all));
    }

    /** The whole cause chain's messages, for asserting what a refusal says (and does not say). */
    static String failureText(Throwable failure) {
        StringBuilder chain = new StringBuilder();
        for (Throwable t = failure; t != null; t = t.getCause()) chain.append(t.getMessage()).append(' ');
        return chain.toString();
    }

    static Throwable startFailure(List<String> profiles, Map<String, String> properties) {
        try (ConfigurableApplicationContext ignored = startServer(profiles, properties)) {
            return null;
        } catch (Throwable t) {
            return t;
        }
    }
}
