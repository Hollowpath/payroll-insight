package com.portfolio.hrpayroll.payroll.run;

import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.identity.Role;
import com.portfolio.hrpayroll.notification.NotificationEvent;
import com.portfolio.hrpayroll.notification.NotificationService;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Routes the payroll lifecycle notifications (plan 3.6, AC-NOT-3). Recipients and event types are derived here from the
 * stored roles, never from a request: a submission goes to the active Admin (who approves), and a send-back, approval,
 * reopening or payment goes to the active Payroll Officer (who submits). Nobody is notified of their own action, and an
 * Employee is never a recipient: the routing never selects one and the database refuses it even for a direct insert.
 * Parameters are only the wage month and the acting role (no amounts, names or free text, so a reason is never copied).
 *
 * <p>Every method runs inside the lifecycle transition (MANDATORY), after the change, its event row and its audit row, so
 * a notification failure rolls the whole transition back. A submission with no active Admin is refused (409), so no
 * submitted run is left that nobody can approve; the other events simply notify nobody when the Officer is inactive.
 */
@Service
public class PayrollNotifications {
    private final NotificationService notifications;
    private final JdbcClient jdbc;

    public PayrollNotifications(NotificationService notifications, JdbcClient jdbc) {
        this.notifications = notifications;
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void submitted(YearMonth month, UUID runId, UUID eventId, UUID actorUserId) {
        UUID admin = activeUser(Role.ADMIN);
        if (admin == null) {
            throw new ConflictException("The " + month + " run cannot be submitted because there is no active Admin to review it. "
                    + "Ask the owner to resolve this and try again.");
        }
        send(NotificationEvent.PAYROLL_SUBMITTED, admin, actorUserId, month, runId, eventId, Role.PAYROLL_OFFICER);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void toOfficer(NotificationEvent event, YearMonth month, UUID runId, UUID eventId, UUID actorUserId) {
        UUID officer = activeUser(Role.PAYROLL_OFFICER);
        if (officer != null) {
            send(event, officer, actorUserId, month, runId, eventId, Role.ADMIN);
        }
    }

    private void send(NotificationEvent event, UUID recipient, UUID actor, YearMonth month, UUID runId, UUID eventId, Role actorRole) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("wageMonth", month.toString());
        params.put("decidedByRole", actorRole.name());
        notifications.create(recipient, actor, event, runId, params, eventId.toString());
    }

    private UUID activeUser(Role role) {
        return jdbc.sql("select id from user_identity where role = :r and active").param("r", role.name())
                .query(UUID.class).optional().orElse(null);
    }
}
