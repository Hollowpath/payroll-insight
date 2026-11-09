package com.portfolio.hrpayroll.employee;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** One effective-dated salary period start. History is only ever added to, never overwritten. */
@Entity
@Table(name = "salary_version")
public class SalaryVersion {
    @Id
    UUID id;
    @Column(name = "employee_id", nullable = false)
    UUID employeeId;
    @Column(name = "effective_from", nullable = false)
    LocalDate effectiveFrom;
    @Column(name = "monthly_basic_salary", nullable = false, precision = 12, scale = 2)
    BigDecimal monthlyBasicSalary;
    @Column(nullable = false)
    String reason;
    @Column(name = "created_at", nullable = false)
    Instant createdAt;
    @Column(name = "created_by")
    UUID createdBy;

    protected SalaryVersion() {}

    SalaryVersion(UUID employeeId, LocalDate effectiveFrom, BigDecimal salary, String reason, Instant now,
                  UUID createdBy) {
        this.id = UUID.randomUUID();
        this.employeeId = employeeId;
        this.effectiveFrom = effectiveFrom;
        this.monthlyBasicSalary = salary;
        this.reason = reason;
        this.createdAt = now;
        this.createdBy = createdBy;
    }
}
