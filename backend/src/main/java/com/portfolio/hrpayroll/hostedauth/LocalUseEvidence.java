package com.portfolio.hrpayroll.hostedauth;

import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * H-8: a database that has ever run local mode is never used for hosted. This is the ONE rule, shared by hosted startup and by the
 * operator command's provisioning. It looks at database content, not at configuration: any account with a password hash, or any
 * audit row written by local seeding or demo tooling (or by the local-only admin and password-reset actions).
 */
public final class LocalUseEvidence {
    /** Audit actors written by local seeding and demo tooling. */
    static final Set<String> LOCAL_ACTOR_LABELS = Set.of("LOCAL_SEED", "PAYROLL_DEMO_PLAN", "PAYROLL_FIXTURE_SEED");
    static final Set<String> LOCAL_ACTIONS = Set.of("ADMIN_IDENTITY_CREATED", "PASSWORD_RESET");

    private LocalUseEvidence() {}

    public static boolean present(JdbcTemplate jdbc) {
        Boolean local = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM user_identity WHERE password_hash IS NOT NULL) "
                + "OR EXISTS (SELECT 1 FROM audit_event WHERE actor_label = ANY (?) OR action = ANY (?))", Boolean.class,
                (Object) LOCAL_ACTOR_LABELS.toArray(new String[0]), (Object) LOCAL_ACTIONS.toArray(new String[0]));
        return Boolean.TRUE.equals(local);
    }
}
