package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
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
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.time.Duration;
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

    record Signed(String cookie, String csrf, UUID sessionId, UUID linkId) {}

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
        LoginTransactionStore.Started s = transactions.start("/home");
        UUID tx = transactions.consume(s.rawState(), s.rawBinder()).orElseThrow().id();
        HostedSessions.Issued issued = hostedSessions.signIn(tx, link).orElseThrow();
        return new Signed(issued.cookieValue(), CsrfTokens.forSession(settings.csrfKey(), issued.sessionId()), issued.sessionId(), link);
    }

    static MockHttpServletRequestBuilder withCookie(MockHttpServletRequestBuilder b, Signed s) {
        return s == null ? b : b.cookie(new Cookie("__Host-hrp_session", s.cookie()));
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
        assertThat(status(get("/api/auth/me").cookie(new Cookie("__Host-hrp_session", "not-a-session")))).isEqualTo(401);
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
        Signed revokedLink = signIn(employeeId, "sub-A");
        assertThat(status(withCookie(get("/api/auth/me"), revokedLink))).isEqualTo(200);
        links.revoke(revokedLink.linkId(), null, "test");
        MvcResult r = hosted.perform(withCookie(get("/api/auth/me"), revokedLink)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(401);
        assertThat(r.getResponse().getHeaders(HttpHeaders.SET_COOKIE).get(0)).startsWith("__Host-hrp_session=;").contains("Max-Age=0");   // stale cookie cleared
        Signed relinked = signIn(employeeId, "sub-A");                                  // the same subject linked again: a new link id
        assertThat(status(withCookie(get("/api/auth/me"), relinked))).isEqualTo(200);
        assertThat(status(withCookie(get("/api/auth/me"), revokedLink))).isEqualTo(401);

        OWNER_JDBC.update("UPDATE user_identity SET active = false WHERE id = ?", employeeId);
        assertThat(status(withCookie(get("/api/auth/me"), relinked))).isEqualTo(401);
        OWNER_JDBC.update("UPDATE user_identity SET active = true WHERE id = ?", employeeId);

        Signed timed = signIn(employeeBId, "sub-B");
        CLOCK.advance(Duration.ofMinutes(14).plusSeconds(59));
        assertThat(status(withCookie(get("/api/auth/me"), timed))).isEqualTo(200);
        CLOCK.advance(Duration.ofSeconds(1));
        assertThat(status(withCookie(get("/api/auth/me"), timed))).isEqualTo(401);       // absolute 15 minutes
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
    void logoutRevokesServerSideAuditsClearsCookiesAndReturnsTheConfiguredUrl() throws Exception {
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
        List<String> cookies = r.getResponse().getHeaders(HttpHeaders.SET_COOKIE);
        assertThat(cookies).hasSize(3).allMatch(c -> c.contains("Max-Age=0"));
        assertThat(cookies.stream().filter(c -> c.startsWith("__Host-hrp_session=;")).findFirst().orElseThrow()).contains("HttpOnly").contains("Secure");
        assertThat(cookies.stream().anyMatch(c -> c.startsWith("XSRF-TOKEN=;"))).isTrue();
        // Revoked in the database, with exactly one SIGN_OUT audit event carrying the session id and nothing secret.
        assertThat(OWNER_JDBC.queryForObject("SELECT revoked_reason FROM auth_session WHERE id = ?", String.class, first.sessionId())).isEqualTo("LOGOUT");
        var audit = OWNER_JDBC.queryForList("SELECT actor_user_id, target_id, summary::text AS summary FROM audit_event WHERE action = 'SIGN_OUT'");
        assertThat(audit).hasSize(1);
        assertThat(audit.get(0).get("actor_user_id")).isEqualTo(employeeId);
        assertThat(audit.get(0).get("summary").toString()).isEqualTo("{\"sessionId\": \"" + first.sessionId() + "\"}");
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM audit_event a WHERE a::text LIKE '%' || ? || '%'", Long.class, first.cookie())).isZero();

        // A copied cookie is useless after logout; so is a second logout; the other session of the account is unaffected.
        assertThat(status(withCookie(get("/api/auth/me"), first))).isEqualTo(401);
        assertThat(status(withCookie(get("/api/me/profile"), first))).isEqualTo(401);
        assertThat(status(unsafe("/api/auth/logout", first, "{}"))).isEqualTo(401);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM audit_event WHERE action = 'SIGN_OUT'", Long.class)).isEqualTo(1);
        assertThat(status(withCookie(get("/api/auth/me"), second))).isEqualTo(200);
        assertThat(status(withCookie(get("/api/me/profile"), second))).isEqualTo(200);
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
            assertThat(r.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();                           // nothing cleared: the sign-out did not happen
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
}
