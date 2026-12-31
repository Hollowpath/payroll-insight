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

    static Cookie secret(String value) {
        return new Cookie(SessionCookies.SECRET, value);
    }

    static Cookie proof(int i, String value) {
        return new Cookie(SessionCookies.PROOF_PREFIX + i, value);
    }

    static String hash(String secret, String proof) {
        return SessionStore.tokenHash(SessionCookies.binderFor(KEY, secret), proof);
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

    int me(Cookie... cookies) throws Exception {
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
    void theEncodingOfBinderAndProofIsUnambiguous() {
        assertThat(SessionStore.tokenHash("ab", "c")).isNotEqualTo(SessionStore.tokenHash("a", "bc"));
        assertThat(SessionStore.tokenHash("a", "b")).isNotEqualTo(OpaqueValue.hash("a")).isNotEqualTo(OpaqueValue.hash("b"));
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
        when(login.start(any(), any())).thenReturn(new HostedLoginService.Started(URI.create("https://idp.example.invalid/authorize"), "new-secret", "new-binder"));
        MvcResult r = run(get("/api/auth/hosted/login").header("Sec-Fetch-Site", "same-origin"), secret("old"), proof(1, "a"), proof(2, "b"));
        verify(login).start(null, "old");
        List<String> cookies = setCookies(r);
        assertThat(cookies).hasSize(4);
        assertThat(cookies.get(0)).startsWith("__Host-hrp_session=new-secret;").contains("Max-Age=29400").contains("SameSite=Strict")
                .contains("Secure").contains("HttpOnly").contains("Path=/").doesNotContain("Domain");
        assertThat(cookies.get(1)).startsWith("__Host-hrp_tx=new-binder;").contains("Max-Age=600").contains("SameSite=Lax").contains("Secure").contains("HttpOnly");
        assertThat(cookies.subList(2, 4)).allSatisfy(c -> assertThat(c).startsWith(SessionCookies.PROOF_PREFIX).contains("=;").contains("Max-Age=0"));
        verify(store, never()).touch(any());
    }

    @Test
    void manyLeftoverProofsAreExpiredWithinTheResponseHeaderLimit() throws Exception {
        String authorize = "https://pool-domain.auth.ap-southeast-5.amazoncognito.com/oauth2/authorize?response_type=code&scope=openid&client_id="
                + "c".repeat(26) + "&redirect_uri=" + "u".repeat(90) + "&state=" + OpaqueValue.generate() + "&nonce=" + OpaqueValue.generate()
                + "&code_challenge=" + OpaqueValue.generate() + "&code_challenge_method=S256&prompt=login";
        when(login.start(any(), any())).thenReturn(new HostedLoginService.Started(URI.create(authorize), OpaqueValue.generate(), OpaqueValue.generate()));
        Cookie[] cookies = new Cookie[60];
        for (int i = 0; i < 60; i++) cookies[i] = new Cookie(SessionCookies.proofName(UUID.randomUUID()), OpaqueValue.generate());
        MvcResult r = run(get("/api/auth/hosted/login").header("Sec-Fetch-Site", "same-origin"), cookies);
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
            MvcResult r = run(write, secret("s"), proof(1, "p"));                  // no CSRF token either: the account is what is refused
            assertThat(r.getResponse().getStatus()).isEqualTo(409);
            assertThat(r.getResponse().getContentAsString()).contains(HostedSessionFilter.ACCOUNT_CHANGED_PROBLEM_TYPE);
            assertThat(setCookies(r)).isEmpty();
        }
        verify(store, never()).touch(any());
        MvcResult noToken = run(post("/api/auth/logout").header(HttpHeaders.ORIGIN, ORIGIN)
                .header(HostedSessionFilter.EXPECTED_ACCOUNT_HEADER, resolved.userIdentityId().toString()), secret("s"), proof(1, "p"));
        assertThat(noToken.getResponse().getStatus()).isEqualTo(403);
        verifyNoInteractions(sessions);
    }

    @Test
    void deadRowsOutliveEveryCookieThatNamesThem() {
        assertThat(HostedAuthCleanup.RETENTION).isGreaterThan(SessionCookies.SECRET_LIFETIME);
    }
}
