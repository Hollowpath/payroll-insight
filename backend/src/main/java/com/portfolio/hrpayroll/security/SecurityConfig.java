package com.portfolio.hrpayroll.security;

import com.portfolio.hrpayroll.identity.UserIdentityRepository;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.convert.converter.Converter;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Stateless bearer-token security. Every request re-reads the identity from the database, so deactivation or a
 * role change takes effect immediately and the token never carries authority.
 */
@Configuration
@EnableMethodSecurity
@Profile("local")
class SecurityConfig {

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    Converter<Jwt, AbstractAuthenticationToken> appJwtConverter(UserIdentityRepository identities) {
        return jwt -> {
            UUID userId;
            try {
                userId = UUID.fromString(jwt.getSubject());
            } catch (RuntimeException e) {
                throw new BadCredentialsException("Invalid token subject");
            }
            return identities.findById(userId)
                    .filter(identity -> identity.active)
                    .map(identity -> (AbstractAuthenticationToken)
                            new AppAuthentication(new AppPrincipal(identity.id, identity.role, identity.employeeId)))
                    .orElseThrow(() -> new BadCredentialsException("Unknown or inactive identity"));
        };
    }

    @Bean
    SecurityFilterChain filterChain(HttpSecurity http, Converter<Jwt, AbstractAuthenticationToken> converter,
                                    JsonSecurityHandlers handlers) throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable) // bearer tokens in a header, no cookies or sessions
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/auth/login", "/actuator/health", "/actuator/health/**",
                                "/v3/api-docs", "/v3/api-docs/**", "/swagger-ui.html", "/swagger-ui/**").permitAll()
                        // Role gates run before request-body validation so unauthorized callers always get 403.
                        // Method-level @PreAuthorize on the controllers remains as a second layer.
                        .requestMatchers(HttpMethod.POST, "/api/employees/**").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.PUT, "/api/employees/**").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.GET, "/api/employees/*/audit").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.GET, "/api/employees", "/api/employees/**")
                        .hasAnyRole("ADMIN", "PAYROLL_OFFICER")
                        .requestMatchers(HttpMethod.GET, "/api/me/profile").hasAnyRole("EMPLOYEE", "PAYROLL_OFFICER")
                        // Phase 2: leave. Holidays are readable by every signed-in user; everything else is gated.
                        .requestMatchers("/api/leave/my/**", "/api/leave/preview", "/api/leave/requests/*/cancel")
                        .hasAnyRole("EMPLOYEE", "PAYROLL_OFFICER")
                        .requestMatchers(HttpMethod.POST, "/api/leave/requests").hasAnyRole("EMPLOYEE", "PAYROLL_OFFICER")
                        .requestMatchers(HttpMethod.GET, "/api/leave/requests").hasAnyRole("ADMIN", "PAYROLL_OFFICER")
                        .requestMatchers("/api/approvals", "/api/approvals/**").hasAnyRole("ADMIN", "PAYROLL_OFFICER")
                        .requestMatchers(HttpMethod.GET, "/api/leave/holidays").authenticated()
                        .requestMatchers("/api/leave/holidays/**", "/api/leave/holidays", "/api/leave/allocations/**",
                                "/api/leave/allocations").hasRole("ADMIN")
                        .anyRequest().authenticated())
                .oauth2ResourceServer(oauth -> oauth
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(converter))
                        .authenticationEntryPoint(handlers)
                        .accessDeniedHandler(handlers))
                .exceptionHandling(e -> e.authenticationEntryPoint(handlers).accessDeniedHandler(handlers));
        return http.build();
    }
}
