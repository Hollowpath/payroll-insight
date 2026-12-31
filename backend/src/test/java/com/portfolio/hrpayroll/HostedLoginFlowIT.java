package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import com.portfolio.hrpayroll.hostedauth.HostedAuthEndpoints;
import com.portfolio.hrpayroll.hostedauth.SessionCookies;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.hostedauth.HostedAuthSettings;
import com.portfolio.hrpayroll.hostedauth.HostedSessions;
import com.portfolio.hrpayroll.hostedauth.HttpRefreshTokenRevoker;
import com.portfolio.hrpayroll.hostedauth.RefreshTokenRevoker;
import com.portfolio.hrpayroll.hostedauth.RemoteKeySettings;
import com.portfolio.hrpayroll.hostedauth.RemoteKeySource;
import com.portfolio.hrpayroll.hostedauth.HostedLoginService;
import com.portfolio.hrpayroll.hostedauth.HttpProviderTokenClient;
import com.portfolio.hrpayroll.hostedauth.IdTokenValidator;
import com.portfolio.hrpayroll.hostedauth.IdentityLinkStore;
import com.portfolio.hrpayroll.hostedauth.LoginTransactionStore;
import com.portfolio.hrpayroll.hostedauth.OpaqueValue;
import com.portfolio.hrpayroll.hostedauth.SessionStore;
import com.portfolio.hrpayroll.common.OperationalClock;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * The hosted login start and callback against a local stub provider, in a test-only context: the endpoints are registered with a
 * standalone MockMvc, the application's hosted startup stays disabled, and nothing leaves the loopback interface. Real
 * PostgreSQL as the restricted runtime role, a controlled clock, and RSA keys generated per run.
 */
class HostedLoginFlowIT extends IntegrationTestBase {
    static final String ISSUER = "https://idp.example.invalid/pool-1";
    static final String CLIENT_ID = "synthetic-client-id";
    static final String CLIENT_SECRET = "synthetic-" + UUID.randomUUID();
    static StubProvider stub;
    static RSAKey signingKey;
    static RSAKey otherKey;
    static RSAKey rotatedKey;

    @Autowired AuditService audit;
    @Autowired PlatformTransactionManager txManager;
    HostedAuthPersistenceIT.TestClock clock;
    IdentityLinkStore links;
    SessionStore sessions;
    LoginTransactionStore transactions;
    HostedAuthSettings settings;
    RemoteKeySource keySource;
    MockMvc mockMvc;
    UUID accountA;
    UUID accountB;
    ListAppender<ILoggingEvent> logs;
    Logger root;

    @BeforeAll
    static void startStub() throws Exception {
        stub = new StubProvider(ISSUER, CLIENT_ID, CLIENT_SECRET);
        signingKey = new RSAKeyGenerator(2048).keyID("k1").generate();
        otherKey = new RSAKeyGenerator(2048).keyID("k1").generate();   // same kid, different key: a forged signature
        rotatedKey = new RSAKeyGenerator(2048).keyID("k2").generate();
    }

    @AfterAll
    static void stopStub() {
        stub.close();
    }

    @BeforeEach
    void setUp() {
        OWNER_JDBC.execute("TRUNCATE auth_session, auth_login_transaction, identity_link CASCADE");
        stub.reset();
        stub.servedKeys = List.of(signingKey);
        clock = new HostedAuthPersistenceIT.TestClock();
        Accounts acc = seedAccounts();
        accountA = OWNER_JDBC.queryForObject("SELECT id FROM user_identity WHERE email = ?", UUID.class, acc.employeeAEmail());
        accountB = OWNER_JDBC.queryForObject("SELECT id FROM user_identity WHERE email = ?", UUID.class, acc.employeeBEmail());
        wire(Duration.ofSeconds(2));
        root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        logs = new ListAppender<>();
        logs.start();
        root.addAppender(logs);
        ((Logger) LoggerFactory.getLogger("com.portfolio.hrpayroll.hostedauth")).setLevel(Level.TRACE);
    }

    @AfterEach
    void detach() {
        root.detachAppender(logs);
        ((Logger) LoggerFactory.getLogger("com.portfolio.hrpayroll.hostedauth")).setLevel(null);
    }

    void wire(Duration exchangeTimeout) {
        OperationalClock operational = new OperationalClock(clock);
        links = new IdentityLinkStore(jdbc, operational);
        sessions = new SessionStore(jdbc, operational);
        transactions = new LoginTransactionStore(jdbc, operational);
        settings = new HostedAuthSettings(ISSUER, CLIENT_ID, CLIENT_SECRET, URI.create("https://app.example.invalid/api/auth/hosted/callback"),
                URI.create("https://idp.example.invalid/oauth2/authorize"), URI.create(stub.tokenEndpoint()), new byte[32], exchangeTimeout,
                Duration.ofSeconds(60), new byte[32], "https://app.example.invalid", URI.create("https://idp.example.invalid/logout"), URI.create("https://app.example.invalid/signed-out"));
        keySource = new RemoteKeySource(new RemoteKeySettings(ISSUER, URI.create(stub.discoveryEndpoint()), URI.create(stub.jwksEndpoint()),
                Duration.ofSeconds(60), Duration.ofSeconds(300), Duration.ofSeconds(10), Duration.ofSeconds(2)), clock);
        IdTokenValidator validator = new IdTokenValidator(settings, keySource, clock);
        RefreshTokenRevoker revoker = new HttpRefreshTokenRevoker(settings, URI.create(stub.revocationEndpoint()), Duration.ofSeconds(1));
        HostedLoginService service = new HostedLoginService(settings, transactions,
                new HostedSessions(sessions, audit, new TransactionTemplate(txManager), ISSUER), links, new HttpProviderTokenClient(settings), validator, revoker);
        mockMvc = MockMvcBuilders.standaloneSetup(new TestEndpoints(service)).build();
    }

    /** The main-code adapter has no stereotype (so it can never be component-scanned); only this test marks it as a controller. */
    @org.springframework.web.bind.annotation.RestController
    static class TestEndpoints extends HostedAuthEndpoints {
        TestEndpoints(HostedLoginService service) { super(service); }
    }

    // ---- helpers ----------------------------------------------------------------------------------------------------

    record Login(String state, String nonce, String challenge, String binder, String location) {}

    Login begin(String returnPath) throws Exception {
        var request = get("/api/auth/hosted/login").header("Sec-Fetch-Site", "same-origin")
                .param("attempt", HostedTestSupport.ATTEMPT).cookie(HostedTestSupport.attemptCookie());
        MvcResult r = mockMvc.perform(returnPath == null ? request : request.param("return_path", returnPath)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(302);
        String location = r.getResponse().getHeader(HttpHeaders.LOCATION);
        Map<String, String> q = query(URI.create(location));
        String binder = HostedTestSupport.cookieValue(r, SessionCookies.BINDER);
        assertThat(q.get("prompt")).as("every sign-in forces a fresh authentication").isEqualTo("login");
        return new Login(q.get("state"), q.get("nonce"), q.get("code_challenge"), binder, location);
    }

    static Map<String, String> query(URI u) {
        Map<String, String> m = new HashMap<>();
        for (String pair : u.getRawQuery().split("&")) {
            String[] kv = pair.split("=", 2);
            m.put(kv[0], URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
        }
        return m;
    }

    JWTClaimsSet.Builder claims(Login l, String subject) {
        Date now = Date.from(clock.instant());
        return new JWTClaimsSet.Builder().issuer(ISSUER).audience(CLIENT_ID).subject(subject).issueTime(now)
                .expirationTime(Date.from(clock.instant().plusSeconds(300))).claim("nonce", l.nonce()).claim("token_use", "id")
                .claim("auth_time", clock.instant().getEpochSecond());
    }

    String sign(JWTClaimsSet claims, RSAKey key, JOSEObjectType type) throws Exception {
        return sign(claims, key, type, "k1");
    }

    String sign(JWTClaimsSet claims, RSAKey key, JOSEObjectType type, String kid) throws Exception {
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(kid).type(type).build(), claims);
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
    }

    String validToken(Login l, String subject) throws Exception {
        return sign(claims(l, subject).build(), signingKey, JOSEObjectType.JWT);
    }

    MvcResult callback(Login l, String code, String state, String binder) throws Exception {
        var req = get("/api/auth/hosted/callback");
        if (code != null) req.param("code", code);
        if (state != null) req.param("state", state);
        if (binder != null) req.cookie(new Cookie(SessionCookies.BINDER, binder));
        return mockMvc.perform(req).andReturn();
    }

    /** A callback with a fresh code registered at the stub against this login's challenge. */
    MvcResult callback(Login l) throws Exception {
        String code = newCode(l);
        return callback(l, code, l.state(), l.binder());
    }

    String newCode(Login l) {
        String code = "code-" + UUID.randomUUID();
        stub.challengeByCode.put(code, l.challenge());
        return code;
    }

    static boolean issuedSession(MvcResult r) {
        return HostedTestSupport.issuedProof(r) != null;
    }

    /** The proof value the answer issued. */
    static String proofOf(MvcResult r) {
        return java.util.Objects.requireNonNull(HostedTestSupport.issuedProof(r)).getValue();
    }

    long sessionRows() {
        return OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_session", Long.class);
    }

    void assertFailedNoSession(MvcResult r) {
        assertThat(r.getResponse().getStatus()).isEqualTo(302);
        assertThat(r.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/signin/error");
        assertThat(issuedSession(r)).isFalse();
        assertThat(r.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).as("a failure writes no cookie")
                .isEmpty();
        assertThat(sessionRows()).isZero();
    }

    /** As above, for a callback that consumed nothing: it sets no cookie at all. */
    void assertPlantsNothing(MvcResult r) {
        assertFailedNoSession(r);
        assertThat(r.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();
    }

    // ---- the flow ---------------------------------------------------------------------------------------------------

    @Test
    void aLinkedIdentitySignsInAndGetsOneOpaqueSession() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        Login l = begin("/payroll/runs?month=2026-11");
        assertThat(l.location()).startsWith("https://idp.example.invalid/oauth2/authorize?").contains("code_challenge_method=S256")
                .contains("scope=openid").contains("response_type=code");
        stub.idToken = () -> {
            try { return validToken(l, "sub-A"); } catch (Exception e) { throw new IllegalStateException(e); }
        };

        MvcResult r = callback(l);

        assertThat(r.getResponse().getStatus()).isEqualTo(302);
        assertThat(r.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/payroll/runs?month=2026-11");
        assertThat(r.getResponse().getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        List<String> cookies = r.getResponse().getHeaders(HttpHeaders.SET_COOKIE);
        String session = cookies.stream().filter(c -> c.startsWith(SessionCookies.PROOF_PREFIX)).findFirst().orElseThrow();
        assertThat(session.substring(0, session.indexOf('='))).matches("__Host-hrp_p_[0-9a-f]{32}");
        assertThat(session).contains("Secure").contains("HttpOnly").contains("SameSite=Strict").contains("Path=/").contains("Max-Age=28800").doesNotContain("Domain");
        assertThat(cookies).as("one proof cookie; the secret and binder are not touched and no CSRF cookie is set").hasSize(1).noneMatch(c -> c.startsWith("__Host-hrp_tx="));
        // One exchange, with the client secret and a verifier that matches the challenge sent at the start.
        assertThat(stub.exchanges.get()).isEqualTo(1);
        assertThat(stub.badClientAuth.get()).isZero();
        assertThat(stub.badVerifier.get()).isZero();
        // The cookie authenticates through the session lookup, with the role from the database.
        SessionStore.Resolved resolved = sessions.resolve(l.binder(), HostedTestSupport.ATTEMPT, proofOf(r), ISSUER).orElseThrow();
        assertThat(resolved.userIdentityId()).isEqualTo(accountA);
        assertThat(resolved.role().name()).isEqualTo("EMPLOYEE");
        assertThat(sessionRows()).isEqualTo(1);
    }

    @Test
    void nothingSecretIsLoggedOrStoredBeyondTheHashes() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        Login l = begin(null);
        String token = validToken(l, "sub-A");
        stub.idToken = () -> token;
        stub.refreshToken = "rt-" + UUID.randomUUID();
        String refreshRaw = stub.refreshToken;
        String code = newCode(l);
        MvcResult r = callback(l, code, l.state(), l.binder());
        String session = proofOf(r);
        assertThat(sessions.resolve(l.binder(), HostedTestSupport.ATTEMPT, session, ISSUER)).isPresent();
        // A failing callback too, so the failure paths are covered by the same scan.
        Login l2 = begin(null);
        stub.idToken = () -> "not-a-jwt";
        String code2 = newCode(l2);
        callback(l2, code2, l2.state(), l2.binder());

        List<String> raws = new ArrayList<>(List.of(l.state(), l.binder(), code, code2, token, session, CLIENT_SECRET, l2.state(), l2.binder(), refreshRaw));
        raws.addAll(stub.verifiersSeen);
        assertThat(stub.verifiersSeen).hasSize(2).allMatch(v -> v.length() == 43);
        String allLogs = String.join("\n", logs.list.stream().map(e -> e.getFormattedMessage() + (e.getThrowableProxy() == null ? "" : e.getThrowableProxy().getMessage())).toList());
        assertThat(allLogs).contains("hosted login: session issued");
        for (String raw : raws) {
            assertThat(allLogs).as("logs must not contain a raw value").doesNotContain(raw);
            assertThat(OWNER_JDBC.queryForObject("SELECT (SELECT count(*) FROM auth_login_transaction t WHERE t::text LIKE '%' || ? || '%') "
                    + "+ (SELECT count(*) FROM auth_session s WHERE s::text LIKE '%' || ? || '%') "
                    + "+ (SELECT count(*) FROM identity_link k WHERE k::text LIKE '%' || ? || '%') "
                    + "+ (SELECT count(*) FROM audit_event a WHERE a::text LIKE '%' || ? || '%')", Long.class, raw, raw, raw, raw))
                    .as("the database must hold hashes only").isZero();
        }
        // The nonce is stored (it is not a secret the browser holds; the design stores it), everything else only as a hash.
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_login_transaction WHERE nonce = ?", Long.class, l.nonce())).isEqualTo(1);
        assertThat(settings.toString()).doesNotContain(CLIENT_SECRET);
    }

    @Test
    void aReplayedCallbackDoesNotExchangeOrIssueAgain() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        Login l = begin(null);
        stub.idToken = () -> { try { return validToken(l, "sub-A"); } catch (Exception e) { throw new IllegalStateException(e); } };
        String code = newCode(l);
        assertThat(issuedSession(callback(l, code, l.state(), l.binder()))).isTrue();
        MvcResult replay = callback(l, code, l.state(), l.binder());
        assertThat(replay.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/signin/error");
        assertThat(issuedSession(replay)).isFalse();
        assertThat(replay.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();
        assertThat(stub.exchanges.get()).isEqualTo(1);
        assertThat(sessionRows()).isEqualTo(1);
    }

    @Test
    void aConsumedLoginCannotBeReplayedWithTheRetainedBinderEvenAfterItsSessionIsRevoked() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        Login l = loginIssuing("sub-A", null);
        String code = newCode(l);
        String session = proofOf(callback(l, code, l.state(), l.binder()));
        assertThat(sessions.revoke(l.binder(), HostedTestSupport.ATTEMPT, session, "LOGOUT")).isTrue();

        // The browser still holds the binder. Neither the same code nor a fresh one for the same transaction works.
        for (String again : List.of(code, newCode(l))) {
            MvcResult replay = callback(l, again, l.state(), l.binder());
            assertThat(replay.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/signin/error");
            assertThat(replay.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();
        }
        assertThat(stub.exchanges.get()).isEqualTo(1);
        assertThat(sessionRows()).isEqualTo(1);
        assertThat(sessions.resolve(l.binder(), HostedTestSupport.ATTEMPT, session, ISSUER)).isEmpty();
    }

    @Test
    void anOldFailedOrReplayedCallbackLeavesANewerBinderAloneAndTheNewerLoginStillCompletes() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        Login old = loginIssuing("sub-A", null);
        String oldCode = newCode(old);
        assertThat(issuedSession(callback(old, oldCode, old.state(), old.binder()))).isTrue();
        Login abandoned = begin(null);
        Login newer = loginIssuing("sub-A", null);      // the browser's binder cookie now holds this login's value

        // Old answers that are delivered late, sent as the browser would send them: with whatever binder it holds now.
        var providerError = get("/api/auth/hosted/callback").param("error", "access_denied").param("state", abandoned.state())
                .cookie(new Cookie(SessionCookies.BINDER, newer.binder()));
        for (MvcResult late : List.of(callback(old, oldCode, old.state(), newer.binder()),      // replayed
                callback(old, oldCode, old.state(), old.binder()),                               // replayed, sent before the newer start
                callback(abandoned, "unknown-code", abandoned.state(), newer.binder()),          // failed: not this binder's login
                mockMvc.perform(providerError).andReturn())) {
            assertThat(late.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/signin/error");
            assertThat(late.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();
        }

        MvcResult done = callback(newer);
        assertThat(issuedSession(done)).isTrue();
        assertThat(sessions.resolve(newer.binder(), HostedTestSupport.ATTEMPT, proofOf(done), ISSUER)).isPresent();
        assertThat(sessionRows()).isEqualTo(2);
    }

    @Test
    void concurrentCallbacksForOneTransactionMakeOneExchangeAndOneSession() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        Login l = begin(null);
        stub.idToken = () -> { try { return validToken(l, "sub-A"); } catch (Exception e) { throw new IllegalStateException(e); } };
        stub.delayMillis = 300;                       // keep the winner's exchange open while the others arrive
        String code = newCode(l);
        List<MvcResult> results = HostedAuthPersistenceIT.runConcurrently(20, () -> callback(l, code, l.state(), l.binder()));
        assertThat(results.stream().filter(HostedLoginFlowIT::issuedSession).count()).isEqualTo(1);
        assertThat(results.stream().filter(r -> "/signin/error".equals(r.getResponse().getHeader(HttpHeaders.LOCATION))).count()).isEqualTo(19);
        assertThat(stub.exchanges.get()).isEqualTo(1);                          // the others failed at the atomic consume, before the provider
        assertThat(sessionRows()).isEqualTo(1);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_login_transaction WHERE consumed_at IS NOT NULL", Long.class)).isEqualTo(1);
    }

    @Test
    void aCallbackWithoutTheRightStateBinderOrCodeNeverReachesTheProvider() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        Login l = begin(null);
        Login other = begin(null);
        String code = newCode(l);
        assertPlantsNothing(callback(l, code, l.state(), null));                      // no binder cookie (a URL delivered to another browser)
        assertPlantsNothing(callback(l, code, l.state(), other.binder()));            // someone else's binder
        assertPlantsNothing(callback(l, code, other.state(), l.binder()));            // mismatched state
        assertPlantsNothing(callback(l, code, "unknown-state", l.binder()));
        assertPlantsNothing(callback(l, code, null, l.binder()));                     // missing state
        assertPlantsNothing(callback(l, null, l.state(), l.binder()));                // missing code, no provider error
        var repeated = get("/api/auth/hosted/callback").param("code", code, "x").param("state", l.state()).cookie(new Cookie(SessionCookies.BINDER, l.binder()));
        assertPlantsNothing(mockMvc.perform(repeated).andReturn());                   // repeated parameter
        assertThat(stub.exchanges.get()).isZero();
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_login_transaction WHERE consumed_at IS NOT NULL", Long.class)).isZero();
    }

    @Test
    void aProviderErrorBurnsTheTransactionWithoutAnExchange() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        Login l = begin(null);
        MvcResult r = mockMvc.perform(get("/api/auth/hosted/callback").param("error", "access_denied").param("state", l.state())
                .cookie(new Cookie(SessionCookies.BINDER, l.binder()))).andReturn();
        assertFailedNoSession(r);
        assertThat(stub.exchanges.get()).isZero();
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_login_transaction WHERE consumed_at IS NOT NULL", Long.class)).isEqualTo(1);
        stub.idToken = () -> { try { return validToken(l, "sub-A"); } catch (Exception e) { throw new IllegalStateException(e); } };
        assertPlantsNothing(callback(l));                                               // the burned transaction cannot be retried
        assertThat(stub.exchanges.get()).isZero();
    }

    // ---- ID token validation ----------------------------------------------------------------------------------------

    @Test
    void anInvalidIdTokenGetsNoSession() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        Map<String, java.util.concurrent.Callable<String>> bad = new java.util.LinkedHashMap<>();
        Login[] current = new Login[1];
        bad.put("bad signature", () -> sign(claims(current[0], "sub-A").build(), otherKey, JOSEObjectType.JWT));
        bad.put("wrong issuer", () -> sign(claims(current[0], "sub-A").issuer("https://evil.example.invalid/pool-1").build(), signingKey, JOSEObjectType.JWT));
        bad.put("wrong audience", () -> sign(claims(current[0], "sub-A").audience("another-client").build(), signingKey, JOSEObjectType.JWT));
        bad.put("two audiences", () -> sign(claims(current[0], "sub-A").audience(List.of(CLIENT_ID, "another-client")).build(), signingKey, JOSEObjectType.JWT));
        bad.put("expired", () -> sign(claims(current[0], "sub-A").expirationTime(Date.from(clock.instant().minusSeconds(61))).build(), signingKey, JOSEObjectType.JWT));
        bad.put("issued in the future", () -> sign(claims(current[0], "sub-A").issueTime(Date.from(clock.instant().plusSeconds(120))).build(), signingKey, JOSEObjectType.JWT));
        bad.put("nonce mismatch", () -> sign(claims(current[0], "sub-A").claim("nonce", "some-other-nonce-value").build(), signingKey, JOSEObjectType.JWT));
        bad.put("no nonce", () -> sign(new JWTClaimsSet.Builder(claims(current[0], "sub-A").build()).claim("nonce", null).build(), signingKey, JOSEObjectType.JWT));
        bad.put("access token marker", () -> sign(claims(current[0], "sub-A").claim("token_use", "access").build(), signingKey, JOSEObjectType.JWT));
        bad.put("no token_use", () -> sign(claims(current[0], "sub-A").claim("token_use", null).build(), signingKey, JOSEObjectType.JWT));
        bad.put("at+jwt header", () -> sign(claims(current[0], "sub-A").build(), signingKey, new JOSEObjectType("at+jwt")));
        bad.put("no subject", () -> sign(new JWTClaimsSet.Builder(claims(current[0], "sub-A").build()).subject(null).build(), signingKey, JOSEObjectType.JWT));
        bad.put("alg HS256 (HMAC)", () -> {
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).keyID("k1").build(), claims(current[0], "sub-A").build());
            jwt.sign(new MACSigner(new byte[32]));
            return jwt.serialize();
        });
        bad.put("alg none", () -> new PlainJWT(claims(current[0], "sub-A").build()).serialize());
        bad.put("jku header pointing at attacker keys", () -> {
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").jwkURL(URI.create(stub.attackerEndpoint())).build(), claims(current[0], "sub-A").build());
            jwt.sign(new RSASSASigner(otherKey));
            return jwt.serialize();
        });
        bad.put("embedded jwk header with attacker key", () -> {
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").jwk(otherKey.toPublicJWK()).build(), claims(current[0], "sub-A").build());
            jwt.sign(new RSASSASigner(otherKey));
            return jwt.serialize();
        });
        bad.put("garbage", () -> "not.a.jwt");
        int attempt = 0;
        for (var e : bad.entrySet()) {
            current[0] = begin(null);
            String token = e.getValue().call();
            stub.idToken = () -> token;
            MvcResult r = callback(current[0]);
            assertThat(r.getResponse().getHeader(HttpHeaders.LOCATION)).as(e.getKey()).isEqualTo("/signin/error");
            assertThat(issuedSession(r)).as(e.getKey()).isFalse();
            assertThat(stub.exchanges.get()).as(e.getKey()).isEqualTo(++attempt);
        }
        assertThat(sessionRows()).isZero();
        assertThat(stub.badClientAuth.get()).isZero();
        assertThat(stub.badVerifier.get()).isZero();
        assertThat(stub.attackerHits.get()).as("token-supplied key URLs are never fetched").isZero();
        assertThat(stub.jwksHits.get()).as("a known key id never triggers a refresh, however many bad tokens arrive").isEqualTo(1);
    }

    @Test
    void anAuthTimeThatDoesNotProveAFreshSignInGetsNoSessionAtTheCallback() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        // The clock skew is 60 seconds in this wiring. Values are relative to the moment the transaction began.
        Map<String, java.util.function.LongFunction<Object>> bad = new java.util.LinkedHashMap<>();
        bad.put("missing", start -> null);
        bad.put("an earlier provider session", start -> start - 61);
        bad.put("in the future", start -> start + 120);
        bad.put("not a number", start -> Long.toString(start));
        for (var e : bad.entrySet()) {
            Login l = begin(null);
            long start = clock.instant().getEpochSecond();
            String token = sign(claims(l, "sub-A").claim("auth_time", e.getValue().apply(start)).build(), signingKey, JOSEObjectType.JWT);
            stub.idToken = () -> token;
            MvcResult r = callback(l);
            assertThat(r.getResponse().getHeader(HttpHeaders.LOCATION)).as(e.getKey()).isEqualTo("/signin/error");
            assertThat(issuedSession(r)).as(e.getKey()).isFalse();
        }
        assertThat(sessionRows()).isZero();
    }

    @Test
    void aValidIdTokenForAnUnlinkedRevokedOrInactiveIdentityGetsNoSession() throws Exception {
        UUID linkB = links.create(accountB, ISSUER, "sub-B", null);
        links.revoke(linkB, null, "test");
        for (String subject : List.of("sub-unknown", "sub-B")) {
            Login l = begin(null);
            stub.idToken = () -> { try { return validToken(l, subject); } catch (Exception e) { throw new IllegalStateException(e); } };
            MvcResult r = callback(l);
            assertThat(r.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/signin/not-authorized");   // no subject anywhere in the URL
            assertThat(issuedSession(r)).isFalse();
            }
        links.create(accountA, ISSUER, "sub-A", null);
        OWNER_JDBC.update("UPDATE user_identity SET active = false WHERE id = ?", accountA);
        Login l = begin(null);
        stub.idToken = () -> { try { return validToken(l, "sub-A"); } catch (Exception e) { throw new IllegalStateException(e); } };
        MvcResult r = callback(l);
        assertThat(r.getResponse().getHeader(HttpHeaders.LOCATION)).startsWith("/signin/not-authorized");
        assertThat(issuedSession(r)).isFalse();
        // A link from another issuer is inert.
        UUID officer = OWNER_JDBC.queryForObject("SELECT id FROM user_identity WHERE role = 'PAYROLL_OFFICER'", UUID.class);   // Employee revocation is final (V23)
        UUID otherIssuer = links.create(officer, "https://other.example.invalid/pool", "sub-B", null);
        assertThat(otherIssuer).isNotNull();
        Login l2 = begin(null);
        stub.idToken = () -> { try { return validToken(l2, "sub-B"); } catch (Exception e) { throw new IllegalStateException(e); } };
        assertThat(callback(l2).getResponse().getHeader(HttpHeaders.LOCATION)).startsWith("/signin/not-authorized");
        assertThat(sessionRows()).isZero();
    }

    @Test
    void tokenTimesAreJudgedOnTheInjectedClockNotSystemTime() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        clock.set(java.time.Instant.parse("2020-01-01T00:00:00Z"));       // years before real time: expired by the system clock, valid on ours
        Login l = begin(null);
        stub.idToken = () -> { try { return validToken(l, "sub-A"); } catch (Exception e) { throw new IllegalStateException(e); } };
        assertThat(issuedSession(callback(l))).isTrue();
    }

    // ---- audit and CSRF cookie ----------------------------------------------------------------------------------------

    @Test
    void signInWritesOneAuditEventAtomicallyWithoutSecretsOrTheSubjectAndSetsNoCsrfCookie() throws Exception {
        links.create(accountA, ISSUER, "sub-A-private-subject", null);
        Login l = begin(null);
        String token = validToken(l, "sub-A-private-subject");
        stub.idToken = () -> token;
        MvcResult r = callback(l, newCode(l), l.state(), l.binder());
        String session = proofOf(r);
        UUID sessionId = OWNER_JDBC.queryForObject("SELECT id FROM auth_session", UUID.class);

        var rows = OWNER_JDBC.queryForList("SELECT actor_user_id, actor_label, action, target_type, target_id, summary::text AS summary FROM audit_event WHERE action = 'SIGN_IN'");
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("actor_user_id")).isEqualTo(accountA);
        assertThat(rows.get(0).get("actor_label")).isEqualTo("EMPLOYEE");
        assertThat(rows.get(0).get("target_type")).isEqualTo("USER_IDENTITY");
        assertThat(rows.get(0).get("target_id")).isEqualTo(accountA);
        assertThat(rows.get(0).get("summary").toString()).isEqualTo("{\"sessionId\": \"" + sessionId + "\"}");   // the session id only
        for (String secret : List.of("sub-A-private-subject", session, token, l.state(), l.binder(), CLIENT_SECRET)) {
            assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM audit_event a WHERE a::text LIKE '%' || ? || '%'", Long.class, secret)).isZero();
        }
        assertThat(r.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).as("the CSRF token is read from /me, never set as a cookie")
                .noneMatch(c -> c.startsWith("XSRF-TOKEN="));
    }

    @Test
    void anAuditFailureRollsBackTheSessionSoSignInFails() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        OWNER_JDBC.execute("CREATE FUNCTION test_fail_audit() RETURNS trigger AS $$ BEGIN RAISE EXCEPTION 'audit unavailable'; END $$ LANGUAGE plpgsql");
        OWNER_JDBC.execute("CREATE TRIGGER test_fail_audit BEFORE INSERT ON audit_event FOR EACH ROW WHEN (NEW.action = 'SIGN_IN') EXECUTE FUNCTION test_fail_audit()");
        try {
            Login l = begin(null);
            stub.idToken = () -> { try { return validToken(l, "sub-A"); } catch (Exception e) { throw new IllegalStateException(e); } };
            assertFailedNoSession(callback(l));                                     // the session insert rolled back with the audit failure
            assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM audit_event WHERE action = 'SIGN_IN'", Long.class)).isZero();
            assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_login_transaction WHERE consumed_at IS NOT NULL", Long.class)).isEqualTo(1);
        } finally {
            OWNER_JDBC.execute("DROP TRIGGER test_fail_audit ON audit_event");
            OWNER_JDBC.execute("DROP FUNCTION test_fail_audit()");
        }
        Login again = begin(null);                                                  // a fresh sign-in works once audit is healthy
        stub.idToken = () -> { try { return validToken(again, "sub-A"); } catch (Exception e) { throw new IllegalStateException(e); } };
        assertThat(issuedSession(callback(again))).isTrue();
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM audit_event WHERE action = 'SIGN_IN'", Long.class)).isEqualTo(1);
    }

    // ---- refresh-token revocation ---------------------------------------------------------------------------------------

    /** Starts a login for a linked account and makes the stub issue a valid ID token and the given refresh token. */
    Login loginIssuing(String subject, String refresh) throws Exception {
        Login l = begin(null);
        stub.refreshToken = refresh;
        String token = validToken(l, subject);
        stub.idToken = () -> token;
        return l;
    }

    String logText() {
        return String.join("\n", logs.list.stream().map(e -> e.getFormattedMessage() + (e.getThrowableProxy() == null ? "" : e.getThrowableProxy().getMessage())).toList());
    }

    void assertNowhere(String raw, MvcResult... responses) throws Exception {
        assertThat(logText()).as("logs").doesNotContain(raw);
        assertThat(OWNER_JDBC.queryForObject("SELECT (SELECT count(*) FROM auth_login_transaction t WHERE t::text LIKE '%' || ? || '%') "
                + "+ (SELECT count(*) FROM auth_session s WHERE s::text LIKE '%' || ? || '%') + (SELECT count(*) FROM identity_link k WHERE k::text LIKE '%' || ? || '%') "
                + "+ (SELECT count(*) FROM audit_event a WHERE a::text LIKE '%' || ? || '%')", Long.class, raw, raw, raw, raw)).as("database").isZero();
        for (MvcResult r : responses) {
            assertThat(r.getResponse().getHeaderNames().stream().flatMap(n -> r.getResponse().getHeaders(n).stream()).toList().toString()).as("response headers").doesNotContain(raw);
            assertThat(r.getResponse().getContentAsString()).as("response body").doesNotContain(raw);
        }
    }

    @Test
    void aRefreshTokenIsRevokedOnceAfterTheSessionIsIssuedAndNeverLeaks() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        String refresh = "rt-" + UUID.randomUUID();
        Login l = loginIssuing("sub-A", refresh);
        long[] sessionsWhenRevoked = {-1};
        stub.onRevoke = () -> sessionsWhenRevoked[0] = sessionRows();
        MvcResult r = callback(l);
        assertThat(issuedSession(r)).isTrue();
        assertThat(stub.revokeHits.get()).isEqualTo(1);
        assertThat(stub.revokedTokens).containsExactly(refresh);
        assertThat(stub.badRevokeAuth.get()).isZero();
        assertThat(sessionsWhenRevoked[0]).as("revocation runs only after the session exists").isEqualTo(1);
        assertThat(logText()).contains("hosted login: refresh token revoked");
        assertNowhere(refresh, r);
    }

    @Test
    void aRevocationFailureLeavesTheSignInIntact() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        int expectedHits = 0;
        for (int status : new int[] {500, 400, 401}) {
            stub.revokeStatus = status;
            String refresh = "rt-" + UUID.randomUUID();
            Login l = loginIssuing("sub-A", refresh);
            MvcResult r = callback(l);
            assertThat(issuedSession(r)).as("status " + status).isTrue();
            assertThat(r.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/");
            assertThat(stub.revokeHits.get()).as("one attempt, no retry").isEqualTo(++expectedHits);
            assertNowhere(refresh, r);
        }
        assertThat(logText()).contains("hosted login: refresh token revocation failed").doesNotContain("refresh token revoked");
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM audit_event WHERE action = 'SIGN_IN'", Long.class)).isEqualTo(3);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM audit_event WHERE action NOT IN ('SIGN_IN') AND summary::text LIKE '%rt-%'", Long.class)).isZero();
    }

    @Test
    void aHungRevocationIsCutOffAndTheSignInStillSucceeds() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        String refresh = "rt-" + UUID.randomUUID();
        Login l = loginIssuing("sub-A", refresh);
        stub.revokeDelayMillis = 3000;                                              // the revoker's timeout is 1 second
        long started = System.nanoTime();
        MvcResult r = callback(l);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(2500));
        assertThat(issuedSession(r)).isTrue();
        assertThat(sessionRows()).isEqualTo(1);
        assertThat(logText()).contains("hosted login: refresh token revocation failed");
        assertNowhere(refresh, r);
    }

    @Test
    void noRevocationIsAttemptedWhenNoRefreshTokenWasIssued() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        Login l = loginIssuing("sub-A", null);
        assertThat(issuedSession(callback(l))).isTrue();
        assertThat(stub.revokeHits.get()).isZero();
    }

    @Test
    void theRefreshTokenIsRevokedEvenWhenTheSignInIsRefused() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        // (a) a valid identity with no link
        String r1 = "rt-" + UUID.randomUUID();
        MvcResult unlinked = callback(loginIssuing("sub-unlinked", r1));
        assertThat(unlinked.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/signin/not-authorized");
        // (b) an invalid ID token
        String r2 = "rt-" + UUID.randomUUID();
        Login bad = loginIssuing("sub-A", r2);
        String forged = sign(claims(bad, "sub-A").build(), otherKey, JOSEObjectType.JWT);
        stub.idToken = () -> forged;
        assertFailedNoSession(callback(bad));
        // (c) a response that arrives after the issuance deadline
        String r3 = "rt-" + UUID.randomUUID();
        Login late = loginIssuing("sub-A", r3);
        stub.onExchange = () -> clock.advance(SessionStore.ISSUE_DEADLINE.plusMillis(1));
        assertFailedNoSession(callback(late));
        assertThat(stub.revokedTokens).containsExactly(r1, r2, r3);
        for (String raw : List.of(r1, r2, r3)) assertNowhere(raw, unlinked);
    }

    @Test
    void aSlowRevocationCannotAffectTheIssuanceDeadline() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        Login l = loginIssuing("sub-A", "rt-" + UUID.randomUUID());
        stub.onExchange = () -> clock.advance(SessionStore.ISSUE_DEADLINE);          // the exchange takes the whole deadline, exactly
        stub.onRevoke = () -> clock.advance(Duration.ofMinutes(2));                  // revocation takes "forever" on the controlled clock
        assertThat(issuedSession(callback(l))).isTrue();                             // the session was issued before revocation began
        assertThat(sessionRows()).isEqualTo(1);
        assertThat(stub.revokeHits.get()).isEqualTo(1);
    }

    // ---- remote keys through the callback -------------------------------------------------------------------------------

    @Test
    void withNoCachedKeysAProviderOutageFailsTheCallbackClosed() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        stub.jwksStatus = 503;
        Login l = loginIssuing("sub-A", null);
        assertFailedNoSession(callback(l));
        assertThat(stub.jwksHits.get()).isEqualTo(1);
        assertThat(logText()).contains("jwks: refresh failed").doesNotContain(CLIENT_SECRET);
    }

    @Test
    void aWarmKeyCacheLetsSignInsContinueDuringAnOutageWithoutAnyKeyRequest() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        assertThat(issuedSession(callback(loginIssuing("sub-A", null)))).isTrue();
        assertThat(stub.jwksHits.get()).isEqualTo(1);
        stub.jwksStatus = 500;
        stub.discoveryStatus = 500;
        assertThat(issuedSession(callback(loginIssuing("sub-A", null)))).isTrue();
        assertThat(stub.jwksHits.get()).isEqualTo(1);
        assertThat(stub.discoveryHits.get()).isEqualTo(1);
    }

    @Test
    void expiredKeysServeOnlyDuringAnOutageAndOnlyWithinTheStaleWindow() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        assertThat(issuedSession(callback(loginIssuing("sub-A", null)))).isTrue();
        clock.advance(Duration.ofSeconds(61));
        stub.jwksStatus = 503;
        assertThat(issuedSession(callback(loginIssuing("sub-A", null)))).isTrue();   // refresh failed, stale keys used
        clock.advance(Duration.ofSeconds(300));                                      // past ttl + the 300 s window
        assertFailedNoSessionKeepingOthers(callback(loginIssuing("sub-A", null)));
    }

    void assertFailedNoSessionKeepingOthers(MvcResult r) {
        assertThat(r.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/signin/error");
        assertThat(issuedSession(r)).isFalse();
    }

    @Test
    void aRotatedKeyIsAcceptedThroughOneRefreshAndTheRetiredKeyIsNot() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        assertThat(issuedSession(callback(loginIssuing("sub-A", null)))).isTrue();     // k1, cached
        clock.advance(Duration.ofSeconds(11));                                         // past the refresh interval, within the cache lifetime
        stub.servedKeys = List.of(rotatedKey);                                         // the provider rotates to k2
        Login rotated = begin(null);
        String tokenK2 = sign(claims(rotated, "sub-A").build(), rotatedKey, JOSEObjectType.JWT, "k2");
        stub.idToken = () -> tokenK2;
        assertThat(issuedSession(callback(rotated))).isTrue();                         // unknown kid: one refresh, then accepted
        assertThat(stub.jwksHits.get()).isEqualTo(2);
        Login retired = begin(null);                                                   // a token still signed with the retired k1
        String tokenK1 = validToken(retired, "sub-A");
        stub.idToken = () -> tokenK1;
        assertFailedNoSessionKeepingOthers(callback(retired));
        assertThat(stub.jwksHits.get()).as("the second refresh is rate-limited").isEqualTo(2);
    }

    @Test
    void repeatedUnknownKeyIdsDoNotHammerTheProvider() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        assertThat(issuedSession(callback(loginIssuing("sub-A", null)))).isTrue();
        clock.advance(Duration.ofSeconds(11));
        for (int i = 0; i < 15; i++) {
            Login l = begin(null);
            String token = sign(claims(l, "sub-A").build(), otherKey, JOSEObjectType.JWT, "kid-" + UUID.randomUUID());
            stub.idToken = () -> token;
            assertFailedNoSessionKeepingOthers(callback(l));
        }
        assertThat(stub.jwksHits.get()).isEqualTo(2);                                  // the first fetch and ONE refresh for fifteen attempts
        assertThat(stub.attackerHits.get()).isZero();
    }

    @Test
    void aDiscoveryDocumentForAnotherIssuerFailsTheCallbackClosed() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        stub.discoveryIssuer = "https://evil.example.invalid/pool-1";
        Login l = loginIssuing("sub-A", null);
        assertFailedNoSession(callback(l));
        assertThat(stub.jwksHits.get()).isZero();
    }

    // ---- return paths -----------------------------------------------------------------------------------------------

    @Test
    void onlyValidatedRelativeReturnPathsAreAccepted() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        Map<String, String> expected = new java.util.LinkedHashMap<>();
        expected.put("/payroll", "/payroll");
        expected.put("//evil.example", "/");
        expected.put("https://evil.example/", "/");
        expected.put("/\\evil.example", "/");
        expected.put("/a/../b", "/");
        for (var e : expected.entrySet()) {
            Login l = begin(e.getKey());
            assertThat(OWNER_JDBC.queryForObject("SELECT return_path FROM auth_login_transaction WHERE state_hash = ?", String.class, OpaqueValue.hash(l.state())))
                    .isEqualTo(e.getValue());
            stub.idToken = () -> { try { return validToken(l, "sub-A"); } catch (Exception ex) { throw new IllegalStateException(ex); } };
            assertThat(callback(l).getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo(e.getValue());
            OWNER_JDBC.update("DELETE FROM auth_session");     // owner cleanup between iterations (the runtime role has no DELETE)
            OWNER_JDBC.update("DELETE FROM auth_login_transaction");
        }
    }

    // ---- bounded exchange and the issuance deadline -----------------------------------------------------------------

    @Test
    void aSlowProviderTimesOutAndIssuesNoSession() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        wire(Duration.ofSeconds(1));
        Login l = begin(null);
        stub.idToken = () -> { try { return validToken(l, "sub-A"); } catch (Exception e) { throw new IllegalStateException(e); } };
        stub.delayMillis = 3000;
        long started = System.nanoTime();
        MvcResult r = callback(l);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(2500));   // bounded, not 3 s
        assertFailedNoSession(r);
        assertThat(stub.exchanges.get()).isEqualTo(1);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_login_transaction WHERE consumed_at IS NOT NULL", Long.class)).isEqualTo(1);
    }

    @Test
    void aProviderResponsePastTheIssuanceDeadlineCannotIssueASession() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        Login l = begin(null);
        stub.idToken = () -> { try { return validToken(l, "sub-A"); } catch (Exception e) { throw new IllegalStateException(e); } };
        // The response arrives inside the HTTP timeout, but the (controlled) clock says the deadline after consumed_at has passed.
        stub.onExchange = () -> clock.advance(SessionStore.ISSUE_DEADLINE.plusMillis(1));
        assertFailedNoSession(callback(l));
        assertThat(stub.exchanges.get()).isEqualTo(1);
    }

    @Test
    void aProviderResponseExactlyAtTheDeadlineStillWorks() throws Exception {
        links.create(accountA, ISSUER, "sub-A", null);
        Login l = begin(null);
        stub.idToken = () -> { try { return validToken(l, "sub-A"); } catch (Exception e) { throw new IllegalStateException(e); } };
        stub.onExchange = () -> clock.advance(SessionStore.ISSUE_DEADLINE);
        assertThat(issuedSession(callback(l))).isTrue();
        assertThat(sessionRows()).isEqualTo(1);
    }

    @Test
    void theDeadlineIsLongerThanTheMaximumExchangeTimeoutAndTheSettingsEnforceThatMaximum() {
        assertThat(SessionStore.ISSUE_DEADLINE).isGreaterThan(HostedAuthSettings.MAX_EXCHANGE_TIMEOUT);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> new HostedAuthSettings(ISSUER, CLIENT_ID, CLIENT_SECRET,
                settings.redirectUri(), settings.authorizeEndpoint(), settings.tokenEndpoint(), new byte[32], Duration.ofSeconds(11), Duration.ofSeconds(60), new byte[32], "https://app.example.invalid", URI.create("https://idp.example.invalid/logout"), URI.create("https://app.example.invalid/signed-out")));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> new HostedAuthSettings("http://idp.example.invalid", CLIENT_ID,
                CLIENT_SECRET, settings.redirectUri(), settings.authorizeEndpoint(), settings.tokenEndpoint(), new byte[32], Duration.ofSeconds(5), Duration.ofSeconds(60), new byte[32], "https://app.example.invalid", URI.create("https://idp.example.invalid/logout"), URI.create("https://app.example.invalid/signed-out")));
    }
}
