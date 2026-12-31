package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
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
import com.portfolio.hrpayroll.hostedauth.OpaqueValue;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * One browser, several sign-ins, answers applied in any order: which account the browser ends on, and that a page opened for one account
 * cannot act as another. Uses {@link HostedEndToEndIT}'s wiring (real routing and security chain, PostgreSQL as the runtime role) with a
 * cookie jar that applies Set-Cookie the way a browser does.
 */
@Import({HostedEndToEndIT.Wiring.class, HostedAccountBindingIT.Email.class})
class HostedAccountBindingIT extends IntegrationTestBase {
    static final String ORIGIN = HostedEndToEndIT.ORIGIN;
    static final String PREFIX = HostedAuthEndpoints.SESSION_COOKIE_PREFIX;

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
        links.create(officer, HostedEndToEndIT.ISSUER, "sub-officer", null);
        links.create(employee, HostedEndToEndIT.ISSUER, "sub-employee", null);
    }

    // ---- the browser ----------------------------------------------------------------------------------------------------

    static final class Jar {
        final Map<String, String> cookies = new LinkedHashMap<>();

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

        List<String> family() {
            return cookies.keySet().stream().filter(n -> n.startsWith(PREFIX)).toList();
        }
    }

    /** What a page holds in memory. */
    record Page(UUID account, String csrf) {}

    /** A sign-in that has started: what its callback will carry. */
    record Pending(String state, String nonce, String challenge, String binder) {}

    MvcResult run(MockHttpServletRequestBuilder b) throws Exception { return mvc.perform(b).andReturn(); }

    static int status(MvcResult r) { return r.getResponse().getStatus(); }

    JsonNode json(MvcResult r) throws Exception { return mapper.readTree(r.getResponse().getContentAsString()); }

    static void tick() { HostedEndToEndIT.CLOCK.advance(Duration.ofSeconds(1)); }

    static Pending pending(MvcResult start) {
        Map<String, String> q = new HashMap<>();
        for (String pair : URI.create(start.getResponse().getHeader(HttpHeaders.LOCATION)).getRawQuery().split("&")) {
            String[] kv = pair.split("=", 2);
            q.put(kv[0], URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
        }
        String binder = start.getResponse().getHeaders(HttpHeaders.SET_COOKIE).get(0);
        return new Pending(q.get("state"), q.get("nonce"), q.get("code_challenge"), binder.substring(binder.indexOf('=') + 1, binder.indexOf(';')));
    }

    Pending start(Jar jar) throws Exception {
        tick();
        MvcResult r = run(jar.on(get("/api/auth/hosted/login")));
        assertThat(status(r)).isEqualTo(302);
        jar.apply(r);
        return pending(r);
    }

    /** The server handles the callback now; the returned answer is applied to a browser whenever the test chooses. */
    MvcResult process(Pending p, String subject, boolean providerError) throws Exception {
        tick();
        var request = get("/api/auth/hosted/callback").param("state", p.state()).cookie(new Cookie(HostedAuthEndpoints.BINDER_COOKIE, p.binder()));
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

    Page signIn(Jar jar, String subject) throws Exception {
        jar.apply(process(start(jar), subject, false));
        return load(jar);
    }

    Page load(Jar jar) throws Exception {
        MvcResult r = run(jar.on(get("/api/auth/me")));
        jar.apply(r);
        assertThat(status(r)).isEqualTo(200);
        assertThat(r.getResponse().getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        return new Page(UUID.fromString(json(r).get("userId").asText()), json(r).get("csrfToken").asText());
    }

    int me(Jar jar) throws Exception {
        MvcResult r = run(jar.on(get("/api/auth/me")));
        jar.apply(r);
        return status(r);
    }

    static MockHttpServletRequestBuilder as(Page page, MockHttpServletRequestBuilder b) {
        return page == null ? b : b.header(HostedSessionFilter.EXPECTED_ACCOUNT_HEADER, page.account().toString());
    }

    static MockHttpServletRequestBuilder write(Page page, String path) {
        return as(page, post(path)).header(HttpHeaders.ORIGIN, ORIGIN).header(HostedSessionFilter.CSRF_HEADER, page == null ? "x" : page.csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{}");
    }

    UUID accountOf(String subject) {
        return "sub-officer".equals(subject) ? officer : employee;
    }

    boolean revoked(String cookieValue) {
        return OWNER_JDBC.queryForObject("SELECT revoked_at IS NOT NULL FROM auth_session WHERE token_hash = ?", Boolean.class, OpaqueValue.hash(cookieValue));
    }

    long count(String sql) {
        return OWNER_JDBC.queryForObject(sql, Long.class);
    }

    static String sessionValue(MvcResult r) {
        return HostedTestSupport.issuedSessionValue(r);
    }

    // ---- ordering -------------------------------------------------------------------------------------------------------

    @Test
    void theSignInThatStartedLastWinsInEveryProcessingAndDeliveryOrderAndBothRoleOrders() throws Exception {
        for (List<String> roles : List.of(List.of("sub-officer", "sub-employee"), List.of("sub-employee", "sub-officer"))) {
            for (boolean olderProcessedFirst : new boolean[] {true, false}) {
                for (boolean olderDeliveredFirst : new boolean[] {true, false}) {
                    String scenario = roles + " processed old first=" + olderProcessedFirst + " delivered old first=" + olderDeliveredFirst;
                    Jar jar = new Jar();
                    Pending older = start(jar);
                    Pending newer = start(jar);
                    MvcResult olderAnswer;
                    MvcResult newerAnswer;
                    if (olderProcessedFirst) {
                        olderAnswer = process(older, roles.get(0), false);
                        newerAnswer = process(newer, roles.get(1), false);
                    } else {
                        newerAnswer = process(newer, roles.get(1), false);
                        olderAnswer = process(older, roles.get(0), false);
                    }
                    assertThat(sessionValue(olderAnswer)).as(scenario).isNotNull();
                    assertThat(sessionValue(newerAnswer)).as(scenario).isNotNull();
                    jar.apply(olderDeliveredFirst ? olderAnswer : newerAnswer).apply(olderDeliveredFirst ? newerAnswer : olderAnswer);

                    Page page = load(jar);
                    assertThat(page.account()).as(scenario).isEqualTo(accountOf(roles.get(1)));
                    assertThat(status(run(jar.on(write(page, "/api/auth/activity"))))).as(scenario).isEqualTo(200);
                    assertThat(jar.family()).as(scenario + ": the older cookie was tidied away").hasSize(1);
                    assertThat(load(jar).account()).isEqualTo(page.account());
                }
            }
        }
    }

    @Test
    void aFailedNewerSignInThenAnOlderSuccessLeavesTheBrowserSignedOut() throws Exception {
        for (boolean failureDeliveredFirst : new boolean[] {true, false}) {
            for (String subject : List.of("sub-officer", "sub-employee")) {
                Jar jar = new Jar();
                Pending older = start(jar);
                Pending newer = start(jar);
                MvcResult failed = process(newer, subject, true);
                MvcResult succeeded = process(older, subject, false);
                HostedTestSupport.assertOnlyAMarker(failed);
                jar.apply(failureDeliveredFirst ? failed : succeeded).apply(failureDeliveredFirst ? succeeded : failed);
                assertThat(me(jar)).isEqualTo(401);
                assertThat(me(jar)).as("still, after tidying").isEqualTo(401);
                assertThat(signIn(jar, subject).account()).as("a later sign-in works").isEqualTo(accountOf(subject));
            }
        }
    }

    @Test
    void anOldReplayedOrFailedCallbackPlantsNothing() throws Exception {
        Jar jar = new Jar();
        Pending first = start(jar);
        jar.apply(process(first, "sub-officer", false));
        Page page = load(jar);
        for (MvcResult late : List.of(process(first, "sub-officer", false), process(first, "sub-officer", true),
                process(new Pending("unknown-state", first.nonce(), first.challenge(), first.binder()), "sub-officer", true))) {
            assertThat(late.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/signin/error");
            assertThat(late.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();
        }
        assertThat(load(jar).account()).isEqualTo(page.account());
    }

    // ---- no fallback, expiry, revocation ------------------------------------------------------------------------------

    @Test
    void aDeadNewestSessionNeverFallsBackToALiveOlderOneAndIsNeverPruned() throws Exception {
        for (List<String> roles : List.of(List.of("sub-officer", "sub-employee"), List.of("sub-employee", "sub-officer"))) {
            Jar jar = new Jar();
            signIn(jar, roles.get(0));
            String olderValue = jar.cookies.get(jar.family().get(0));
            Pending p = start(jar);
            MvcResult answer = process(p, roles.get(1), false);
            jar.apply(answer);
            OWNER_JDBC.update("UPDATE auth_session SET revoked_at = now(), revoked_reason = 'OPERATOR' WHERE token_hash = ?", OpaqueValue.hash(sessionValue(answer)));
            Jar before = jar.copy();
            MvcResult r = run(jar.on(get("/api/auth/me")));
            assertThat(status(r)).isEqualTo(401);
            jar.apply(r);
            assertThat(jar.cookies.values()).contains(sessionValue(answer)).doesNotContain(olderValue);
            assertThat(revoked(olderValue)).as("the older session is still live on the server: only the ranking refuses it").isFalse();
            assertThat(status(run(before.on(get("/api/me/profile"))))).isEqualTo(401);
            assertThat(me(jar)).isEqualTo(401);
        }
        Jar expiring = new Jar();
        signIn(expiring, "sub-officer");
        MvcResult latest = process(start(expiring), "sub-employee", false);
        expiring.apply(latest);
        HostedEndToEndIT.CLOCK.advance(Duration.ofMinutes(31));
        assertThat(me(expiring)).isEqualTo(401);
        assertThat(me(expiring)).isEqualTo(401);
        assertThat(expiring.family()).as("the expired newest stays; the older one is tidied").hasSize(1);
        assertThat(expiring.cookies.get(expiring.family().get(0))).isEqualTo(sessionValue(latest));
    }

    // ---- the expected account -------------------------------------------------------------------------------------------

    @Test
    void aPageForAnotherAccountIsRefusedEverythingWithNoSideEffect() throws Exception {
        for (List<String> roles : List.of(List.of("sub-officer", "sub-employee"), List.of("sub-employee", "sub-officer"))) {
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
                assertThat(r.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).as(what).isEmpty();
            }
            assertThat(OWNER_JDBC.queryForObject("SELECT max(last_seen_at) FROM auth_session", OffsetDateTime.class)).isEqualTo(seen);
            assertThat(count("SELECT count(*) FROM user_identity")).isEqualTo(users);
            assertThat(count("SELECT count(*) FROM audit_event")).isEqualTo(audits);
            assertThat(count("SELECT count(*) FROM auth_session WHERE revoked_at IS NOT NULL")).isEqualTo(revocations);
            assertThat(status(run(jar.on(as(current, get("/api/auth/session")))))).isEqualTo(200);
            assertThat(status(run(jar.on(get("/api/auth/mode"))))).isEqualTo(200);
            assertThat(status(run(jar.on(get("/api/auth/hosted/provider-logout"))))).as("exempt: its own answer").isEqualTo(409);
            assertThat(json(run(jar.on(get("/api/auth/hosted/provider-logout")))).get("type").asText()).doesNotContain("account-changed");
        }
    }

    // ---- sign-out -----------------------------------------------------------------------------------------------------

    @Test
    void signOutRevokesEveryPresentedSessionEachAuditedAndUsesUpAnUnusedSignIn() throws Exception {
        Jar jar = new Jar();
        signIn(jar, "sub-officer");
        String officerValue = jar.cookies.get(jar.family().get(0));
        Pending p = start(jar);
        MvcResult answer = process(p, "sub-employee", false);
        jar.apply(answer);
        MvcResult meBody = run(jar.copy().on(get("/api/auth/me")));                  // on a copy: the older cookie stays in the jar
        Page page = new Page(employee, json(meBody).get("csrfToken").asText());
        Pending unused = start(jar);

        MvcResult out = run(jar.on(write(page, "/api/auth/logout")));

        assertThat(status(out)).isEqualTo(200);
        HostedTestSupport.assertOnlyAMarker(out);
        jar.apply(out);
        assertThat(revoked(officerValue)).isTrue();
        assertThat(revoked(sessionValue(answer))).isTrue();
        assertThat(count("SELECT count(*) FROM audit_event WHERE action = 'SIGN_OUT'")).isEqualTo(2);
        assertThat(sessionValue(process(unused, "sub-officer", false))).as("consumed by the sign-out").isNull();
        assertThat(me(jar)).isEqualTo(401);
        assertThat(signIn(jar, "sub-officer").account()).isEqualTo(officer);
    }

    @Test
    void signOutWhileAnotherSignInIsExchangingItsCodeLeavesTheBrowserSignedOut() throws Exception {
        for (boolean alreadySignedIn : new boolean[] {true, false}) {
            Jar jar = new Jar();
            Page page = alreadySignedIn ? signIn(jar, "sub-officer") : null;
            Pending inFlight = start(jar);
            MvcResult[] out = new MvcResult[1];
            hostedSessions.hooksForTest(() -> {                                         // consumed, session not yet issued
                try {
                    out[0] = run(jar.on(write(page, "/api/auth/logout")));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }, () -> {});
            MvcResult late;
            try {
                late = process(inFlight, "sub-employee", false);
            } finally {
                hostedSessions.hooksForTest(() -> {}, () -> {});
            }
            assertThat(status(out[0])).isEqualTo(alreadySignedIn ? 200 : 401);
            if (alreadySignedIn) {
                assertThat(sessionValue(late)).as("the server refuses to issue it").isNull();
                assertThat(status(late)).isEqualTo(302);
                assertThat(late.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/signin/error");
                HostedTestSupport.assertOnlyAMarker(late);
                assertThat(count("SELECT count(*) FROM auth_session WHERE revoked_at IS NULL")).isZero();
            } else {
                assertThat(sessionValue(late)).as("nothing to attribute a block to: only the marker shadows it").isNotNull();
            }
            jar.apply(out[0]).apply(late);
            assertThat(me(jar)).isEqualTo(401);
            assertThat(me(jar)).isEqualTo(401);
        }
    }

    @Test
    void aStaleSignOutProcessedAfterANewerSignInLeavesTheNewerOneSignedIn() throws Exception {
        for (boolean oldSessionAlreadyDead : new boolean[] {false, true}) {
            Jar jar = new Jar();
            Page old = signIn(jar, "sub-officer");
            Jar sentWith = jar.copy();                                                // what the delayed request carries
            if (oldSessionAlreadyDead) {
                OWNER_JDBC.update("UPDATE auth_session SET revoked_at = now(), revoked_reason = 'OPERATOR' WHERE token_hash = ?",
                        OpaqueValue.hash(sentWith.cookies.get(sentWith.family().get(0))));
            }
            Page newer = signIn(jar, "sub-employee");

            MvcResult stale = run(sentWith.on(write(old, "/api/auth/logout")));

            assertThat(status(stale)).isEqualTo(oldSessionAlreadyDead ? 401 : 200);
            HostedTestSupport.assertOnlyAMarker(stale);
            jar.apply(stale);
            assertThat(load(jar).account()).isEqualTo(newer.account());

            MvcResult provider = run(sentWith.on(get("/api/auth/hosted/provider-logout").header("Sec-Fetch-Site", "same-origin")));
            assertThat(status(provider)).isEqualTo(200);
            jar.apply(provider);
            assertThat(load(jar).account()).isEqualTo(newer.account());
        }
    }

    @Test
    void aSignOutWhoseReplyIsLostStillStopsTheSignInInFlight() throws Exception {
        for (boolean newestDead : new boolean[] {false, true}) {
            OWNER_JDBC.execute("TRUNCATE auth_session, auth_login_transaction CASCADE");
            Jar jar = new Jar();
            Page page = signIn(jar, "sub-officer");
            if (newestDead) {                                                          // the 401 path, with that session's own CSRF token
                OWNER_JDBC.update("UPDATE auth_session SET revoked_at = now(), revoked_reason = 'OPERATOR'");
            }
            Pending inFlight = start(jar);
            MvcResult[] out = new MvcResult[1];
            var signOuts = count("SELECT count(*) FROM audit_event WHERE action = 'SIGN_OUT'");
            var blocked = count("SELECT count(*) FROM audit_event WHERE action = 'PENDING_SIGN_IN_BLOCKED'");
            hostedSessions.hooksForTest(() -> {
                try {
                    out[0] = run(jar.on(write(page, "/api/auth/logout")));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }, () -> {});
            MvcResult late;
            try {
                late = process(inFlight, "sub-employee", false);
            } finally {
                hostedSessions.hooksForTest(() -> {}, () -> {});
            }
            assertThat(status(out[0])).isEqualTo(newestDead ? 401 : 200);
            assertThat(sessionValue(late)).isNull();
            assertThat(status(late)).isEqualTo(302);
            assertThat(late.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/signin/error");
            jar.apply(late);                                                           // the sign-out's own answer never arrives
            assertThat(me(jar)).isEqualTo(401);
            assertThat(count("SELECT count(*) FROM auth_session WHERE revoked_at IS NULL")).isZero();
            // The blocked sign-in has its own action; only a session that was live is recorded as signed out.
            assertThat(count("SELECT count(*) FROM audit_event WHERE action = 'PENDING_SIGN_IN_BLOCKED'") - blocked).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM audit_event WHERE action = 'SIGN_OUT'") - signOuts).isEqualTo(newestDead ? 0 : 1);
        }
    }

    @Test
    void issuanceRacingSignOutEndsWithNoLiveSessionInEitherOrder() throws Exception {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 12; i++) {
                Jar jar = new Jar();
                Page page = signIn(jar, "sub-officer");
                Pending inFlight = start(jar);
                java.util.concurrent.CyclicBarrier together = new java.util.concurrent.CyclicBarrier(2);
                Runnable meet = () -> {
                    try {
                        together.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                };
                hostedSessions.hooksForTest(meet, () -> {});
                var issuing = pool.submit(() -> process(inFlight, "sub-employee", false));
                var leaving = pool.submit(() -> {
                    meet.run();
                    return run(jar.on(write(page, "/api/auth/logout")));
                });
                MvcResult issued = issuing.get(30, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(status(leaving.get(30, java.util.concurrent.TimeUnit.SECONDS))).isEqualTo(200);
                assertThat(status(issued)).isEqualTo(302);
                assertThat(count("SELECT count(*) FROM auth_session WHERE revoked_at IS NULL")).as("round " + i).isZero();
                hostedSessions.hooksForTest(() -> {}, () -> {});
            }
        } finally {
            hostedSessions.hooksForTest(() -> {}, () -> {});
            pool.shutdownNow();
        }
    }

    @Test
    void aSignOutWithADeadNewestSessionRevokesOlderOnesOnlyWithAPresentedCsrfTokenAndTheRightAccount() throws Exception {
        Jar jar = new Jar();
        Page older = signIn(jar, "sub-officer");
        String olderValue = jar.cookies.get(jar.family().get(0));
        MvcResult latest = process(start(jar), "sub-employee", false);              // applied without a page load, so the older cookie stays
        jar.apply(latest);
        Page newer = new Page(employee, json(run(jar.copy().on(get("/api/auth/me")))).get("csrfToken").asText());
        OWNER_JDBC.update("UPDATE auth_session SET revoked_at = now(), revoked_reason = 'OPERATOR' WHERE token_hash = ?",
                OpaqueValue.hash(sessionValue(latest)));

        MvcResult wrongAccount = run(jar.on(write(older, "/api/auth/logout")));
        assertThat(status(wrongAccount)).isEqualTo(409);
        assertThat(json(wrongAccount).get("type").asText()).isEqualTo(HostedSessionFilter.ACCOUNT_CHANGED_PROBLEM_TYPE);
        assertThat(wrongAccount.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();
        assertThat(revoked(olderValue)).isFalse();

        MvcResult noToken = run(jar.copy().on(write(new Page(employee, "not-a-token"), "/api/auth/logout")));
        assertThat(status(noToken)).isEqualTo(401);
        assertThat(revoked(olderValue)).isFalse();

        MvcResult foreign = run(jar.copy().on(as(newer, post("/api/auth/logout")).header(HttpHeaders.ORIGIN, "https://evil.example.invalid")
                .header(HostedSessionFilter.CSRF_HEADER, newer.csrf())));
        assertThat(status(foreign)).isEqualTo(403);
        assertThat(revoked(olderValue)).isFalse();

        MvcResult out = run(jar.on(write(newer, "/api/auth/logout")));               // the dead session's own token is enough
        assertThat(status(out)).isEqualTo(401);
        HostedTestSupport.assertOnlyAMarker(out);
        assertThat(revoked(olderValue)).isTrue();
        assertThat(count("SELECT count(*) FROM audit_event WHERE action = 'SIGN_OUT'")).isEqualTo(1);
    }

    // ---- pruning under accumulation ---------------------------------------------------------------------------------------

    @Test
    void manyRetainedCookiesAreDrainedWithoutEverTouchingTheNewest() throws Exception {
        Jar jar = new Jar();
        for (int i = 0; i < 45; i++) jar.apply(process(start(jar), i % 2 == 0 ? "sub-officer" : "sub-employee", false));
        String newest = jar.cookies.get(jar.family().get(44));
        assertThat(load(jar).account()).isEqualTo(officer);
        assertThat(jar.family()).hasSize(25);
        load(jar);
        load(jar);
        assertThat(jar.family()).hasSize(1);
        assertThat(jar.cookies.get(jar.family().get(0))).isEqualTo(newest);
    }

    // ---- step-up and the email change ------------------------------------------------------------------------------------

    @Test
    void stepUpNamesItsAccountAndItsNewSessionIsTheOneEmailConfirmationUses() throws Exception {
        login.withStepUp(new StepUpTokens(HostedEndToEndIT.CLOCK));
        HostedEndToEndIT.STUB.refreshToken = "refresh-" + UUID.randomUUID();
        Jar jar = new Jar();
        Page before = signIn(jar, "sub-officer");
        long transactions = count("SELECT count(*) FROM auth_login_transaction");
        for (String query : List.of("", "?account=" + employee)) {
            HostedEndToEndIT.CLOCK.advance(Duration.ofMinutes(2));                    // past the activity throttle
            OffsetDateTime seen = OWNER_JDBC.queryForObject("SELECT max(last_seen_at) FROM auth_session", OffsetDateTime.class);
            MvcResult refused = run(jar.on(get("/api/account/email-change/step-up" + query)));
            assertThat(OWNER_JDBC.queryForObject("SELECT max(last_seen_at) FROM auth_session", OffsetDateTime.class)).as("not activity").isEqualTo(seen);
            assertThat(status(refused)).isEqualTo(302);
            assertThat(refused.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/account/email");
            assertThat(refused.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();
        }
        assertThat(count("SELECT count(*) FROM auth_login_transaction")).isEqualTo(transactions);

        tick();
        MvcResult started = run(jar.on(get("/api/account/email-change/step-up").param("account", officer.toString())));
        assertThat(started.getResponse().getHeader(HttpHeaders.LOCATION)).contains("aws.cognito.signin.user.admin");
        jar.apply(started);
        MvcResult done = process(pending(started), "sub-officer", false);
        assertThat(sessionValue(done)).isNotNull();
        jar.apply(done);
        Page after = load(jar);
        assertThat(after.account()).isEqualTo(before.account());
        assertThat(after.csrf()).isNotEqualTo(before.csrf());
        UUID newSession = OWNER_JDBC.queryForObject("SELECT id FROM auth_session WHERE token_hash = ?", UUID.class, OpaqueValue.hash(sessionValue(done)));

        MvcResult confirm = run(jar.on(write(after, "/api/account/email-change/confirm").content("{\"code\":\"123456\"}")));

        assertThat(status(confirm)).isEqualTo(200);
        verify(Email.SERVICE).confirm(any(), eq(newSession), eq("123456"));
    }
}
