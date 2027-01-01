package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.portfolio.hrpayroll.hostedauth.AccountEmailChangeService;
import com.portfolio.hrpayroll.hostedauth.AccountEmailEndpoints;
import com.portfolio.hrpayroll.hostedauth.HostedAuthEndpoints;
import com.portfolio.hrpayroll.hostedauth.HostedLoginService;
import com.portfolio.hrpayroll.hostedauth.HostedSessionFilter;
import com.portfolio.hrpayroll.hostedauth.HostedSessions;
import com.portfolio.hrpayroll.hostedauth.IdentityLinkStore;
import com.portfolio.hrpayroll.hostedauth.LoginTransactionStore;
import com.portfolio.hrpayroll.hostedauth.OpaqueValue;
import com.portfolio.hrpayroll.hostedauth.SessionCookies;
import com.portfolio.hrpayroll.hostedauth.SessionStore;
import com.portfolio.hrpayroll.hostedauth.StepUpTokens;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
/**
 * One browser, several sign-ins, answers applied in any order: a session needs the secret of the browser's current sign-in and the proof a
 * callback gave it, and a page opened for one account cannot act as another. Uses {@link HostedEndToEndIT}'s wiring (real routing and
 * security chain, PostgreSQL as the runtime role) with a cookie jar that applies Set-Cookie the way a browser does.
 */
@Import({HostedEndToEndIT.Wiring.class, HostedAccountBindingIT.Email.class})
class HostedAccountBindingIT extends IntegrationTestBase {
    static final String ORIGIN = HostedEndToEndIT.ORIGIN;
    static final String OFFICER = "sub-officer";
    static final String EMPLOYEE = "sub-employee";

    @TestConfiguration
    static class Email {
        static final AccountEmailChangeService SERVICE = mock(AccountEmailChangeService.class);

        @Bean TestEmailEndpoints emailEndpoints(HostedLoginService login) { return new TestEmailEndpoints(login); }
    }

    @RestController static class TestEmailEndpoints extends AccountEmailEndpoints {
        TestEmailEndpoints(HostedLoginService login) { super(Email.SERVICE, login); }
    }

    @Autowired IdentityLinkStore links;
    @Autowired HostedSessions hostedSessions;
    @Autowired SessionStore store;
    @Autowired LoginTransactionStore transactions;
    @Autowired PlatformTransactionManager txManager;
    @Autowired HostedLoginService login;
    @Autowired ObjectMapper mapper;

    UUID officer;
    UUID employee;

    @BeforeEach
    void setUp() {
        OWNER_JDBC.execute("TRUNCATE auth_session, auth_login_transaction, identity_link CASCADE");
        HostedEndToEndIT.CLOCK.set(HostedAuthPersistenceIT.T0);
        HostedEndToEndIT.STUB.reset();
        HostedEndToEndIT.STUB.servedKeys = List.of(HostedEndToEndIT.KEY);
        Accounts acc = seedAccounts();
        officer = OWNER_JDBC.queryForObject("SELECT id FROM user_identity WHERE email = ?", UUID.class, acc.officerEmail());
        employee = OWNER_JDBC.queryForObject("SELECT id FROM user_identity WHERE email = ?", UUID.class, acc.employeeAEmail());
        links.create(officer, HostedEndToEndIT.ISSUER, OFFICER, null);
        links.create(employee, HostedEndToEndIT.ISSUER, EMPLOYEE, null);
        login.withStepUp(new StepUpTokens(HostedEndToEndIT.CLOCK));
        HostedEndToEndIT.STUB.refreshToken = "refresh-" + UUID.randomUUID();
    }

    // ---- the browser ----------------------------------------------------------------------------------------------------

    static final class Jar {
        final Map<String, String> cookies = new LinkedHashMap<>();

        /** One marker for the whole suite: these scenarios' newer starts all reach the server. */
        Jar() {
            cookies.put(SessionCookies.ATTEMPT, HostedTestSupport.ATTEMPT);
        }

        Jar apply(MvcResult r) {
            for (String header : r.getResponse().getHeaders(HttpHeaders.SET_COOKIE)) {
                String name = header.substring(0, header.indexOf('='));
                if (header.contains("Max-Age=0")) cookies.remove(name);
                else cookies.put(name, header.substring(name.length() + 1, header.indexOf(';')));
            }
            return this;
        }

        Jar copy() {
            Jar j = new Jar();
            j.cookies.putAll(cookies);
            return j;
        }

        MockHttpServletRequestBuilder on(MockHttpServletRequestBuilder b) {
            return cookies.isEmpty() ? b : b.cookie(cookies.entrySet().stream().map(e -> new Cookie(e.getKey(), e.getValue())).toArray(Cookie[]::new));
        }

        String secret() { return cookies.get(SessionCookies.SECRET); }

        String binder() { return cookies.get(SessionCookies.BINDER); }

        List<String> proofs() {
            return cookies.keySet().stream().filter(n -> n.startsWith(SessionCookies.PROOF_PREFIX)).toList();
        }
    }

    /** What a page holds in memory. */
    record Page(UUID account, String csrf) {}

    /** A sign-in that has started: what its callback will carry. */
    record Pending(String state, String nonce, String challenge, String binder) {}

    MvcResult run(MockHttpServletRequestBuilder b) throws Exception { return mvc.perform(b).andReturn(); }

    static int status(MvcResult r) { return r.getResponse().getStatus(); }

    static List<String> setCookies(MvcResult r) { return r.getResponse().getHeaders(HttpHeaders.SET_COOKIE); }

    JsonNode json(MvcResult r) throws Exception { return mapper.readTree(r.getResponse().getContentAsString()); }

    static void tick() { HostedEndToEndIT.CLOCK.advance(Duration.ofSeconds(1)); }

    static MockHttpServletRequestBuilder loginRequest() {
        return get("/api/auth/hosted/login").header("Sec-Fetch-Site", "same-origin").param("attempt", HostedTestSupport.ATTEMPT);
    }

    static Pending pending(MvcResult start) {
        Map<String, String> q = new HashMap<>();
        for (String pair : URI.create(start.getResponse().getHeader(HttpHeaders.LOCATION)).getRawQuery().split("&")) {
            String[] kv = pair.split("=", 2);
            q.put(kv[0], URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
        }
        return new Pending(q.get("state"), q.get("nonce"), q.get("code_challenge"), HostedTestSupport.cookieValue(start, SessionCookies.BINDER));
    }

    Pending start(Jar jar) throws Exception {
        tick();
        MvcResult r = run(jar.on(loginRequest()));
        assertThat(status(r)).isEqualTo(302);
        jar.apply(r);
        return pending(r);
    }

    /** The server handles the callback now; the returned answer is applied to a browser whenever the test chooses. */
    MvcResult process(Pending p, String subject, boolean providerError) throws Exception {
        tick();
        var request = get("/api/auth/hosted/callback").param("state", p.state()).cookie(new Cookie(SessionCookies.BINDER, p.binder()));
        if (providerError) return run(request.param("error", "access_denied"));
        var clock = HostedEndToEndIT.CLOCK;
        JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer(HostedEndToEndIT.ISSUER).audience(HostedEndToEndIT.CLIENT_ID).subject(subject)
                .issueTime(Date.from(clock.instant())).expirationTime(Date.from(clock.instant().plusSeconds(300))).claim("nonce", p.nonce())
                .claim("token_use", "id").claim("auth_time", clock.instant().getEpochSecond()).build();
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").type(JOSEObjectType.JWT).build(), claims);
        jwt.sign(new RSASSASigner(HostedEndToEndIT.KEY));
        String token = jwt.serialize();
        HostedEndToEndIT.STUB.idToken = () -> token;
        String code = "code-" + UUID.randomUUID();
        HostedEndToEndIT.STUB.challengeByCode.put(code, p.challenge());
        return run(request.param("code", code));
    }

    static boolean signedIn(MvcResult callback) { return HostedTestSupport.issuedProof(callback) != null; }

    /** A callback that produced nothing: no cookie of any kind. */
    static void assertNothingFrom(MvcResult callback) {
        assertThat(callback.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/signin/error");
        assertThat(setCookies(callback)).isEmpty();
    }

    Page signIn(Jar jar, String subject) throws Exception {
        MvcResult done = process(start(jar), subject, false);
        assertThat(signedIn(done)).isTrue();
        jar.apply(done);
        return load(jar);
    }

    Page load(Jar jar) throws Exception {
        MvcResult r = run(jar.on(get("/api/auth/me")));
        assertThat(status(r)).isEqualTo(200);
        assertThat(setCookies(r)).isEmpty();
        assertThat(r.getResponse().getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        return new Page(UUID.fromString(json(r).get("userId").asText()), json(r).get("csrfToken").asText());
    }

    int me(Jar jar) throws Exception {
        return status(run(jar.on(get("/api/auth/me"))));
    }

    static MockHttpServletRequestBuilder as(Page page, MockHttpServletRequestBuilder b) {
        return page == null ? b : b.header(HostedSessionFilter.EXPECTED_ACCOUNT_HEADER, page.account().toString());
    }

    static MockHttpServletRequestBuilder write(Page page, String path) {
        var b = as(page, post(path)).header(HttpHeaders.ORIGIN, ORIGIN).contentType(MediaType.APPLICATION_JSON).content("{}");
        return page == null ? b : b.header(HostedSessionFilter.CSRF_HEADER, page.csrf());
    }

    UUID accountOf(String subject) {
        return OFFICER.equals(subject) ? officer : employee;
    }

    long count(String sql) {
        return OWNER_JDBC.queryForObject(sql, Long.class);
    }

    long liveSessions() { return count("SELECT count(*) FROM auth_session WHERE revoked_at IS NULL"); }

    long signOuts() { return count("SELECT count(*) FROM audit_event WHERE action = 'SIGN_OUT'"); }

    // ---- what authenticates ---------------------------------------------------------------------------------------------

    @Test
    void copyingTheStartSecretTheBinderOrAProofAloneCannotAuthenticate() throws Exception {
        Jar shared = new Jar();
        Pending p = start(shared);
        Jar copiedAtStart = shared.copy();                                       // secret and binder, taken before anyone authenticated
        shared.apply(process(p, EMPLOYEE, false));                              // the victim completes
        load(shared);
        String name = shared.proofs().get(0);
        String proof = shared.cookies.get(name);
        String secret = shared.secret();

        assertThat(me(copiedAtStart)).as("secret and binder").isEqualTo(401);
        Map<String, Map<String, String>> attempts = new LinkedHashMap<>();
        attempts.put("secret alone", Map.of(SessionCookies.SECRET, secret));
        attempts.put("binder alone", Map.of(SessionCookies.BINDER, copiedAtStart.binder()));
        attempts.put("proof alone", Map.of(name, proof));
        attempts.put("binder and proof", Map.of(SessionCookies.BINDER, copiedAtStart.binder(), name, proof));
        attempts.put("secret and a chosen proof", Map.of(SessionCookies.SECRET, secret, name, "chosen"));
        attempts.put("secret as its own proof", Map.of(SessionCookies.SECRET, secret, name, secret));
        attempts.put("binder as the secret", Map.of(SessionCookies.SECRET, copiedAtStart.binder(), name, proof));
        for (var e : attempts.entrySet()) {
            Jar forged = new Jar();
            forged.cookies.putAll(e.getValue());
            assertThat(me(forged)).as(e.getKey()).isEqualTo(401);
        }
        assertThat(me(shared)).isEqualTo(200);
        assertThat(OWNER_JDBC.queryForObject("SELECT token_hash FROM auth_session", String.class))
                .isNotEqualTo(OpaqueValue.hash(secret)).isNotEqualTo(OpaqueValue.hash(proof));

        Jar other = new Jar();                                                   // another browser's proof does not fit this secret
        signIn(other, OFFICER);
        Jar mixed = shared.copy();
        mixed.cookies.remove(name);
        mixed.cookies.put(other.proofs().get(0), other.cookies.get(other.proofs().get(0)));
        assertThat(me(mixed)).isEqualTo(401);
    }

    // ---- a newer sign-in --------------------------------------------------------------------------------------------------

    @Test
    void aNewerStartEndsTheOlderSignInInEveryOrderAndBothRoleOrders() throws Exception {
        for (List<String> roles : List.of(List.of(OFFICER, EMPLOYEE), List.of(EMPLOYEE, OFFICER))) {
            for (boolean olderProcessedBeforeNewerStart : new boolean[] {true, false}) {
                for (boolean olderDeliveredLast : new boolean[] {true, false}) {
                    String scenario = roles + " processed first=" + olderProcessedBeforeNewerStart + " delivered last=" + olderDeliveredLast;
                    Jar jar = new Jar();
                    Pending older = start(jar);
                    MvcResult olderAnswer = olderProcessedBeforeNewerStart ? process(older, roles.get(0), false) : null;
                    Pending newer = start(jar);
                    if (olderAnswer == null) {
                        olderAnswer = process(older, roles.get(0), false);
                        assertNothingFrom(olderAnswer);
                    }
                    MvcResult newerAnswer = process(newer, roles.get(1), false);
                    jar.apply(olderDeliveredLast ? newerAnswer : olderAnswer).apply(olderDeliveredLast ? olderAnswer : newerAnswer);

                    Page page = load(jar);
                    assertThat(page.account()).as(scenario).isEqualTo(accountOf(roles.get(1)));
                    assertThat(status(run(jar.on(write(page, "/api/auth/activity"))))).as(scenario).isEqualTo(200);
                }
            }
        }
    }

    @Test
    void anAbandonedExpiredOrFailedNewerSignInThenAnOlderSuccessLeavesTheBrowserAnonymous() throws Exception {
        for (String newerEnds : List.of("abandoned", "expired", "failed")) {
            for (String subject : List.of(OFFICER, EMPLOYEE)) {
                String scenario = newerEnds + " " + subject;
                Jar jar = new Jar();
                Pending older = start(jar);
                MvcResult succeeded = process(older, subject, false);                 // processed; the answer is held back
                Pending newer = start(jar);
                if (newerEnds.equals("expired")) {
                    HostedEndToEndIT.CLOCK.advance(Duration.ofMinutes(11));
                    assertNothingFrom(process(newer, subject, false));
                } else if (newerEnds.equals("failed")) {
                    assertNothingFrom(process(newer, subject, true));
                }
                jar.apply(succeeded);
                assertThat(me(jar)).as(scenario).isEqualTo(401);
                assertThat(liveSessions()).as(scenario).isZero();
                assertThat(signIn(jar, subject).account()).as("a later sign-in works").isEqualTo(accountOf(subject));
                OWNER_JDBC.execute("TRUNCATE auth_session, auth_login_transaction CASCADE");
            }
        }
    }

    /**
     * The person presses Sign in again but that request never arrives. The click still wrote a newer marker, so the browser refuses the older
     * sign-in's late session. The server never heard of the click: the session is live, and works again with the older marker put back.
     */
    @Test
    void aNewerClickThatNeverArrivesMakesTheBrowserRefuseTheOlderSignInWithoutRevokingIt() throws Exception {
        String newer = OpaqueValue.generate();
        Jar jar = new Jar();
        Pending older = start(jar);
        MvcResult heldBack = process(older, OFFICER, false);
        jar.cookies.put(SessionCookies.ATTEMPT, newer);                          // the newer click; its request is never performed
        jar.apply(heldBack);
        assertThat(me(jar)).isEqualTo(401);
        assertThat(liveSessions()).isEqualTo(1);

        jar.cookies.put(SessionCookies.ATTEMPT, HostedTestSupport.ATTEMPT);
        assertThat(load(jar).account()).isEqualTo(officer);                      // positive control

        Jar captured = jar.copy();
        jar.cookies.put(SessionCookies.ATTEMPT, newer);                          // a retry that does arrive revokes it
        tick();
        jar.apply(run(jar.on(get("/api/auth/hosted/login").header("Sec-Fetch-Site", "same-origin").param("attempt", newer))));
        assertThat(liveSessions()).isZero();
        assertThat(me(captured)).isEqualTo(401);
    }

    @Test
    void aStepUpCompletingAfterANewerClickThatNeverArrivesIsRefusedByTheBrowser() throws Exception {
        Jar jar = new Jar();
        signIn(jar, OFFICER);
        tick();
        MvcResult started = run(jar.on(stepUp(officer)));
        jar.apply(started);
        jar.cookies.put(SessionCookies.ATTEMPT, OpaqueValue.generate());         // the newer click; its request is never performed
        MvcResult done = process(pending(started), OFFICER, false);
        assertThat(signedIn(done)).isTrue();
        jar.apply(done);
        assertThat(me(jar)).isEqualTo(401);
        assertThat(liveSessions()).isEqualTo(2);                                 // neither the initiating nor the new session is revoked

        jar.cookies.put(SessionCookies.ATTEMPT, HostedTestSupport.ATTEMPT);
        assertThat(load(jar).account()).isEqualTo(officer);
    }

    @Test
    void aLateStartReplyCanSignTheBrowserOutButNeverSwitchesTheAccount() throws Exception {
        Jar jar = new Jar();
        tick();
        MvcResult lateStart = run(jar.on(loginRequest()));                     // sent first, its answer delayed
        Page page = signIn(jar, EMPLOYEE);
        jar.apply(lateStart);                                                    // overwrites the secret and binder

        assertThat(me(jar)).isEqualTo(401);
        assertThat(status(run(jar.on(write(page, "/api/auth/activity"))))).isEqualTo(401);
    }

    @Test
    void simultaneousFirstSignInsEndOnOneAccountWhicheverCallbackRuns() throws Exception {
        for (boolean loserProcessedFirst : new boolean[] {true, false}) {
            Jar first = new Jar();
            Jar second = new Jar();                                              // both sent before either answer arrived
            tick();
            MvcResult a = run(first.on(loginRequest()));
            tick();
            MvcResult b = run(second.on(loginRequest()));
            Jar jar = new Jar().apply(a).apply(b);                               // the last answer holds the secret and binder
            Pending loser = pending(a);
            Pending winner = pending(b);
            if (loserProcessedFirst) {
                // Sent while the browser still held its own binder: a session exists, but its proof matches no held secret.
                jar.apply(process(loser, OFFICER, false));
                assertThat(me(jar)).isEqualTo(401);
            } else {
                assertNothingFrom(process(new Pending(loser.state(), loser.nonce(), loser.challenge(), jar.binder()), OFFICER, false));
            }
            jar.apply(process(winner, EMPLOYEE, false));
            assertThat(load(jar).account()).isEqualTo(employee);
        }
    }

    @Test
    void anOldReplayedOrFailedCallbackPlantsNothingAndHarmsNothing() throws Exception {
        Jar jar = new Jar();
        Pending first = start(jar);
        jar.apply(process(first, OFFICER, false));
        Page page = load(jar);
        for (MvcResult late : List.of(process(first, OFFICER, false), process(first, OFFICER, true),
                process(new Pending("unknown-state", first.nonce(), first.challenge(), first.binder()), OFFICER, true))) {
            assertNothingFrom(late);
        }
        assertThat(load(jar).account()).isEqualTo(page.account());
    }

    // ---- a rejected start ---------------------------------------------------------------------------------------------------

    @Test
    void aStartNotFromTheApplicationsOwnPageChangesNoCookieAndNoRow() throws Exception {
        Jar jar = new Jar();
        signIn(jar, OFFICER);
        start(jar.copy());                                                        // a pending transaction, on a copy of the browser
        jar = new Jar();
        signIn(jar, OFFICER);
        HostedEndToEndIT.CLOCK.advance(Duration.ofMinutes(5));
        String rows = "SELECT (SELECT string_agg(t::text, '|' ORDER BY id) FROM auth_login_transaction t) || "
                + "(SELECT string_agg(s::text, '|' ORDER BY id) FROM auth_session s) || (SELECT count(*) FROM audit_event)::text";
        String before = OWNER_JDBC.queryForObject(rows, String.class);
        for (String site : new String[] {null, "cross-site", "same-site", "none"}) {
            for (String path : List.of("/api/auth/hosted/login", "/api/account/email-change/step-up?account=" + officer)) {
                var request = get(path);
                if (site != null) request.header("Sec-Fetch-Site", site);
                MvcResult r = run(jar.on(request));
                assertThat(status(r)).as(site + " " + path).isEqualTo(302);
                assertThat(r.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo(path.contains("step-up") ? "/account/email" : "/login");
                assertThat(setCookies(r)).as(site + " " + path).isEmpty();
            }
        }
        assertThat(OWNER_JDBC.queryForObject(rows, String.class)).isEqualTo(before);
    }

    // ---- no fallback, expiry, revocation, accumulation ---------------------------------------------------------------------

    @Test
    void aDeadNewestSessionNeverFallsBackToALiveOlderOne() throws Exception {
        Jar jar = new Jar();
        signIn(jar, OFFICER);
        String olderName = jar.proofs().get(0);
        String older = jar.cookies.get(olderName);
        tick();
        MvcResult started = run(jar.on(stepUp(officer)));
        jar.apply(started);
        jar.apply(process(pending(started), OFFICER, false));
        jar.cookies.put(olderName, older);                                       // as if the expiry of the replaced proof never arrived
        load(jar);
        UUID newest = OWNER_JDBC.queryForObject("SELECT id FROM auth_session ORDER BY created_at DESC LIMIT 1", UUID.class);
        OWNER_JDBC.update("UPDATE auth_session SET revoked_at = now(), revoked_reason = 'OPERATOR' WHERE id = ?", newest);

        assertThat(me(jar)).isEqualTo(401);
        jar.cookies.keySet().removeIf(n -> n.startsWith(SessionCookies.PROOF_PREFIX) && !n.equals(olderName));
        assertThat(me(jar)).as("the older session is live on its own").isEqualTo(200);
    }

    @Test
    void anExpiredOrSuspendedSessionIsAnonymous() throws Exception {
        Jar jar = new Jar();
        signIn(jar, OFFICER);
        HostedEndToEndIT.CLOCK.advance(Duration.ofMinutes(31));
        assertThat(me(jar)).isEqualTo(401);
        signIn(jar, EMPLOYEE);
        OWNER_JDBC.update("UPDATE user_identity SET active = false WHERE id = ?", employee);
        assertThat(me(jar)).isEqualTo(401);
    }

    @Test
    void repeatedSignInsLeaveOneSecretOneBinderAndOneProof() throws Exception {
        Jar jar = new Jar();
        for (int i = 0; i < 100; i++) jar.apply(process(start(jar), i % 2 == 0 ? OFFICER : EMPLOYEE, false));
        assertThat(load(jar).account()).isEqualTo(employee);
        assertThat(jar.cookies).hasSize(4);                                     // secret, binder, proof and the marker
        assertThat(liveSessions()).isEqualTo(1);
    }

    // ---- the expected account -------------------------------------------------------------------------------------------

    @Test
    void aPageForAnotherAccountIsRefusedEverythingWithNoSideEffect() throws Exception {
        for (List<String> roles : List.of(List.of(OFFICER, EMPLOYEE), List.of(EMPLOYEE, OFFICER))) {
            Jar jar = new Jar();
            Page stale = signIn(jar, roles.get(0));
            Page current = signIn(jar, roles.get(1));
            HostedEndToEndIT.CLOCK.advance(Duration.ofMinutes(5));
            OffsetDateTime seen = OWNER_JDBC.queryForObject("SELECT max(last_seen_at) FROM auth_session", OffsetDateTime.class);
            long users = count("SELECT count(*) FROM user_identity");
            long audits = count("SELECT count(*) FROM audit_event");
            long revocations = count("SELECT count(*) FROM auth_session WHERE revoked_at IS NOT NULL");
            Page wrongTokenToo = new Page(stale.account(), current.csrf());
            List<MockHttpServletRequestBuilder> attempts = new ArrayList<>(List.of(
                    as(stale, get("/api/me/profile")), as(stale, get("/api/auth/session")),
                    as(stale, get("/api/me/payslips/00000000-0000-4000-8000-000000000001/document")),
                    write(stale, "/api/employees"), write(wrongTokenToo, "/api/employees"), write(wrongTokenToo, "/api/auth/activity"),
                    write(wrongTokenToo, "/api/auth/logout"), write(stale, "/api/account/email-change/confirm"),
                    get("/api/me/profile")));                                                     // no expected account at all
            for (MockHttpServletRequestBuilder b : attempts) {
                MvcResult r = run(jar.on(b));
                String what = r.getRequest().getMethod() + " " + r.getRequest().getRequestURI();
                assertThat(status(r)).as(what).isEqualTo(409);
                assertThat(json(r).get("type").asText()).as(what).isEqualTo(HostedSessionFilter.ACCOUNT_CHANGED_PROBLEM_TYPE);
                assertThat(setCookies(r)).as(what).isEmpty();
            }
            assertThat(OWNER_JDBC.queryForObject("SELECT max(last_seen_at) FROM auth_session", OffsetDateTime.class)).isEqualTo(seen);
            assertThat(count("SELECT count(*) FROM user_identity")).isEqualTo(users);
            assertThat(count("SELECT count(*) FROM audit_event")).isEqualTo(audits);
            assertThat(count("SELECT count(*) FROM auth_session WHERE revoked_at IS NOT NULL")).isEqualTo(revocations);
            assertThat(status(run(jar.on(as(current, get("/api/auth/session")))))).isEqualTo(200);
            assertThat(status(run(jar.on(get("/api/auth/mode"))))).isEqualTo(200);
            MvcResult provider = run(jar.on(get("/api/auth/hosted/provider-logout").header("Sec-Fetch-Site", "same-origin")));
            assertThat(status(provider)).as("exempt: its own answer").isEqualTo(409);
            assertThat(json(provider).get("type").asText()).doesNotContain("account-changed");
        }
    }

    // ---- sign-out -----------------------------------------------------------------------------------------------------

    @Test
    void signOutRevokesAndAuditsTheCurrentSignInAndRemovesOnlyItsProofs() throws Exception {
        Jar jar = new Jar();
        Page page = signIn(jar, OFFICER);
        String secret = jar.secret();

        MvcResult out = run(jar.on(write(page, "/api/auth/logout")));

        assertThat(status(out)).isEqualTo(200);
        HostedTestSupport.assertOnlyExpiresProofs(out);
        Jar kept = jar.copy();
        jar.apply(out);
        assertThat(jar.secret()).isEqualTo(secret);
        assertThat(jar.proofs()).isEmpty();
        assertThat(me(kept)).as("a copy taken before is dead").isEqualTo(401);
        assertThat(liveSessions()).isZero();
        assertThat(signOuts()).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM auth_login_transaction WHERE cancelled_at IS NULL")).isZero();
        assertThat(signIn(jar, EMPLOYEE).account()).isEqualTo(employee);
    }

    /** What a reloaded sign-out warning sends: neither account nor token. A live session under the marker refuses it and stays. */
    @Test
    void aSignOutNamingNoAccountLeavesALiveSessionAlone() throws Exception {
        Jar jar = new Jar();
        signIn(jar, OFFICER);

        MvcResult out = run(jar.on(write(null, "/api/auth/logout")));

        assertThat(status(out)).isEqualTo(409);
        assertThat(json(out).get("type").asText()).isEqualTo(HostedSessionFilter.ACCOUNT_CHANGED_PROBLEM_TYPE);
        assertThat(me(jar)).isEqualTo(200);
        assertThat(liveSessions()).isEqualTo(1);
        assertThat(signOuts()).isZero();
    }

    /** Several sign-ins are outstanding and the sign-out's answer is lost: nothing any of them does afterwards signs the browser in. */
    @Test
    void aLostSignOutReplyWithSeveralPendingSignInsStaysSignedOut() throws Exception {
        Jar jar = new Jar();
        Page page = signIn(jar, OFFICER);
        Pending first = start(jar);
        MvcResult firstAnswer = process(first, EMPLOYEE, false);                    // held
        Pending second = start(jar);
        Pending third = start(jar);
        page = null;

        MvcResult out = run(jar.on(write(page, "/api/auth/logout")));              // never applied
        assertThat(status(out)).as("the newest start already ended the session").isEqualTo(401);

        jar.apply(firstAnswer);
        assertThat(me(jar)).isEqualTo(401);
        assertNothingFrom(process(second, EMPLOYEE, false));
        assertNothingFrom(process(third, EMPLOYEE, false));
        assertThat(me(jar)).isEqualTo(401);
        assertThat(liveSessions()).isZero();
    }

    @Test
    void aSignOutWhileTheCodeIsBeingExchangedProducesNothing() throws Exception {
        for (boolean stepUpFirst : new boolean[] {true, false}) {
            Jar jar = new Jar();
            Pending inFlight;
            Page page = null;
            if (stepUpFirst) {                                                     // a live session while another transaction is exchanging
                page = signIn(jar, OFFICER);
                tick();
                MvcResult started = run(jar.on(stepUp(officer)));
                jar.apply(started);
                inFlight = pending(started);
            } else {                                                               // a first-ever sign-in: no session to sign out with
                inFlight = start(jar);
            }
            Page current = page;
            MvcResult[] out = new MvcResult[1];
            hostedSessions.hooksForTest(() -> {                                    // consumed, session not yet issued
                try {
                    out[0] = run(jar.on(write(current, "/api/auth/logout")));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }, () -> {});
            MvcResult late;
            try {
                late = process(inFlight, OFFICER, false);
            } finally {
                hostedSessions.hooksForTest(() -> {}, () -> {});
            }
            assertThat(status(out[0])).isEqualTo(stepUpFirst ? 200 : 401);
            assertNothingFrom(late);                                              // the sign-out's own answer never arrives
            assertThat(me(jar)).isEqualTo(401);
            assertThat(liveSessions()).isZero();
        }
    }

    @Test
    void signOutWithoutAUsableSessionNeedsOnlyTheOriginAndTheStrictSecret() throws Exception {
        Jar jar = new Jar();
        Pending pending = start(jar);                                              // first ever: no session, no token, no account
        MvcResult foreign = run(jar.on(post("/api/auth/logout").header(HttpHeaders.ORIGIN, "https://evil.example.invalid")));
        assertThat(status(foreign)).isEqualTo(403);
        Jar noSecret = jar.copy();
        noSecret.cookies.remove(SessionCookies.SECRET);
        assertThat(status(run(noSecret.on(write(null, "/api/auth/logout"))))).isEqualTo(401);
        assertThat(count("SELECT count(*) FROM auth_login_transaction WHERE cancelled_at IS NOT NULL")).isZero();

        assertThat(status(run(jar.on(write(null, "/api/auth/logout"))))).isEqualTo(401);
        assertNothingFrom(process(pending, OFFICER, false));

        signIn(jar, EMPLOYEE);                                                     // then a session of a deactivated account: unusable but unrevoked
        OWNER_JDBC.update("UPDATE user_identity SET active = false WHERE id = ?", employee);
        assertThat(me(jar)).isEqualTo(401);
        assertThat(status(run(jar.on(write(null, "/api/auth/logout"))))).isEqualTo(401);
        assertThat(liveSessions()).isZero();
        assertThat(signOuts()).isEqualTo(1);
    }

    @Test
    void providerLogoutFromTheApplicationAlsoCancelsAPendingSignIn() throws Exception {
        Jar jar = new Jar();
        Pending pending = start(jar);
        assertThat(status(run(jar.on(get("/api/auth/hosted/provider-logout"))))).isEqualTo(200);
        assertThat(count("SELECT count(*) FROM auth_login_transaction WHERE cancelled_at IS NOT NULL")).isZero();
        assertThat(status(run(jar.on(get("/api/auth/hosted/provider-logout").header("Sec-Fetch-Site", "same-origin"))))).isEqualTo(200);
        assertNothingFrom(process(pending, OFFICER, false));
    }

    @Test
    void aSignOutDelayedPastANewerSignInLeavesTheNewerOneSignedIn() throws Exception {
        for (boolean oldSessionAlreadyDead : new boolean[] {false, true}) {
            Jar jar = new Jar();
            Page old = signIn(jar, OFFICER);
            Jar sentWith = jar.copy();                                                // what the delayed request carries
            if (oldSessionAlreadyDead) OWNER_JDBC.update("UPDATE auth_session SET revoked_at = now(), revoked_reason = 'OPERATOR' WHERE revoked_at IS NULL");
            Page newer = signIn(jar, EMPLOYEE);

            MvcResult stale = run(sentWith.on(write(old, "/api/auth/logout")));

            assertThat(status(stale)).isEqualTo(401);                                 // the newer start had already ended it
            HostedTestSupport.assertOnlyExpiresProofs(stale);
            jar.apply(stale);
            assertThat(load(jar).account()).isEqualTo(newer.account());
            MvcResult provider = run(sentWith.on(get("/api/auth/hosted/provider-logout").header("Sec-Fetch-Site", "same-origin")));
            jar.apply(provider);
            assertThat(load(jar).account()).isEqualTo(newer.account());
        }
    }

    // ---- issuance against cancellation, on two database connections -------------------------------------------------------

    @Test
    void aCancellationWaitsForAnIssuanceHoldingTheRowAndThenRevokesWhatItIssued() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Jar jar = new Jar();
            Pending p = start(jar);
            Future<?>[] cancel = new Future<?>[1];
            hostedSessions.hooksForTest(() -> {}, () -> {                          // inside the issuing transaction, the row locked
                cancel[0] = pool.submit(() -> hostedSessions.signOut(p.binder()));
                assertThatThrownBy(() -> cancel[0].get(700, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            });
            MvcResult done = process(p, OFFICER, false);
            assertThat(signedIn(done)).isTrue();
            assertThat(cancel[0].get(10, TimeUnit.SECONDS)).isEqualTo(true);
            jar.apply(done);
            assertThat(me(jar)).isEqualTo(401);
            assertThat(liveSessions()).isZero();
            assertThat(signOuts()).isEqualTo(1);
        } finally {
            hostedSessions.hooksForTest(() -> {}, () -> {});
            pool.shutdownNow();
        }
    }

    @Test
    void anIssuanceWaitsForACancellationHoldingTheRowAndThenIssuesNothing() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Jar jar = new Jar();
            Pending p = start(jar);
            UUID link = OWNER_JDBC.queryForObject("SELECT id FROM identity_link WHERE user_identity_id = ?", UUID.class, officer);
            UUID tx = transactions.consume(p.state(), p.binder()).orElseThrow().id();
            Future<?>[] issue = new Future<?>[1];
            new TransactionTemplate(txManager).executeWithoutResult(status -> {
                store.cancelForBinder(p.binder());
                issue[0] = pool.submit(() -> hostedSessions.signIn(tx, link, p.binder(), HostedTestSupport.ATTEMPT));
                assertThatThrownBy(() -> issue[0].get(700, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            });
            assertThat(issue[0].get(10, TimeUnit.SECONDS)).isEqualTo(java.util.Optional.empty());
            assertThat(liveSessions()).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void issuanceRacingSignOutEndsWithNoLiveSessionInEitherOrder() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 12; i++) {
                Jar jar = new Jar();
                Pending inFlight = start(jar);
                CyclicBarrier together = new CyclicBarrier(2);
                Runnable meet = () -> {
                    try {
                        together.await(10, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                };
                hostedSessions.hooksForTest(meet, () -> {});
                var issuing = pool.submit(() -> process(inFlight, EMPLOYEE, false));
                var leaving = pool.submit(() -> {
                    meet.run();
                    return run(jar.on(write(null, "/api/auth/logout")));
                });
                MvcResult issued = issuing.get(30, TimeUnit.SECONDS);
                assertThat(status(leaving.get(30, TimeUnit.SECONDS))).isEqualTo(401);
                assertThat(status(issued)).isEqualTo(302);
                assertThat(liveSessions()).as("round " + i).isZero();
                hostedSessions.hooksForTest(() -> {}, () -> {});
            }
        } finally {
            hostedSessions.hooksForTest(() -> {}, () -> {});
            pool.shutdownNow();
        }
    }

    // ---- step-up and the email change ------------------------------------------------------------------------------------

    static MockHttpServletRequestBuilder stepUp(UUID account) {
        return get("/api/account/email-change/step-up").param("account", account.toString()).header("Sec-Fetch-Site", "same-origin");
    }

    @Test
    void stepUpNamesItsAccountAndItsNewSessionIsTheOneEmailConfirmationUses() throws Exception {
        Jar jar = new Jar();
        Page before = signIn(jar, OFFICER);
        String secret = jar.secret();
        String oldProof = jar.proofs().get(0);
        long transactionRows = count("SELECT count(*) FROM auth_login_transaction");
        for (String query : List.of("", "?account=" + employee)) {
            HostedEndToEndIT.CLOCK.advance(Duration.ofMinutes(2));                    // past the activity throttle
            OffsetDateTime seen = OWNER_JDBC.queryForObject("SELECT max(last_seen_at) FROM auth_session", OffsetDateTime.class);
            MvcResult refused = run(jar.on(get("/api/account/email-change/step-up" + query).header("Sec-Fetch-Site", "same-origin")));
            assertThat(OWNER_JDBC.queryForObject("SELECT max(last_seen_at) FROM auth_session", OffsetDateTime.class)).as("not activity").isEqualTo(seen);
            assertThat(status(refused)).isEqualTo(302);
            assertThat(refused.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/account/email");
            assertThat(setCookies(refused)).isEmpty();
        }
        assertThat(count("SELECT count(*) FROM auth_login_transaction")).isEqualTo(transactionRows);

        tick();
        MvcResult started = run(jar.on(stepUp(officer)));
        assertThat(started.getResponse().getHeader(HttpHeaders.LOCATION)).contains("aws.cognito.signin.user.admin");
        assertThat(setCookies(started)).singleElement().asString().startsWith(SessionCookies.BINDER + "=");
        jar.apply(started);
        Jar beforeAnswer = jar.copy();
        MvcResult done = process(pending(started), OFFICER, false);
        assertThat(signedIn(done)).isTrue();
        jar.apply(done);
        assertThat(jar.secret()).isEqualTo(secret);
        assertThat(jar.proofs()).hasSize(1).doesNotContain(oldProof);
        Page after = load(jar);
        assertThat(after.account()).isEqualTo(before.account());
        assertThat(after.csrf()).isNotEqualTo(before.csrf());
        assertThat(OWNER_JDBC.queryForList("SELECT DISTINCT expires_at FROM auth_session", OffsetDateTime.class))
                .as("the step-up session ends when the one that started it does").hasSize(1);
        assertThat(me(beforeAnswer)).as("the initiating session is not revoked: a lost answer loses nothing").isEqualTo(200);
        UUID newSession = OWNER_JDBC.queryForObject("SELECT id FROM auth_session WHERE login_transaction_id = ?", UUID.class,
                HostedTestSupport.transactionOf(jar.proofs().get(0)));

        MvcResult confirm = run(jar.on(write(after, "/api/account/email-change/confirm").content("{\"code\":\"123456\"}")));

        assertThat(status(confirm)).isEqualTo(200);
        verify(Email.SERVICE).confirm(any(), eq(newSession), eq("123456"));

        assertThat(status(run(jar.on(write(after, "/api/auth/logout"))))).isEqualTo(200);
        assertThat(me(beforeAnswer)).as("sign-out ends both").isEqualTo(401);
        assertThat(liveSessions()).isZero();
    }

    @Test
    void aCancelledOrFailedStepUpKeepsTheSession() throws Exception {
        Jar jar = new Jar();
        Page page = signIn(jar, OFFICER);
        for (boolean cancelled : new boolean[] {true, false}) {
            tick();
            MvcResult started = run(jar.on(stepUp(officer)));
            jar.apply(started);
            assertNothingFrom(process(pending(started), cancelled ? OFFICER : EMPLOYEE, cancelled));
            assertThat(load(jar).account()).isEqualTo(page.account());
        }
        tick();
        MvcResult abandoned = run(jar.on(stepUp(officer)));                       // never completed
        jar.apply(abandoned);
        assertThat(load(jar).account()).isEqualTo(page.account());
    }
}
