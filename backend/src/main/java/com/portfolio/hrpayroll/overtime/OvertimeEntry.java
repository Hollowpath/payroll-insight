package com.portfolio.hrpayroll.overtime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.hibernate.annotations.DynamicUpdate;

/**
 * One manually entered normal-day overtime entry. Submitted entries are immutable (D-44): every submission column is
 * {@code updatable = false} here and the runtime role holds UPDATE only on the decision columns, so a code defect
 * cannot rewrite minutes, date or reason. Persistence only: no service or endpoint uses it yet.
 */
@Entity
@Table(name = "overtime_entry")
@DynamicUpdate
public class OvertimeEntry {
    @Id
    UUID id;
    @Column(name = "employee_id", nullable = false, updatable = false)
    UUID employeeId;
    @Column(name = "work_date", nullable = false, updatable = false)
    LocalDate workDate;
    @Column(nullable = false, updatable = false)
    int minutes;
    @Column(nullable = false, updatable = false)
    String reason;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    OvertimeStatus status = OvertimeStatus.PENDING;
    @Column(name = "month_start", nullable = false, updatable = false)
    LocalDate monthStart;
    @Column(name = "submitted_by", nullable = false, updatable = false)
    UUID submittedBy;
    @Column(name = "submitted_at", nullable = false, updatable = false)
    Instant submittedAt;
    @Column(name = "decided_by")
    UUID decidedBy;
    @Column(name = "decided_at")
    Instant decidedAt;
    @Column(name = "decision_reason")
    String decisionReason;
    @Column(name = "invalidated_by")
    UUID invalidatedBy;
    @Column(name = "invalidated_at")
    Instant invalidatedAt;
    @Column(name = "invalidation_reason")
    String invalidationReason;
    @Version
    long version;

    protected OvertimeEntry() {}

    public OvertimeEntry(UUID employeeId, LocalDate workDate, int minutes, String reason, UUID submittedBy,
                         Instant submittedAt) {
        this.id = UUID.randomUUID();
        this.employeeId = employeeId;
        this.workDate = workDate;
        this.minutes = minutes;
        this.reason = reason;
        this.monthStart = workDate.withDayOfMonth(1);
        this.submittedBy = submittedBy;
        this.submittedAt = submittedAt;
    }

    public UUID id() { return id; }
    public UUID employeeId() { return employeeId; }
    public LocalDate workDate() { return workDate; }
    public int minutes() { return minutes; }
    public String reason() { return reason; }
    public OvertimeStatus status() { return status; }
    public LocalDate monthStart() { return monthStart; }
    public UUID decidedBy() { return decidedBy; }
    public String decisionReason() { return decisionReason; }
    public UUID invalidatedBy() { return invalidatedBy; }
    public Instant invalidatedAt() { return invalidatedAt; }
    public String invalidationReason() { return invalidationReason; }
    public long version() { return version; }
}
