package com.portfolio.hrpayroll.employee;

import com.portfolio.hrpayroll.employee.Declarations.PayrollSupport;
import com.portfolio.hrpayroll.employee.Declarations.SupportAssessment;
import com.portfolio.hrpayroll.employee.Declarations.TaxDeclarations;
import com.portfolio.hrpayroll.identity.Role;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Role-specific response projections. Authorization is enforced by choosing the projection on the server:
 * the Officer type has no field that could carry a full identity number, a date of birth or any contact detail.
 */
public final class EmployeeViews {
    private EmployeeViews() {}

    public record SalaryVersionView(UUID id, LocalDate effectiveFrom, BigDecimal monthlyBasicSalary, String reason) {}

    /** Admin only. Full identity number and contact details. */
    public record AdminEmployeeView(String projection, UUID id, String employeeNo, String fullName,
                                    String identityNumber, LocalDate dateOfBirth, String citizenship,
                                    String loginEmail, String phone, Role role, LocalDate joinDate,
                                    LocalDate lastWorkingDay, TaxDeclarations declarations,
                                    SupportAssessment payrollSupport, List<SalaryVersionView> salaryHistory,
                                    long version, Instant createdAt, Instant updatedAt) {}

    /** Payroll Officer: payroll-necessary fields only. Masked identity number; no contacts, no date of birth. */
    public record OfficerEmployeeView(String projection, UUID id, String employeeNo, String fullName,
                                      String maskedIdentityNumber, Role role, LocalDate joinDate,
                                      LocalDate lastWorkingDay, TaxDeclarations declarations,
                                      SupportAssessment payrollSupport, List<SalaryVersionView> salaryHistory) {}

    /** The signed-in person's own profile. Identity number stays masked; no salary or payroll-support assessment. */
    public record SelfProfileView(String projection, UUID id, String employeeNo, String fullName,
                                  String maskedIdentityNumber, LocalDate dateOfBirth, String loginEmail,
                                  String phone, Role role, LocalDate joinDate, LocalDate lastWorkingDay,
                                  TaxDeclarations declarations) {}

    public record AdminEmployeeSummary(UUID id, String employeeNo, String fullName, String loginEmail, Role role,
                                       LocalDate joinDate, LocalDate lastWorkingDay, PayrollSupport payrollSupport) {}

    public record OfficerEmployeeSummary(UUID id, String employeeNo, String fullName, Role role,
                                         LocalDate joinDate, LocalDate lastWorkingDay,
                                         PayrollSupport payrollSupport) {}

    public record PageView<T>(List<T> items, int page, int size, long totalElements, int totalPages) {}

    /** Local mode: the generated first password, returned exactly once to the Admin and never stored or logged. Hosted mode: null. */
    public record CreatedEmployeeView(AdminEmployeeView employee, String initialPassword) {}

    public record AuditEntryView(UUID id, Instant occurredAt, String actor, String action,
                                 Map<String, Object> summary) {}
}
