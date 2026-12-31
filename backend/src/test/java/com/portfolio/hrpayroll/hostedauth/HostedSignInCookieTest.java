package com.portfolio.hrpayroll.hostedauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.portfolio.hrpayroll.employee.MeService;
import com.portfolio.hrpayroll.employee.MeView;
import com.portfolio.hrpayroll.identity.Role;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

/** The sign-in cookies, with the stores mocked (no database): what authenticates, and which answer writes which cookie. */
class HostedSignInCookieTest {
    static final byte[] KEY = IdTokenValidatorTest.SETTINGS.csrfKey();
    static final String ORIGIN = IdTokenValidatorTest.SETTINGS.appOrigin();
    static final String ISSUER = IdTokenValidatorTest.SETTINGS.issuer();
    static final UUID TX = UUID.fromString("00000000-0000-4000-8000-000000000001");

    @RestController
    static class Sessions extends HostedSessionEndpoints {
        Sessions(HostedSessions s, MeService me) { super(s, me, IdTokenValidatorTest.SETTINGS); }
    }

    @RestController
    static class Auth extends HostedAuthEndpoints {
        Auth(HostedLoginService s) { super(s); }
    }

    final SessionStore store = mock(SessionStore.class);
    final HostedSessions sessions = mock(HostedSessions.class);
    final HostedLoginService login = mock(HostedLoginService.class);
    final MeService me = mock(MeService.class);
    final MockMvc mvc = MockMvcBuilders.standaloneSetup(new Sessions(sessions, me), new Auth(login))
            .addFilters(new HostedSessionFilter(store, IdTokenValidatorTest.SETTINGS, new ObjectMapper())).build();
    final SessionStore.Resolved resolved = new SessionStore.Resolved(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), Role.EMPLOYEE, UUID.randomUUID());

    HostedSignInCookieTest() {
        when(me.forUser(any())).thenReturn(new MeView(resolved.userIdentityId(), resolved.role(), "Test", resolved.employeeId(), "E-1"));
    }

    static final String A = "a".repeat(43);
    static final String NEWER = "n".repeat(43);

    static Cookie marker(String value) {
        return new Cookie(SessionCookies.ATTEMPT, value);
    }

    static Cookie[] with(Cookie[] cookies, Cookie... more) {
        Cookie[] all = java.util.Arrays.copyOf(cookies, cookies.length + more.length);
        System.arraycopy(more, 0, all, cookies.length, more.length);
        return all;
    }

    static MockHttpServletRequestBuilder start(String attempt) {
        return get("/api/auth/hosted/login").header("Sec-Fetch-Site", "same-origin").param("attempt", attempt);
    }

    static Cookie secret(String value) {
        return new Cookie(SessionCookies.SECRET, value);
    }

    static Cookie proof(int i, String value) {
        return new Cookie(SessionCookies.PROOF_PREFIX + i, value);
    }

    static String hash(String secret, String proof) {
        return SessionStore.tokenHash(SessionCookies.binderFor(KEY, secret), A, proof);
    }

    /** The store has exactly one session, for this pair, and it is live. */
    void live(String secret, String proof) {
        String h = hash(secret, proof);
        when(store.newest(any())).thenAnswer(i -> i.<List<String>>getArgument(0).contains(h) ? Optional.of(h) : Optional.empty());
        when(store.resolveHash(h, ISSUER)).thenReturn(Optional.of(resolved));
    }

    MvcResult run(MockHttpServletRequestBuilder b, Cookie... cookies) throws Exception {
        return mvc.perform(cookies.length == 0 ? b : b.cookie(cookies)).andReturn();
    }

    /** With the marker the session was started under. */
    int me(Cookie... cookies) throws Exception {
        return rawMe(with(cookies, marker(A)));
    }

    int rawMe(Cookie... cookies) throws Exception {
        MvcResult r = run(get("/api/auth/me"), cookies);
        assertThat(setCookies(r)).as("/me writes no cookie").isEmpty();
        return r.getResponse().getStatus();
    }

    static List<String> setCookies(MvcResult r) {
        return r.getResponse().getHeaders(HttpHeaders.SET_COOKIE);
    }

    @Test
    void onlyOneSecretTogetherWithItsProofAuthenticates() throws Exception {
        live("s", "p");
        assertThat(me(secret("s"), proof(1, "p"))).isEqualTo(200);
        assertThat(me(secret("s"), proof(1, "old"), proof(2, "p"))).as("the matching one of several").isEqualTo(200);
        String binder = SessionCookies.binderFor(KEY, "s");
        for (Cookie[] attempt : new Cookie[][] {
                {secret("s")}, {proof(1, "p")}, {new Cookie(SessionCookies.BINDER, binder)},
                {new Cookie(SessionCookies.BINDER, binder), proof(1, "p")}, {secret("s"), proof(1, "chosen")},
                {secret("s"), proof(1, "s")}, {secret("other"), proof(1, "p")}, {secret(binder), proof(1, "p")},
                {secret("s"), secret("s"), proof(1, "p")}, {secret("s"), proof(1, "p"), proof(1, "q")}}) {
            assertThat(me(attempt)).as(java.util.Arrays.stream(attempt).map(c -> c.getName() + "=" + c.getValue()).toList().toString()).isEqualTo(401);
        }
    }

    @Test
    void theMarkerIsRequiredSingleAndTheOneTheSessionWasStartedUnder() throws Exception {
        live("s", "p");
        Cookie[] pair = {secret("s"), proof(1, "p")};
        assertThat(rawMe(with(pair, marker(A)))).isEqualTo(200);
        for (Cookie[] attempt : new Cookie[][] {
                pair, with(pair, marker(NEWER)), with(pair, marker("")), with(pair, marker("short")), with(pair, marker(A), marker(A)),
                with(pair, marker(A), marker(NEWER)), {marker(A)}, {secret("s"), marker(A)}, {proof(1, "p"), marker(A)}}) {
            assertThat(rawMe(attempt)).as(java.util.Arrays.stream(attempt).map(c -> c.getName() + "=" + c.getValue()).toList().toString()).isEqualTo(401);
        }
        verify(store, org.mockito.Mockito.times(1)).touch(any());
    }

    @Test
    void aStartNeedsTheClicksOwnMarkerInBothPlaces() throws Exception {
        live("s", "p");
        Object[][] given = {{"no cookie", new String[] {A}, new Cookie[] {}}, {"no parameter", new String[] {}, new Cookie[] {marker(A)}},
                {"a later click replaced the cookie", new String[] {A}, new Cookie[] {marker(NEWER)}},
                {"two cookies", new String[] {A}, new Cookie[] {marker(A), marker(A)}}, {"two parameters", new String[] {A, A}, new Cookie[] {marker(A)}},
                {"malformed", new String[] {"x"}, new Cookie[] {marker("x")}}};
        for (Object[] g : given) {
            var request = get("/api/auth/hosted/login").header("Sec-Fetch-Site", "same-origin");
            for (String v : (String[]) g[1]) request.param("attempt", v);
            MvcResult r = run(request, with(new Cookie[] {secret("s"), proof(1, "p")}, (Cookie[]) g[2]));
            assertThat(r.getResponse().getHeader(HttpHeaders.LOCATION)).as((String) g[0]).isEqualTo("/login");
            assertThat(setCookies(r)).as((String) g[0]).isEmpty();
        }
        verifyNoInteractions(login, sessions);
    }

    /**
     * G1c, both role orders: a sign-in is started (older click), the person clicks Sign in again (newer marker) and that request never
     * reaches the server, then the older sign-in's callback succeeds. The real login service and filter; the stores are stand-ins.
     */
    @Test
    void anOlderCallbackAfterANewerClickThatNeverArrivedDoesNotAuthenticate() throws Exception {
        for (Role role : new Role[] {Role.ADMIN, Role.EMPLOYEE}) {
            var transactions = mock(LoginTransactionStore.class);
            var issuing = mock(HostedSessions.class);
            var links = mock(IdentityLinkStore.class);
            var provider = mock(ProviderTokenClient.class);
            var validator = mock(IdTokenValidator.class);
            var real = new HostedLoginService(IdTokenValidatorTest.SETTINGS, transactions, issuing, links, provider, validator);
            var both = MockMvcBuilders.standaloneSetup(new Sessions(sessions, me), new Auth(real))
                    .addFilters(new HostedSessionFilter(store, IdTokenValidatorTest.SETTINGS, new ObjectMapper())).build();
            var who = new SessionStore.Resolved(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), role, null);
            when(me.forUser(who.userIdentityId())).thenReturn(new MeView(who.userIdentityId(), role, "Test", null, null));
            String state = "s".repeat(43) + "." + A;
            when(transactions.start(any(), any(), any())).thenAnswer(i -> new LoginTransactionStore.Started(TX, state, i.getArgument(1), "n-1"));

            MvcResult started = both.perform(start(A).cookie(marker(A))).andReturn();
            String s = started.getResponse().getCookie(SessionCookies.SECRET).getValue();
            String b = started.getResponse().getCookie(SessionCookies.BINDER).getValue();
            assertThat(b).isEqualTo(SessionCookies.binderFor(KEY, s));                  // cancellation stays keyed on the secret alone
            verify(transactions).start("/", b, A);

            when(transactions.consume(state, b)).thenReturn(Optional.of(new LoginTransactionStore.Consumed(TX, "n-1", "/home", null, null, java.time.Instant.EPOCH)));
            when(provider.exchange(any(), any())).thenReturn(new ProviderTokenClient.ProviderTokens("id", null, null));
            when(validator.validate(any(), any(), any())).thenReturn("subject");
            when(links.findActive(any(), any())).thenReturn(Optional.of(UUID.randomUUID()));
            when(issuing.signIn(any(), any(), any(), any())).thenAnswer(i -> {
                String h = SessionStore.tokenHash(i.getArgument(2), i.getArgument(3), "proof-" + role);
                // doAnswer: re-stubbing with when(...) would run the previous answer while stubbing.
                org.mockito.Mockito.doAnswer(n -> n.<List<String>>getArgument(0).contains(h) ? Optional.of(h) : Optional.empty()).when(store).newest(any());
                org.mockito.Mockito.doReturn(Optional.of(who)).when(store).resolveHash(h, ISSUER);
                return Optional.of(new HostedSessions.Issued("proof-" + role, who.sessionId(), null));
            });
            // The callback is cross-site: the browser sends the Lax binder only, never the Strict marker.
            MvcResult callback = both.perform(get("/api/auth/hosted/callback").param("code", "c").param("state", state)
                    .cookie(new Cookie(SessionCookies.BINDER, b))).andReturn();
            Cookie p = callback.getResponse().getCookie(SessionCookies.proofName(TX));

            assertThat(both.perform(get("/api/auth/me").cookie(secret(s), p, marker(A))).andReturn().getResponse().getStatus()).as("no newer click").isEqualTo(200);
            assertThat(both.perform(get("/api/auth/me").cookie(secret(s), p, marker(NEWER))).andReturn().getResponse().getStatus()).as("after it, %s", role).isEqualTo(401);
        }
    }

    /** A step-up in flight when a newer click replaces the marker, its start never arriving: the server still issues; the browser is refused. */
    @Test
    void aStepUpCompletingAfterANewerClickThatNeverArrivedIsRefusedByTheBrowserOnly() throws Exception {
        var transactions = mock(LoginTransactionStore.class);
        var issuing = mock(HostedSessions.class);
        var links = mock(IdentityLinkStore.class);
        var provider = mock(ProviderTokenClient.class);
        var validator = mock(IdTokenValidator.class);
        var tokens = new StepUpTokens(java.time.Clock.systemUTC());
        var real = new HostedLoginService(IdTokenValidatorTest.SETTINGS, transactions, issuing, links, provider, validator).withStepUp(tokens);
        var both = MockMvcBuilders.standaloneSetup(new Sessions(sessions, me), new Auth(real))
                .addFilters(new HostedSessionFilter(store, IdTokenValidatorTest.SETTINGS, new ObjectMapper())).build();
        var who = new SessionStore.Resolved(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), Role.EMPLOYEE, null);
        when(me.forUser(who.userIdentityId())).thenReturn(new MeView(who.userIdentityId(), Role.EMPLOYEE, "Test", null, null));
        UUID initiating = UUID.randomUUID();
        String b = SessionCookies.binderFor(KEY, "s");
        String state = "s".repeat(43) + "." + A;
        when(transactions.startStepUp(any(), any(), any(), any(), any()))
                .thenReturn(new LoginTransactionStore.Started(TX, state, b, "n-1"));

        real.startStepUp(who.userIdentityId(), initiating, "s", A);
        verify(transactions).startStepUp(HostedLoginService.STEP_UP_RETURN, who.userIdentityId(), initiating, b, A);

        when(transactions.consume(state, b)).thenReturn(Optional.of(new LoginTransactionStore.Consumed(TX, "n-1",
                HostedLoginService.STEP_UP_RETURN, who.userIdentityId(), initiating, java.time.Instant.EPOCH)));
        when(provider.exchange(any(), any())).thenReturn(new ProviderTokenClient.ProviderTokens("id", "refresh", "access"));
        when(validator.validate(any(), any(), any())).thenReturn("subject");
        UUID link = UUID.randomUUID();
        when(links.findActive(any(), any())).thenReturn(Optional.of(link));
        when(links.accountOf(link)).thenReturn(Optional.of(who.userIdentityId()));
        when(issuing.isLive(initiating, who.userIdentityId())).thenReturn(true);
        String h = SessionStore.tokenHash(b, A, "step-proof");
        when(issuing.signInStepUp(TX, link, b, A, initiating, who.userIdentityId()))
                .thenReturn(Optional.of(new HostedSessions.Issued("step-proof", who.sessionId(), null)));
        when(store.newest(any())).thenAnswer(n -> n.<List<String>>getArgument(0).contains(h) ? Optional.of(h) : Optional.empty());
        when(store.resolveHash(h, ISSUER)).thenReturn(Optional.of(who));

        MvcResult callback = both.perform(get("/api/auth/hosted/callback").param("code", "c").param("state", state)
                .cookie(new Cookie(SessionCookies.BINDER, b))).andReturn();
        Cookie p = callback.getResponse().getCookie(SessionCookies.proofName(TX));
        assertThat(p).as("the server issued the session").isNotNull();
        assertThat(tokens.ready(who.sessionId())).as("and holds the provider tokens").isTrue();

        assertThat(both.perform(get("/api/auth/me").cookie(secret("s"), p, marker(NEWER))).andReturn().getResponse().getStatus()).isEqualTo(401);
        assertThat(both.perform(get("/api/auth/me").cookie(secret("s"), p, marker(A))).andReturn().getResponse().getStatus())
                .as("positive control: nothing was revoked").isEqualTo(200);
    }

    @Test
    void aStateWithoutAMarkerIsRefusedBeforeAnythingIsConsumed() {
        var transactions = mock(LoginTransactionStore.class);
        var real = new HostedLoginService(IdTokenValidatorTest.SETTINGS, transactions, sessions, mock(IdentityLinkStore.class),
                mock(ProviderTokenClient.class), mock(IdTokenValidator.class));
        for (String state : new String[] {"s".repeat(43), "s".repeat(43) + ".", "s".repeat(43) + ".x", "." + A}) {
            assertThat(real.callback(List.of("c"), List.of(state), false, List.of("b"))).as(state).isInstanceOf(HostedLoginService.Failed.class);
        }
        verifyNoInteractions(transactions);
    }

    @Test
    void signOutStillEndsTheSignInWhenTheMarkerHasChangedOrIsGone() throws Exception {
        live("s", "p");
        for (Cookie[] c : new Cookie[][] {{secret("s"), proof(1, "p"), marker(NEWER)}, {secret("s"), proof(1, "p")}}) {
            assertThat(run(post("/api/auth/logout").header(HttpHeaders.ORIGIN, ORIGIN), c).getResponse().getStatus()).isEqualTo(401);
        }
        verify(sessions, org.mockito.Mockito.times(2)).signOut(SessionCookies.binderFor(KEY, "s"));
    }

    @Test
    void theEncodingOfBinderAndProofIsUnambiguous() {
        assertThat(SessionStore.tokenHash("ab", "c", "d")).isNotEqualTo(SessionStore.tokenHash("a", "bc", "d"))
                .isNotEqualTo(SessionStore.tokenHash("ab", "cd", "")).isNotEqualTo(SessionStore.tokenHash("ab", "", "cd"));
        assertThat(SessionStore.tokenHash("a", "b", "c")).isNotEqualTo(OpaqueValue.hash("a")).isNotEqualTo(OpaqueValue.hash("c"));
        byte[] otherKey = KEY.clone();
        otherKey[0] ^= 1;
        assertThat(SessionCookies.binderFor(KEY, "s")).hasSize(43).isNotEqualTo(SessionCookies.binderFor(otherKey, "s"));
    }

    @Test
    void aStartFromAnywhereButTheApplicationsOwnPageTouchesNothing() throws Exception {
        live("s", "p");
        for (String site : new String[] {null, "cross-site", "same-site", "none"}) {
            var request = get("/api/auth/hosted/login");
            if (site != null) request.header("Sec-Fetch-Site", site);
            MvcResult r = run(request, secret("s"), proof(1, "p"));
            assertThat(r.getResponse().getStatus()).isEqualTo(302);
            assertThat(r.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/login");
            assertThat(setCookies(r)).as(String.valueOf(site)).isEmpty();
        }
        verifyNoInteractions(login, sessions);
        verify(store, never()).touch(any());
    }

    @Test
    void aStartWritesTheSecretAndBinderAndExpiresThePresentedProofs() throws Exception {
        when(login.start(any(), any(), any())).thenReturn(new HostedLoginService.Started(URI.create("https://idp.example.invalid/authorize"), "new-secret", "new-binder"));
        MvcResult r = run(start(A), secret("old"), proof(1, "a"), proof(2, "b"), marker(A));
        verify(login).start(null, "old", A);
        List<String> cookies = setCookies(r);
        assertThat(cookies).hasSize(4);
        assertThat(cookies.get(0)).startsWith("__Host-hrp_session=new-secret;").contains("Max-Age=29400").contains("SameSite=Strict")
                .contains("Secure").contains("HttpOnly").contains("Path=/").doesNotContain("Domain");
        assertThat(cookies.get(1)).startsWith("__Host-hrp_tx=new-binder;").contains("Max-Age=600").contains("SameSite=Lax").contains("Secure").contains("HttpOnly");
        assertThat(cookies).noneMatch(c -> c.startsWith(SessionCookies.ATTEMPT));
        assertThat(cookies.subList(2, 4)).allSatisfy(c -> assertThat(c).startsWith(SessionCookies.PROOF_PREFIX).contains("=;").contains("Max-Age=0"));
        verify(store, never()).touch(any());
    }

    @Test
    void manyLeftoverProofsAreExpiredWithinTheResponseHeaderLimit() throws Exception {
        String authorize = "https://pool-domain.auth.ap-southeast-5.amazoncognito.com/oauth2/authorize?response_type=code&scope=openid&client_id="
                + "c".repeat(26) + "&redirect_uri=" + "u".repeat(90) + "&state=" + OpaqueValue.generate() + "&nonce=" + OpaqueValue.generate()
                + "&code_challenge=" + OpaqueValue.generate() + "&code_challenge_method=S256&prompt=login";
        when(login.start(any(), any(), any())).thenReturn(new HostedLoginService.Started(URI.create(authorize), OpaqueValue.generate(), OpaqueValue.generate()));
        Cookie[] cookies = new Cookie[60];
        for (int i = 0; i < 60; i++) cookies[i] = new Cookie(SessionCookies.proofName(UUID.randomUUID()), OpaqueValue.generate());
        MvcResult r = run(start(A), with(cookies, marker(A)));
        assertThat(setCookies(r)).hasSize(2 + SessionCookies.MAX_EXPIRED);
        int bytes = r.getResponse().getHeaderNames().stream()
                .flatMap(n -> r.getResponse().getHeaders(n).stream().map(v -> n + ": " + v + "\r\n")).mapToInt(String::length).sum();
        assertThat(bytes).isLessThan(3584);
    }

    @Test
    void aCallbackWritesOnlyAProofAndAFailureWritesNothing() throws Exception {
        var callback = get("/api/auth/hosted/callback").param("code", "c").param("state", "s");
        Cookie binder = new Cookie(SessionCookies.BINDER, "b");
        when(login.callback(any(), any(), anyBoolean(), any())).thenReturn(new HostedLoginService.SignedIn(TX, "proof-value", "/home", null));
        List<String> ordinary = setCookies(run(callback, binder));
        assertThat(ordinary).singleElement().asString().startsWith("__Host-hrp_p_00000000000040008000000000000001=proof-value;")
                .contains("Max-Age=28800").contains("SameSite=Strict").contains("Secure").contains("HttpOnly").contains("Path=/");

        UUID replaced = UUID.fromString("00000000-0000-4000-8000-000000000002");
        when(login.callback(any(), any(), anyBoolean(), any())).thenReturn(new HostedLoginService.SignedIn(TX, "proof-value", "/account/email", replaced));
        List<String> stepUp = setCookies(run(callback, binder));
        assertThat(stepUp).hasSize(2);
        assertThat(stepUp.get(1)).startsWith(SessionCookies.proofName(replaced) + "=;").contains("Max-Age=0");

        for (HostedLoginService.Outcome outcome : List.of(new HostedLoginService.Failed(), new HostedLoginService.NotAuthorized())) {
            when(login.callback(any(), any(), anyBoolean(), any())).thenReturn(outcome);
            assertThat(setCookies(run(callback, binder, secret("s")))).isEmpty();
        }
    }

    @Test
    void aSignOutEndsTheSignInTheSecretNamesAndNeverRewritesIt() throws Exception {
        live("s", "p");
        var logout = post("/api/auth/logout").header(HttpHeaders.ORIGIN, ORIGIN);
        String binder = SessionCookies.binderFor(KEY, "s");

        MvcResult noSession = run(logout, secret("s"), proof(1, "dead"));
        assertThat(noSession.getResponse().getStatus()).isEqualTo(401);
        verify(sessions).signOut(binder);
        assertThat(setCookies(noSession)).singleElement().asString().startsWith(SessionCookies.PROOF_PREFIX + "1=;").contains("Max-Age=0");

        MvcResult nothing = run(post("/api/auth/logout").header(HttpHeaders.ORIGIN, ORIGIN));   // a fresh builder: cookie() accumulates
        assertThat(nothing.getResponse().getStatus()).isEqualTo(401);
        assertThat(setCookies(nothing)).isEmpty();

        assertThat(run(post("/api/auth/logout").header(HttpHeaders.ORIGIN, "https://evil.example.invalid"), secret("x")).getResponse().getStatus()).isEqualTo(403);
        verify(sessions, never()).signOut(SessionCookies.binderFor(KEY, "x"));
    }

    @Test
    void theExpectedAccountIsCheckedBeforeTheCsrfTokenAndActivity() throws Exception {
        live("s", "p");
        for (String account : new String[] {null, UUID.randomUUID().toString()}) {
            var write = post("/api/auth/logout").header(HttpHeaders.ORIGIN, ORIGIN);
            if (account != null) write.header(HostedSessionFilter.EXPECTED_ACCOUNT_HEADER, account);
            MvcResult r = run(write, secret("s"), proof(1, "p"), marker(A));                  // no CSRF token either: the account is what is refused
            assertThat(r.getResponse().getStatus()).isEqualTo(409);
            assertThat(r.getResponse().getContentAsString()).contains(HostedSessionFilter.ACCOUNT_CHANGED_PROBLEM_TYPE);
            assertThat(setCookies(r)).isEmpty();
        }
        verify(store, never()).touch(any());
        MvcResult noToken = run(post("/api/auth/logout").header(HttpHeaders.ORIGIN, ORIGIN)
                .header(HostedSessionFilter.EXPECTED_ACCOUNT_HEADER, resolved.userIdentityId().toString()), secret("s"), proof(1, "p"), marker(A));
        assertThat(noToken.getResponse().getStatus()).isEqualTo(403);
        verifyNoInteractions(sessions);
    }

    @Test
    void deadRowsOutliveEveryCookieThatNamesThem() {
        assertThat(HostedAuthCleanup.RETENTION).isGreaterThan(SessionCookies.SECRET_LIFETIME);
    }
}
