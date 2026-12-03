package com.portfolio.hrpayroll.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/** The local-profile mode bean. The hosted profile provides the HOSTED bean instead (HostedCommonConfiguration); never both. */
@Configuration
@Profile("local")
class AuthModeConfig {
    @Bean
    AuthMode localAuthMode() {
        return AuthMode.LOCAL;
    }
}
