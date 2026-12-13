package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.common.OperationalClock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** The one write the sign-in path makes to the invitation table. A plain class (not a bean); see {@link IdentityLinkStore}. */
public class EmployeeInvitationStore {
    private final JdbcTemplate jdbc;
    private final OperationalClock clock;

    public EmployeeInvitationStore(JdbcTemplate jdbc, OperationalClock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * Records the first successful sign-in for the link an invitation bound. Returns true only for that first time; a later sign-in,
     * a sign-in by an account that was never invited this way, or an unknown link changes nothing.
     */
    public boolean markAccepted(UUID identityLinkId) {
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.clock().instant(), ZoneOffset.UTC);
        return jdbc.update("UPDATE employee_access_invitation SET accepted_at = ?, updated_at = ? WHERE identity_link_id = ? AND accepted_at IS NULL",
                now, now, identityLinkId) == 1;
    }
}
