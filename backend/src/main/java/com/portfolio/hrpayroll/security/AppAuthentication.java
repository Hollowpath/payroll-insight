package com.portfolio.hrpayroll.security;

import java.util.List;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

public class AppAuthentication extends AbstractAuthenticationToken {
    private final AppPrincipal principal;

    public AppAuthentication(AppPrincipal principal) {
        super(List.of(new SimpleGrantedAuthority("ROLE_" + principal.role().name())));
        this.principal = principal;
        setAuthenticated(true);
    }

    @Override
    public Object getCredentials() {
        return "";
    }

    @Override
    public AppPrincipal getPrincipal() {
        return principal;
    }
}
