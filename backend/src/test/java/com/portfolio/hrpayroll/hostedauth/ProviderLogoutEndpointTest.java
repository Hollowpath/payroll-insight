package com.portfolio.hrpayroll.hostedauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.portfolio.hrpayroll.employee.MeService;
import com.portfolio.hrpayroll.identity.Role;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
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

/** GET /api/auth/hosted/provider-logout behind the real session filter, with the session store mocked (no database). */
class ProviderLogoutEndpointTest {
    static final String PATH = "/api/auth/hosted/provider-logout";

    @RestController
    static class Endpoints extends HostedSessionEndpoints {
        Endpoints(HostedSessions sessions, MeService me, HostedAuthSettings settings) { super(sessions, me, settings); }
    }

    final SessionStore store = mock(SessionStore.class);
    final HostedSessions sessions = mock(HostedSessions.class);
    final MockMvc mvc = MockMvcBuilders.standaloneSetup(new Endpoints(sessions, mock(MeService.class), IdTokenValidatorTest.SETTINGS))
            .addFilters(new HostedSessionFilter(store, IdTokenValidatorTest.SETTINGS, new ObjectMapper())).build();

    @Test
    void withoutALiveSessionItGivesOnlyTheConfiguredUrlWhateverTheCallerSends() throws Exception {
        when(store.resolve(any(), any())).thenReturn(Optional.empty());
        MvcResult r = mvc.perform(get(PATH).cookie(new Cookie(SessionCookies.PREFIX + "0000000000000000", "stale"))
                .param("logout_uri", "https://evil.example.invalid/").param("client_id", "attacker")).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        assertThat(r.getResponse().getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(new ObjectMapper().readTree(r.getResponse().getContentAsString()).get("logoutUrl").asText())
                .isEqualTo(IdTokenValidatorTest.SETTINGS.logoutUrl());
        assertThat(r.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).as("a stale cookie is ignored, not deleted").isEmpty();
        assertThat(mvc.perform(get(PATH)).andReturn().getResponse().getStatus()).as("no cookie at all").isEqualTo(200);
    }

    @Test
    void onlyTheApplicationsOwnPageGetsAMarkerSoACrossSiteLinkSignsNobodyOut() throws Exception {
        when(sessions.signOutMarker(any(), any())).thenReturn(Optional.of(SessionCookies.marker(IdTokenValidatorTest.SETTINGS.csrfKey(), Instant.parse("2026-12-01T10:00:00Z"))));
        for (String site : new String[] {null, "cross-site", "same-site", "none"}) {
            var request = get(PATH);
            if (site != null) request.header("Sec-Fetch-Site", site);
            MvcResult r = mvc.perform(request).andReturn();
            assertThat(r.getResponse().getStatus()).isEqualTo(200);
            assertThat(r.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).as(String.valueOf(site)).isEmpty();
        }
        assertThat(mvc.perform(get(PATH).header("Sec-Fetch-Site", "same-origin")).andReturn().getResponse().getHeaders(HttpHeaders.SET_COOKIE))
                .singleElement().asString().contains("=m1.");
    }

    @Test
    void withALiveSessionItAnswers409WithoutAUrlAndWithoutRecordingActivity() throws Exception {
        SessionStore.Resolved resolved = new SessionStore.Resolved(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), Role.EMPLOYEE, UUID.randomUUID());
        when(store.resolve(any(), any())).thenReturn(Optional.of(resolved));
        when(store.rank(any())).thenReturn(List.of(new SessionStore.Ranked(OpaqueValue.hash("live"), Instant.parse("2026-12-01T10:00:00Z"))));

        MvcResult r = mvc.perform(get(PATH).cookie(new Cookie(SessionCookies.PREFIX + "0000000000000000", "live"))).andReturn();

        assertThat(r.getResponse().getStatus()).isEqualTo(409);
        assertThat(r.getResponse().getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(r.getResponse().getContentType()).startsWith("application/problem+json");
        assertThat(r.getResponse().getContentAsString()).contains(HostedSessionEndpoints.SESSION_LIVE_PROBLEM_TYPE).doesNotContain("logoutUrl")
                .doesNotContain("idp.example.invalid");
        assertThat(r.getResponse().getHeader(HttpHeaders.SET_COOKIE)).isNull();
        verify(store, never()).touch(any());
        verifyNoInteractions(sessions);
    }
}
