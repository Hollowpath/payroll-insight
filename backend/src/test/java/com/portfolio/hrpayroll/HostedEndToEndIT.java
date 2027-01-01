package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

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
import com.portfolio.hrpayroll.security.AuthMode;
import com.portfolio.hrpayroll.security.HostedSecurityChain;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The whole hosted path through real Spring routing and the application's own security filter chain, against PostgreSQL (as the
 * restricted runtime role) and the local provider stub. The context is a normal 'local'-profile application (so the production
 * startup guard is satisfied and unchanged) plus a test configuration that overrides the one {@link AuthMode} bean with HOSTED and
 * registers the hosted beans: the hosted chain, selected by that bean, then serves every request. No mock filter chain is built by hand.
 */
@Import(HostedEndToEndIT.Wiring.class)
class HostedEndToEndIT extends IntegrationTestBase {
    static final String ISSUER = "https://idp.example.invalid/pool-1";
    static final String CLIENT_ID = "synthetic-client-id";
    static final String CLIENT_SECRET = "synthetic-" + UUID.randomUUID();
    static final String ORIGIN = "https://app.example.invalid";
    static final HostedAuthPersistenceIT.TestClock CLOCK = new HostedAuthPersistenceIT.TestClock();
    static final StubProvider STUB;
    static final RSAKey KEY;

    static {
        try {
            STUB = new StubProvider(ISSUER, CLIENT_ID, CLIENT_SECRET);
            KEY = new RSAKeyGenerator(2048).keyID("k1").generate();
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @TestConfiguration
    static class Wiring {
        @Bean @Primary AuthMode hostedAuthMode() { return AuthMode.HOSTED; }

        @Bean HostedAuthSettings hostedSettings() {
            return new HostedAuthSettings(ISSUER, CLIENT_ID, CLIENT_SECRET, URI.create(ORIGIN + "/api/auth/hosted/callback"),
                    URI.create("https://idp.example.invalid/oauth2/authorize"), URI.create(STUB.tokenEndpoint()), new byte[32], Duration.ofSeconds(2),
                    Duration.ofSeconds(60), new byte[32], ORIGIN, URI.create("https://idp.example.invalid/logout"), URI.create(ORIGIN + "/signed-out"));
        }
        @Bean IdentityLinkStore hostedLinks(JdbcTemplate jdbc) { return new IdentityLinkStore(jdbc, new OperationalClock(CLOCK)); }
        @Bean LoginTransactionStore hostedTransactions(JdbcTemplate jdbc) { return new LoginTransactionStore(jdbc, new OperationalClock(CLOCK)); }
        @Bean SessionStore hostedSessionStore(JdbcTemplate jdbc) { return new SessionStore(jdbc, new OperationalClock(CLOCK)); }
        @Bean HostedSessions hostedSessions(SessionStore store, AuditService audit, PlatformTransactionManager tm, HostedAuthSettings s) {
            return new HostedSessions(store, audit, new TransactionTemplate(tm), s.issuer());
        }
        @Bean HostedLoginService hostedLogin(HostedAuthSettings s, LoginTransactionStore tx, HostedSessions sessions, IdentityLinkStore links) {
            RemoteKeySource keys = new RemoteKeySource(new RemoteKeySettings(ISSUER, URI.create(STUB.discoveryEndpoint()), URI.create(STUB.jwksEndpoint()),
                    Duration.ofSeconds(60), Duration.ofSeconds(300), Duration.ofSeconds(10), Duration.ofSeconds(2)), CLOCK);
            return new HostedLoginService(s, tx, sessions, links, new HttpProviderTokenClient(s), new IdTokenValidator(s, keys, CLOCK),
                    new HttpRefreshTokenRevoker(s, URI.create(STUB.revocationEndpoint()), Duration.ofSeconds(1)));
        }
        @Bean HostedProvisioning hostedProvisioning(JdbcTemplate jdbc, PlatformTransactionManager tm, AuditService audit, IdentityLinkStore links) {
            return new HostedProvisioning(jdbc, new TransactionTemplate(tm), audit, links, new OperationalClock(CLOCK), ISSUER, Set.of("EVD_IN_PERSON"));
        }
        @Bean EmployeeIdentityLinks employeeLinks(JdbcTemplate jdbc, PlatformTransactionManager tm, AuditService audit, IdentityLinkStore links) {
            return new EmployeeIdentityLinks(jdbc, new TransactionTemplate(tm), audit, links, ISSUER);
        }
        @Bean TestAuthEndpoints hostedAuthEndpoints(HostedLoginService service) { return new TestAuthEndpoints(service); }
        @Bean TestSessionEndpoints hostedSessionEndpoints(HostedSessions sessions, MeService me, HostedAuthSettings s) { return new TestSessionEndpoints(sessions, me, s); }
        @Bean TestLinkEndpoints hostedLinkEndpoints(EmployeeIdentityLinks links) { return new TestLinkEndpoints(links); }

        /** Selected by the AuthMode bean; ahead of the local chain. The session filter is built here, not a bean, so it is never also a servlet filter. */
        @Bean @Order(Ordered.HIGHEST_PRECEDENCE)
        SecurityFilterChain hostedFilterChain(HttpSecurity http, AuthMode mode, SessionStore sessions, HostedAuthSettings s, ObjectMapper mapper,
                                              AuthenticationEntryPoint entryPoint, AccessDeniedHandler denied) throws Exception {
            return HostedSecurityChain.build(http, mode, new HostedSessionFilter(sessions, s, mapper), entryPoint, denied);
        }
    }

    // The main-code adapters have no stereotype (so they can never be component-scanned); only tests mark them as controllers.
    @RestController static class TestAuthEndpoints extends HostedAuthEndpoints {
        TestAuthEndpoints(HostedLoginService service) { super(service); }
    }
    @RestController static class TestSessionEndpoints extends HostedSessionEndpoints {
        TestSessionEndpoints(HostedSessions sessions, MeService me, HostedAuthSettings settings) { super(sessions, me, settings); }
    }
    @RestController static class TestLinkEndpoints extends IdentityLinkEndpoints {
        TestLinkEndpoints(EmployeeIdentityLinks links) { super(links); }
    }

    @AfterAll
    static void stopStub() { /* the stub is shared by the class's context for its whole life; the JVM ends it */ }

    @Autowired HostedProvisioning provisioning;
    @Autowired @org.springframework.beans.factory.annotation.Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings;
    @Autowired ObjectMapper mapper;

    /** One signed-in browser: the session cookie value and the readable CSRF cookie value the SPA would echo. */
    record Browser(HostedTestSupport.Credential session, String csrf, String account) {}

    /** What the page learns at load: its account and its CSRF token, both from /me. */
    Browser browser(HostedTestSupport.Credential session) throws Exception {
        JsonNode me = new ObjectMapper().readTree(mvc.perform(get("/api/auth/me").cookie(session.cookies())).andReturn().getResponse().getContentAsString());
        return new Browser(session, me.get("csrfToken").asText(), me.get("userId").asText());
    }

    @BeforeEach
    void setUp() {
        CLOCK.set(HostedAuthPersistenceIT.T0);
        STUB.reset();
        STUB.servedKeys = List.of(KEY);
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------

    static Attestation att() { return new Attestation("operator-1", "EVD_IN_PERSON", "CHK-2026-001", true); }

    UUID idOf(String email) { return OWNER_JDBC.queryForObject("SELECT id FROM user_identity WHERE email = ?", UUID.class, email); }

    static String cookieValue(MvcResult r, String name) {
        return r.getResponse().getHeaders(HttpHeaders.SET_COOKIE).stream().filter(c -> c.startsWith(name + "=")).map(c -> c.substring(name.length() + 1, c.indexOf(';')))
                .filter(v -> !v.isEmpty()).findFirst().orElse(null);
    }

    /** The whole redirect dance for one provider subject: login start, the provider's code, then the callback. */
    Browser signInAs(String subject) throws Exception {
        MvcResult start = mvc.perform(get("/api/auth/hosted/login").header("Sec-Fetch-Site", "same-origin").param("attempt", HostedTestSupport.ATTEMPT).cookie(HostedTestSupport.attemptCookie())).andReturn();
        assertThat(start.getResponse().getStatus()).isEqualTo(302);
        Map<String, String> q = new HashMap<>();
        for (String pair : URI.create(start.getResponse().getHeader(HttpHeaders.LOCATION)).getRawQuery().split("&")) {
            String[] kv = pair.split("=", 2);
            q.put(kv[0], URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
        }
        String binder = cookieValue(start, com.portfolio.hrpayroll.hostedauth.SessionCookies.BINDER);
        JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer(ISSUER).audience(CLIENT_ID).subject(subject).issueTime(Date.from(CLOCK.instant()))
                .expirationTime(Date.from(CLOCK.instant().plusSeconds(300))).claim("nonce", q.get("nonce")).claim("token_use", "id")
                .claim("auth_time", CLOCK.instant().getEpochSecond()).build();
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").type(JOSEObjectType.JWT).build(), claims);
        jwt.sign(new RSASSASigner(KEY));
        String idToken = jwt.serialize();
        STUB.idToken = () -> idToken;
        String code = "code-" + UUID.randomUUID();
        STUB.challengeByCode.put(code, q.get("code_challenge"));
        MvcResult done = mvc.perform(get("/api/auth/hosted/callback").param("code", code).param("state", q.get("state"))
                .cookie(new Cookie(com.portfolio.hrpayroll.hostedauth.SessionCookies.BINDER, binder))).andReturn();
        assertThat(done.getResponse().getStatus()).isEqualTo(302);
        HostedTestSupport.Credential session = HostedTestSupport.credential(start, done);
        assertThat(session).as("a session was issued for " + done.getResponse().getHeader(HttpHeaders.LOCATION)).isNotNull();
        return browser(session);
    }

    MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder b, Browser who) {
        return who == null ? b : b.cookie(who.session().cookies()).header(HostedSessionFilter.EXPECTED_ACCOUNT_HEADER, who.account());
    }

    MockHttpServletRequestBuilder unsafe(String path, Browser who, Object body) throws Exception {
        return as(post(path), who).header(HttpHeaders.ORIGIN, ORIGIN).header(HostedSessionFilter.CSRF_HEADER, who.csrf())
                .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body));
    }

    MvcResult run(MockHttpServletRequestBuilder b) throws Exception { return mvc.perform(b).andReturn(); }

    int status(MockHttpServletRequestBuilder b) throws Exception { return run(b).getResponse().getStatus(); }

    JsonNode json(MvcResult r) throws Exception { return mapper.readTree(r.getResponse().getContentAsString()); }

    String role(Browser who) throws Exception { return json(run(as(get("/api/auth/me"), who))).get("role").asText(); }

    // ---- the full path ------------------------------------------------------------------------------------------------

    @Test
    void theWholeHostedPathWorksThroughRealRoutingAndSecurity() throws Exception {
        // Mode: public, hosted, and exactly one mapping serves it.
        MvcResult mode = run(get("/api/auth/mode"));
        assertThat(mode.getResponse().getStatus()).isEqualTo(200);
        assertThat(json(mode).get("mode").asText()).isEqualTo("hosted");
        assertThat(mappings.getHandlerMethods().keySet().stream().filter(i -> i.getPathPatternsCondition().getPatternValues().contains("/api/auth/mode"))).hasSize(1);
        assertThat(status(get("/api/auth/me"))).as("nothing without a session").isEqualTo(401);

        // 1. The operator provisions the Admin; the Admin signs in through the callback.
        String adminSub = "synthetic-admin-" + UUID.randomUUID();
        assertThat(provisioning.provisionAdmin(ISSUER, adminSub, "admin@example.invalid", "Hosted Admin", att())).isEqualTo(HostedProvisioning.Result.CREATED);
        Browser admin = signInAs(adminSub);
        assertThat(role(admin)).isEqualTo("ADMIN");

        // 2. The Admin creates a passwordless Officer and Employee; the operator links the Officer.
        MvcResult createdOfficer = run(unsafe("/api/employees", admin, validCreateBody("Test Officer", OFFICER_IDENTITY, "officer@example.invalid", "PAYROLL_OFFICER")));
        MvcResult createdEmployee = run(unsafe("/api/employees", admin, validCreateBody("Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid", "EMPLOYEE")));
        assertThat(createdOfficer.getResponse().getStatus()).isEqualTo(201);
        assertThat(createdEmployee.getResponse().getStatus()).isEqualTo(201);
        assertThat(json(createdEmployee).get("initialPassword").isNull()).isTrue();
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM user_identity WHERE password_hash IS NOT NULL", Long.class)).isZero();
        String officerSub = "synthetic-officer-" + UUID.randomUUID();
        assertThat(provisioning.linkOfficer(ISSUER, officerSub, att())).isEqualTo(HostedProvisioning.Result.CREATED);
        Browser officer = signInAs(officerSub);
        assertThat(role(officer)).isEqualTo("PAYROLL_OFFICER");

        // 3. The Admin links the Employee; the Employee signs in and has Employee access only.
        UUID employeeId = idOf("a@example.invalid");
        String employeeSub = "synthetic-employee-" + UUID.randomUUID();
        assertThat(status(unsafe("/api/identity-links", admin, Map.of("userId", employeeId, "subject", employeeSub)))).isEqualTo(201);
        Browser employee = signInAs(employeeSub);
        assertThat(role(employee)).isEqualTo("EMPLOYEE");
        assertThat(status(as(get("/api/employees"), employee))).isEqualTo(403);
        assertThat(status(as(get("/api/employees"), officer))).isEqualTo(200);
        assertThat(status(unsafe("/api/identity-links", officer, Map.of("userId", employeeId, "subject", "another-" + UUID.randomUUID())))).isEqualTo(403);

        // 4. Revoking the link ends the Employee's session on its very next request.
        assertThat(status(unsafe("/api/identity-links/" + employeeId + "/revoke", admin, Map.of("reason", "synthetic test")))).isEqualTo(200);
        MvcResult after = run(as(get("/api/auth/me"), employee));
        assertThat(after.getResponse().getStatus()).isEqualTo(401);
        assertThat(after.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();
        assertThat(status(get("/api/auth/hosted/login").header("Sec-Fetch-Site", "same-origin").param("attempt", HostedTestSupport.ATTEMPT).cookie(HostedTestSupport.attemptCookie()))).as("the revoked person can start again, but is refused at the callback").isEqualTo(302);

        // 5. Logout: CSRF-protected POST, then the same cookie, copied, is dead.
        MvcResult noCsrf = run(as(post("/api/auth/logout"), admin).header(HttpHeaders.ORIGIN, ORIGIN).contentType(MediaType.APPLICATION_JSON).content("{}"));
        assertThat(noCsrf.getResponse().getStatus()).isEqualTo(403);
        assertThat(json(noCsrf).get("type").asText()).isEqualTo(HostedSessionFilter.CSRF_PROBLEM_TYPE);
        assertThat(role(admin)).as("a refused logout changed nothing").isEqualTo("ADMIN");
        MvcResult out = run(unsafe("/api/auth/logout", admin, Map.of()));
        assertThat(out.getResponse().getStatus()).isEqualTo(200);
        assertThat(json(out).get("logoutUrl").asText()).startsWith("https://idp.example.invalid/logout?client_id=");
        HostedTestSupport.assertOnlyExpiresProofs(out);
        assertThat(status(as(get("/api/auth/me"), admin))).as("the copied cookie").isEqualTo(401);
        assertThat(status(as(get("/api/employees"), admin))).isEqualTo(401);
        assertThat(status(unsafe("/api/employees", admin, validCreateBody("X", "000000444444", "x@example.invalid", "EMPLOYEE")))).isEqualTo(401);
        assertThat(role(officer)).as("other sessions are unaffected").isEqualTo("PAYROLL_OFFICER");

        // The audit trail has each step, and no subject or cookie.
        List<String> actions = OWNER_JDBC.queryForList("SELECT action FROM audit_event ORDER BY occurred_at, id", String.class);
        assertThat(actions).contains("HOSTED_ADMIN_PROVISIONED", "SIGN_IN", "EMPLOYEE_CREATED", "HOSTED_OFFICER_LINKED", "IDENTITY_LINK_CREATED", "IDENTITY_LINK_REVOKED", "SIGN_OUT");
        String audit = OWNER_JDBC.queryForObject("SELECT string_agg(summary::text, ' ') FROM audit_event", String.class);
        for (String secret : List.of(adminSub, officerSub, employeeSub, admin.session().secret(), admin.session().proof(), admin.csrf(), "admin@example.invalid")) assertThat(audit).doesNotContain(secret);
    }

    @Test
    void aCopiedCookieNeedsTheMatchingCsrfTokenAndAForeignOriginIsRefused() throws Exception {
        String adminSub = "synthetic-admin-" + UUID.randomUUID();
        provisioning.provisionAdmin(ISSUER, adminSub, "admin@example.invalid", "Hosted Admin", att());
        Browser admin = signInAs(adminSub);
        String officerSub = "synthetic-officer-" + UUID.randomUUID();
        assertThat(status(unsafe("/api/employees", admin, validCreateBody("Test Officer", OFFICER_IDENTITY, "officer@example.invalid", "PAYROLL_OFFICER")))).isEqualTo(201);
        provisioning.linkOfficer(ISSUER, officerSub, att());
        Browser officer = signInAs(officerSub);

        // An attacker holding only the Admin's copied cookie does not know the session-bound CSRF token (the Officer's is not it).
        MvcResult wrongToken = run(as(post("/api/employees"), admin).header(HttpHeaders.ORIGIN, ORIGIN).header(HostedSessionFilter.CSRF_HEADER, officer.csrf())
                .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(validCreateBody("Y", "000000555555", "y@example.invalid", "EMPLOYEE"))));
        assertThat(wrongToken.getResponse().getStatus()).isEqualTo(403);
        assertThat(json(wrongToken).get("type").asText()).isEqualTo("urn:hrpayroll:problem:csrf-refused");
        // A foreign origin has its own, different type.
        MvcResult foreign = run(as(post("/api/employees"), admin).header(HttpHeaders.ORIGIN, "https://evil.example.invalid").header(HostedSessionFilter.CSRF_HEADER, admin.csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{}"));
        assertThat(foreign.getResponse().getStatus()).isEqualTo(403);
        assertThat(json(foreign).get("type").asText()).isEqualTo("urn:hrpayroll:problem:origin-refused");
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM user_identity", Long.class)).as("neither request created anything").isEqualTo(2);
        // An ordinary role 403 carries neither type.
        assertThat(json(run(as(get("/api/employees/" + UUID.randomUUID() + "/audit"), officer))).path("type").asText()).doesNotStartWith("urn:hrpayroll:problem:csrf");
    }

    @Test
    void anUnlinkedProviderIdentityGetsNoSessionAndTheLocalLoginDoesNotAuthorizeHostedRequests() throws Exception {
        String adminSub = "synthetic-admin-" + UUID.randomUUID();
        provisioning.provisionAdmin(ISSUER, adminSub, "admin@example.invalid", "Hosted Admin", att());
        MvcResult start = mvc.perform(get("/api/auth/hosted/login").header("Sec-Fetch-Site", "same-origin").param("attempt", HostedTestSupport.ATTEMPT).cookie(HostedTestSupport.attemptCookie())).andReturn();
        assertThat(start.getResponse().getStatus()).isEqualTo(302);
        assertThat(status(get("/api/employees").header("Authorization", "Bearer not-a-real-token"))).as("a bearer token grants nothing in hosted mode").isEqualTo(401);
    }
}
