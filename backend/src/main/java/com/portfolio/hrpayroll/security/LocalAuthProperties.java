package com.portfolio.hrpayroll.security;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Settings for local-only, development-profile authentication. The secret has no default. */
@ConfigurationProperties(prefix = "app.auth.local")
public record LocalAuthProperties(String jwtSecret, String issuer, Duration tokenTtl) {
}
