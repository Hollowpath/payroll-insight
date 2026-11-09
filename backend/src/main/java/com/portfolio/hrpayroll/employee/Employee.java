package com.portfolio.hrpayroll.employee;

import com.portfolio.hrpayroll.employee.Declarations.Dependants;
import com.portfolio.hrpayroll.employee.Declarations.MaritalStatus;
import com.portfolio.hrpayroll.employee.Declarations.TaxDeclarations;
import com.portfolio.hrpayroll.employee.Declarations.TaxResidency;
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

/** Persistence entity. Never returned by the API: responses use role-specific projections. */
@Entity
@Table(name = "employee")
public class Employee {
    @Id
    UUID id;
    @Column(name = "employee_no", nullable = false)
    String employeeNo;
    @Column(name = "full_name", nullable = false)
    String fullName;
    @Column(name = "identity_number", nullable = false, length = 12)
    String identityNumber;
    @Column(name = "date_of_birth", nullable = false)
    LocalDate dateOfBirth;
    @Column(nullable = false)
    String citizenship = "MALAYSIAN";
    String phone;
    @Column(name = "join_date", nullable = false)
    LocalDate joinDate;
    @Column(name = "last_working_day")
    LocalDate lastWorkingDay;
    @Enumerated(EnumType.STRING)
    @Column(name = "tax_residency", nullable = false)
    TaxResidency taxResidency = TaxResidency.NOT_DECLARED;
    @Enumerated(EnumType.STRING)
    @Column(name = "marital_status", nullable = false)
    MaritalStatus maritalStatus = MaritalStatus.NOT_DECLARED;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    Dependants dependants = Dependants.NOT_DECLARED;
    @Version
    long version;
    @Column(name = "created_at", nullable = false)
    Instant createdAt;
    @Column(name = "updated_at", nullable = false)
    Instant updatedAt;

    protected Employee() {}

    Employee(UUID id, String employeeNo, Instant now) {
        this.id = id;
        this.employeeNo = employeeNo;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public UUID getId() { return id; }

    TaxDeclarations declarations() {
        return new TaxDeclarations(taxResidency, maritalStatus, dependants);
    }

    void applyDeclarations(TaxDeclarations d) {
        this.taxResidency = d.taxResidency();
        this.maritalStatus = d.maritalStatus();
        this.dependants = d.dependants();
    }
}
