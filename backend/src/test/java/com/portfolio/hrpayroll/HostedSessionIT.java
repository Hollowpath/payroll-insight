package com.portfolio.hrpayroll;

import com.portfolio.hrpayroll.hostedauth.SessionCookies;
import jakarta.servlet.http.Cookie;
import java.util.Arrays;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.OperationalClock;
import com.portfolio.hrpayroll.employee.MeService;
import com.portfolio.hrpayroll.hostedauth.CsrfTokens;
import com.portfolio.hrpayroll.hostedauth.HostedAuthSettings;
import com.portfolio.hrpayroll.hostedauth.HostedSessionEndpoints;
import com.portfolio.hrpayroll.hostedauth.HostedSessionFilter;
import com.portfolio.hrpayroll.hostedauth.HostedSessions;
import com.portfolio.hrpayroll.hostedauth.IdentityLinkStore;
import com.portfolio.hrpayroll.hostedauth.LoginTransactionStore;
import com.portfolio.hrpayroll.hostedauth.SessionStore;
import com.portfolio.hrpayroll.security.HostedSecurityChain;
import java.net.URI;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The hosted session filter, CSRF protection and logout in a test-only context: the real application controllers and URL role
 * rules, behind a hosted cookie-session chain that is built here and is NOT a bean, so the running application (and its startup
 * guard) is unchanged. The local bearer chain is exercised side by side for role parity.
 */
@Import(HostedSessionIT.Wiring.class)
class HostedSessionIT extends IntegrationTestBase {
    static final String ISSUER = "https://idp.example.invalid/pool-1";
    static final String ORIGIN = "https://app.example.invalid";
    static final HostedAuthPersistenceIT.TestClock CLOCK = new HostedAuthPersistenceIT.TestClock();

    @TestConfiguration
    static class Wiring {
        @Bean HostedAuthSettings hostedSettings() {
            return new HostedAuthSettings(ISSUER, "synthetic-client-id", "synthetic-" + UUID.randomUUID(), URI.create(ORIGIN + "/api/auth/hosted/callback"),
                    URI.create("https://idp.example.invalid/oauth2/authorize"), URI.create("https://idp.example.invalid/oauth2/token"), new byte[32],
                    Duration.ofSeconds(2), Duration.ofSeconds(60), new byte[32], ORIGIN, URI.create("https://idp.example.invalid/logout"),
                    URI.create(ORIGIN + "/signed-out"));
        }
        @Bean IdentityLinkStore hostedLinks(JdbcTemplate jdbc) { return new IdentityLinkStore(jdbc, new OperationalClock(CLOCK)); }
        @Bean LoginTransactionStore hostedTransactions(JdbcTemplate jdbc) { return new LoginTransactionStore(jdbc, new OperationalClock(CLOCK)); }
        @Bean SessionStore hostedSessionStore(JdbcTemplate jdbc) { return new SessionStore(jdbc, new OperationalClock(CLOCK)); }
        @Bean HostedSessions hostedSessions(SessionStore store, AuditService audit, PlatformTransactionManager tm, HostedAuthSettings s) {
            return new HostedSessions(store, audit, new TransactionTemplate(tm), s.issuer());
        }
        @Bean TestSessionEndpoints hostedSessionEndpoints(HostedSessions sessions, MeService me, HostedAuthSettings s) {
            return new TestSessionEndpoints(sessions, me, s);
        }
    }

    /** The main-code adapter has no stereotype; only this test marks it as a controller. */
    @RestController
    static class TestSessionEndpoints extends HostedSessionEndpoints {
        TestSessionEndpoints(HostedSessions sessions, MeService me, HostedAuthSettings settings) { super(sessions, me, settings); }
    }

    @Autowired WebApplicationContext wac;
    @Autowired ObjectProvider<HttpSecurity> httpSecurity;
    @Autowired HostedAuthSettings settings;
    @Autowired IdentityLinkStore links;
    @Autowired LoginTransactionStore transactions;
    @Autowired SessionStore sessions;
    @Autowired HostedSessions hostedSessions;
    @Autowired ObjectMapper mapper;

    MockMvc hosted;
    Accounts acc;
    UUID adminId;
    UUID officerId;
    UUID employeeId;
    UUID employeeBId;

    record Signed(HostedTestSupport.Credential cookie, String csrf, UUID sessionId, UUID linkId, UUID account) {}

    @BeforeEach
    void setUp() throws Exception {
        OWNER_JDBC.execute("TRUNCATE auth_session, auth_login_transaction, identity_link CASCADE");
        CLOCK.set(HostedAuthPersistenceIT.T0);
        acc = seedAccounts();
        adminId = id(acc.adminEmail());
        officerId = id(acc.officerEmail());
        employeeId = id(acc.employeeAEmail());
        employeeBId = id(acc.employeeBEmail());
        HostedSessionFilter filter = new HostedSessionFilter(sessions, settings, mapper);
        var chain = HostedSecurityChain.build(httpSecurity.getObject(), filter, wac.getBean(AuthenticationEntryPoint.class), wac.getBean(AccessDeniedHandler.class));
        hosted = MockMvcBuilders.webAppContextSetup(wac).addFilters(new FilterChainProxy(chain)).build();
    }

    UUID id(String email) {
        return OWNER_JDBC.queryForObject("SELECT id FROM user_identity WHERE email = ?", UUID.class, email);
    }

    /** A signed-in session through the real transaction consume and the audited, atomic sign-in. */
    Signed signIn(UUID account, String subject) {
        UUID link = links.create(account, ISSUER, subject, null);
        return signInWithLink(link);
    }

    Signed signInWithLink(UUID link) {
        HostedTestSupport.Credential cookie = HostedTestSupport.signIn(transactions, hostedSessions, settings.csrfKey(), link);
        UUID sessionId = OWNER_JDBC.queryForObject("SELECT id FROM auth_session WHERE login_transaction_id = ?", UUID.class,
                HostedTestSupport.transactionOf(cookie.proofName()));
        UUID account = OWNER_JDBC.queryForObject("SELECT user_identity_id FROM identity_link WHERE id = ?", UUID.class, link);
        return new Signed(cookie, CsrfTokens.forSession(settings.csrfKey(), sessionId), sessionId, link, account);
    }

    static MockHttpServletRequestBuilder withCookie(MockHttpServletRequestBuilder b, Signed s) {
        return s == null ? b : b.cookie(s.cookie().cookies()).header(HostedSessionFilter.EXPECTED_ACCOUNT_HEADER, s.account().toString());
    }

    /** A state-changing request as the SPA would send it: right origin and the session-bound CSRF header. */
    MockHttpServletRequestBuilder unsafe(String path, Signed s, String body) {
        return withCookie(post(path), s).header(HttpHeaders.ORIGIN, ORIGIN).header(HostedSessionFilter.CSRF_HEADER, s == null ? "x" : s.csrf())
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    int status(MockHttpServletRequestBuilder b) throws Exception {
        return hosted.perform(b).andReturn().getResponse().getStatus();
    }

    String body(MvcResult r) throws Exception {
        return r.getResponse().getContentAsString();
    }

    // ---- authentication -----------------------------------------------------------------------------------------------

    @Test
    void meResolvesFromTheCookieAndTheDatabaseOnly() throws Exception {
        Signed s = signIn(employeeId, "sub-A");
        MvcResult r = hosted.perform(withCookie(get("/api/auth/me"), s)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        JsonNode me = mapper.readTree(body(r));
        assertThat(me.get("role").asText()).isEqualTo("EMPLOYEE");
        assertThat(me.get("userId").asText()).isEqualTo(employeeId.toString());
        assertThat(r.getResponse().getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(status(get("/api/auth/me"))).isEqualTo(401);                                          // no cookie
        assertThat(status(get("/api/auth/me").cookie(new HostedTestSupport.Credential("not-a-secret", "__Host-hrp_p_x", "not-a-proof").cookies()))).isEqualTo(401);
    }

    @Test
    void aBearerHeaderNeverGrantsAccessInHostedMode() throws Exception {
        String adminBearer = bearer(login(acc.adminEmail(), acc.adminPassword()));
        assertThat(mvc.perform(get("/api/employees").header("Authorization", adminBearer)).andReturn().getResponse().getStatus()).isEqualTo(200);   // local chain: works
        assertThat(status(get("/api/employees").header("Authorization", adminBearer))).isEqualTo(401);                                              // hosted chain: ignored
        assertThat(status(get("/api/auth/me").header("Authorization", adminBearer))).isEqualTo(401);
        // A bearer next to a lower-role cookie does not escalate: the identity is the cookie's, role from the database.
        Signed employee = signIn(employeeId, "sub-A");
        assertThat(status(withCookie(get("/api/employees"), employee).header("Authorization", adminBearer))).isEqualTo(403);
        assertThat(mapper.readTree(body(hosted.perform(withCookie(get("/api/auth/me"), employee).header("Authorization", adminBearer)).andReturn()))
                .get("role").asText()).isEqualTo("EMPLOYEE");
    }

    @Test
    void roleRulesBehaveExactlyAsInTheLocalChainForEachRole() throws Exception {
        Map<String, Signed> hostedSessionsByRole = new LinkedHashMap<>();
        hostedSessionsByRole.put("ADMIN", signIn(adminId, "sub-admin"));
        hostedSessionsByRole.put("PAYROLL_OFFICER", signIn(officerId, "sub-officer"));
        hostedSessionsByRole.put("EMPLOYEE", signIn(employeeId, "sub-employee"));
        Map<String, String> bearers = Map.of("ADMIN", bearer(login(acc.adminEmail(), acc.adminPassword())),
                "PAYROLL_OFFICER", bearer(login(acc.officerEmail(), acc.officerPassword())),
                "EMPLOYEE", bearer(login(acc.employeeAEmail(), acc.employeeAPassword())));
        // method, path, body (null for GET)
        List<String[]> endpoints = List.of(
                new String[] {"GET", "/api/employees", null}, new String[] {"GET", "/api/me/profile", null},
                new String[] {"GET", "/api/leave/holidays", null}, new String[] {"GET", "/api/payroll/settings", null},
                new String[] {"GET", "/api/payroll/runs", null}, new String[] {"GET", "/api/me/payslips", null},
                new String[] {"GET", "/api/substitute-holidays", null}, new String[] {"GET", "/api/approvals", null},
                new String[] {"POST", "/api/employees", "{}"}, new String[] {"POST", "/api/leave/requests", "{}"},
                new String[] {"POST", "/api/payroll/runs/2026-11/submit", "{}"}, new String[] {"POST", "/api/substitute-holidays", "{}"},
                new String[] {"POST", "/api/me/payslips/00000000-0000-4000-8000-000000000001/explanation", "{}"});
        java.util.Set<Integer> distinct = new java.util.TreeSet<>();
        for (var role : hostedSessionsByRole.entrySet()) {
            for (String[] e : endpoints) {
                MockHttpServletRequestBuilder local = e[0].equals("GET") ? get(e[1]) : post(e[1]).contentType(MediaType.APPLICATION_JSON).content(e[2]);
                int localStatus = mvc.perform(local.header("Authorization", bearers.get(role.getKey()))).andReturn().getResponse().getStatus();
                Signed s = role.getValue();
                MockHttpServletRequestBuilder h = e[0].equals("GET") ? withCookie(get(e[1]), s) : unsafe(e[1], s, e[2]);
                int hostedStatus = status(h);
                assertThat(hostedStatus).as(role.getKey() + " " + e[0] + " " + e[1]).isEqualTo(localStatus);
                distinct.add(hostedStatus);
            }
        }
        assertThat(distinct).contains(200, 403);          // the comparison really exercised both allowed and refused paths
    }

    @Test
    void aSessionStopsAuthorizingWhenItsLinkAccountOrTimeChanges() throws Exception {
        Signed revokedLink = signIn(officerId, "sub-A");
        assertThat(status(withCookie(get("/api/auth/me"), revokedLink))).isEqualTo(200);
        links.revoke(revokedLink.linkId(), null, "test");
        MvcResult r = hosted.perform(withCookie(get("/api/auth/me"), revokedLink)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(401);
        assertThat(r.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).as("the stale cookie is ignored, not deleted").isEmpty();
        Signed relinked = signIn(officerId, "sub-A");                                  // the same subject linked again: a new link id
        assertThat(status(withCookie(get("/api/auth/me"), relinked))).isEqualTo(200);
        assertThat(status(withCookie(get("/api/auth/me"), revokedLink))).isEqualTo(401);

        OWNER_JDBC.update("UPDATE user_identity SET active = false WHERE id = ?", officerId);
        assertThat(status(withCookie(get("/api/auth/me"), relinked))).isEqualTo(401);
        OWNER_JDBC.update("UPDATE user_identity SET active = true WHERE id = ?", officerId);

    }

    // ---- inactivity and absolute lifetime ------------------------------------------------------------------------------

    MockHttpServletRequestBuilder poll(Signed s) {
        return withCookie(get("/api/auth/me"), s).header(HostedSessionFilter.BACKGROUND_HEADER, "1");
    }

    OffsetDateTime lastSeen(Signed s) {
        return OWNER_JDBC.queryForObject("SELECT last_seen_at FROM auth_session WHERE id = ?", OffsetDateTime.class, s.sessionId());
    }

    @Test
    void aSessionEndsAfterThirtyMinutesWithoutActivityButActivityKeepsItGoingUpToEightHours() throws Exception {
        Signed idle = signIn(employeeBId, "sub-B");
        CLOCK.advance(Duration.ofMinutes(29).plusSeconds(59));
        assertThat(status(poll(idle))).as("the last second before the idle end").isEqualTo(200);
        CLOCK.advance(Duration.ofMinutes(30));
        assertThat(status(withCookie(get("/api/auth/me"), idle))).as("30 minutes with nothing but a background check").isEqualTo(401);

        Signed busy = signIn(employeeId, "sub-A");
        for (int i = 0; i < 15; i++) {                                                    // 15 x 25 minutes of use: far past the old fixed 15 minutes
            CLOCK.advance(Duration.ofMinutes(25));
            assertThat(status(withCookie(get("/api/auth/me"), busy))).as("use at minute " + (i + 1) * 25).isEqualTo(200);
        }
        CLOCK.advance(Duration.ofMinutes(25));
        assertThat(status(withCookie(get("/api/auth/me"), busy))).as("still active at 6 h 40 min").isEqualTo(200);
    }

    @Test
    void theAbsoluteLimitEndsAnActiveSessionAtExactlyEightHoursAndActivityNeverMovesIt() throws Exception {
        Signed s = signIn(employeeBId, "sub-B");
        OffsetDateTime end = OWNER_JDBC.queryForObject("SELECT expires_at FROM auth_session WHERE id = ?", OffsetDateTime.class, s.sessionId());
        assertThat(end.toInstant()).isEqualTo(HostedAuthPersistenceIT.T0.plus(SessionStore.ABSOLUTE));
        for (int i = 0; i < 31; i++) {
            CLOCK.advance(Duration.ofMinutes(15));
            assertThat(status(withCookie(get("/api/auth/me"), s))).isEqualTo(200);
        }                                                                                 // 7 h 45 min
        assertThat(OWNER_JDBC.queryForObject("SELECT expires_at FROM auth_session WHERE id = ?", OffsetDateTime.class, s.sessionId())).isEqualTo(end);
        CLOCK.advance(Duration.ofMinutes(14).plusSeconds(59));
        assertThat(status(withCookie(get("/api/auth/me"), s))).as("one second before eight hours, in constant use").isEqualTo(200);
        CLOCK.advance(Duration.ofSeconds(1));
        assertThat(status(withCookie(get("/api/auth/me"), s))).as("eight hours").isEqualTo(401);
    }

    @Test
    void backgroundChecksAndTheTimingEndpointNeverExtendAnAbandonedSession() throws Exception {
        Signed s = signIn(employeeBId, "sub-B");
        OffsetDateTime start = lastSeen(s);
        for (int i = 0; i < 5; i++) {
            CLOCK.advance(Duration.ofMinutes(5));
            assertThat(status(poll(s))).isEqualTo(200);
            assertThat(status(withCookie(get("/api/auth/session"), s).header(HostedSessionFilter.BACKGROUND_HEADER, "1"))).isEqualTo(200);
            assertThat(status(withCookie(get("/api/auth/session"), s))).as("the timing endpoint is never activity, with or without the marker").isEqualTo(200);
        }
        assertThat(lastSeen(s)).as("25 minutes of polling recorded no activity").isEqualTo(start);
        CLOCK.advance(Duration.ofMinutes(5));
        assertThat(status(poll(s))).as("30 minutes after the last real activity").isEqualTo(401);
    }

    @Test
    void ordinaryRequestsRecordActivityAtMostOncePerMinuteAndNeverBackwards() throws Exception {
        Signed s = signIn(employeeBId, "sub-B");
        OffsetDateTime issued = lastSeen(s);
        CLOCK.advance(Duration.ofSeconds(59));
        assertThat(status(withCookie(get("/api/auth/me"), s))).isEqualTo(200);
        assertThat(lastSeen(s)).as("within the throttle: nothing written").isEqualTo(issued);
        CLOCK.advance(Duration.ofSeconds(2));
        assertThat(status(withCookie(get("/api/auth/me"), s))).isEqualTo(200);
        assertThat(lastSeen(s).toInstant()).isEqualTo(HostedAuthPersistenceIT.T0.plusSeconds(61));
        // A delayed update that carries an earlier time changes nothing (the SQL condition) and the database refuses to move it backwards.
        CLOCK.set(HostedAuthPersistenceIT.T0.plusSeconds(10));
        assertThat(sessions.touch(s.sessionId())).isFalse();
        assertThat(lastSeen(s).toInstant()).isEqualTo(HostedAuthPersistenceIT.T0.plusSeconds(61));
        assertThatThrownBy(() -> OWNER_JDBC.update("UPDATE auth_session SET last_seen_at = last_seen_at - interval '1 second' WHERE id = ?", s.sessionId()))
                .hasMessageContaining("only moves forward");
    }

    @Test
    void aRefusedRequestIsNotActivityAndNeitherIsOneWithoutASession() throws Exception {
        Signed s = signIn(employeeBId, "sub-B");
        OffsetDateTime issued = lastSeen(s);
        CLOCK.advance(Duration.ofMinutes(10));
        assertThat(status(withCookie(post("/api/auth/logout"), s).header(HttpHeaders.ORIGIN, ORIGIN))).as("no CSRF token").isEqualTo(403);
        assertThat(status(withCookie(post("/api/auth/logout"), s).header(HttpHeaders.ORIGIN, "https://evil.example.invalid"))).isEqualTo(403);
        assertThat(lastSeen(s)).isEqualTo(issued);
        assertThat(status(get("/api/auth/me"))).isEqualTo(401);
        assertThat(lastSeen(s)).isEqualTo(issued);
    }

    @Test
    void staySignedInIsAnExplicitActivityThatCannotPassTheAbsoluteEndOrReviveAnythingEnded() throws Exception {
        Signed s = signIn(employeeBId, "sub-B");
        CLOCK.advance(Duration.ofMinutes(29));
        JsonNode before = mapper.readTree(body(hosted.perform(withCookie(get("/api/auth/session"), s)).andReturn()));
        assertThat(java.time.Instant.parse(before.get("idleExpiresAt").asText())).isEqualTo(HostedAuthPersistenceIT.T0.plus(SessionStore.IDLE));
        assertThat(java.time.Instant.parse(before.get("absoluteExpiresAt").asText())).isEqualTo(HostedAuthPersistenceIT.T0.plus(SessionStore.ABSOLUTE));
        assertThat(before.get("idleTimeoutSeconds").asLong()).isEqualTo(1800);
        JsonNode after = mapper.readTree(body(hosted.perform(unsafe("/api/auth/activity", s, "{}")).andReturn()));
        assertThat(java.time.Instant.parse(after.get("idleExpiresAt").asText())).isEqualTo(HostedAuthPersistenceIT.T0.plus(Duration.ofMinutes(59)));
        assertThat(after.get("absoluteExpiresAt")).isEqualTo(before.get("absoluteExpiresAt"));
        // Without the CSRF token it is refused and records nothing.
        CLOCK.advance(Duration.ofMinutes(1));
        assertThat(status(withCookie(post("/api/auth/activity"), s).header(HttpHeaders.ORIGIN, ORIGIN))).isEqualTo(403);
        // Near the absolute end the idle end is clamped by it in what the person is told: both are reported, the earlier one governs.
        CLOCK.set(HostedAuthPersistenceIT.T0.plus(SessionStore.ABSOLUTE).minusSeconds(60));
        sessions.touch(s.sessionId());                                                      // (the idle window would have passed long ago: nothing changes)
        assertThat(status(unsafe("/api/auth/activity", s, "{}"))).isEqualTo(401);
        // A session that has ended cannot be revived by an activity request.
        Signed gone = signIn(employeeId, "sub-A");
        CLOCK.advance(Duration.ofMinutes(31));
        assertThat(status(unsafe("/api/auth/activity", gone, "{}"))).isEqualTo(401);
        assertThat(status(withCookie(get("/api/auth/me"), gone))).isEqualTo(401);
    }

    @Test
    void anActivityUpdateCannotReviveARevokedOrExpiredSessionAndLosesARaceWithRevocation() throws Exception {
        Signed revoked = signIn(employeeBId, "sub-B");
        CLOCK.advance(Duration.ofMinutes(5));
        assertThat(status(unsafe("/api/auth/logout", revoked, "{}"))).isEqualTo(200);
        CLOCK.advance(Duration.ofMinutes(5));
        assertThat(sessions.touch(revoked.sessionId())).as("revoked").isFalse();
        assertThatThrownBy(() -> OWNER_JDBC.update("UPDATE auth_session SET last_seen_at = now() + interval '1 hour' WHERE id = ?", revoked.sessionId()))
                .hasMessageContaining("revoked session is immutable");
        assertThat(status(withCookie(get("/api/auth/me"), revoked))).isEqualTo(401);

        Signed expired = signIn(employeeId, "sub-A");
        CLOCK.advance(Duration.ofMinutes(31));
        assertThat(sessions.touch(expired.sessionId())).as("idle-expired").isFalse();
        assertThat(status(withCookie(get("/api/auth/me"), expired))).isEqualTo(401);
        // The database backstop refuses what the SQL condition would have: activity after the idle end, or after the absolute end.
        assertThatThrownBy(() -> OWNER_JDBC.update("UPDATE auth_session SET last_seen_at = last_seen_at + interval '31 minutes' WHERE id = ?", expired.sessionId()))
                .hasMessageContaining("idle expiry");
        assertThatThrownBy(() -> OWNER_JDBC.update("UPDATE auth_session SET last_seen_at = expires_at WHERE id = ?", expired.sessionId())).isInstanceOf(DataAccessException.class);

        // Concurrent: many activity updates racing one revocation. Whatever the interleaving, a revoked session is never live again and never changes.
        Signed raced = signIn(officerId, "sub-O");
        CLOCK.advance(Duration.ofMinutes(2));
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        List<java.util.concurrent.Future<?>> work = new java.util.ArrayList<>();
        for (int i = 0; i < 6; i++) work.add(pool.submit(() -> { go.await(); for (int k = 0; k < 20; k++) sessions.touch(raced.sessionId()); return null; }));
        work.add(pool.submit(() -> { go.await(); return sessions.revoke(raced.cookie().binder(settings.csrfKey()), HostedTestSupport.ATTEMPT, raced.cookie().proof(), "LOGOUT"); }));
        go.countDown();
        for (java.util.concurrent.Future<?> f : work) f.get();
        pool.shutdown();
        OffsetDateTime frozen = lastSeen(raced);
        assertThat(OWNER_JDBC.queryForObject("SELECT revoked_at IS NOT NULL FROM auth_session WHERE id = ?", Boolean.class, raced.sessionId())).isTrue();
        CLOCK.advance(Duration.ofMinutes(5));
        assertThat(sessions.touch(raced.sessionId())).isFalse();
        assertThat(lastSeen(raced)).isEqualTo(frozen);
        assertThat(status(withCookie(get("/api/auth/me"), raced))).isEqualTo(401);
    }

    @Test
    void stepUpStillRequiresTheSessionThatStartedItToBeLiveAndRevocationIsStillImmediate() throws Exception {
        Signed s = signIn(employeeBId, "sub-B");
        UUID account = employeeBId;
        assertThat(sessions.isLive(s.sessionId(), account, ISSUER, true)).isTrue();
        CLOCK.advance(Duration.ofMinutes(31));
        assertThat(sessions.isLive(s.sessionId(), account, ISSUER, true)).as("idle-expired: a step-up cannot complete on it").isFalse();
        Signed t = signIn(employeeId, "sub-A");
        assertThat(sessions.isLive(t.sessionId(), employeeId, ISSUER)).isTrue();
        assertThat(status(unsafe("/api/auth/logout", t, "{}"))).isEqualTo(200);
        assertThat(sessions.isLive(t.sessionId(), employeeId, ISSUER)).as("revocation is immediate, whatever the idle clock says").isFalse();
    }

    // ---- CSRF and origin ----------------------------------------------------------------------------------------------

    @Test
    void theExplanationPostIsProtectedLikeAnyHostedPostAndStaysEmployeeOrOfficerOnly() throws Exception {
        String path = "/api/me/payslips/00000000-0000-4000-8000-000000000001/explanation";   // an unknown run: the neutral 404 once the request is let through
        Signed employee = signIn(employeeId, "sub-expl-emp");
        Signed officer = signIn(officerId, "sub-expl-off");
        Signed admin = signIn(adminId, "sub-expl-adm");
        Signed other = signIn(employeeBId, "sub-expl-b");
        assertThat(status(unsafe(path, employee, "{}"))).isEqualTo(404);                  // right origin and token: reaches the controller, which authorizes first
        assertThat(status(unsafe(path, officer, "{}"))).isEqualTo(404);                   // the Officer as an employee
        assertThat(status(unsafe(path, admin, "{}"))).isEqualTo(403);                     // the Admin has no payslip
        assertThat(status(withCookie(post(path), employee).header(HttpHeaders.ORIGIN, ORIGIN))).isEqualTo(403);                                          // no token
        assertThat(status(withCookie(post(path), employee).header(HttpHeaders.ORIGIN, ORIGIN).header(HostedSessionFilter.CSRF_HEADER, other.csrf()))).isEqualTo(403);   // another session's token
        assertThat(status(withCookie(post(path), employee).header(HttpHeaders.ORIGIN, "https://evil.example.invalid")
                .header(HostedSessionFilter.CSRF_HEADER, employee.csrf()))).isEqualTo(403);                                                               // foreign origin
        assertThat(status(withCookie(post(path), employee).header(HostedSessionFilter.CSRF_HEADER, employee.csrf()))).isEqualTo(403);                     // no Origin or Referer
        assertThat(status(post(path).header(HttpHeaders.ORIGIN, ORIGIN))).isEqualTo(401);                                                                // no session
        assertThat(status(withCookie(get(path), employee))).isEqualTo(404);                                                                               // the GET is unchanged
    }


    @Test
    void unsafeRequestsNeedTheConfiguredOriginAndTheSessionBoundToken() throws Exception {
        Signed admin = signIn(adminId, "sub-admin");
        Signed other = signIn(employeeId, "sub-A");
        String path = "/api/employees";                                                  // an Admin-only POST; an empty body is a 400 once CSRF passes
        assertThat(status(unsafe(path, admin, "{}"))).isEqualTo(400);                    // correct origin and token: reaches validation
        assertThat(status(withCookie(post(path), admin).header(HttpHeaders.ORIGIN, ORIGIN).contentType(MediaType.APPLICATION_JSON).content("{}"))).isEqualTo(403);   // no token
        assertThat(status(withCookie(post(path), admin).header(HttpHeaders.ORIGIN, ORIGIN).header(HostedSessionFilter.CSRF_HEADER, "wrong")
                .contentType(MediaType.APPLICATION_JSON).content("{}"))).isEqualTo(403);                                                                           // wrong token
        assertThat(status(withCookie(post(path), admin).header(HttpHeaders.ORIGIN, ORIGIN).header(HostedSessionFilter.CSRF_HEADER, other.csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{}"))).isEqualTo(403);                                                                           // another session's token
        assertThat(status(withCookie(post(path), admin).header(HttpHeaders.ORIGIN, "https://evil.example.invalid").header(HostedSessionFilter.CSRF_HEADER, admin.csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{}"))).isEqualTo(403);                                                                           // foreign origin, even with the right token
        assertThat(status(withCookie(post(path), admin).header(HostedSessionFilter.CSRF_HEADER, admin.csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{}"))).isEqualTo(403);                                                                           // no Origin and no Referer
        assertThat(status(withCookie(post(path), admin).header(HttpHeaders.REFERER, ORIGIN + "/payroll").header(HostedSessionFilter.CSRF_HEADER, admin.csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{}"))).isEqualTo(400);                                                                           // Referer of the same origin is accepted
        assertThat(status(withCookie(post(path), admin).header(HttpHeaders.REFERER, "https://evil.example.invalid/x").header(HostedSessionFilter.CSRF_HEADER, admin.csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{}"))).isEqualTo(403);
        assertThat(status(withCookie(post(path), admin).header(HttpHeaders.ORIGIN, ORIGIN + ".evil.example.invalid").header(HostedSessionFilter.CSRF_HEADER, admin.csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{}"))).isEqualTo(403);                                                                           // look-alike origin
        // Without a session the origin is still checked first, then authentication decides.
        assertThat(status(post(path).header(HttpHeaders.ORIGIN, "https://evil.example.invalid").contentType(MediaType.APPLICATION_JSON).content("{}"))).isEqualTo(403);
        assertThat(status(post(path).header(HttpHeaders.ORIGIN, ORIGIN).contentType(MediaType.APPLICATION_JSON).content("{}"))).isEqualTo(401);
        // Safe methods are not subject to the check.
        assertThat(status(withCookie(get("/api/auth/me"), admin).header(HttpHeaders.ORIGIN, "https://evil.example.invalid"))).isEqualTo(200);
    }

    // ---- logout -----------------------------------------------------------------------------------------------------

    @Test
    void logoutRevokesServerSideAuditsDeletesNoCookieAndReturnsTheConfiguredUrl() throws Exception {
        Signed first = signIn(employeeId, "sub-A");
        // A second session of the same account (its own login transaction), which logout must leave alone.
        Signed second = signInWithLink(first.linkId());
        assertThat(status(withCookie(post("/api/auth/logout"), first).header(HttpHeaders.ORIGIN, "https://evil.example.invalid")
                .header(HostedSessionFilter.CSRF_HEADER, first.csrf()))).isEqualTo(403);
        assertThat(status(withCookie(post("/api/auth/logout"), first).header(HttpHeaders.ORIGIN, ORIGIN))).isEqualTo(403);              // no CSRF token
        assertThat(status(withCookie(get("/api/auth/me"), first))).isEqualTo(200);                                                      // refused logouts changed nothing

        MvcResult r = hosted.perform(unsafe("/api/auth/logout", first, "{}")).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        JsonNode out = mapper.readTree(body(r));
        assertThat(out.get("logoutUrl").asText()).isEqualTo(settings.logoutUrl())
                .startsWith("https://idp.example.invalid/logout?client_id=").contains("logout_uri=https%3A%2F%2Fapp.example.invalid%2Fsigned-out");
        HostedTestSupport.assertOnlyExpiresProofs(r);
        // Revoked in the database, with exactly one SIGN_OUT audit event carrying the session id and nothing secret.
        assertThat(OWNER_JDBC.queryForObject("SELECT revoked_reason FROM auth_session WHERE id = ?", String.class, first.sessionId())).isEqualTo("LOGOUT");
        var audit = OWNER_JDBC.queryForList("SELECT actor_user_id, target_id, summary::text AS summary FROM audit_event WHERE action = 'SIGN_OUT'");
        assertThat(audit).hasSize(1);
        assertThat(audit.get(0).get("actor_user_id")).isEqualTo(employeeId);
        assertThat(audit.get(0).get("summary").toString()).isEqualTo("{\"sessionId\": \"" + first.sessionId() + "\"}");
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM audit_event a WHERE a::text LIKE '%' || ? || '%'", Long.class, first.cookie().proof())).isZero();

        // A copied cookie is useless after logout; so is a second logout; the other session of the account is unaffected.
        assertThat(status(withCookie(get("/api/auth/me"), first))).isEqualTo(401);
        assertThat(status(withCookie(get("/api/me/profile"), first))).isEqualTo(401);
        assertThat(status(unsafe("/api/auth/logout", first, "{}"))).isEqualTo(401);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM audit_event WHERE action = 'SIGN_OUT'", Long.class)).isEqualTo(1);
        assertThat(status(withCookie(get("/api/auth/me"), second))).isEqualTo(200);
        assertThat(status(withCookie(get("/api/me/profile"), second))).isEqualTo(200);
        assertThat(status(unsafe("/api/auth/activity", second, "{}"))).as("a CSRF-protected write still works").isEqualTo(200);
        assertThat(OWNER_JDBC.queryForObject("SELECT revoked_at IS NULL FROM auth_session WHERE id = ?", Boolean.class, second.sessionId())).isTrue();
    }

    @Test
    void anAuditFailureRollsBackTheRevocationSoTheSessionStaysUsableAndNothingIsCleared() throws Exception {
        Signed s = signIn(employeeId, "sub-A");
        OWNER_JDBC.execute("CREATE FUNCTION test_fail_audit() RETURNS trigger AS $$ BEGIN RAISE EXCEPTION 'audit unavailable'; END $$ LANGUAGE plpgsql");
        OWNER_JDBC.execute("CREATE TRIGGER test_fail_audit BEFORE INSERT ON audit_event FOR EACH ROW WHEN (NEW.action = 'SIGN_OUT') EXECUTE FUNCTION test_fail_audit()");
        try {
            MvcResult r = hosted.perform(unsafe("/api/auth/logout", s, "{}")).andReturn();
            assertThat(r.getResponse().getStatus()).isEqualTo(500);
            assertThat(r.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();
            assertThat(body(r)).doesNotContain("logoutUrl");
            assertThat(OWNER_JDBC.queryForObject("SELECT revoked_at IS NULL FROM auth_session WHERE id = ?", Boolean.class, s.sessionId())).isTrue();
            assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM audit_event WHERE action = 'SIGN_OUT'", Long.class)).isZero();
            assertThat(status(withCookie(get("/api/auth/me"), s))).isEqualTo(200);
        } finally {
            OWNER_JDBC.execute("DROP TRIGGER test_fail_audit ON audit_event");
            OWNER_JDBC.execute("DROP FUNCTION test_fail_audit()");
        }
        assertThat(status(unsafe("/api/auth/logout", s, "{}"))).isEqualTo(200);                                  // the user can simply retry
        assertThat(status(withCookie(get("/api/auth/me"), s))).isEqualTo(401);
    }

    // ---- retained cookies ----------------------------------------------------------------------------------------------

    /** Nothing deletes the cookie, so the browser keeps sending it. It must restore nothing, by any route. */
    @Test
    void aRetainedCookieCannotRestoreARevokedOrExpiredSessionByAnyRoute() throws Exception {
        // Expire the first one before the others exist, so each of the others is refused for its own reason only.
        Signed expired = signIn(officerId, "sub-officer");
        CLOCK.advance(SessionStore.IDLE);
        Signed loggedOut = signIn(adminId, "sub-admin");
        assertThat(status(withCookie(get("/api/auth/me"), loggedOut))).isEqualTo(200);
        assertThat(status(unsafe("/api/auth/logout", loggedOut, "{}"))).isEqualTo(200);
        Signed unlinked = signIn(employeeId, "sub-A");
        links.revoke(unlinked.linkId(), null, "test");

        for (Signed dead : List.of(loggedOut, expired, unlinked)) {
            OffsetDateTime seen = lastSeen(dead);
            List<MockHttpServletRequestBuilder> attempts = List.of(
                    withCookie(get("/api/auth/me"), dead), poll(dead), withCookie(get("/api/auth/session"), dead),
                    unsafe("/api/auth/activity", dead, "{}"), withCookie(get("/api/me/profile"), dead),
                    withCookie(get("/api/employees"), dead), unsafe("/api/employees", dead, "{}"), unsafe("/api/auth/logout", dead, "{}"));
            for (MockHttpServletRequestBuilder b : attempts) {
                MvcResult r = hosted.perform(b).andReturn();
                assertThat(r.getResponse().getStatus()).as(r.getRequest().getMethod() + " " + r.getRequest().getRequestURI()).isEqualTo(401);
                if (r.getRequest().getRequestURI().equals("/api/auth/logout")) HostedTestSupport.assertOnlyExpiresProofs(r);
                else assertThat(r.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();      // nothing else removes a cookie, even a dead one
            }
            assertThat(lastSeen(dead)).as("a retained cookie records no activity").isEqualTo(seen);
        }
    }

    // ---- finishing the provider sign-out once the app session is gone ---------------------------------------------------

    static final String PROVIDER_LOGOUT = "/api/auth/hosted/provider-logout";

    /** 200 with exactly the configured URL, never cached. */
    void assertGivesTheConfiguredLogoutUrl(MockHttpServletRequestBuilder b, String as) throws Exception {
        MvcResult r = hosted.perform(b).andReturn();
        assertThat(r.getResponse().getStatus()).as(as).isEqualTo(200);
        assertThat(r.getResponse().getHeader(HttpHeaders.CACHE_CONTROL)).as(as).isEqualTo("no-store");
        assertThat(mapper.readTree(body(r)).get("logoutUrl").asText()).as(as).isEqualTo(settings.logoutUrl());
    }

    @Test
    void providerLogoutGivesTheConfiguredUrlWhenThereIsNoLiveSession() throws Exception {
        assertGivesTheConfiguredLogoutUrl(get(PROVIDER_LOGOUT), "no cookie");

        Signed expired = signIn(employeeId, "sub-A");
        CLOCK.advance(SessionStore.IDLE);
        assertGivesTheConfiguredLogoutUrl(withCookie(get(PROVIDER_LOGOUT), expired), "expired");
        assertThat(hosted.perform(withCookie(get(PROVIDER_LOGOUT), expired)).andReturn().getResponse().getHeaders(HttpHeaders.SET_COOKIE))
                .as("the stale cookie is ignored, not deleted").isEmpty();

        Signed revoked = signIn(officerId, "sub-B");
        links.revoke(revoked.linkId(), null, "test");
        assertGivesTheConfiguredLogoutUrl(withCookie(get(PROVIDER_LOGOUT), revoked), "revoked");

        Signed loggedOut = signIn(adminId, "sub-C");
        assertThat(status(unsafe("/api/auth/logout", loggedOut, ""))).isEqualTo(200);
        assertGivesTheConfiguredLogoutUrl(withCookie(get(PROVIDER_LOGOUT), loggedOut), "logged out");
    }

    @Test
    void providerLogoutRefusesALiveSessionWithoutExtendingItAndIgnoresCallerDestinations() throws Exception {
        Signed s = signIn(employeeId, "sub-A");
        OffsetDateTime issued = lastSeen(s);
        CLOCK.advance(Duration.ofMinutes(10));
        MvcResult r = hosted.perform(withCookie(get(PROVIDER_LOGOUT), s).param("logout_uri", "https://evil.example.invalid/")
                .param("redirect_uri", "https://evil.example.invalid/")).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(409);
        assertThat(r.getResponse().getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(mapper.readTree(body(r)).get("type").asText()).isEqualTo(HostedSessionEndpoints.SESSION_LIVE_PROBLEM_TYPE);
        assertThat(body(r)).doesNotContain("logoutUrl").doesNotContain("idp.example.invalid").doesNotContain("evil");
        assertThat(lastSeen(s)).as("asking is not activity").isEqualTo(issued);
        assertThat(status(withCookie(get("/api/auth/me"), s))).as("still signed in").isEqualTo(200);

        assertGivesTheConfiguredLogoutUrl(get(PROVIDER_LOGOUT).param("logout_uri", "https://evil.example.invalid/")
                .param("client_id", "attacker"), "caller parameters are ignored");
    }

    @Test
    void aLostLogoutResponseEndsAtTheProviderLogoutAndASignInFromAnotherTabIsNotSignedOutByIt() throws Exception {
        Signed s = signIn(employeeId, "sub-A");
        assertThat(status(unsafe("/api/auth/logout", s, ""))).isEqualTo(200);                  // the browser never sees this answer
        assertThat(status(unsafe("/api/auth/logout", s, ""))).as("the retry").isEqualTo(401);
        assertGivesTheConfiguredLogoutUrl(withCookie(get(PROVIDER_LOGOUT), s), "after the retry");

        Signed again = signInWithLink(s.linkId());                                             // signed in again in another tab
        assertThat(status(withCookie(get(PROVIDER_LOGOUT), again))).isEqualTo(409);
        assertThat(status(withCookie(get("/api/auth/me"), again))).isEqualTo(200);
    }

    // ---- what a sign-out answer proves, and the retry guard -------------------------------------------------------------

    String type(MvcResult r) throws Exception {
        JsonNode type = mapper.readTree(body(r)).get("type");
        return type == null ? null : type.asText();
    }

    boolean unrevoked(Signed s) {
        return OWNER_JDBC.queryForObject("SELECT revoked_at IS NULL FROM auth_session WHERE id = ?", Boolean.class, s.sessionId());
    }

    /** The browser's marker no longer matches, so the session check says 401 while the session is still live; only the POST ends it. */
    @Test
    void aSessionCheckOf401IsNotSignOutAndThePostStillEndsTheSession() throws Exception {
        Signed s = signIn(employeeId, "sub-A");
        String later = "B".repeat(43);
        Cookie[] changed = Arrays.stream(s.cookie().cookies())
                .map(c -> c.getName().equals(SessionCookies.ATTEMPT) ? new Cookie(SessionCookies.ATTEMPT, later) : c).toArray(Cookie[]::new);
        assertThat(status(get("/api/auth/me").cookie(changed))).isEqualTo(401);
        assertThat(unrevoked(s)).as("still usable with its own marker").isTrue();
        assertThat(status(withCookie(get("/api/auth/me"), s))).isEqualTo(200);

        MvcResult r = hosted.perform(post("/api/auth/logout").cookie(changed).header(HttpHeaders.ORIGIN, ORIGIN)
                .header(HostedSessionEndpoints.EXPECTED_ATTEMPT_HEADER, later)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(401);
        assertThat(type(r)).isEqualTo(HostedSessionEndpoints.SIGNED_OUT_PROBLEM_TYPE);
        assertThat(unrevoked(s)).isFalse();
        assertThat(status(withCookie(get("/api/auth/me"), s))).as("the saved cookies are refused").isEqualTo(401);
    }

    @Test
    void a401WithoutTheSecretEndsNothingAndSaysSo() throws Exception {
        Signed s = signIn(employeeId, "sub-A");
        Cookie[] withoutSecret = Arrays.stream(s.cookie().cookies()).filter(c -> !c.getName().equals(SessionCookies.SECRET)).toArray(Cookie[]::new);
        MvcResult r = hosted.perform(post("/api/auth/logout").cookie(withoutSecret).header(HttpHeaders.ORIGIN, ORIGIN)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(401);
        assertThat(type(r)).isEqualTo(HostedSessionEndpoints.NOTHING_TO_END_PROBLEM_TYPE);
        assertThat(unrevoked(s)).isTrue();
    }

    @Test
    void aSignOutForAnEarlierMarkerChangesNothing() throws Exception {
        Signed s = signIn(employeeId, "sub-A");
        String earlier = "C".repeat(43);
        for (MockHttpServletRequestBuilder b : List.of(
                unsafe("/api/auth/logout", s, "{}").header(HostedSessionEndpoints.EXPECTED_ATTEMPT_HEADER, earlier),
                get(PROVIDER_LOGOUT).cookie(s.cookie().cookies()).header("Sec-Fetch-Site", "same-origin")
                        .header(HostedSessionEndpoints.EXPECTED_ATTEMPT_HEADER, earlier))) {
            MvcResult r = hosted.perform(b).andReturn();
            assertThat(r.getResponse().getStatus()).isEqualTo(409);
            assertThat(r.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();
            assertThat(body(r)).doesNotContain("logoutUrl");
        }
        assertThat(unrevoked(s)).isTrue();
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_login_transaction WHERE cancelled_at IS NOT NULL", Long.class)).isZero();
        assertThat(status(unsafe("/api/auth/logout", s, "{}").header(HostedSessionEndpoints.EXPECTED_ATTEMPT_HEADER, HostedTestSupport.ATTEMPT)))
                .as("the marker it was made for").isEqualTo(200);
        assertThat(unrevoked(s)).isFalse();
    }
}
