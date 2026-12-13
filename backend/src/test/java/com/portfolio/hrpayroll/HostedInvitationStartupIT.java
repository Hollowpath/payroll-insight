package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.hostedauth.CognitoInvitationProvider;
import com.portfolio.hrpayroll.hostedauth.EmployeeAccessService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * The real hosted startup path with the invitation settings: off by default (no provider bean, no AWS client), and when on, only for the
 * pool that is the configured issuer. No AWS call is made: building the SDK client needs no network, and nothing sends.
 */
class HostedInvitationStartupIT {
    static final String POOL_ISSUER = "https://cognito-idp.ap-southeast-1.amazonaws.com/ap-southeast-1_Synthetic1";

    @BeforeEach @AfterEach void clean() { HostedTestSupport.cleanDatabase(); }

    private static Map<String, String> settings() {
        Map<String, String> m = new LinkedHashMap<>(HostedTestSupport.settings(null));
        m.put("app.hosted.issuer", POOL_ISSUER);
        m.put("app.hosted.discovery-uri", POOL_ISSUER + "/.well-known/openid-configuration");
        m.put("app.hosted.jwks-uri", POOL_ISSUER + "/.well-known/jwks.json");
        return m;
    }

    @Test
    void invitationsAreOffByDefaultAndNoProviderIsBuilt() {
        try (ConfigurableApplicationContext app = HostedTestSupport.startServer(List.of("hosted"), settings(), HostedTestSupport.LoopbackStubPolicy.class)) {
            assertThat(app.getBeansOfType(CognitoInvitationProvider.class)).isEmpty();
            assertThat(app.getBean(EmployeeAccessService.class)).isNotNull();       // state and revoke still work with invitations off
        }
    }

    @Test
    void invitationsOnForThePoolBehindTheIssuerBuildsTheProvider() {
        Map<String, String> m = settings();
        m.put("app.hosted.invitations.enabled", "true");
        m.put("app.hosted.invitations.user-pool-id", "ap-southeast-1_Synthetic1");
        m.put("app.hosted.invitations.region", "ap-southeast-1");
        try (ConfigurableApplicationContext app = HostedTestSupport.startServer(List.of("hosted"), m, HostedTestSupport.LoopbackStubPolicy.class)) {
            assertThat(app.getBeansOfType(CognitoInvitationProvider.class)).hasSize(1);
        }
    }

    @Test
    void aPoolThatIsNotTheIssuersPoolRefusesStartupWithoutNamingValues() {
        Map<String, String> m = settings();
        m.put("app.hosted.invitations.enabled", "true");
        m.put("app.hosted.invitations.user-pool-id", "ap-southeast-1_Other");
        m.put("app.hosted.invitations.region", "ap-southeast-1");
        Throwable failure = HostedTestSupport.startFailure(List.of("hosted"), m);
        assertThat(failure).isNotNull();
        assertThat(HostedTestSupport.failureText(failure)).contains("app.hosted.invitations.user-pool-id").doesNotContain("Synthetic1").doesNotContain("Other");
    }
}
