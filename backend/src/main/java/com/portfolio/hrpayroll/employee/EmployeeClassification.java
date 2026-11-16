package com.portfolio.hrpayroll.employee;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** One effective-dated classification period start. History is only ever added to, never overwritten. */
@Entity
@Table(name = "employee_classification")
public class EmployeeClassification {
    @Id
    UUID id;
    @Column(name = "employee_id", nullable = false, updatable = false)
    UUID employeeId;
    @Column(name = "effective_from", nullable = false, updatable = false)
    LocalDate effectiveFrom;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    OccupationalClassification classification;
    @Column(nullable = false, updatable = false)
    String reason;
    @Column(name = "created_at", nullable = false, updatable = false)
    Instant createdAt;
    @Column(name = "created_by", updatable = false)
    UUID createdBy;

    protected EmployeeClassification() {}

    public EmployeeClassification(UUID employeeId, LocalDate effectiveFrom, OccupationalClassification classification,
                                  String reason, Instant now, UUID createdBy) {
        this.id = UUID.randomUUID();
        this.employeeId = employeeId;
        this.effectiveFrom = effectiveFrom;
        this.classification = classification;
        this.reason = reason;
        this.createdAt = now;
        this.createdBy = createdBy;
    }

    public UUID id() { return id; }
    public UUID employeeId() { return employeeId; }
    public LocalDate effectiveFrom() { return effectiveFrom; }
    public OccupationalClassification classification() { return classification; }
    public String reason() { return reason; }
}
