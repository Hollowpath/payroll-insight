package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.OperationalClock;
import java.net.URI;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The one-shot operator command's wiring: provisioning and the command, and nothing else. It runs in the 'hosted' + 'operator'
 * profiles, which have no web server (application-operator.yml), no security chain, no endpoints, no sign-in service and no provider
 * settings or secrets: the command needs only the database, the issuer label and the owner's evidence-code allowlist.
 */
@Configuration
@Profile("hosted & operator")
class HostedOperatorConfiguration {

    @Bean
    HostedProvisioning hostedProvisioning(JdbcTemplate jdbc, PlatformTransactionManager tm, AuditService audit, IdentityLinkStore links,
                                          OperationalClock clock, Environment environment, HostedEndpointPolicy policy) {
        String issuer = environment.getProperty(HostedRuntimeSettings.PREFIX + "issuer", "").trim();
        if (issuer.isEmpty()) {
            throw new IllegalStateException("Refusing to start: " + HostedRuntimeSettings.PREFIX + "issuer is required for the operator command.");
        }
        try {
            policy.requireProviderEndpoint(HostedRuntimeSettings.PREFIX + "issuer", URI.create(issuer));
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Refusing to start: invalid hosted setting: " + e.getMessage(), e);
        }
        return new HostedProvisioning(jdbc, new TransactionTemplate(tm), audit, links, clock, issuer, HostedOperatorCommand.evidenceCodes(environment));
    }

    @Bean
    HostedOperatorCommand hostedOperatorCommand(HostedProvisioning provisioning, Environment environment) {
        return new HostedOperatorCommand(provisioning, environment);
    }
}
