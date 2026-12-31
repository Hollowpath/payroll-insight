package com.portfolio.hrpayroll.hostedauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.employee.MeService;
import com.portfolio.hrpayroll.employee.MeView;
import com.portfolio.hrpayroll.identity.Role;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

/**
 * The session cookie family, with the stores mocked (no database): which cookie counts, which may be expired, what markers are
 * believed and how a sign-out's marker is stamped. A response must never delete a cookie that could still be current.
 */
class HostedCookieRetentionTest {
    static final byte[] KEY = IdTokenValidatorTest.SETTINGS.csrfKey();
    static final String ORIGIN = IdTokenValidatorTest.SETTINGS.appOrigin();
    static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");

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

    HostedCookieRetentionTest() {
        when(store.now()).thenReturn(NOW);
        when(me.forUser(any())).thenReturn(new MeView(resolved.userIdentityId(), resolved.role(), "Test", resolved.employeeId(), "E-1"));
    }

    static String name(int i) {
        return String.format("%s%016d", SessionCookies.PREFIX, i);
    }

    static Cookie cookie(int i, String value) {
        return new Cookie(name(i), value);
    }

    /** The store knows these values, listed newest first, each started a second before the one before it. */
    void known(String... newestFirst) {
        List<SessionStore.Ranked> ranked = new ArrayList<>();
        for (int i = 0; i < newestFirst.length; i++) ranked.add(new SessionStore.Ranked(OpaqueValue.hash(newestFirst[i]), NOW.minusSeconds(100 + i), resolved.sessionId(), resolved.userIdentityId(), resolved.identityLinkId()));
        when(store.rank(anyList())).thenReturn(ranked);
    }

    void live(String value) {
        when(store.resolve(value, IdTokenValidatorTest.SETTINGS.issuer())).thenReturn(Optional.of(resolved));
    }

    static List<String> setCookies(MvcResult r) {
        return r.getResponse().getHeaders(HttpHeaders.SET_COOKIE);
    }

    static List<String> expiredNames(MvcResult r) {
        return setCookies(r).stream().filter(c -> c.contains("Max-Age=0")).map(c -> c.substring(0, c.indexOf('='))).toList();
    }

    static Instant markerTime(MvcResult r) {
        String c = setCookies(r).get(0);
        return SessionCookies.markerTime(KEY, c.substring(c.indexOf('=') + 1, c.indexOf(';')));
    }

    MvcResult run(MockHttpServletRequestBuilder b, Cookie... cookies) throws Exception {
        return run(mvc, b, cookies);
    }

    static MvcResult run(MockMvc mvc, MockHttpServletRequestBuilder b, Cookie... cookies) throws Exception {
        return mvc.perform(cookies.length == 0 ? b : b.cookie(cookies)).andReturn();
    }

    @Test
    void meExpiresOnlyVerifiedCookiesStrictlyOlderThanTheNewestEvenWhenItIsDead() throws Exception {
        known("newest-dead", "older");                                  // nothing resolves: the newest is dead
        MvcResult r = run(get("/api/auth/me"), cookie(1, "older"), cookie(2, "newest-dead"), cookie(3, "unknown"), cookie(4, "m1.1.forged"),
                new Cookie("__Host-hrp_session", "older"), new Cookie(SessionCookies.PREFIX + "short", "older"));
        assertThat(r.getResponse().getStatus()).isEqualTo(401);
        assertThat(expiredNames(r)).containsExactly(name(1));
        verify(store, never()).resolve("older", IdTokenValidatorTest.SETTINGS.issuer());     // no fallback
        for (String path : List.of("/api/auth/session", "/api/auth/hosted/provider-logout")) {
            assertThat(expiredNames(run(get(path), cookie(1, "older"), cookie(2, "newest-dead")))).as(path).isEmpty();
        }
    }

    @Test
    void aMarkerOutranksSignInsStartedUpToItsTimeAndIsNeverItselfTheOnePruned() throws Exception {
        known("live");
        live("live");
        String newer = SessionCookies.markerValue(KEY, NOW);
        MvcResult shadowed = run(get("/api/auth/me"), cookie(1, "live"), cookie(2, newer));
        assertThat(shadowed.getResponse().getStatus()).isEqualTo(401);
        assertThat(expiredNames(shadowed)).containsExactly(name(1));
        String sameTime = SessionCookies.markerValue(KEY, NOW.minusSeconds(100));
        assertThat(run(get("/api/auth/me"), cookie(1, "live"), cookie(2, sameTime)).getResponse().getStatus()).isEqualTo(401);
        String older = SessionCookies.markerValue(KEY, NOW.minusSeconds(101));
        MvcResult stands = run(get("/api/auth/session"), cookie(1, "live"), cookie(2, older));
        assertThat(expiredNames(stands)).isEmpty();
        assertThat(expiredNames(run(get("/api/auth/me"), cookie(1, "live"), cookie(2, older)))).containsExactly(name(2));
    }

    @Test
    void aForgedOrFutureMarkerIsNeitherBelievedNorDeleted() throws Exception {
        known("live");
        live("live");
        String genuine = SessionCookies.markerValue(KEY, NOW);
        String forged = SessionCookies.markerValue(new byte[] {1}, NOW);
        String moved = genuine.replace("m1.", "m1.9");                                          // another time under the old signature
        String future = SessionCookies.markerValue(KEY, NOW.plus(SessionCookies.MARKER_SKEW).plusSeconds(1));
        for (String bad : List.of(forged, moved, future)) {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.setCookies(cookie(1, "live"), cookie(2, bad));
            SessionCookies.Selection s = SessionCookies.select(request, store, KEY);
            assertThat(s.newest()).isEqualTo("live");
            assertThat(s.older()).isEmpty();
        }
        assertThat(SessionCookies.markerTime(KEY, genuine)).isEqualTo(NOW);
        assertThat(genuine).doesNotContain(CsrfTokens.forSession(KEY, resolved.sessionId()));
    }

    @Test
    void aRepeatedNameIsAnonymousAndPrunesNothing() throws Exception {
        known("live", "older");
        live("live");
        MvcResult r = run(get("/api/auth/me"), cookie(1, "live"), cookie(1, "older"), cookie(2, "older"));
        assertThat(r.getResponse().getStatus()).isEqualTo(401);
        assertThat(setCookies(r)).isEmpty();
    }

    @Test
    void manyCookiesAreDrainedOldestFirstAFewAtATime() throws Exception {
        String[] values = new String[100];
        Cookie[] cookies = new Cookie[100];
        for (int i = 0; i < 100; i++) {
            values[i] = "v" + i;                                        // v0 is the newest
            cookies[i] = cookie(i, values[i]);
        }
        known(values);
        MvcResult r = run(get("/api/auth/me"), cookies);
        assertThat(expiredNames(r)).hasSize(SessionCookies.MAX_PRUNED).startsWith(name(99), name(98)).doesNotContain(name(0));
        assertThat(setCookies(r).stream().mapToInt(String::length).sum()).isLessThan(4096);
    }

    @Test
    void theExpectedAccountIsCheckedBeforeTheCsrfTokenAndActivity() throws Exception {
        known("live");
        live("live");
        for (String account : new String[] {null, UUID.randomUUID().toString()}) {
            var write = post("/api/auth/logout").header(HttpHeaders.ORIGIN, ORIGIN);
            if (account != null) write.header(HostedSessionFilter.EXPECTED_ACCOUNT_HEADER, account);
            MvcResult r = run(write, cookie(1, "live"));                  // no CSRF token either: the account is what is refused
            assertThat(r.getResponse().getStatus()).isEqualTo(409);
            assertThat(r.getResponse().getContentAsString()).contains(HostedSessionFilter.ACCOUNT_CHANGED_PROBLEM_TYPE);
            assertThat(setCookies(r)).isEmpty();
        }
        verify(store, never()).touch(any());
        verify(sessions, never()).signOut(anyList(), any());
        MvcResult noToken = run(post("/api/auth/logout").header(HttpHeaders.ORIGIN, ORIGIN)
                .header(HostedSessionFilter.EXPECTED_ACCOUNT_HEADER, resolved.userIdentityId().toString()), cookie(1, "live"));
        assertThat(noToken.getResponse().getStatus()).isEqualTo(403);
    }

    @Test
    void aSignOutWithoutASessionStampsItsMarkerFromWhatItPresentedNeverFromTheClock() throws Exception {
        MockMvc real = MockMvcBuilders.standaloneSetup(new Sessions(new HostedSessions(store, mock(AuditService.class),
                new TransactionTemplate(mock(PlatformTransactionManager.class)), "issuer"), me))
                .addFilters(new HostedSessionFilter(store, IdTokenValidatorTest.SETTINGS, new ObjectMapper())).build();
        var logout = post("/api/auth/logout").header(HttpHeaders.ORIGIN, ORIGIN)
                .header(HostedSessionFilter.EXPECTED_ACCOUNT_HEADER, resolved.userIdentityId().toString());
        assertThat(setCookies(run(real, logout))).as("nothing presented").isEmpty();
        assertThat(setCookies(run(real, logout, cookie(1, "unknown")))).as("nothing recognised").isEmpty();

        known("dead");
        MvcResult stale = run(real, logout, cookie(1, "dead"));
        assertThat(stale.getResponse().getStatus()).isEqualTo(401);
        assertThat(setCookies(stale)).hasSize(1);
        assertThat(markerTime(stale)).isEqualTo(NOW.minusSeconds(100));

        when(store.startedAtForBinder("binder")).thenReturn(Optional.of(NOW.minusSeconds(5)));      // a sign-in still exchanging its code
        MvcResult inFlight = run(real, logout, cookie(1, "dead"), new Cookie(HostedAuthEndpoints.BINDER_COOKIE, "binder"));
        assertThat(markerTime(inFlight)).isEqualTo(NOW.minusSeconds(5));
    }

    @Test
    void aSignOutWithoutASessionRevokesOnlyWithAPresentedSessionsCsrfTokenAndTheRightAccount() throws Exception {
        UUID account = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        when(sessions.newestAccount(any(), any())).thenReturn(account);
        when(sessions.known(anyList())).thenReturn(List.of(new SessionStore.Ranked(OpaqueValue.hash("dead"), NOW, sessionId, account, UUID.randomUUID())));
        String token = CsrfTokens.forSession(KEY, sessionId);

        MvcResult other = run(post("/api/auth/logout").header(HttpHeaders.ORIGIN, ORIGIN).header(HostedSessionFilter.CSRF_HEADER, token), cookie(1, "dead"));
        assertThat(other.getResponse().getStatus()).isEqualTo(409);
        assertThat(run(post("/api/auth/logout").header(HttpHeaders.ORIGIN, ORIGIN).header(HostedSessionFilter.EXPECTED_ACCOUNT_HEADER, account.toString()),
                cookie(1, "dead")).getResponse().getStatus()).as("no token").isEqualTo(401);
        verify(sessions, never()).signOut(anyList(), any());

        assertThat(run(post("/api/auth/logout").header(HttpHeaders.ORIGIN, ORIGIN).header(HostedSessionFilter.EXPECTED_ACCOUNT_HEADER, account.toString())
                .header(HostedSessionFilter.CSRF_HEADER, token), cookie(1, "dead")).getResponse().getStatus()).isEqualTo(401);
        verify(sessions).signOut(List.of("dead"), null);
    }

    @Test
    void aSignOutDeletesNothingAndRevokesWhatWasPresented() throws Exception {
        known("live", "older");
        live("live");
        MvcResult r = run(post("/api/auth/logout").header(HttpHeaders.ORIGIN, ORIGIN)
                        .header(HostedSessionFilter.EXPECTED_ACCOUNT_HEADER, resolved.userIdentityId().toString())
                        .header(HostedSessionFilter.CSRF_HEADER, CsrfTokens.forSession(KEY, resolved.sessionId())),
                cookie(1, "live"), cookie(2, "older"), new Cookie(HostedAuthEndpoints.BINDER_COOKIE, "binder"));
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        assertThat(expiredNames(r)).isEmpty();
        verify(sessions).signOut(List.of("live", "older"), "binder");
    }

    @Test
    void aCallbackSetsOnlyANewSessionCookieOrAMarkerForAnAbandonedSignIn() throws Exception {
        var callback = get("/api/auth/hosted/callback").param("code", "c").param("state", "s");
        Cookie binder = new Cookie(HostedAuthEndpoints.BINDER_COOKIE, "old-binder");
        when(login.callback(any(), any(), anyBoolean(), any())).thenReturn(new HostedLoginService.SignedIn("new-session", "/home"));
        List<String> first = setCookies(run(callback, binder));
        List<String> second = setCookies(run(callback, binder));
        assertThat(first).hasSize(1);
        assertThat(first.get(0)).startsWith(SessionCookies.PREFIX).contains("=new-session;").contains("Max-Age=28800").contains("SameSite=Strict")
                .contains("Secure").contains("HttpOnly");
        assertThat(second.get(0).substring(0, 35)).as("a name of its own each time").isNotEqualTo(first.get(0).substring(0, 35));

        when(login.marker(any())).thenAnswer(i -> SessionCookies.marker(KEY, i.getArgument(0)));
        for (HostedLoginService.Outcome abandoned : List.of(new HostedLoginService.Failed(NOW), new HostedLoginService.NotAuthorized(NOW))) {
            when(login.callback(any(), any(), anyBoolean(), any())).thenReturn(abandoned);
            MvcResult r = run(callback, binder);
            assertThat(setCookies(r)).hasSize(1);
            assertThat(markerTime(r)).isEqualTo(NOW);
        }
        for (HostedLoginService.Outcome unknown : List.of(new HostedLoginService.Failed(), new HostedLoginService.NotAuthorized())) {
            when(login.callback(any(), any(), anyBoolean(), any())).thenReturn(unknown);
            assertThat(setCookies(run(callback, binder))).isEmpty();
        }
    }

    @Test
    void deadRowsOutliveEveryCookieThatNamesThem() {
        assertThat(HostedAuthCleanup.RETENTION).isGreaterThan(SessionStore.ABSOLUTE);
    }
}
