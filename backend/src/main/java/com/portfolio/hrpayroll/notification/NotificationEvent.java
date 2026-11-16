package com.portfolio.hrpayroll.notification;

/**
 * The events that can produce a notification. The link path belongs to the event and is fixed here: it is derived by
 * the server and never accepted from a request. Payroll and payslip events are reserved by the database but have no
 * producer yet.
 */
public enum NotificationEvent {
    LEAVE_SUBMITTED("/approvals"),
    LEAVE_CANCELLED("/approvals"),
    LEAVE_APPROVED("/leave"),
    LEAVE_REJECTED("/leave"),
    OVERTIME_SUBMITTED("/approvals"),
    OVERTIME_APPROVED("/overtime"),
    OVERTIME_REJECTED("/overtime"),
    SUBSTITUTE_SCHEDULED("/substitute-days"),
    /** Payroll lifecycle events reach only the Admin or the Payroll Officer, never an Employee (AC-NOT-3, the V6 check). */
    PAYROLL_SUBMITTED("/payroll"),
    PAYROLL_SENT_BACK("/payroll"),
    PAYROLL_APPROVED("/payroll"),
    PAYROLL_REOPENED("/payroll"),
    PAYROLL_PAID("/payroll"),
    /** An issued payslip PDF is ready: addressed to the employee it belongs to. */
    PAYSLIP_AVAILABLE("/payslips");

    private final String linkPath;

    NotificationEvent(String linkPath) {
        this.linkPath = linkPath;
    }

    public String linkPath() {
        return linkPath;
    }
}
