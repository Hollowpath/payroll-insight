package com.portfolio.hrpayroll.notification;

import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.identity.Role;
import com.portfolio.hrpayroll.security.AppPrincipal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Routes leave and overtime notifications (AC-NOT-1). An Employee's request goes to the Payroll Officer, the Officer's to
 * the Admin; a decision goes back to the requester only; nobody is notified of their own action. Recipients, event types
 * and links are derived here from the stored roles, never from request data. Every method must run inside the business
 * transaction (MANDATORY), after the change and its audit row succeeded, so a failure rolls all of it back.
 *
 * <p>A new submission needs a correctly routed active approver: without one the submission is refused with a 409 and the
 * whole transaction (request, audit row, notification) rolls back, so no request is left that nobody can decide. A
 * cancellation and a decision never fail for want of a recipient: a missing approver or an inactive requester simply
 * means nobody is notified.
 */
@Service
public class RequestNotifications {
    public enum Kind { LEAVE, OVERTIME }

    private final NotificationService notifications;
    private final JdbcClient jdbc;

    public RequestNotifications(NotificationService notifications, JdbcClient jdbc) {
        this.notifications = notifications;
        this.jdbc = jdbc;
    }

    /** A request was submitted: tell the correctly routed approver, or refuse (409) when there is none. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void submitted(Kind kind, AppPrincipal requester, UUID requestId, Map<String, Object> details) {
        Role approverRole = approverRole(requester);
        if (approverRole == null) {
            return; // the Admin has no employee record and makes no requests
        }
        UUID approver = activeUser(approverRole);
        if (approver == null) {
            throw new ConflictException("This request cannot be submitted because there is no active "
                    + (approverRole == Role.ADMIN ? "Admin" : "Payroll Officer") + " to review it. Ask the Admin to "
                    + "resolve this and try again.");
        }
        notify(kind == Kind.LEAVE ? NotificationEvent.LEAVE_SUBMITTED : NotificationEvent.OVERTIME_SUBMITTED, requester,
                approver, requestId, details);
    }

    /** A pending leave request was cancelled by its requester: tell the same approver, if there is one. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelled(AppPrincipal requester, UUID requestId, Map<String, Object> details) {
        Role approverRole = approverRole(requester);
        if (approverRole == null) {
            return;
        }
        notify(NotificationEvent.LEAVE_CANCELLED, requester, activeUser(approverRole), requestId, details);
    }

    /** An approver decided a request: tell the requester only, if the requester is still an active user. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void decided(Kind kind, AppPrincipal approver, UUID requesterEmployeeId, UUID requestId, boolean approve,
                        Map<String, Object> details) {
        NotificationEvent event = kind == Kind.LEAVE
                ? (approve ? NotificationEvent.LEAVE_APPROVED : NotificationEvent.LEAVE_REJECTED)
                : (approve ? NotificationEvent.OVERTIME_APPROVED : NotificationEvent.OVERTIME_REJECTED);
        UUID requesterUser = jdbc.sql("select id from user_identity where employee_id = :e and active")
                .param("e", requesterEmployeeId).query(UUID.class).optional().orElse(null);
        Map<String, Object> params = new LinkedHashMap<>(details);
        params.put("decidedByRole", approver.role().name());
        notifications.create(requesterUser, approver.userId(), event, requestId, params, requestId.toString());
    }

    private static Role approverRole(AppPrincipal requester) {
        return switch (requester.role()) {
            case EMPLOYEE -> Role.PAYROLL_OFFICER;
            case PAYROLL_OFFICER -> Role.ADMIN;
            default -> null;
        };
    }

    private UUID activeUser(Role role) {
        return jdbc.sql("select id from user_identity where role = :r and active").param("r", role.name())
                .query(UUID.class).optional().orElse(null);
    }

    private void notify(NotificationEvent event, AppPrincipal requester, UUID approver, UUID requestId,
                        Map<String, Object> details) {
        String name = jdbc.sql("select full_name from employee where id = :e").param("e", requester.employeeId())
                .query(String.class).optional().orElse(null);
        Map<String, Object> params = new LinkedHashMap<>(details);
        if (name != null) {
            params.put("requesterName", name);
        }
        notifications.create(approver, requester.userId(), event, requestId, params, requestId.toString());
    }
}
