package com.portfolio.hrpayroll.employee;

import com.portfolio.hrpayroll.employee.Declarations.Dependants;
import com.portfolio.hrpayroll.employee.Declarations.MaritalStatus;
import com.portfolio.hrpayroll.employee.Declarations.TaxResidency;
import com.portfolio.hrpayroll.identity.Role;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;

public final class EmployeeRequests {
    private EmployeeRequests() {}

    public record CreateEmployeeRequest(
            @NotBlank @Size(min = 2, max = 120) String fullName,
            @NotBlank @Size(max = 20) String identityNumber,
            @NotNull LocalDate dateOfBirth,
            @NotBlank String citizenship,
            @NotBlank @Email @Size(max = 254) String loginEmail,
            @Size(max = 20) String phone,
            @NotNull Role role,
            @NotNull LocalDate joinDate,
            @NotNull @DecimalMin(value = "0.01", message = "must be greater than zero")
            @DecimalMax(value = "999999.99", message = "must not exceed 999999.99")
            @Digits(integer = 6, fraction = 2, message = "must have at most 2 decimal places") BigDecimal monthlyBasicSalary,
            TaxResidency taxResidency,
            MaritalStatus maritalStatus,
            Dependants dependants) {}

    public record UpdateEmployeeRequest(
            @NotBlank @Size(min = 2, max = 120) String fullName,
            @NotBlank @Size(max = 20) String identityNumber,
            @NotNull LocalDate dateOfBirth,
            @NotBlank @Email @Size(max = 254) String loginEmail,
            @Size(max = 20) String phone,
            @NotNull LocalDate joinDate,
            LocalDate lastWorkingDay,
            TaxResidency taxResidency,
            MaritalStatus maritalStatus,
            Dependants dependants,
            @NotNull Long version,
            /** Only for a join-date correction into a month earlier than the first salary: the salary that starts then. */
            @DecimalMin(value = "0.01", message = "must be greater than zero")
            @DecimalMax(value = "999999.99", message = "must not exceed 999999.99")
            @Digits(integer = 6, fraction = 2, message = "must have at most 2 decimal places") BigDecimal joinMonthSalary) {}

    /** The reason is stored trimmed; a blank one is refused. A date before the join date is refused by the service. */
    public record DeclareClassificationRequest(
            @NotNull OccupationalClassification classification,
            @NotNull LocalDate effectiveFrom,
            @NotBlank @Size(max = 200) String reason) {}

    public record AddSalaryVersionRequest(
            @NotNull LocalDate effectiveFrom,
            @NotNull @DecimalMin(value = "0.01", message = "must be greater than zero")
            @DecimalMax(value = "999999.99", message = "must not exceed 999999.99")
            @Digits(integer = 6, fraction = 2, message = "must have at most 2 decimal places") BigDecimal monthlyBasicSalary,
            @NotBlank @Size(max = 200) String reason) {}
}
