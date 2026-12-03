package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.common.OperationalClock;
import com.portfolio.hrpayroll.security.AuthMode;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * What every hosted process has, the server and the one-shot operator command alike: the HOSTED mode bean, the strict endpoint policy,
 * the identity-link store, and a password encoder that can never encode or match anything. Employee and identity services require a
 * {@link PasswordEncoder}; hosted mode has no local passwords, so the one it gets refuses every use instead of quietly hashing.
 */
@Configuration
@Profile("hosted")
class HostedCommonConfiguration {

    @Bean
    AuthMode hostedAuthMode() {
        return AuthMode.HOSTED;
    }

    /** The only policy the running application has: https, no loopback. A test may add a primary bean of its own; the jar has none. */
    @Bean
    HostedEndpointPolicy hostedEndpointPolicy() {
        return HostedEndpointPolicy.STRICT;
    }

    @Bean
    PasswordEncoder hostedRefusingPasswordEncoder() {
        return new PasswordEncoder() {
            @Override
            public String encode(CharSequence rawPassword) {
                throw new UnsupportedOperationException("hosted mode has no local passwords");
            }

            @Override
            public boolean matches(CharSequence rawPassword, String encodedPassword) {
                return false;
            }
        };
    }

    @Bean
    IdentityLinkStore identityLinkStore(JdbcTemplate jdbc, OperationalClock clock) {
        return new IdentityLinkStore(jdbc, clock);
    }
}
