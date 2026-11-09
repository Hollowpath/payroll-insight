package com.portfolio.hrpayroll.security;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.identity.Role;
import java.util.UUID;

/** The authenticated caller as resolved from the database on every request (role is never read from the token). */
public record AppPrincipal(UUID userId, Role role, UUID employeeId) {
    public Actor asActor() {
        return Actor.user(userId, role.name());
    }
}
