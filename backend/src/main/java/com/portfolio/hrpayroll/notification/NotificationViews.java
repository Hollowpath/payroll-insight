package com.portfolio.hrpayroll.notification;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

public final class NotificationViews {
    private NotificationViews() {}

    /**
     * One of the signed-in user's own notifications. {@code params} holds only safe structured values (never a pay
     * amount, sensitive or government identifier such as an identity number, contact detail or free-text reason; a
     * requester's display name is deliberately allowed); {@code linkPath} is a fixed in-app route.
     */
    public record NotificationView(UUID id, String eventType, String subjectType, UUID subjectId, String linkPath,
                                   JsonNode params, Instant createdAt, Instant readAt) {}

    /** The caller's notifications, newest first, with the number of unread ones (counted across all, not the page). */
    public record NotificationsView(long unreadCount, List<NotificationView> notifications) {}
}
