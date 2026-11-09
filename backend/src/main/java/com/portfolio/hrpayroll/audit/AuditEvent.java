package com.portfolio.hrpayroll.audit;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** Append-only audit row (also protected by a database trigger). */
@Entity
@Table(name = "audit_event")
public class AuditEvent {
    @Id
    public UUID id;
    @Column(name = "occurred_at", nullable = false)
    public Instant occurredAt;
    @Column(name = "actor_user_id")
    public UUID actorUserId;
    @Column(name = "actor_label", nullable = false)
    public String actorLabel;
    @Column(nullable = false)
    public String action;
    @Column(name = "target_type", nullable = false)
    public String targetType;
    @Column(name = "target_id", nullable = false)
    public UUID targetId;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    public Map<String, Object> summary;

    protected AuditEvent() {}

    AuditEvent(UUID id, Instant occurredAt, Actor actor, String action, String targetType, UUID targetId,
               Map<String, Object> summary) {
        this.id = id;
        this.occurredAt = occurredAt;
        this.actorUserId = actor.userId();
        this.actorLabel = actor.label();
        this.action = action;
        this.targetType = targetType;
        this.targetId = targetId;
        this.summary = summary;
    }
}
