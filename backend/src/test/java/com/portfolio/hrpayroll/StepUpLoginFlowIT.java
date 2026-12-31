package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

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
import com.portfolio.hrpayroll.hostedauth.HostedAuthEndpoints;
import com.portfolio.hrpayroll.hostedauth.HostedAuthSettings;
import com.portfolio.hrpayroll.hostedauth.HostedLoginService;
import com.portfolio.hrpayroll.hostedauth.HostedSessions;
import com.portfolio.hrpayroll.hostedauth.HttpProviderTokenClient;
import com.portfolio.hrpayroll.hostedauth.HttpRefreshTokenRevoker;
import com.portfolio.hrpayroll.hostedauth.IdTokenValidator;
import com.portfolio.hrpayroll.hostedauth.IdentityLinkStore;
import com.portfolio.hrpayroll.hostedauth.LoginTransactionStore;
import com.portfolio.hrpayroll.hostedauth.RefreshTokenRevoker;
import com.portfolio.hrpayroll.hostedauth.RemoteKeySettings;
import com.portfolio.hrpayroll.hostedauth.RemoteKeySource;
import com.portfolio.hrpayroll.hostedauth.SessionStore;
import com.portfolio.hrpayroll.hostedauth.StepUpTokens;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The step-up sign-in end to end against a loopback stub provider: it must be an explicit transaction bound to the account that asked for it,
 * force a fresh authentication (prompt=login, and an ID token whose auth_time is after the transaction began), and keep the provider's refresh
 * token (revoking it would end the access token too) until the confirmation is done, the token expires or the session ends. An ordinary sign-in
 * that merely returns to the same page keeps nothing.
 */
class StepUpLoginFlowIT extends IntegrationTestBase {
    static final String ISSUER = "https://idp.example.invalid/pool-1";
    static final String CLIENT_ID = "synthetic-client-id";
    static final String CLIENT_SECRET = "synthetic-" + UUID.randomUUID();
    static StubProvider stub;
    static RSAKey signingKey;

    @Autowired AuditService audit;
    @Autowired PlatformTransactionManager txManager;
    HostedAuthPersistenceIT.TestClock clock;
    IdentityLinkStore links;
    SessionStore sessions;
    HostedSessions hostedSessions;
    StepUpTokens stepUp;
    HostedLoginService service;
    MockMvc mockMvc;
    UUID accountA;
    UUID accountB;

    @BeforeAll
    static void startStub() throws Exception {
        stub = new StubProvider(ISSUER, CLIENT_ID, CLIENT_SECRET);
        signingKey = new RSAKeyGenerator(2048).keyID("k1").generate();
    }

    @AfterAll
    static void stopStub() {
        stub.close();
    }

    @BeforeEach
    void setUp() {
        OWNER_JDBC.execute("TRUNCATE auth_session, auth_login_transaction, identity_link CASCADE");
        stub.reset();
        stub.servedKeys = java.util.List.of(signingKey);
        stub.refreshToken = "refresh-" + UUID.randomUUID();
        clock = new HostedAuthPersistenceIT.TestClock();
        Accounts acc = seedAccounts();
        accountA = OWNER_JDBC.queryForObject("SELECT id FROM user_identity WHERE email = ?", UUID.class, acc.employeeAEmail());
        accountB = OWNER_JDBC.queryForObject("SELECT id FROM user_identity WHERE email = ?", UUID.class, acc.employeeBEmail());
        OperationalClock operational = new OperationalClock(clock);
        links = new IdentityLinkStore(jdbc, operational);
        sessions = new SessionStore(jdbc, operational);
        LoginTransactionStore transactions = new LoginTransactionStore(jdbc, operational);
        HostedAuthSettings settings = new HostedAuthSettings(ISSUER, CLIENT_ID, CLIENT_SECRET, URI.create("https://app.example.invalid/api/auth/hosted/callback"),
                URI.create("https://idp.example.invalid/oauth2/authorize"), URI.create(stub.tokenEndpoint()), new byte[32], Duration.ofSeconds(2),
                Duration.ofSeconds(60), new byte[32], "https://app.example.invalid", URI.create("https://idp.example.invalid/logout"), URI.create("https://app.example.invalid/signed-out"));
        RemoteKeySource keys = new RemoteKeySource(new RemoteKeySettings(ISSUER, URI.create(stub.discoveryEndpoint()), URI.create(stub.jwksEndpoint()),
                Duration.ofSeconds(60), Duration.ofSeconds(300), Duration.ofSeconds(10), Duration.ofSeconds(2)), clock);
        RefreshTokenRevoker revoker = new HttpRefreshTokenRevoker(settings, URI.create(stub.revocationEndpoint()), Duration.ofSeconds(1));
        stepUp = new StepUpTokens(clock, revoker);
        hostedSessions = new HostedSessions(sessions, audit, new TransactionTemplate(txManager), ISSUER).withStepUp(stepUp);
        service = new HostedLoginService(settings, transactions, hostedSessions, links, new HttpProviderTokenClient(settings),
                new IdTokenValidator(settings, keys, clock), revoker).withStepUp(stepUp);
        mockMvc = MockMvcBuilders.standaloneSetup(new TestEndpoints(service)).build();
        links.create(accountA, ISSUER, "sub-A", null);
        links.create(accountB, ISSUER, "sub-B", null);
    }

    @org.springframework.web.bind.annotation.RestController
    static class TestEndpoints extends HostedAuthEndpoints {
        TestEndpoints(HostedLoginService service) { super(service); }
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------

    record Started(String state, String nonce, String challenge, String binder, String location) {}

    static Map<String, String> query(URI u) {
        Map<String, String> m = new HashMap<>();
        for (String pair : u.getRawQuery().split("&")) {
            String[] kv = pair.split("=", 2);
            m.put(kv[0], URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
        }
        return m;
    }

    Started parse(HostedLoginService.Started s) {
        Map<String, String> q = query(s.authorizationUrl());
        return new Started(q.get("state"), q.get("nonce"), q.get("code_challenge"), s.binderCookieValue(), s.authorizationUrl().toString());
    }

    record Initiator(UUID accountId, UUID sessionId, String cookie) {}

    /** A real, live application session for the account (an ordinary sign-in), with the provider's revocation counters reset afterwards. */
    Initiator signedIn(UUID account) throws Exception {
        String subject = account.equals(accountA) ? "sub-A" : "sub-B";
        MvcResult r = callback(ordinary("/home"), subject, now());
        assertThat(issuedSession(r)).isTrue();
        Initiator i = new Initiator(account, sessionIdOf(r), sessionCookie(r));
        stub.revokeHits.set(0);
        stub.revokedTokens.clear();
        return i;
    }

    Started stepUpFor(UUID account) throws Exception {
        return stepUpFrom(signedIn(account));
    }

    Started stepUpFrom(Initiator i) {
        return parse(service.startStepUp(i.accountId(), i.sessionId()));
    }

    Started ordinary(String returnPath) {
        return parse(service.start(returnPath));
    }

    /** The callback with an ID token for {@code subject}; {@code authTime} null omits the claim. */
    MvcResult callback(Started l, String subject, Long authTime) throws Exception {
        JWTClaimsSet.Builder b = new JWTClaimsSet.Builder().issuer(ISSUER).audience(CLIENT_ID).subject(subject).issueTime(Date.from(clock.instant()))
                .expirationTime(Date.from(clock.instant().plusSeconds(300))).claim("nonce", l.nonce()).claim("token_use", "id");
        if (authTime != null) b.claim("auth_time", authTime);
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").type(JOSEObjectType.JWT).build(), b.build());
        jwt.sign(new RSASSASigner(signingKey));
        String token = jwt.serialize();
        stub.idToken = () -> token;
        String code = "code-" + UUID.randomUUID();
        stub.challengeByCode.put(code, l.challenge());
        return mockMvc.perform(get("/api/auth/hosted/callback").param("code", code).param("state", l.state())
                .cookie(new Cookie(HostedAuthEndpoints.BINDER_COOKIE, l.binder()))).andReturn();
    }

    long now() { return clock.instant().getEpochSecond(); }

    static boolean issuedSession(MvcResult r) {
        return r.getResponse().getHeaders(HttpHeaders.SET_COOKIE).stream().anyMatch(c -> c.startsWith(HostedAuthEndpoints.SESSION_COOKIE + "=") && !c.startsWith(HostedAuthEndpoints.SESSION_COOKIE + "=;"));
    }

    static String sessionCookie(MvcResult r) {
        String c = r.getResponse().getHeaders(HttpHeaders.SET_COOKIE).stream().filter(x -> x.startsWith(HostedAuthEndpoints.SESSION_COOKIE + "=")).findFirst().orElseThrow();
        return c.substring(c.indexOf('=') + 1, c.indexOf(';'));
    }

    UUID sessionIdOf(MvcResult r) {
        return sessions.resolve(sessionCookie(r), ISSUER).orElseThrow().sessionId();
    }

    // ---- the flow -----------------------------------------------------------------------------------------------------

    @Test
    void everySignInAsksForFreshAuthenticationButOnlyAStepUpAsksForTheExtraScope() throws Exception {
        Started up = stepUpFor(accountA);
        assertThat(up.location()).contains("prompt=login").contains("scope=openid%20aws.cognito.signin.user.admin").contains("response_type=code");
        Started plain = ordinary("/account/email");
        assertThat(plain.location()).contains("&prompt=login").contains("scope=openid&").doesNotContain("aws.cognito.signin.user.admin");
    }

    @Test
    void aFreshReauthenticationOfTheSameAccountKeepsTheTokensAndDoesNotRevokeTheRefreshTokenAtOnce() throws Exception {
        Started up = stepUpFor(accountA);
        clock.advance(Duration.ofSeconds(20));
        MvcResult r = callback(up, "sub-A", now());

        assertThat(r.getResponse().getStatus()).isEqualTo(302);
        assertThat(r.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/account/email");
        assertThat(issuedSession(r)).isTrue();
        UUID session = sessionIdOf(r);
        assertThat(stepUp.ready(session)).isTrue();
        assertThat(stub.revokeHits.get()).as("the refresh token must NOT be revoked at the callback: that would end the access token").isZero();
        assertThat(stepUp.use(session)).isEqualTo("stub-access");
    }

    @Test
    void theTokensAreRevokedExactlyOnceAfterConfirmationNeverBefore() throws Exception {
        Started up = stepUpFor(accountA);
        MvcResult r = callback(up, "sub-A", now());
        UUID session = sessionIdOf(r);
        String refresh = stub.refreshToken;
        assertThat(stub.revokeHits.get()).isZero();

        stepUp.drop(session);                                   // what the confirmation does once the code was accepted

        assertThat(stub.revokedTokens).containsExactly(refresh);
        assertThat(stepUp.ready(session)).isFalse();
        stepUp.drop(session);
        assertThat(stub.revokeHits.get()).as("a second drop does not revoke again").isEqualTo(1);
    }

    @Test
    void anOrdinarySignInThatReturnsToTheSamePageKeepsNothingAndRevokesItsRefreshTokenAtOnce() throws Exception {
        Started plain = ordinary("/account/email");
        MvcResult r = callback(plain, "sub-A", now());

        assertThat(issuedSession(r)).isTrue();
        assertThat(r.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/account/email");
        assertThat(stepUp.ready(sessionIdOf(r))).as("only an explicit step-up transaction qualifies").isFalse();
        assertThat(stub.revokeHits.get()).isEqualTo(1);
    }

    @Test
    void aStaleOrMissingAuthTimeIsRefusedAndRevokesWhatTheProviderIssued() throws Exception {
        Started up = stepUpFor(accountA);
        clock.advance(Duration.ofMinutes(5));
        MvcResult stale = callback(up, "sub-A", now() - 600);                         // the provider reused an earlier sign-in
        assertThat(issuedSession(stale)).isFalse();
        assertThat(stale.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/signin/error");
        assertThat(stub.revokeHits.get()).isEqualTo(1);

        Started up2 = stepUpFor(accountA);
        MvcResult missing = callback(up2, "sub-A", null);
        assertThat(issuedSession(missing)).isFalse();
        assertThat(stub.revokeHits.get()).as("each step-up starts from a fresh sign-in that resets the counter").isEqualTo(1);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_session", Long.class)).as("only the two initiating sessions exist").isEqualTo(2L);
    }

    @Test
    void aDifferentAccountSigningInDuringAStepUpIsRefusedAndNothingIsKept() throws Exception {
        Started up = stepUpFor(accountA);
        MvcResult r = callback(up, "sub-B", now());

        assertThat(issuedSession(r)).isFalse();
        assertThat(r.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/signin/error");
        assertThat(stub.revokeHits.get()).isEqualTo(1);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_session", Long.class)).as("only the initiating session exists").isEqualTo(1L);
    }

    @Test
    void aStepUpWithoutARefreshTokenFromTheProviderFailsClosed() throws Exception {
        stub.refreshToken = null;
        Started up = stepUpFor(accountA);
        MvcResult r = callback(up, "sub-A", now());
        assertThat(issuedSession(r)).isFalse();
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_session", Long.class)).isEqualTo(1L);
    }

    @Test
    void aStepUpTransactionIsOneTimeAndAReplayIsRefused() throws Exception {
        Started up = stepUpFor(accountA);
        assertThat(issuedSession(callback(up, "sub-A", now()))).isTrue();
        assertThat(issuedSession(callback(up, "sub-A", now()))).isFalse();
    }

    // ---- the token lifecycle ------------------------------------------------------------------------------------------

    @Test
    void anExpiredTokenIsRevokedBySweepAndNotBefore() throws Exception {
        MvcResult r = callback(stepUpFor(accountA), "sub-A", now());
        UUID session = sessionIdOf(r);
        clock.advance(StepUpTokens.TTL.minusSeconds(5));
        stepUp.sweep();
        assertThat(stepUp.ready(session)).isTrue();
        assertThat(stub.revokeHits.get()).isZero();

        clock.advance(Duration.ofSeconds(10));
        assertThat(stepUp.ready(session)).as("expired tokens are not usable").isFalse();
        stepUp.sweep();
        assertThat(stub.revokedTokens).hasSize(1);
    }

    @Test
    void signingOutEndsTheTokensAtTheProvider() throws Exception {
        MvcResult r = callback(stepUpFor(accountA), "sub-A", now());
        String cookie = sessionCookie(r);
        SessionStore.Resolved who = sessions.resolve(cookie, ISSUER).orElseThrow();
        assertThat(hostedSessions.signOut(cookie, who)).isTrue();
        assertThat(stepUp.ready(who.sessionId())).isFalse();
        assertThat(stub.revokedTokens).hasSize(1);
    }

    @Test
    void suspendingOrRevokingAnAccountEndsItsTokens() throws Exception {
        MvcResult r = callback(stepUpFor(accountA), "sub-A", now());
        UUID session = sessionIdOf(r);
        stepUp.dropForAccount(accountB);
        assertThat(stepUp.ready(session)).as("another account's drop leaves it alone").isTrue();
        stepUp.dropForAccount(accountA);
        assertThat(stepUp.ready(session)).isFalse();
        assertThat(stub.revokedTokens).hasSize(1);
    }

    @Test
    void tooManyWrongCodeAttemptsEndTheTokens() throws Exception {
        MvcResult r = callback(stepUpFor(accountA), "sub-A", now());
        UUID session = sessionIdOf(r);
        for (int i = 0; i < 5; i++) assertThat(stepUp.use(session)).isNotNull();
        assertThat(stepUp.use(session)).isNull();
        assertThat(stub.revokedTokens).hasSize(1);
        assertThat(stepUp.ready(session)).isFalse();
    }

    // ---- the initiating session must still stand ------------------------------------------------------------------------

    @Test
    void loggingOutWhileTheAuthenticationIsOpenEndsTheStepUpAndKeepsNothing() throws Exception {
        Initiator i = signedIn(accountA);
        Started up = stepUpFrom(i);
        SessionStore.Resolved who = sessions.resolve(i.cookie(), ISSUER).orElseThrow();
        assertThat(hostedSessions.signOut(i.cookie(), who)).isTrue();

        MvcResult r = callback(up, "sub-A", now());

        assertThat(issuedSession(r)).as("no new session for a step-up whose initiating session is gone").isFalse();
        assertThat(r.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/signin/error");
        assertThat(stub.revokeHits.get()).as("what the provider issued is revoked, not kept").isEqualTo(1);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_session WHERE revoked_at IS NULL", Long.class)).isZero();
    }

    @Test
    void aSuspensionWhileTheAuthenticationIsOpenEndsTheStepUp() throws Exception {
        Initiator i = signedIn(accountA);
        Started up = stepUpFrom(i);
        OWNER_JDBC.update("INSERT INTO account_suspension (id, user_identity_id, suspended_at, suspended_by, reason) VALUES (?, ?, now(), ?, 'test')", UUID.randomUUID(), accountA, accountB);
        OWNER_JDBC.update("UPDATE auth_session SET revoked_at = now(), revoked_reason = 'ACCOUNT_SUSPENDED' WHERE user_identity_id = ?", accountA);

        MvcResult r = callback(up, "sub-A", now());

        assertThat(issuedSession(r)).isFalse();
        assertThat(stub.revokeHits.get()).isEqualTo(1);
    }

    @Test
    void aSessionRevokedForAnyReasonOrExpiredBeforeTheCallbackEndsTheStepUp() throws Exception {
        Initiator revokedSession = signedIn(accountA);
        Started up = stepUpFrom(revokedSession);
        OWNER_JDBC.update("UPDATE auth_session SET revoked_at = now(), revoked_reason = 'OPERATOR' WHERE id = ?", revokedSession.sessionId());
        assertThat(issuedSession(callback(up, "sub-A", now()))).isFalse();

        Initiator expiring = signedIn(accountA);
        clock.advance(Duration.ofMinutes(29));                              // the session ends 30 minutes after its last activity (none here); the authentication itself is within its 10
        Started up2 = stepUpFrom(expiring);
        clock.advance(Duration.ofMinutes(2));
        assertThat(issuedSession(callback(up2, "sub-A", now()))).as("the initiating session expired while the authentication was open").isFalse();
        assertThat(stub.revokeHits.get()).isEqualTo(1);
    }

    @Test
    void aStepUpStartedFromAnotherAccountsSessionIsRefused() throws Exception {
        Initiator b = signedIn(accountB);
        Started up = parse(service.startStepUp(accountA, b.sessionId()));          // account A, but B's session
        MvcResult r = callback(up, "sub-A", now());
        assertThat(issuedSession(r)).isFalse();
        assertThat(stub.revokeHits.get()).isEqualTo(1);
    }

    @Test
    void gracefulShutdownRevokesEveryHeldToken() throws Exception {
        UUID s1 = sessionIdOf(callback(stepUpFor(accountA), "sub-A", now()));
        stub.refreshToken = "refresh-second";
        UUID s2 = sessionIdOf(callback(stepUpFor(accountB), "sub-B", now()));
        assertThat(stepUp.ready(s1)).isTrue();
        assertThat(stepUp.ready(s2)).isTrue();
        assertThat(stub.revokeHits.get()).isZero();

        stepUp.close();

        assertThat(stub.revokedTokens).hasSize(2).contains("refresh-second");
        assertThat(stepUp.ready(s1)).isFalse();
        assertThat(stepUp.ready(s2)).isFalse();
        stepUp.close();
        assertThat(stub.revokeHits.get()).as("closing again revokes nothing more").isEqualTo(2);
    }

    // ---- the initiating-session check is part of the issuing transaction --------------------------------------------------

    @Test
    void aLogoutBetweenValidationAndIssuanceIsCaughtInsideTheIssuingTransaction() throws Exception {
        Initiator i = signedIn(accountA);
        Started up = stepUpFrom(i);
        SessionStore.Resolved who = sessions.resolve(i.cookie(), ISSUER).orElseThrow();
        // The early check has passed; the logout lands after it and before the session is issued.
        hostedSessions.hooksForTest(() -> assertThat(hostedSessions.signOut(i.cookie(), who)).isTrue(), () -> {});

        MvcResult r = callback(up, "sub-A", now());

        assertThat(issuedSession(r)).as("no session for a step-up whose initiating session was logged out in the gap").isFalse();
        assertThat(r.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/signin/error");
        assertThat(stub.revokeHits.get()).as("the provider tokens are revoked, not kept").isEqualTo(1);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_session WHERE revoked_at IS NULL", Long.class)).isZero();
    }

    @Test
    void aLogoutRacingTheIssuanceWaitsForItInsteadOfSlippingBetweenCheckAndInsert() throws Exception {
        Initiator i = signedIn(accountA);
        Started up = stepUpFrom(i);
        SessionStore.Resolved who = sessions.resolve(i.cookie(), ISSUER).orElseThrow();
        java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Future<Boolean>> logout = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            // Inside the issuing transaction, with the initiating session locked: a concurrent logout must block until the transaction ends.
            hostedSessions.hooksForTest(() -> {}, () -> {
                logout.set(pool.submit(() -> hostedSessions.signOut(i.cookie(), who)));
                assertThatThrownBy(() -> logout.get().get(700, java.util.concurrent.TimeUnit.MILLISECONDS)).isInstanceOf(java.util.concurrent.TimeoutException.class);
            });

            MvcResult r = callback(up, "sub-A", now());

            assertThat(issuedSession(r)).as("the logout had not happened when the session was issued").isTrue();
            assertThat(logout.get().get(10, java.util.concurrent.TimeUnit.SECONDS)).as("the logout then completes").isTrue();
            assertThat(OWNER_JDBC.queryForObject("SELECT revoked_reason FROM auth_session WHERE id = ?", String.class, i.sessionId())).isEqualTo("LOGOUT");
        } finally {
            pool.shutdownNow();
        }
    }
}
