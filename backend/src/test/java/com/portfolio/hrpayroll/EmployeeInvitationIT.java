package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.common.OperationalClock;
import com.portfolio.hrpayroll.employee.MeService;
import com.portfolio.hrpayroll.hostedauth.Attestation;
import com.portfolio.hrpayroll.hostedauth.EmployeeAccessEndpoints;
import com.portfolio.hrpayroll.hostedauth.EmployeeAccessService;
import com.portfolio.hrpayroll.hostedauth.EmployeeIdentityLinks;
import com.portfolio.hrpayroll.hostedauth.EmployeeInvitationProvider;
import com.portfolio.hrpayroll.hostedauth.EmployeeInvitationStore;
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
import com.portfolio.hrpayroll.hostedauth.InvitationSettings;
import com.portfolio.hrpayroll.hostedauth.LoginTransactionStore;
import com.portfolio.hrpayroll.hostedauth.RemoteKeySettings;
import com.portfolio.hrpayroll.hostedauth.RemoteKeySource;
import com.portfolio.hrpayroll.hostedauth.SessionStore;
import com.portfolio.hrpayroll.identity.Role;
import com.portfolio.hrpayroll.security.AppPrincipal;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Admin-sent Employee invitations (hosted mode) through real routing, the hosted security chain and PostgreSQL as the restricted runtime
 * role, with a controllable fake in place of the identity provider's admin API. The fake never calls out. What this cannot show, and the
 * owner must: that Cognito really delivers the invitation and the recovery e-mail (docs/hosted-employee-invitations.md, section 6).
 */
@Import(EmployeeInvitationIT.Wiring.class)
class EmployeeInvitationIT extends IntegrationTestBase {
    static final String ISSUER = "https://idp.example.invalid/pool-1";
    static final String CLIENT_ID = "synthetic-client-id";
    static final String CLIENT_SECRET = "synthetic-" + UUID.randomUUID();
    static final String ORIGIN = "https://app.example.invalid";
    static final HostedAuthPersistenceIT.TestClock CLOCK = new HostedAuthPersistenceIT.TestClock();
    static final Duration VALIDITY = Duration.ofDays(7);
    static final StubProvider STUB;
    static final RSAKey KEY;
    static final FakeProvider PROVIDER = new FakeProvider();

    static {
        try {
            STUB = new StubProvider(ISSUER, CLIENT_ID, CLIENT_SECRET);
            KEY = new RSAKeyGenerator(2048).keyID("k1").generate();
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** The provider's admin API as the application sees it: one account per address, a stable subject, scripted failures and hooks. */
    static final class FakeProvider implements EmployeeInvitationProvider {
        final Map<String, String> subjectByEmail = new ConcurrentHashMap<>();
        final Map<String, String> emailBySubject = new ConcurrentHashMap<>();
        final List<String> sentTo = new CopyOnWriteArrayList<>();
        final List<String> discarded = new CopyOnWriteArrayList<>();
        final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        final ConcurrentLinkedDeque<Failure> failNext = new ConcurrentLinkedDeque<>();
        volatile String forcedSubject;
        volatile boolean createThenFail;
        volatile Runnable duringCall = () -> {};
        volatile Runnable beforeReturn = () -> {};

        void reset() {
            subjectByEmail.clear();
            emailBySubject.clear();
            sentTo.clear();
            discarded.clear();
            calls.set(0);
            failNext.clear();
            forcedSubject = null;
            createThenFail = false;
            duringCall = () -> {};
            beforeReturn = () -> {};
        }

        /** An account that already exists at the provider and that this application never created for the person. */
        void preexisting(String email) { create(email); }

        private String create(String email) {
            String sub = "synthetic-employee-" + UUID.randomUUID();
            subjectByEmail.put(email, sub);
            emailBySubject.put(sub, email);
            return sub;
        }

        private Invited deliver(String email, String sub) {
            sentTo.add(email);
            Runnable hook = beforeReturn;
            beforeReturn = () -> {};
            hook.run();
            return new Invited(forcedSubject != null ? forcedSubject : sub);
        }

        @Override
        public Invited invite(String email, String displayName) throws ProviderFailure {
            calls.incrementAndGet();
            Runnable hook = duringCall;
            duringCall = () -> {};
            hook.run();
            String existing = subjectByEmail.get(email);
            if (existing != null) throw new ProviderFailure(Failure.EXISTING_ACCOUNT);       // never resent to, linked or deleted
            Failure scripted = failNext.poll();
            if (scripted != null) throw new ProviderFailure(scripted);
            String sub = create(email);
            if (createThenFail) {
                createThenFail = false;
                throw new ProviderFailure(Failure.UNAVAILABLE);
            }
            return deliver(email, sub);
        }

        @Override
        public Invited resend(String subject) throws ProviderFailure {
            calls.incrementAndGet();
            Runnable hook = duringCall;
            duringCall = () -> {};
            hook.run();
            String email = emailBySubject.get(subject);
            if (email == null) throw new ProviderFailure(Failure.PROVIDER_ACCOUNT_MISSING);
            Failure scripted = failNext.poll();
            if (scripted != null) throw new ProviderFailure(scripted);
            return deliver(email, subject);
        }

        @Override
        public boolean discard(String subject) {
            discarded.add(subject);
            String email = emailBySubject.remove(subject);
            if (email != null) subjectByEmail.remove(email);
            return email != null;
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
        @Bean EmployeeInvitationStore invitationStore(JdbcTemplate jdbc) { return new EmployeeInvitationStore(jdbc, new OperationalClock(CLOCK)); }
        @Bean LoginTransactionStore hostedTransactions(JdbcTemplate jdbc) { return new LoginTransactionStore(jdbc, new OperationalClock(CLOCK)); }
        @Bean SessionStore hostedSessionStore(JdbcTemplate jdbc) { return new SessionStore(jdbc, new OperationalClock(CLOCK)); }
        @Bean HostedSessions hostedSessions(SessionStore store, AuditService audit, PlatformTransactionManager tm, HostedAuthSettings s, EmployeeInvitationStore inv) {
            return new HostedSessions(store, audit, new TransactionTemplate(tm), s.issuer(), inv);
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
        @Bean EmployeeAccessService employeeAccess(JdbcTemplate jdbc, PlatformTransactionManager tm, AuditService audit, IdentityLinkStore links) {
            return new EmployeeAccessService(jdbc, new TransactionTemplate(tm), audit, links, new OperationalClock(CLOCK), ISSUER,
                    new InvitationSettings(true, "synthetic_pool", "synthetic-region-1", VALIDITY, Duration.ofSeconds(5)), PROVIDER);
        }
        @Bean TestAuthEndpoints hostedAuthEndpoints(HostedLoginService service) { return new TestAuthEndpoints(service); }
        @Bean TestSessionEndpoints hostedSessionEndpoints(HostedSessions sessions, MeService me, HostedAuthSettings s) { return new TestSessionEndpoints(sessions, me, s); }
        @Bean TestLinkEndpoints hostedLinkEndpoints(EmployeeIdentityLinks links) { return new TestLinkEndpoints(links); }
        @Bean TestAccessEndpoints accessEndpoints(EmployeeAccessService access) { return new TestAccessEndpoints(access); }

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
    @RestController static class TestAccessEndpoints extends EmployeeAccessEndpoints {
        TestAccessEndpoints(EmployeeAccessService access) { super(access); }
    }

    @Autowired HostedProvisioning provisioning;
    @Autowired EmployeeAccessService access;
    @Autowired ObjectMapper mapper;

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
        PROVIDER.reset();
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------

    static Attestation att() { return new Attestation("operator-1", "EVD_IN_PERSON", "CHK-2026-001", true); }

    static String cookieValue(MvcResult r, String name) {
        return r.getResponse().getHeaders(HttpHeaders.SET_COOKIE).stream().filter(c -> c.startsWith(name + "=")).map(c -> c.substring(name.length() + 1, c.indexOf(';')))
                .filter(v -> !v.isEmpty()).findFirst().orElse(null);
    }

    /** The whole redirect dance for one provider subject. Returns null when the callback issues no session. */
    Browser attemptSignIn(String subject) throws Exception {
        MvcResult start = mvc.perform(get("/api/auth/hosted/login").header("Sec-Fetch-Site", "same-origin").param("attempt", HostedTestSupport.ATTEMPT).cookie(HostedTestSupport.attemptCookie())).andReturn();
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
        HostedTestSupport.Credential session = HostedTestSupport.credential(start, done);
        return session == null ? null : browser(session);
    }

    Browser signInAs(String subject) throws Exception {
        Browser b = attemptSignIn(subject);
        assertThat(b).as("a session was issued").isNotNull();
        return b;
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

    Browser adminBrowser;
    String adminSub;

    /** A signed-in Admin. */
    Browser signedInAdmin() throws Exception {
        adminSub = "synthetic-admin-" + UUID.randomUUID();
        provisioning.provisionAdmin(ISSUER, adminSub, "admin@example.invalid", "Hosted Admin", att());
        adminBrowser = signInAs(adminSub);
        return adminBrowser;
    }

    UUID createEmployee(Browser admin, String name, String identity, String email, String role) throws Exception {
        MvcResult created = run(unsafe("/api/employees", admin, validCreateBody(name, identity, email, role)));
        assertThat(created.getResponse().getStatus()).isEqualTo(201);
        return UUID.fromString(json(created).get("employee").get("id").asText());
    }

    JsonNode accessOf(Browser admin, UUID employeeId) throws Exception {
        MvcResult r = run(as(get("/api/employees/" + employeeId + "/access"), admin));
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        return json(r);
    }

    MvcResult invite(Browser admin, UUID employeeId) throws Exception { return run(unsafe("/api/employees/" + employeeId + "/access/invitation", admin, Map.of())); }
    MvcResult revoke(Browser admin, UUID employeeId, String reason) throws Exception { return run(unsafe("/api/employees/" + employeeId + "/access/revoke", admin, Map.of("reason", reason))); }

    UUID accountOf(UUID employeeId) { return OWNER_JDBC.queryForObject("SELECT id FROM user_identity WHERE employee_id = ?", UUID.class, employeeId); }
    long count(String sql, Object... args) { return OWNER_JDBC.queryForObject(sql, Long.class, args); }
    String roleOf(Browser who) throws Exception { return json(run(as(get("/api/auth/me"), who))).get("role").asText(); }

    // ---- onboarding ---------------------------------------------------------------------------------------------------

    @Test
    void anInvitedEmployeeIsBoundByTheProvidersSubjectSignsInAndBecomesActive() throws Exception {
        Browser admin = signedInAdmin();
        UUID employeeId = createEmployee(admin, "Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid", "EMPLOYEE");
        UUID account = accountOf(employeeId);

        JsonNode before = accessOf(admin, employeeId);
        assertThat(before.get("status").asText()).isEqualTo("NOT_INVITED");
        assertThat(before.get("canInvite").asBoolean()).isTrue();
        assertThat(before.get("canRevoke").asBoolean()).isFalse();
        assertThat(attemptSignIn("synthetic-employee-not-yet-invited")).as("nothing is matched by address or guessed").isNull();

        MvcResult sent = invite(admin, employeeId);
        assertThat(sent.getResponse().getStatus()).isEqualTo(200);
        JsonNode pending = json(sent);
        assertThat(pending.get("status").asText()).isEqualTo("PENDING");
        assertThat(pending.get("expiresAt").asText()).isEqualTo(HostedAuthPersistenceIT.T0.plus(VALIDITY).toString());
        assertThat(pending.get("invitationExpired").asBoolean()).isFalse();
        assertThat(pending.get("attempts").asInt()).isEqualTo(1);
        String body = sent.getResponse().getContentAsString();
        String subject = PROVIDER.subjectByEmail.get("a@example.invalid");
        assertThat(PROVIDER.sentTo).containsExactly("a@example.invalid");
        assertThat(body).doesNotContain(subject).doesNotContain("a@example.invalid");

        // The link is bound to the configured issuer and the subject the provider returned, created by the Admin's request.
        List<Map<String, Object>> linkRows = OWNER_JDBC.queryForList("SELECT issuer, subject, status, created_by FROM identity_link WHERE user_identity_id = ?", account);
        assertThat(linkRows).hasSize(1);
        assertThat(linkRows.get(0)).containsEntry("issuer", ISSUER).containsEntry("subject", subject).containsEntry("status", "ACTIVE");
        assertThat(OWNER_JDBC.queryForObject("SELECT password_hash IS NULL FROM user_identity WHERE id = ?", Boolean.class, account)).isTrue();

        // First sign-in: the person has chosen their password at the provider; the callback resolves (issuer, subject) only.
        Browser employee = signInAs(subject);
        assertThat(roleOf(employee)).isEqualTo("EMPLOYEE");
        assertThat(status(as(get("/api/employees"), employee))).isEqualTo(403);
        JsonNode active = accessOf(admin, employeeId);
        assertThat(active.get("status").asText()).isEqualTo("ACTIVE");
        assertThat(active.get("acceptedAt").isNull()).isFalse();
        assertThat(active.get("canInvite").asBoolean()).as("nothing to invite once active").isFalse();
        assertThat(active.get("canRevoke").asBoolean()).isTrue();

        List<String> actions = OWNER_JDBC.queryForList("SELECT action FROM audit_event ORDER BY occurred_at, id", String.class);
        assertThat(actions).contains("IDENTITY_LINK_CREATED", "EMPLOYEE_ACCESS_INVITE_SENT", "EMPLOYEE_ACCESS_ACCEPTED");
        String audit = OWNER_JDBC.queryForObject("SELECT string_agg(summary::text, ' ') FROM audit_event", String.class);
        for (String secret : List.of(subject, adminSub, "a@example.invalid", employee.session().secret(), employee.session().proof(), employee.csrf())) assertThat(audit).doesNotContain(secret);
    }

    @Test
    void retriesAndDoubleSendsNeverCreateASecondLinkOrAccount() throws Exception {
        Browser admin = signedInAdmin();
        UUID employeeId = createEmployee(admin, "Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid", "EMPLOYEE");
        UUID account = accountOf(employeeId);
        long accounts = count("SELECT count(*) FROM user_identity");

        assertThat(invite(admin, employeeId).getResponse().getStatus()).isEqualTo(200);
        UUID firstLink = OWNER_JDBC.queryForObject("SELECT id FROM identity_link WHERE user_identity_id = ?", UUID.class, account);
        CLOCK.advance(Duration.ofMinutes(5));
        Browser later = signInAs(adminSub);                      // the Admin's 15-minute session is still fine; this is a fresh one anyway
        JsonNode again = json(invite(later, employeeId));
        assertThat(again.get("attempts").asInt()).isEqualTo(2);
        assertThat(PROVIDER.sentTo).as("the second send re-sent to the one waiting account").containsExactly("a@example.invalid", "a@example.invalid");
        assertThat(count("SELECT count(*) FROM identity_link WHERE user_identity_id = ?", account)).isEqualTo(1);
        assertThat(OWNER_JDBC.queryForObject("SELECT id FROM identity_link WHERE user_identity_id = ?", UUID.class, account)).isEqualTo(firstLink);
        assertThat(count("SELECT count(*) FROM employee_access_invitation")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM user_identity")).isEqualTo(accounts);
        assertThat(again.get("expiresAt").asText()).as("a resend restarts the expiry").isEqualTo(HostedAuthPersistenceIT.T0.plus(Duration.ofMinutes(5)).plus(VALIDITY).toString());

        // Two sends at once: the second is refused while the first is talking to the provider, and nothing is duplicated.
        UUID otherEmployee = createEmployee(later, "Test Employee B", EMPLOYEE_B_IDENTITY, "b@example.invalid", "EMPLOYEE");
        int[] concurrent = new int[1];
        PROVIDER.duringCall = () -> {
            PROVIDER.duringCall = () -> {};
            try {
                concurrent[0] = invite(later, otherEmployee).getResponse().getStatus();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        assertThat(invite(later, otherEmployee).getResponse().getStatus()).isEqualTo(200);
        assertThat(concurrent[0]).as("a second send while one is in progress").isEqualTo(409);
        assertThat(count("SELECT count(*) FROM identity_link WHERE user_identity_id = ?", accountOf(otherEmployee))).isEqualTo(1);
        assertThat(PROVIDER.sentTo.stream().filter("b@example.invalid"::equals).count()).isEqualTo(1);
    }

    @Test
    void aFailedSendIsRecordedWithAFixedMessageAndTheRetryCompletesWithoutDuplicates() throws Exception {
        Browser admin = signedInAdmin();
        UUID employeeId = createEmployee(admin, "Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid", "EMPLOYEE");
        UUID account = accountOf(employeeId);

        PROVIDER.failNext.add(EmployeeInvitationProvider.Failure.DELIVERY_FAILED);
        MvcResult failed = invite(admin, employeeId);
        assertThat(failed.getResponse().getStatus()).isEqualTo(502);
        assertThat(failed.getResponse().getContentAsString()).contains(EmployeeInvitationProvider.Failure.DELIVERY_FAILED.message())
                .doesNotContain("a@example.invalid").doesNotContain("synthetic-employee");
        JsonNode view = accessOf(admin, employeeId);
        assertThat(view.get("status").asText()).as("a failed first send binds nothing").isEqualTo("NOT_INVITED");
        assertThat(view.get("lastSendFailed").asBoolean()).isTrue();
        assertThat(view.get("failureMessage").asText()).isEqualTo(EmployeeInvitationProvider.Failure.DELIVERY_FAILED.message());
        assertThat(view.get("canInvite").asBoolean()).isTrue();
        assertThat(count("SELECT count(*) FROM identity_link WHERE user_identity_id = ?", account)).isZero();
        assertThat(OWNER_JDBC.queryForObject("SELECT failure_code FROM employee_access_invitation WHERE user_identity_id = ?", String.class, account)).isEqualTo("DELIVERY_FAILED");

        PROVIDER.failNext.add(EmployeeInvitationProvider.Failure.UNAVAILABLE);
        assertThat(invite(admin, employeeId).getResponse().getStatus()).as("an outage is also recorded and retryable").isEqualTo(502);

        MvcResult ok = invite(admin, employeeId);
        assertThat(ok.getResponse().getStatus()).isEqualTo(200);
        JsonNode pending = json(ok);
        assertThat(pending.get("status").asText()).isEqualTo("PENDING");
        assertThat(pending.get("lastSendFailed").asBoolean()).isFalse();
        assertThat(pending.get("attempts").asInt()).isEqualTo(3);
        assertThat(count("SELECT count(*) FROM identity_link WHERE user_identity_id = ?", account)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM employee_access_invitation")).isEqualTo(1);
        assertThat(OWNER_JDBC.queryForList("SELECT action FROM audit_event WHERE action LIKE 'EMPLOYEE_ACCESS_INVITE%'", String.class))
                .containsExactlyInAnyOrder("EMPLOYEE_ACCESS_INVITE_FAILED", "EMPLOYEE_ACCESS_INVITE_FAILED", "EMPLOYEE_ACCESS_INVITE_SENT");
    }

    @Test
    void anExpiredInvitationIsShownAndResentToTheSameIdentity() throws Exception {
        Browser admin = signedInAdmin();
        UUID employeeId = createEmployee(admin, "Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid", "EMPLOYEE");
        UUID account = accountOf(employeeId);
        assertThat(invite(admin, employeeId).getResponse().getStatus()).isEqualTo(200);
        String subject = PROVIDER.subjectByEmail.get("a@example.invalid");

        CLOCK.advance(VALIDITY.plusMinutes(1));                      // the provider's temporary password has lapsed; the app's session too
        assertThat(status(as(get("/api/auth/me"), admin))).isEqualTo(401);
        Browser admin2 = signInAs(adminSub);
        JsonNode expired = accessOf(admin2, employeeId);
        assertThat(expired.get("status").asText()).isEqualTo("PENDING");
        assertThat(expired.get("invitationExpired").asBoolean()).isTrue();
        assertThat(expired.get("canInvite").asBoolean()).isTrue();

        JsonNode resent = json(invite(admin2, employeeId));
        assertThat(resent.get("invitationExpired").asBoolean()).isFalse();
        assertThat(resent.get("status").asText()).isEqualTo("PENDING");
        assertThat(count("SELECT count(*) FROM identity_link WHERE user_identity_id = ?", account)).isEqualTo(1);
        assertThat(OWNER_JDBC.queryForObject("SELECT subject FROM identity_link WHERE user_identity_id = ?", String.class, account)).isEqualTo(subject);
        assertThat(signInAs(subject)).isNotNull();
        assertThat(accessOf(admin2, employeeId).get("status").asText()).isEqualTo("ACTIVE");
    }

    // ---- wrong account, wrong role -------------------------------------------------------------------------------------

    @Test
    void aProviderIdentityThatIsNotTheOneBoundIsNeverLinkedOrSignedIn() throws Exception {
        Browser admin = signedInAdmin();
        UUID a = createEmployee(admin, "Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid", "EMPLOYEE");
        UUID b = createEmployee(admin, "Test Employee B", EMPLOYEE_B_IDENTITY, "b@example.invalid", "EMPLOYEE");
        assertThat(invite(admin, a).getResponse().getStatus()).isEqualTo(200);
        String subjectA = PROVIDER.subjectByEmail.get("a@example.invalid");

        // A resend that comes back with a different subject than the one bound is refused, never rebound.
        PROVIDER.forcedSubject = "synthetic-someone-else";
        MvcResult mismatch = invite(admin, a);
        assertThat(mismatch.getResponse().getStatus()).isEqualTo(502);
        assertThat(mismatch.getResponse().getContentAsString()).contains(EmployeeInvitationProvider.Failure.IDENTITY_MISMATCH.message()).doesNotContain("synthetic-someone-else");
        assertThat(OWNER_JDBC.queryForObject("SELECT subject FROM identity_link WHERE user_identity_id = ?", String.class, accountOf(a))).isEqualTo(subjectA);

        // A provider identity that already belongs to Employee A cannot be bound to Employee B.
        PROVIDER.forcedSubject = subjectA;
        MvcResult inUse = invite(admin, b);
        assertThat(inUse.getResponse().getStatus()).isEqualTo(502);
        assertThat(count("SELECT count(*) FROM identity_link WHERE user_identity_id = ?", accountOf(b))).isZero();
        assertThat(accessOf(admin, b).get("status").asText()).isEqualTo("NOT_INVITED");

        // Signing in with A's subject always lands on A's account, whatever the address on either record.
        PROVIDER.forcedSubject = null;
        Browser employeeA = signInAs(subjectA);
        assertThat(json(run(as(get("/api/auth/me"), employeeA))).get("userId").asText()).isEqualTo(accountOf(a).toString());
        assertThat(accessOf(admin, a).get("status").asText()).isEqualTo("ACTIVE");
    }

    @Test
    void onlyTheAdminMayManageAccessAndOnlyForEmployeeAccounts() throws Exception {
        Browser admin = signedInAdmin();
        UUID officerEmployee = createEmployee(admin, "Test Officer", OFFICER_IDENTITY, "officer@example.invalid", "PAYROLL_OFFICER");
        UUID a = createEmployee(admin, "Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid", "EMPLOYEE");
        UUID b = createEmployee(admin, "Test Employee B", EMPLOYEE_B_IDENTITY, "b@example.invalid", "EMPLOYEE");
        String officerSub = "synthetic-officer-" + UUID.randomUUID();
        provisioning.linkOfficer(ISSUER, officerSub, att());
        Browser officer = signInAs(officerSub);
        assertThat(invite(admin, a).getResponse().getStatus()).isEqualTo(200);
        Browser employeeA = signInAs(PROVIDER.subjectByEmail.get("a@example.invalid"));
        assertThat(invite(admin, b).getResponse().getStatus()).isEqualTo(200);
        long sentBefore = PROVIDER.sentTo.size();

        // The Officer and an Employee are refused on every verb, for any employee record, before anything is read or sent.
        for (Browser caller : List.of(officer, employeeA)) {
            for (UUID target : List.of(a, b)) {
                assertThat(status(as(get("/api/employees/" + target + "/access"), caller))).isEqualTo(403);
                assertThat(status(unsafe("/api/employees/" + target + "/access/invitation", caller, Map.of()))).isEqualTo(403);
                assertThat(status(unsafe("/api/employees/" + target + "/access/revoke", caller, Map.of("reason", "not allowed")))).isEqualTo(403);
            }
        }
        assertThat(status(get("/api/employees/" + a + "/access"))).isEqualTo(401);
        assertThat(status(as(post("/api/employees/" + a + "/access/revoke"), admin).header(HttpHeaders.ORIGIN, ORIGIN)
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"no token\"}"))).as("the CSRF token is required").isEqualTo(403);
        assertThat(PROVIDER.sentTo).hasSize((int) sentBefore);
        assertThat(roleOf(employeeA)).as("nothing was revoked").isEqualTo("EMPLOYEE");

        // The Payroll Officer is managed here like an Employee (an operator-linked Officer shows as Active, with no invitation row); the caller checks above still hold.
        assertThat(accessOf(admin, officerEmployee).get("status").asText()).isEqualTo("ACTIVE");
        assertThat(PROVIDER.sentTo).hasSize((int) sentBefore);
        assertThat(roleOf(officer)).isEqualTo("PAYROLL_OFFICER");

        // Disabled invitations: the service refuses before touching anything.
        EmployeeAccessService off = new EmployeeAccessService(jdbc, new TransactionTemplate(txManager), auditService, new IdentityLinkStore(jdbc, new OperationalClock(CLOCK)),
                new OperationalClock(CLOCK), ISSUER, InvitationSettings.disabled(), PROVIDER);
        UUID adminAccount = OWNER_JDBC.queryForObject("SELECT id FROM user_identity WHERE role = 'ADMIN'", UUID.class);
        assertThatThrownBy(() -> off.invite(new AppPrincipal(adminAccount, Role.ADMIN, null), createdByOwnerSql())).isInstanceOf(ConflictException.class);
    }

    @Autowired PlatformTransactionManager txManager;
    @Autowired AuditService auditService;

    private UUID createdByOwnerSql() {
        return OWNER_JDBC.queryForObject("SELECT employee_id FROM user_identity WHERE email = 'b@example.invalid'", UUID.class);
    }

    // ---- recovery ----------------------------------------------------------------------------------------------------

    @Test
    void recoveringAccessAtTheProviderSignsTheSamePersonInWithoutANewIdentity() throws Exception {
        Browser admin = signedInAdmin();
        UUID employeeId = createEmployee(admin, "Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid", "EMPLOYEE");
        UUID account = accountOf(employeeId);
        assertThat(invite(admin, employeeId).getResponse().getStatus()).isEqualTo(200);
        String subject = PROVIDER.subjectByEmail.get("a@example.invalid");
        Browser first = signInAs(subject);
        Object acceptedAt = OWNER_JDBC.queryForObject("SELECT accepted_at FROM employee_access_invitation WHERE user_identity_id = ?", Object.class, account);
        UUID linkId = OWNER_JDBC.queryForObject("SELECT id FROM identity_link WHERE user_identity_id = ?", UUID.class, account);

        // Forgot password: the provider's recovery changes the password and keeps the same subject. The app sees only a normal sign-in.
        CLOCK.advance(Duration.ofHours(2));
        assertThat(status(as(get("/api/auth/me"), first))).as("the old session simply expired (idle for two hours)").isEqualTo(401);
        Browser recovered = signInAs(subject);
        assertThat(json(run(as(get("/api/auth/me"), recovered))).get("userId").asText()).isEqualTo(account.toString());
        assertThat(count("SELECT count(*) FROM identity_link WHERE user_identity_id = ?", account)).isEqualTo(1);
        assertThat(OWNER_JDBC.queryForObject("SELECT id FROM identity_link WHERE user_identity_id = ?", UUID.class, account)).isEqualTo(linkId);
        assertThat(OWNER_JDBC.queryForObject("SELECT accepted_at FROM employee_access_invitation WHERE user_identity_id = ?", Object.class, account))
                .as("first sign-in is recorded once").isEqualTo(acceptedAt);
        assertThat(count("SELECT count(*) FROM audit_event WHERE action = 'EMPLOYEE_ACCESS_ACCEPTED'")).isEqualTo(1);

        // A different provider account with the same address (a recreated or hijacked one) is not the bound identity: no session.
        assertThat(attemptSignIn("synthetic-other-account-same-address")).isNull();

        // An active person is not re-invited: the provider is not even called.
        int sent = PROVIDER.sentTo.size();
        Browser admin2 = signInAs(adminSub);
        assertThat(invite(admin2, employeeId).getResponse().getStatus()).isEqualTo(409);
        assertThat(PROVIDER.sentTo).hasSize(sent);
    }

    // ---- revocation --------------------------------------------------------------------------------------------------

    @Test
    void revokingEndsEveryLiveSessionAtOnceAndLeavesEmploymentAndPayrollRecordsAlone() throws Exception {
        Browser admin = signedInAdmin();
        UUID employeeId = createEmployee(admin, "Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid", "EMPLOYEE");
        UUID account = accountOf(employeeId);
        assertThat(invite(admin, employeeId).getResponse().getStatus()).isEqualTo(200);
        String subject = PROVIDER.subjectByEmail.get("a@example.invalid");
        Browser phone = signInAs(subject);
        Browser laptop = signInAs(subject);

        // The last working day is a separate fact: recording one changes no access.
        OWNER_JDBC.update("UPDATE employee SET last_working_day = ? WHERE id = ?", java.sql.Date.valueOf("2026-12-31"), employeeId);
        assertThat(roleOf(phone)).isEqualTo("EMPLOYEE");
        assertThat(accessOf(admin, employeeId).get("status").asText()).isEqualTo("ACTIVE");
        Map<String, Object> employeeRow = OWNER_JDBC.queryForMap("SELECT * FROM employee WHERE id = ?", employeeId);
        long salaryRows = count("SELECT count(*) FROM salary_version WHERE employee_id = ?", employeeId);

        assertThat(status(unsafe("/api/employees/" + employeeId + "/access/revoke", admin, Map.of("reason", "  ")))).as("a reason is required").isEqualTo(400);
        assertThat(roleOf(phone)).isEqualTo("EMPLOYEE");

        MvcResult revoked = revoke(admin, employeeId, "Left the company");
        assertThat(revoked.getResponse().getStatus()).isEqualTo(200);
        JsonNode view = json(revoked);
        assertThat(view.get("status").asText()).isEqualTo("REVOKED");
        assertThat(view.get("canInvite").asBoolean()).isFalse();
        assertThat(view.get("canRevoke").asBoolean()).isFalse();

        for (Browser session : List.of(phone, laptop)) {
            MvcResult after = run(as(get("/api/auth/me"), session));
            assertThat(after.getResponse().getStatus()).as("the very next request").isEqualTo(401);
            assertThat(status(as(get("/api/leave/my/balance"), session))).isEqualTo(401);
        }
        assertThat(OWNER_JDBC.queryForList("SELECT revoked_reason FROM auth_session WHERE user_identity_id = ? AND revoked_at IS NOT NULL", String.class, account))
                .containsExactly("LINK_REVOKED", "LINK_REVOKED");
        assertThat(attemptSignIn(subject)).as("the revoked identity cannot sign in again").isNull();

        // Employment and payroll records, and the account itself, are untouched; the Admin can still read them.
        assertThat(OWNER_JDBC.queryForMap("SELECT * FROM employee WHERE id = ?", employeeId)).isEqualTo(employeeRow);
        assertThat(count("SELECT count(*) FROM salary_version WHERE employee_id = ?", employeeId)).isEqualTo(salaryRows);
        assertThat(OWNER_JDBC.queryForObject("SELECT active FROM user_identity WHERE id = ?", Boolean.class, account)).isTrue();
        Browser admin2 = signInAs(adminSub);
        assertThat(status(as(get("/api/employees/" + employeeId), admin2))).isEqualTo(200);
        assertThat(OWNER_JDBC.queryForObject("SELECT revoke_reason FROM identity_link WHERE user_identity_id = ?", String.class, account)).isEqualTo("Left the company");

        // Revoked access is final here: no second revoke, no new invitation, nothing sent.
        int sent = PROVIDER.sentTo.size();
        assertThat(revoke(admin2, employeeId, "again").getResponse().getStatus()).isEqualTo(409);
        assertThat(invite(admin2, employeeId).getResponse().getStatus()).isEqualTo(409);
        assertThat(PROVIDER.sentTo).hasSize(sent);
        assertThat(count("SELECT count(*) FROM identity_link WHERE user_identity_id = ?", account)).isEqualTo(1);
        assertThat(OWNER_JDBC.queryForList("SELECT action FROM audit_event WHERE action = 'EMPLOYEE_ACCESS_REVOKED'", String.class)).hasSize(1);
    }

    @Test
    void aPendingInvitationCanBeRevokedAndThenCannotBeUsed() throws Exception {
        Browser admin = signedInAdmin();
        UUID employeeId = createEmployee(admin, "Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid", "EMPLOYEE");
        assertThat(revoke(admin, employeeId, "nothing to revoke yet").getResponse().getStatus()).as("not invited").isEqualTo(404);
        assertThat(invite(admin, employeeId).getResponse().getStatus()).isEqualTo(200);
        String subject = PROVIDER.subjectByEmail.get("a@example.invalid");

        assertThat(revoke(admin, employeeId, "Invited by mistake").getResponse().getStatus()).isEqualTo(200);
        assertThat(accessOf(admin, employeeId).get("status").asText()).isEqualTo("REVOKED");
        assertThat(attemptSignIn(subject)).as("the temporary password at the provider no longer opens the application").isNull();
        assertThat(count("SELECT count(*) FROM audit_event WHERE action = 'EMPLOYEE_ACCESS_ACCEPTED'")).isZero();
    }

    // ---- review fixes: final revocation, correctable pending invitations, stable identity and guarded attempts ---------

    MvcResult cancel(Browser admin, UUID employeeId) throws Exception { return run(unsafe("/api/employees/" + employeeId + "/access/cancel", admin, Map.of())); }
    void editEmail(UUID employeeId, String email) { OWNER_JDBC.update("UPDATE user_identity SET email = ? WHERE employee_id = ?", email, employeeId); }
    long activeLinks(UUID account) { return count("SELECT count(*) FROM identity_link WHERE user_identity_id = ? AND status = 'ACTIVE'", account); }

    @Test
    void revokedEmployeeAccessCannotBeRestoredByAnyRoute() throws Exception {
        Browser admin = signedInAdmin();
        UUID employeeId = createEmployee(admin, "Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid", "EMPLOYEE");
        UUID account = accountOf(employeeId);
        assertThat(invite(admin, employeeId).getResponse().getStatus()).isEqualTo(200);
        String subject = PROVIDER.subjectByEmail.get("a@example.invalid");
        signInAs(subject);
        assertThat(revoke(admin, employeeId, "Left the company").getResponse().getStatus()).isEqualTo(200);
        int sent = PROVIDER.sentTo.size();

        assertThat(invite(admin, employeeId).getResponse().getStatus()).as("the invitation flow").isEqualTo(409);
        assertThat(cancel(admin, employeeId).getResponse().getStatus()).as("a revoked employee has no pending invitation to cancel").isEqualTo(409);
        assertThat(status(unsafe("/api/identity-links", admin, Map.of("userId", account, "subject", subject)))).as("legacy endpoint, same subject").isEqualTo(409);
        assertThat(status(unsafe("/api/identity-links", admin, Map.of("userId", account, "subject", "synthetic-new-" + UUID.randomUUID())))).as("legacy endpoint, new subject").isEqualTo(409);
        assertThatThrownBy(() -> OWNER_JDBC.update("INSERT INTO identity_link (id, user_identity_id, issuer, subject, status, created_by, created_at) VALUES (?, ?, ?, ?, 'ACTIVE', ?, now())",
                UUID.randomUUID(), account, ISSUER, "synthetic-direct-" + UUID.randomUUID(), account)).as("the database refuses a direct insert too").hasMessageContaining("final");

        assertThat(activeLinks(account)).isZero();
        assertThat(attemptSignIn(subject)).isNull();
        assertThat(accessOf(admin, employeeId).get("status").asText()).isEqualTo("REVOKED");
        assertThat(PROVIDER.sentTo).hasSize(sent);
    }

    @Test
    void aChangedAddressIsNeverSentToAndCancelAndReinviteCorrectsAPendingInvitation() throws Exception {
        Browser admin = signedInAdmin();
        UUID employeeId = createEmployee(admin, "Test Employee A", EMPLOYEE_A_IDENTITY, "typo@example.invalid", "EMPLOYEE");
        UUID account = accountOf(employeeId);
        assertThat(invite(admin, employeeId).getResponse().getStatus()).isEqualTo(200);
        String wrongSubject = PROVIDER.subjectByEmail.get("typo@example.invalid");

        editEmail(employeeId, "right@example.invalid");
        JsonNode view = accessOf(admin, employeeId);
        assertThat(view.get("recipientChanged").asBoolean()).isTrue();
        assertThat(view.get("canInvite").asBoolean()).isFalse();
        assertThat(view.get("canCancel").asBoolean()).isTrue();
        int calls = PROVIDER.calls.get();
        assertThat(invite(admin, employeeId).getResponse().getStatus()).as("resend after the address was edited").isEqualTo(409);
        assertThat(PROVIDER.calls.get()).as("no provider call at all").isEqualTo(calls);
        assertThat(PROVIDER.subjectByEmail).doesNotContainKey("right@example.invalid");

        assertThat(cancel(admin, employeeId).getResponse().getStatus()).isEqualTo(200);
        assertThat(PROVIDER.discarded).containsExactly(wrongSubject);
        assertThat(attemptSignIn(wrongSubject)).as("the mistaken recipient can no longer sign in").isNull();
        assertThat(accessOf(admin, employeeId).get("status").asText()).isEqualTo("NOT_INVITED");
        assertThat(count("SELECT count(*) FROM audit_event WHERE action = 'EMPLOYEE_ACCESS_INVITE_CANCELLED'")).isEqualTo(1);

        assertThat(invite(admin, employeeId).getResponse().getStatus()).as("a new invitation to the corrected address").isEqualTo(200);
        String rightSubject = PROVIDER.subjectByEmail.get("right@example.invalid");
        assertThat(rightSubject).isNotEqualTo(wrongSubject);
        assertThat(activeLinks(account)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM identity_link WHERE user_identity_id = ?", account)).isEqualTo(2);
        signInAs(rightSubject);
        assertThat(accessOf(admin, employeeId).get("status").asText()).isEqualTo("ACTIVE");

        assertThat(cancel(admin, employeeId).getResponse().getStatus()).as("a person who has signed in is revoked, not cancelled").isEqualTo(409);
        assertThat(revoke(admin, employeeId, "Left").getResponse().getStatus()).isEqualTo(200);
        assertThat(invite(admin, employeeId).getResponse().getStatus()).as("and that revocation is final").isEqualTo(409);
    }

    @Test
    void anAddressEditedWhileASendIsInFlightNeverBindsTheOldRecipient() throws Exception {
        Browser admin = signedInAdmin();
        UUID employeeId = createEmployee(admin, "Test Employee A", EMPLOYEE_A_IDENTITY, "typo@example.invalid", "EMPLOYEE");
        UUID account = accountOf(employeeId);
        PROVIDER.beforeReturn = () -> editEmail(employeeId, "right@example.invalid");

        assertThat(invite(admin, employeeId).getResponse().getStatus()).isEqualTo(502);
        assertThat(count("SELECT count(*) FROM identity_link WHERE user_identity_id = ?", account)).as("nobody was linked").isZero();
        assertThat(PROVIDER.discarded).as("the account that reached the old address was removed").hasSize(1);
        JsonNode view = accessOf(admin, employeeId);
        assertThat(view.get("status").asText()).isEqualTo("NOT_INVITED");
        assertThat(view.get("failureMessage").asText()).contains("login email was changed");

        assertThat(invite(admin, employeeId).getResponse().getStatus()).isEqualTo(200);
        assertThat(PROVIDER.sentTo).containsExactly("typo@example.invalid", "right@example.invalid");
        signInAs(PROVIDER.subjectByEmail.get("right@example.invalid"));
    }

    @Test
    void aTimedOutFirstSendIsNeverResolvedByAdoptingWhateverIsAtThatAddress() throws Exception {
        Browser admin = signedInAdmin();
        UUID employeeId = createEmployee(admin, "Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid", "EMPLOYEE");
        UUID account = accountOf(employeeId);

        PROVIDER.createThenFail = true;                         // the send timed out; the provider may or may not have made an account
        assertThat(invite(admin, employeeId).getResponse().getStatus()).isEqualTo(502);
        assertThat(count("SELECT count(*) FROM identity_link WHERE user_identity_id = ?", account)).isZero();
        // The retry finds a pending account at the same address. It may be ours or unrelated: it cannot be told apart, so it is left alone.
        String found = PROVIDER.subjectByEmail.get("a@example.invalid");
        int sent = PROVIDER.sentTo.size();
        assertThat(invite(admin, employeeId).getResponse().getStatus()).isEqualTo(502);
        assertThat(count("SELECT count(*) FROM identity_link WHERE user_identity_id = ?", account)).as("not linked").isZero();
        assertThat(PROVIDER.sentTo).as("not resent to").hasSize(sent);
        assertThat(PROVIDER.discarded).as("not deleted").isEmpty();
        assertThat(PROVIDER.emailBySubject).as("still exactly as it was").containsOnlyKeys(found);
        assertThat(attemptSignIn(found)).as("and it cannot sign in as this employee").isNull();
        JsonNode view = accessOf(admin, employeeId);
        assertThat(view.get("status").asText()).isEqualTo("NOT_INVITED");
        assertThat(view.get("needsReconciliation").asBoolean()).isTrue();
        assertThat(view.get("failureMessage").asText()).contains("Remove it only if it is confirmed to be an orphan");
        assertThat(count("SELECT count(*) FROM audit_event WHERE action = 'EMPLOYEE_ACCESS_INVITE_FAILED' AND summary::text LIKE '%EXISTING_ACCOUNT%'")).isEqualTo(1);

        // Once the owner has removed the account at the provider, the same button works and nothing else was needed.
        PROVIDER.emailBySubject.clear();
        PROVIDER.subjectByEmail.clear();
        assertThat(invite(admin, employeeId).getResponse().getStatus()).isEqualTo(200);
        assertThat(accessOf(admin, employeeId).get("needsReconciliation").asBoolean()).isFalse();
        assertThat(activeLinks(account)).isEqualTo(1);

        // An unrelated pending account at another person's address is refused the same way.
        UUID other = createEmployee(admin, "Test Employee B", EMPLOYEE_B_IDENTITY, "b@example.invalid", "EMPLOYEE");
        PROVIDER.preexisting("b@example.invalid");
        assertThat(invite(admin, other).getResponse().getStatus()).isEqualTo(502);
        assertThat(invite(admin, other).getResponse().getStatus()).as("still refused on the retry").isEqualTo(502);
        assertThat(count("SELECT count(*) FROM identity_link WHERE user_identity_id = ?", accountOf(other))).isZero();
        assertThat(PROVIDER.sentTo).doesNotContain("b@example.invalid");
    }

    @Test
    void aResendAddressesTheStableSubjectEvenIfTheProviderAnswersForAnotherAccount() throws Exception {
        Browser admin = signedInAdmin();
        UUID employeeId = createEmployee(admin, "Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid", "EMPLOYEE");
        assertThat(invite(admin, employeeId).getResponse().getStatus()).isEqualTo(200);
        String subject = PROVIDER.subjectByEmail.get("a@example.invalid");
        PROVIDER.subjectByEmail.remove("a@example.invalid");     // the address no longer finds an account, the subject still does
        CLOCK.advance(Duration.ofMinutes(5));
        Browser later = signInAs(adminSub);
        assertThat(invite(later, employeeId).getResponse().getStatus()).isEqualTo(200);
        assertThat(PROVIDER.emailBySubject).hasSize(1).containsKey(subject);
        assertThat(count("SELECT count(*) FROM identity_link")).isEqualTo(2);   // the Admin's and this one
    }

    @Test
    void anExpiredRequestCannotOverwriteANewerAttemptEitherWay() throws Exception {
        Browser admin = signedInAdmin();
        UUID employeeId = createEmployee(admin, "Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid", "EMPLOYEE");
        UUID account = accountOf(employeeId);

        // Request 1 stalls before the provider answers; its lease runs out and request 2 completes the invitation. Then 1 fails: it writes nothing.
        int[] second = new int[1];
        PROVIDER.duringCall = () -> {
            CLOCK.advance(EmployeeAccessService.SEND_LEASE.plusSeconds(1));
            try {
                second[0] = invite(signInAs(adminSub), employeeId).getResponse().getStatus();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        assertThat(invite(admin, employeeId).getResponse().getStatus()).as("the stale failure reports a conflict, not a failed send").isEqualTo(409);
        assertThat(second[0]).isEqualTo(200);
        assertThat(OWNER_JDBC.queryForObject("SELECT state FROM employee_access_invitation WHERE user_identity_id = ?", String.class, account)).isEqualTo("SENT");
        assertThat(OWNER_JDBC.queryForObject("SELECT attempts FROM employee_access_invitation WHERE user_identity_id = ?", Integer.class, account)).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM audit_event WHERE action = 'EMPLOYEE_ACCESS_INVITE_FAILED'")).isZero();
        assertThat(activeLinks(account)).isEqualTo(1);

        // The same for a stale success, on a resend (a first send can no longer be overtaken: a second first send finds the account and fails closed).
        UUID other = createEmployee(signInAs(adminSub), "Test Employee B", EMPLOYEE_B_IDENTITY, "b@example.invalid", "EMPLOYEE");
        UUID otherAccount = accountOf(other);
        assertThat(invite(signInAs(adminSub), other).getResponse().getStatus()).isEqualTo(200);
        int[] overtaking = new int[1];
        PROVIDER.beforeReturn = () -> {
            CLOCK.advance(EmployeeAccessService.SEND_LEASE.plusSeconds(1));
            try {
                overtaking[0] = invite(signInAs(adminSub), other).getResponse().getStatus();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        assertThat(invite(signInAs(adminSub), other).getResponse().getStatus()).as("the stale success").isEqualTo(409);
        assertThat(overtaking[0]).isEqualTo(200);
        assertThat(OWNER_JDBC.queryForObject("SELECT attempts FROM employee_access_invitation WHERE user_identity_id = ?", Integer.class, otherAccount)).isEqualTo(3);
        assertThat(OWNER_JDBC.queryForObject("SELECT state FROM employee_access_invitation WHERE user_identity_id = ?", String.class, otherAccount)).isEqualTo("SENT");
        assertThat(activeLinks(otherAccount)).isEqualTo(1);
        assertThat(PROVIDER.subjectByEmail).hasSize(2);          // still one provider account per person
        assertThat(count("SELECT count(*) FROM audit_event WHERE action = 'EMPLOYEE_ACCESS_INVITE_SENT' AND target_id = ?", other)).isEqualTo(2);
    }
}
