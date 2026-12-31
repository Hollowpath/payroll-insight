package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.hostedauth.HostedAuthEndpoints;
import com.portfolio.hrpayroll.hostedauth.HostedEndpointPolicy;
import com.portfolio.hrpayroll.hostedauth.OpaqueValue;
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

    private HostedTestSupport() {}

    /** A test browser's name for a session value: the server ranks by value, so any name of the family works; this one is stable. */
    static String cookieName(String value) {
        return HostedAuthEndpoints.SESSION_COOKIE_PREFIX + OpaqueValue.hash(value).substring(0, 16);
    }

    static Cookie sessionCookie(String value) {
        return new Cookie(cookieName(value), value);
    }

    private static String setCookieValue(MvcResult r, boolean marker) {
        return r.getResponse().getHeaders(HttpHeaders.SET_COOKIE).stream().filter(c -> c.startsWith(HostedAuthEndpoints.SESSION_COOKIE_PREFIX))
                .map(c -> c.substring(c.indexOf('=') + 1, c.indexOf(';'))).filter(v -> !v.isEmpty() && v.startsWith("m1.") == marker).findFirst().orElse(null);
    }

    /** The session value this answer issued, or null. */
    static String issuedSessionValue(MvcResult r) {
        return setCookieValue(r, false);
    }

    /** The marker value this answer set, or null. */
    static String markerValue(MvcResult r) {
        return setCookieValue(r, true);
    }

    /** Asserts that the answer's only cookie is one marker (which authenticates nothing and deletes nothing). */
    static void assertOnlyAMarker(MvcResult r) {
        List<String> cookies = r.getResponse().getHeaders(HttpHeaders.SET_COOKIE);
        assertThat(cookies).hasSize(1);
        assertThat(cookies.get(0)).startsWith(HostedAuthEndpoints.SESSION_COOKIE_PREFIX).contains("=m1.").contains("Max-Age=28800")
                .contains("Secure").contains("HttpOnly").contains("SameSite=Strict");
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
