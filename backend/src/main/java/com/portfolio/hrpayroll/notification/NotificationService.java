package com.portfolio.hrpayroll.notification;

import com.portfolio.hrpayroll.common.ApiExceptions.NotFoundException;
import com.portfolio.hrpayroll.notification.NotificationViews.NotificationView;
import com.portfolio.hrpayroll.notification.NotificationViews.NotificationsView;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * In-app notifications. Creation has {@code Propagation.MANDATORY}: a notification commits or rolls back together with
 * the business change and its audit row, and can never be written on its own. The recipient and the link are derived by
 * the server; a client can read and mark read only its own notifications and can never create, edit or delete one.
 */
@Service
public class NotificationService {
    /** The only parameter names a notification may carry: no pay amounts, sensitive or government identifiers, contacts or free text. */
    static final Set<String> SAFE_PARAMS = Set.of("requesterName", "leaveType", "startDate", "endDate", "countedDays",
            "workDate", "minutes", "decidedByRole", "originDate", "scheduledDate", "previousDate", "displacedBy", "wageMonth");
    static final int MAX_LIMIT = 100;

    private final JdbcClient jdbc;
    private final Clock clock;
    private final ObjectMapper mapper;

    public NotificationService(JdbcClient jdbc, Clock clock, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.mapper = mapper;
    }

    /**
     * Creates one notification for an active recipient, unless there is no recipient or the recipient is the actor (nobody
     * is notified of their own action). The same event for the same recipient and dedupe key is created once.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void create(UUID recipientUserId, UUID actorUserId, NotificationEvent event, UUID subjectId,
                       Map<String, Object> params, String dedupeKey) {
        if (recipientUserId == null || recipientUserId.equals(actorUserId)) {
            return;
        }
        for (var entry : params.entrySet()) {
            Object value = entry.getValue();
            if (!SAFE_PARAMS.contains(entry.getKey()) || !(value instanceof String || value instanceof Number)
                    || (value instanceof String s && s.length() > 150)) {
                throw new IllegalArgumentException("Unsafe notification parameter: " + entry.getKey());
            }
        }
        String subjectType = event.name().startsWith("LEAVE") ? "LEAVE_REQUEST"
                : event.name().startsWith("SUBSTITUTE") ? "SUBSTITUTE_HOLIDAY"
                : event.name().startsWith("PAYROLL") ? "PAYROLL_RUN"
                : event.name().startsWith("PAYSLIP") ? "PAYSLIP_DOCUMENT" : "OVERTIME_ENTRY";
        jdbc.sql("insert into notification (id, recipient_user_id, audience_role, event_type, subject_type, subject_id, "
                        + "link_path, params, dedupe_key, created_at) "
                        + "select :id, u.id, u.role, :type, :st, :sid, :link, cast(:params as jsonb), :dk, :t "
                        + "from user_identity u where u.id = :r and u.active "
                        + "on conflict (recipient_user_id, event_type, dedupe_key) do nothing")
                .param("id", UUID.randomUUID()).param("type", event.name()).param("st", subjectType)
                .param("sid", subjectId).param("link", event.linkPath()).param("params", mapper.writeValueAsString(params))
                .param("dk", dedupeKey).param("t", Timestamp.from(Instant.now(clock))).param("r", recipientUserId)
                .update();
    }

    @Transactional(readOnly = true)
    public NotificationsView list(UUID userId, int limit) {
        int n = Math.min(Math.max(limit, 1), MAX_LIMIT);
        List<NotificationView> items = jdbc.sql(SELECT + "where recipient_user_id = :u "
                        + "order by created_at desc, id desc limit :n")
                .param("u", userId).param("n", n).query(this::map).list();
        long unread = jdbc.sql("select count(*) from notification where recipient_user_id = :u and read_at is null")
                .param("u", userId).query(Long.class).single();
        return new NotificationsView(unread, items);
    }

    /** Marks the caller's own notification read. Idempotent; anything not the caller's is a neutral 404. */
    @Transactional
    public NotificationView markRead(UUID userId, UUID id) {
        jdbc.sql("update notification set read_at = :t where id = :id and recipient_user_id = :u and read_at is null")
                .param("t", Timestamp.from(Instant.now(clock))).param("id", id).param("u", userId).update();
        return jdbc.sql(SELECT + "where id = :id and recipient_user_id = :u").param("id", id).param("u", userId)
                .query(this::map).optional().orElseThrow(() -> new NotFoundException("Notification not found."));
    }

    private static final String SELECT = "select id, event_type, subject_type, subject_id, link_path, params::text, "
            + "created_at, read_at from notification ";

    private NotificationView map(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        JsonNode params = mapper.readTree(rs.getString(6));
        Timestamp read = rs.getTimestamp(8);
        return new NotificationView(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                rs.getObject(4, UUID.class), rs.getString(5), params, rs.getTimestamp(7).toInstant(),
                read == null ? null : read.toInstant());
    }
}
