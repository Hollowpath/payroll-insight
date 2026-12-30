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
import org.springframework.security.config.annotation.web.configurers.AuthorizeHttpRequestsConfigurer;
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
                .authorizeHttpRequests(auth -> {
                    auth.requestMatchers("/api/auth/login", "/api/auth/mode", "/actuator/health", "/actuator/health/**",
                            "/v3/api-docs", "/v3/api-docs/**", "/swagger-ui.html", "/swagger-ui/**").permitAll();
                    roleRules(auth);
                })
                .oauth2ResourceServer(oauth -> oauth
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(converter))
                        .authenticationEntryPoint(handlers)
                        .accessDeniedHandler(handlers))
                .exceptionHandling(e -> e.authenticationEntryPoint(handlers).accessDeniedHandler(handlers));
        return http.build();
    }

    /**
     * The role rules shared by the local bearer chain and the hosted cookie chain (HostedSecurityChain), so both enforce exactly
     * the same URL authorization. Public paths are added by each chain before this runs. Behaviour-neutral extraction.
     */
    static void roleRules(AuthorizeHttpRequestsConfigurer<HttpSecurity>.AuthorizationManagerRequestMatcherRegistry auth) {
        auth
                        // Role gates run before request-body validation so unauthorized callers always get 403.
                        // Method-level @PreAuthorize on the controllers remains as a second layer.
                        .requestMatchers(HttpMethod.POST, "/api/employees/**").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.PUT, "/api/employees/**").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.GET, "/api/employees/*/audit", "/api/employees/*/access", "/api/employees/*/access/**").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.GET, "/api/employees", "/api/employees/**")
                        .hasAnyRole("ADMIN", "PAYROLL_OFFICER")
                        .requestMatchers(HttpMethod.GET, "/api/me/profile").hasAnyRole("EMPLOYEE", "PAYROLL_OFFICER")
                        // Phase 2: leave. Holidays are readable by every signed-in user; everything else is gated.
                        .requestMatchers("/api/leave/my/**", "/api/leave/preview", "/api/leave/requests/*/cancel")
                        .hasAnyRole("EMPLOYEE", "PAYROLL_OFFICER")
                        .requestMatchers(HttpMethod.POST, "/api/leave/requests").hasAnyRole("EMPLOYEE", "PAYROLL_OFFICER")
                        .requestMatchers(HttpMethod.GET, "/api/leave/requests").hasAnyRole("ADMIN", "PAYROLL_OFFICER")
                        .requestMatchers("/api/approvals", "/api/approvals/**").hasAnyRole("ADMIN", "PAYROLL_OFFICER")
                        // Payroll Step 4: substitute days. Admin and Officer read all, only the Admin schedules; the
                        // own-entitlement read is under /api/leave/my above.
                        .requestMatchers(HttpMethod.GET, "/api/substitute-holidays").hasAnyRole("ADMIN", "PAYROLL_OFFICER")
                        .requestMatchers("/api/substitute-holidays/**").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.GET, "/api/leave/holidays").authenticated()
                        .requestMatchers("/api/leave/holidays/**", "/api/leave/holidays", "/api/leave/allocations/**",
                                "/api/leave/allocations").hasRole("ADMIN")
                        // Payroll Step 1: own declarations (Employee, and the Officer as an employee; never the Admin).
                        .requestMatchers(HttpMethod.GET, "/api/me/jurisdiction", "/api/me/tax-declaration",
                                "/api/me/contribution-history").hasAnyRole("EMPLOYEE", "PAYROLL_OFFICER")
                        // Payroll company settings: Admin and Officer read, Admin writes. Every other /api/payroll
                        // path is Admin-only until the step that adds it names its own rules (deny by default).
                        .requestMatchers(HttpMethod.GET, "/api/payroll/settings", "/api/payroll/forfeiture-policy")
                        .hasAnyRole("ADMIN", "PAYROLL_OFFICER")
                        // Payroll Step 9: Draft runs. The Officer prepares and calculates (the Admin cannot); Admin and Officer read.
                        .requestMatchers(HttpMethod.POST, "/api/payroll/runs/*", "/api/payroll/runs/*/calculate")
                        .hasRole("PAYROLL_OFFICER")
                        .requestMatchers(HttpMethod.GET, "/api/payroll/runs/*/revisions", "/api/payroll/runs/*/compare/*/*",
                                "/api/payroll/runs/*/readiness")
                        .hasAnyRole("ADMIN", "PAYROLL_OFFICER")
                        // Payroll Step 11: management views (Admin and Officer, masked for the Officer) and the Employee's own
                        // Paid-only payslip data (the Officer as an employee; never the Admin, who has no employee record).
                        .requestMatchers(HttpMethod.GET, "/api/payroll/runs", "/api/payroll/runs/*", "/api/payroll/runs/*/employees/*",
                                "/api/payroll/runs/*/summary.csv", "/api/payroll/runs/*/change-from/*")
                        .hasAnyRole("ADMIN", "PAYROLL_OFFICER")
                        .requestMatchers(HttpMethod.GET, "/api/me/payslips", "/api/me/payslips/*", "/api/me/payslips/*/document",
                                "/api/me/payslips/*/explanation", "/api/me/payslips/*/compare/*")
                        .hasAnyRole("EMPLOYEE", "PAYROLL_OFFICER")
                        // Async "Explain my pay": the POST that queues it is the caller's own, never the Admin's (explicit, not left to anyRequest).
                        .requestMatchers(HttpMethod.POST, "/api/me/payslips/*/explanation").hasAnyRole("EMPLOYEE", "PAYROLL_OFFICER")
                        // Payroll Step 10: the Officer declares the month-end inputs and submits; the Admin declares the
                        // unsupported wage items and sends back, approves, reopens and records payment.
                        .requestMatchers(HttpMethod.POST, "/api/payroll/runs/*/declarations/month-end-inputs", "/api/payroll/runs/*/submit")
                        .hasRole("PAYROLL_OFFICER")
                        .requestMatchers(HttpMethod.POST, "/api/payroll/runs/*/declarations/unsupported-wage-items",
                                "/api/payroll/runs/*/send-back", "/api/payroll/runs/*/approve", "/api/payroll/runs/*/reopen",
                                "/api/payroll/runs/*/record-payment")
                        .hasRole("ADMIN")
                        // AI Payroll Review: read-only investigation for the Admin and the Payroll Officer (POST carries the question).
                        .requestMatchers(HttpMethod.GET, "/api/payroll/runs/*/review").hasAnyRole("ADMIN", "PAYROLL_OFFICER")
                        .requestMatchers(HttpMethod.POST, "/api/payroll/runs/*/review").hasAnyRole("ADMIN", "PAYROLL_OFFICER")
                        .requestMatchers("/api/payroll/**").hasRole("ADMIN")
                        // Payroll Calculator: a read-only simulation for every signed-in role.
                        .requestMatchers("/api/calculator/**").hasAnyRole("ADMIN", "PAYROLL_OFFICER", "EMPLOYEE")
                        .anyRequest().authenticated();
    }
}
