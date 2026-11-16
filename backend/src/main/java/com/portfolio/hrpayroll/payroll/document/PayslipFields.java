package com.portfolio.hrpayroll.payroll.document;

import java.util.List;

/** The label keys every reviewed payslip glossary must define in both Bahasa Malaysia and English (plan section 9). */
public final class PayslipFields {
    private PayslipFields() {}

    public static final List<String> KEYS = List.of(
            "title", "employer", "employeeName", "employeeNo", "identity", "wageMonth", "paymentDate",
            "dayCounts", "scheduledNormalWorkingDays", "paidNormalWorkingDays", "annualLeaveDays", "unpaidWorkingDays",
            "prorationEligibleCalendarDays", "prorationCalendarDaysInMonth",
            "earnings", "contractualMonthlyRate", "basicPayable", "overtimeMinutes", "overtimePay", "gross",
            "deductions", "epf", "socso", "skbbk", "eis", "pcb", "totalDeductions", "netPay",
            "employerContributions", "employerTotal", "employerNote");
}
