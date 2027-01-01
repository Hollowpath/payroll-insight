package com.portfolio.hrpayroll.security;

import com.portfolio.hrpayroll.hostedauth.HostedSessionFilter;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.context.SecurityContextHolderFilter;

/**
 * The hosted cookie-session security chain, registered as THE security chain by the hosted runtime configuration (profile 'hosted',
 * never together with 'local'). It has no oauth2 resource server, so an Authorization header is never examined and a bearer token is
 * never accepted; Spring's own CSRF support is off because {@link HostedSessionFilter} enforces origin and a session-bound token. The
 * URL role rules are exactly the local chain's ({@link SecurityConfig#roleRules}). Tests may also build it explicitly.
 */
public final class HostedSecurityChain {
    private HostedSecurityChain() {}

    public static SecurityFilterChain build(HttpSecurity http, HostedSessionFilter sessionFilter, AuthenticationEntryPoint entryPoint,
                                            AccessDeniedHandler accessDenied) throws Exception {
        return build(http, request -> true, sessionFilter, entryPoint, accessDenied);
    }

    /**
     * The chain for a Spring context whose {@link AuthMode} bean is HOSTED: it claims every request only in that mode, and is
     * ordered ahead of the local chain by the bean that registers it. In LOCAL mode it never matches, so the local chain serves.
     */
    public static SecurityFilterChain build(HttpSecurity http, AuthMode mode, HostedSessionFilter sessionFilter,
                                            AuthenticationEntryPoint entryPoint, AccessDeniedHandler accessDenied) throws Exception {
        return build(http, request -> mode == AuthMode.HOSTED, sessionFilter, entryPoint, accessDenied);
    }

    private static SecurityFilterChain build(HttpSecurity http, org.springframework.security.web.util.matcher.RequestMatcher matcher,
                                             HostedSessionFilter sessionFilter, AuthenticationEntryPoint entryPoint,
                                             AccessDeniedHandler accessDenied) throws Exception {
        http
                .securityMatcher(matcher)
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterAfter(sessionFilter, SecurityContextHolderFilter.class)
                .authorizeHttpRequests(auth -> {
                    auth.requestMatchers("/api/auth/hosted/**", "/api/auth/mode", "/actuator/health", "/actuator/health/**").permitAll();
                    // Sign-out answers its own 401: without a live session it still ends the sign-in the browser's secret cookie names, with no
                    // CSRF token, on the authority of the origin check (already made by the session filter) and that cookie being Strict.
                    auth.requestMatchers(org.springframework.http.HttpMethod.POST, "/api/auth/logout").permitAll();
                    SecurityConfig.roleRules(auth);
                })
                .exceptionHandling(e -> e.authenticationEntryPoint(entryPoint).accessDeniedHandler(accessDenied));
        return http.build();
    }
}
