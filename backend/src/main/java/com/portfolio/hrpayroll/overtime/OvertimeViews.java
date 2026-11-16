package com.portfolio.hrpayroll.overtime;

import com.portfolio.hrpayroll.identity.Role;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public final class OvertimeViews {
    private OvertimeViews() {}

    /**
     * An employee's own overtime entry. It deliberately carries no calculated pay amount, rate or salary: employees see
     * hours and status only (AC-OT-7), and pay is not calculated anywhere in this phase.
     */
    public record OvertimeEntryView(UUID id, LocalDate workDate, int minutes, String reason, String status,
                                    Instant submittedAt, Instant decidedAt, String decisionReason,
                                    Instant invalidatedAt, String invalidationReason) {}

    /**
     * An entry as the approver sees it (list and decision response): who asked, for what, and the decision. Like the
     * employee's own view it carries no calculated pay amount, rate or salary.
     */
    public record OvertimeApprovalView(UUID id, UUID employeeId, String employeeNo, String employeeName,
                                       Role requesterRole, LocalDate workDate, int minutes, String reason, String status,
                                       Instant submittedAt, String decidedByName, Instant decidedAt,
                                       String decisionReason, long version, Instant invalidatedAt,
                                       String invalidatedByName, String invalidationReason) {}

    /** The approver's inbox with the live count of pending entries they may decide. */
    public record OvertimeApprovalsView(List<OvertimeApprovalView> items, long pendingCount) {}
}
