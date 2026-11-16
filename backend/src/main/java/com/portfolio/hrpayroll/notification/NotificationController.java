package com.portfolio.hrpayroll.notification;

import com.portfolio.hrpayroll.notification.NotificationViews.NotificationView;
import com.portfolio.hrpayroll.notification.NotificationViews.NotificationsView;
import com.portfolio.hrpayroll.security.AppPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Each signed-in user (Admin, Payroll Officer or Employee) reads and marks read only their own notifications. There is
 * no endpoint to create, edit or delete a notification.
 */
@RestController
@RequestMapping("/api/notifications")
@Tag(name = "Notifications")
class NotificationController {
    private final NotificationService service;

    NotificationController(NotificationService service) {
        this.service = service;
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER','EMPLOYEE')")
    @Operation(summary = "My notifications, newest first, with the unread count",
            description = "Only the caller's own. limit defaults to 50 (maximum 100).")
    NotificationsView mine(@AuthenticationPrincipal AppPrincipal principal,
                           @RequestParam(defaultValue = "50") int limit) {
        return service.list(principal.userId(), limit);
    }

    @PostMapping("/{id}/read")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER','EMPLOYEE')")
    @Operation(summary = "Mark one of my notifications read (idempotent)",
            description = "Another user's or an unknown notification is a neutral 404.")
    NotificationView markRead(@AuthenticationPrincipal AppPrincipal principal, @PathVariable UUID id) {
        return service.markRead(principal.userId(), id);
    }
}
