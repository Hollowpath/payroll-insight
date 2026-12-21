package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.OperationalClock;
import com.portfolio.hrpayroll.employee.MeService;
import com.portfolio.hrpayroll.security.AuthMode;
import com.portfolio.hrpayroll.security.HostedSecurityChain;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

/**
 * The hosted server: the cookie-session security chain, the hosted sign-in, session and link endpoints, and nothing local. Active only
 * in the 'hosted' profile and not in the one-shot 'operator' run. Nothing here reads a default: every provider setting and secret comes
 * from {@link HostedRuntimeSettings}, which refuses startup when anything is missing or invalid.
 *
 * <p>The hosted chain is the ONLY security chain (the local chain is profile-gated to 'local'); there is no oauth2 resource server, no
 * JWT decoder or encoder, no login form and no basic authentication, and {@link HostedStartupChecks} verifies that at startup.
 */
@Configuration
@Profile("hosted & !operator & !maintenance")
@EnableMethodSecurity
class HostedRuntimeConfiguration {

    @Bean
    HostedRuntimeSettings hostedRuntimeSettings(Environment environment, HostedEndpointPolicy policy) {
        return HostedRuntimeSettings.from(environment, policy);
    }

    @Bean
    HostedAuthSettings hostedAuthSettings(HostedRuntimeSettings settings) {
        return settings.auth();
    }

    @Bean
    LoginTransactionStore loginTransactionStore(JdbcTemplate jdbc, OperationalClock clock) {
        return new LoginTransactionStore(jdbc, clock);
    }

    @Bean
    SessionStore sessionStore(JdbcTemplate jdbc, OperationalClock clock) {
        return new SessionStore(jdbc, clock);
    }

    @Bean
    EmployeeInvitationStore employeeInvitationStore(JdbcTemplate jdbc, OperationalClock clock) {
        return new EmployeeInvitationStore(jdbc, clock);
    }

    @Bean
    HostedSessions hostedSessions(SessionStore store, AuditService audit, PlatformTransactionManager tm, HostedAuthSettings settings,
                                  EmployeeInvitationStore invitations, StepUpTokens stepUp) {
        return new HostedSessions(store, audit, new TransactionTemplate(tm), settings.issuer(), invitations).withStepUp(stepUp);
    }

    /** Admin-sent invitations: off unless app.hosted.invitations.enabled=true, and then the settings must name the pool behind the issuer. */
    @Bean
    InvitationSettings invitationSettings(Environment environment, HostedAuthSettings settings) {
        return InvitationSettings.from(environment, settings.issuer());
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "app.hosted.invitations.enabled", havingValue = "true")
    CognitoInvitationProvider cognitoInvitationProvider(InvitationSettings settings) {
        return new CognitoInvitationProvider(settings.region(), settings.userPoolId(), settings.timeout());
    }

    @Bean
    EmployeeAccessService employeeAccessService(JdbcTemplate jdbc, PlatformTransactionManager tm, AuditService audit, IdentityLinkStore links,
                                                OperationalClock clock, HostedAuthSettings auth, InvitationSettings settings,
                                                ObjectProvider<CognitoInvitationProvider> provider, StepUpTokens stepUp) {
        CognitoInvitationProvider cognito = provider.getIfAvailable();
        return new EmployeeAccessService(jdbc, new TransactionTemplate(tm), audit, links, clock, auth.issuer(), settings, cognito, cognito).withStepUp(stepUp);
    }

    @Bean
    StepUpTokens stepUpTokens(OperationalClock clock, HostedRuntimeSettings runtime) {
        return new StepUpTokens(clock.clock(), new HttpRefreshTokenRevoker(runtime.auth(), runtime.revocationEndpoint(), runtime.revocationTimeout()))
                .startSweeper(java.time.Duration.ofSeconds(30));
    }

    @Bean
    AccountEmailChangeService accountEmailChangeService(JdbcTemplate jdbc, PlatformTransactionManager tm, AuditService audit, OperationalClock clock,
                                                        HostedAuthSettings auth, ObjectProvider<CognitoInvitationProvider> provider, StepUpTokens stepUp) {
        return new AccountEmailChangeService(jdbc, new TransactionTemplate(tm), audit, clock, auth.issuer(), provider.getIfAvailable(), stepUp);
    }

    @Bean
    HostedLoginService hostedLoginService(HostedRuntimeSettings runtime, LoginTransactionStore transactions, HostedSessions sessions,
                                          IdentityLinkStore links, OperationalClock clock, StepUpTokens stepUp) {
        HostedAuthSettings s = runtime.auth();
        RemoteKeySource keys = new RemoteKeySource(runtime.keys(), clock.clock());
        return new HostedLoginService(s, transactions, sessions, links, new HttpProviderTokenClient(s), new IdTokenValidator(s, keys, clock.clock()),
                new HttpRefreshTokenRevoker(s, runtime.revocationEndpoint(), runtime.revocationTimeout())).withStepUp(stepUp);
    }

    @Bean
    EmployeeIdentityLinks employeeIdentityLinks(JdbcTemplate jdbc, PlatformTransactionManager tm, AuditService audit, IdentityLinkStore links,
                                                HostedAuthSettings settings) {
        return new EmployeeIdentityLinks(jdbc, new TransactionTemplate(tm), audit, links, settings.issuer());
    }

    /**
     * No users at all. Spring Boot would otherwise create a default user with a generated password (and log it) when no user store
     * exists; hosted mode has no password sign-in of any kind.
     */
    @Bean
    UserDetailsService hostedNoLocalUsers() {
        return new InMemoryUserDetailsManager();
    }

    /** The one chain. The session filter is built here, not a bean, so it is never also registered as a servlet filter. */
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    SecurityFilterChain hostedFilterChain(HttpSecurity http, AuthMode mode, SessionStore sessions, HostedAuthSettings settings, ObjectMapper mapper,
                                          AuthenticationEntryPoint entryPoint, AccessDeniedHandler denied) throws Exception {
        return HostedSecurityChain.build(http, mode, new HostedSessionFilter(sessions, settings, mapper), entryPoint, denied);
    }

    // The endpoint classes carry no stereotype themselves (so a local or test context can never scan them in); these hosted-only
    // subclasses are the production registration, and they too are inactive outside the hosted server profile.
    @RestController
    @Profile("hosted & !operator & !maintenance")
    static class RuntimeAuthEndpoints extends HostedAuthEndpoints {
        RuntimeAuthEndpoints(HostedLoginService service) {
            super(service);
        }
    }

    @RestController
    @Profile("hosted & !operator & !maintenance")
    static class RuntimeSessionEndpoints extends HostedSessionEndpoints {
        RuntimeSessionEndpoints(HostedSessions sessions, MeService me, HostedAuthSettings settings) {
            super(sessions, me, settings);
        }
    }

    @RestController
    @Profile("hosted & !operator & !maintenance")
    static class RuntimeAccessEndpoints extends EmployeeAccessEndpoints {
        RuntimeAccessEndpoints(EmployeeAccessService access) {
            super(access);
        }
    }

    @RestController
    @Profile("hosted & !operator & !maintenance")
    static class RuntimeEmailEndpoints extends AccountEmailEndpoints {
        RuntimeEmailEndpoints(AccountEmailChangeService service, SessionStore sessions, HostedAuthSettings settings, HostedLoginService login) {
            super(service, sessions, settings.issuer(), login);
        }
    }

    @RestController
    @Profile("hosted & !operator & !maintenance")
    static class RuntimeLinkEndpoints extends IdentityLinkEndpoints {
        RuntimeLinkEndpoints(EmployeeIdentityLinks links) {
            super(links);
        }
    }
}
