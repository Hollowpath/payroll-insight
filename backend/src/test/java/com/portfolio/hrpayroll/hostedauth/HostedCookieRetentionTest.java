package com.portfolio.hrpayroll.hostedauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.portfolio.hrpayroll.employee.MeService;
import com.portfolio.hrpayroll.identity.Role;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

/**
 * Browsers apply Set-Cookie by name, whatever value they hold by then, so a late answer to an old request must never delete a
 * cookie: it could be a newer session's or a newer login's. No database: the stores and services are mocked.
 */
class HostedCookieRetentionTest {
    @RestController
    static class Sessions extends HostedSessionEndpoints {
        Sessions(HostedSessions sessions) { super(sessions, mock(MeService.class), IdTokenValidatorTest.SETTINGS); }
    }

    @RestController
    static class Auth extends HostedAuthEndpoints {
        Auth(HostedLoginService service) { super(service); }
    }

    final SessionStore store = mock(SessionStore.class);
    final HostedSessions sessions = mock(HostedSessions.class);
    final HostedLoginService login = mock(HostedLoginService.class);
    final MockMvc mvc = MockMvcBuilders.standaloneSetup(new Sessions(sessions))
            .addFilters(new HostedSessionFilter(store, IdTokenValidatorTest.SETTINGS, new ObjectMapper())).build();
    final MockMvc auth = MockMvcBuilders.standaloneSetup(new Auth(login)).build();

    static List<String> setCookies(MvcResult r) {
        return r.getResponse().getHeaders(HttpHeaders.SET_COOKIE);
    }

    static Cookie sessionCookie(String value) {
        return new Cookie(HostedAuthEndpoints.SESSION_COOKIE, value);
    }

    @Test
    void aSuccessfulLogoutRevokesAndReturnsTheProviderUrlWithoutTouchingAnyCookie() throws Exception {
        UUID sessionId = UUID.randomUUID();
        SessionStore.Resolved resolved = new SessionStore.Resolved(sessionId, UUID.randomUUID(), UUID.randomUUID(), Role.EMPLOYEE, UUID.randomUUID());
        when(store.resolve(any(), any())).thenReturn(Optional.of(resolved));

        MvcResult r = mvc.perform(post("/api/auth/logout").cookie(sessionCookie("live"))
                .header(HttpHeaders.ORIGIN, IdTokenValidatorTest.SETTINGS.appOrigin())
                .header(HostedSessionFilter.CSRF_HEADER, CsrfTokens.forSession(IdTokenValidatorTest.SETTINGS.csrfKey(), sessionId))).andReturn();

        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        assertThat(new ObjectMapper().readTree(r.getResponse().getContentAsString()).get("logoutUrl").asText())
                .isEqualTo(IdTokenValidatorTest.SETTINGS.logoutUrl());
        assertThat(setCookies(r)).isEmpty();
        verify(sessions).signOut("live", resolved);
    }

    @Test
    void aStaleSessionCookieIsRefusedWithoutDeletingIt() throws Exception {
        when(store.resolve(any(), any())).thenReturn(Optional.empty());

        MvcResult r = mvc.perform(get("/api/auth/me").cookie(sessionCookie("stale"))).andReturn();

        assertThat(r.getResponse().getStatus()).isEqualTo(401);
        assertThat(setCookies(r)).isEmpty();
    }

    @Test
    void aFailedOrRefusedCallbackSendsNoCookie() throws Exception {
        for (HostedLoginService.Outcome outcome : List.of(new HostedLoginService.Failed(), new HostedLoginService.NotAuthorized())) {
            when(login.callback(any(), any(), anyBoolean(), any())).thenReturn(outcome);
            assertThat(setCookies(auth.perform(get("/api/auth/hosted/callback")).andReturn())).as(outcome.toString()).isEmpty();
        }
        when(login.callback(any(), any(), anyBoolean(), any())).thenThrow(new IllegalStateException("synthetic"));
        assertThat(setCookies(auth.perform(get("/api/auth/hosted/callback")).andReturn())).as("an exception").isEmpty();
    }

    @Test
    void aSuccessfulCallbackSetsOnlyTheSessionAndCsrfCookies() throws Exception {
        when(login.callback(any(), any(), anyBoolean(), any())).thenReturn(new HostedLoginService.SignedIn("new-session", "new-csrf", "/home"));

        List<String> cookies = setCookies(auth.perform(get("/api/auth/hosted/callback")).andReturn());

        assertThat(cookies).hasSize(2);
        assertThat(cookies.get(0)).startsWith(HostedAuthEndpoints.SESSION_COOKIE + "=new-session;")
                .contains("Path=/", "Secure", "HttpOnly", "SameSite=Strict", "Max-Age=28800");
        assertThat(cookies.get(1)).startsWith(HostedAuthEndpoints.CSRF_COOKIE + "=new-csrf;")
                .contains("Path=/", "Secure", "SameSite=Strict", "Max-Age=28800").doesNotContain("HttpOnly");
    }
}
