package com.portfolio.hrpayroll.identity;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Management-only identities. The Admin is not exposed through any API; it is created by local seeding only. */
@Service
public class IdentityService {
    private final UserIdentityRepository identities;
    private final PasswordEncoder encoder;
    private final AuditService audit;
    private final Clock clock;

    public IdentityService(UserIdentityRepository identities, PasswordEncoder encoder, AuditService audit,
                           Clock clock) {
        this.identities = identities;
        this.encoder = encoder;
        this.audit = audit;
        this.clock = clock;
    }

    /** The database unique index is the authority for "at most one Admin", including concurrent attempts. */
    @Transactional
    public UUID createAdmin(String email, String displayName, String rawPassword, Actor actor) {
        UserIdentity identity = new UserIdentity(UUID.randomUUID(), email.trim().toLowerCase(Locale.ROOT),
                encoder.encode(rawPassword), Role.ADMIN, null, displayName, Instant.now(clock));
        try {
            identities.saveAndFlush(identity);
        } catch (DataIntegrityViolationException e) {
            throw toConflict(e);
        }
        audit.record(actor, "ADMIN_IDENTITY_CREATED", "USER_IDENTITY", identity.id, Map.of("role", "ADMIN"));
        return identity.id;
    }

    /** Whether the given raw password matches the stored hash for this login email (false if no such account). */
    @Transactional(readOnly = true)
    public boolean passwordMatches(String email, String rawPassword) {
        return identities.findByEmail(email.trim().toLowerCase(Locale.ROOT))
                .map(i -> i.passwordHash != null && encoder.matches(rawPassword, i.passwordHash)).orElse(false);
    }

    /** Explicit operator recovery only (never called implicitly). Audited; the password itself is never recorded. */
    @Transactional
    public void resetPassword(String email, String rawPassword, Actor actor, String reason) {
        UserIdentity identity = identities.findByEmail(email.trim().toLowerCase(Locale.ROOT))
                .orElseThrow(() -> new com.portfolio.hrpayroll.common.ApiExceptions.NotFoundException("Unknown account."));
        identity.passwordHash = encoder.encode(rawPassword);
        identities.saveAndFlush(identity);
        audit.record(actor, "PASSWORD_RESET", "USER_IDENTITY", identity.id, Map.of("reason", reason));
    }

    /** Maps database constraint violations to field-level conflicts without echoing submitted values. */
    public static ConflictException toConflict(DataIntegrityViolationException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof ConstraintViolationException cve && cve.getConstraintName() != null) {
                String name = cve.getConstraintName().toLowerCase(Locale.ROOT);
                if (name.contains("uq_identity_single_admin")) {
                    return new ConflictException("An Admin already exists.", Map.of("role", "Only one Admin is allowed."));
                }
                if (name.contains("uq_identity_single_officer")) {
                    return new ConflictException("A Payroll Officer already exists.",
                            Map.of("role", "Only one Payroll Officer is allowed."));
                }
                if (name.contains("uq_identity_email")) {
                    return new ConflictException("That login email is already in use.",
                            Map.of("loginEmail", "This email is already in use."));
                }
                if (name.contains("uq_employee_identity_number")) {
                    return new ConflictException("An employee with that identity number already exists.",
                            Map.of("identityNumber", "An employee with this identity number already exists."));
                }
                if (name.contains("uq_salary_employee_effective")) {
                    return new ConflictException("A salary already starts in that month.",
                            Map.of("effectiveFrom", "A salary version already exists for this month."));
                }
            }
        }
        throw e;
    }
}
