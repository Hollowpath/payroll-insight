package com.portfolio.hrpayroll.leave;

import com.portfolio.hrpayroll.identity.Role;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** Response shapes for the leave module. No identity numbers, contact details or pay amounts appear anywhere. */
public final class LeaveViews {
    private LeaveViews() {}

    public record MonthCount(LocalDate monthStart, int countedDays) {}

    public record LeaveRequestView(UUID id, UUID employeeId, String employeeNo, String employeeName, Role requesterRole,
                                   LeaveType leaveType, LocalDate startDate, LocalDate endDate, int countedDays,
                                   List<MonthCount> months, String reason, LeaveStatus status, Instant submittedAt,
                                   String decidedByName, Instant decidedAt, String decisionReason, Instant cancelledAt,
                                   long version) {
        LeaveRequestView withMonths(List<MonthCount> m) {
            return new LeaveRequestView(id, employeeId, employeeNo, employeeName, requesterRole, leaveType, startDate,
                    endDate, countedDays, m, reason, status, submittedAt, decidedByName, decidedAt, decisionReason,
                    cancelledAt, version);
        }
    }

    /** entitlement = used + reserved + available (available never negative). */
    public record Balance(int year, boolean allocated, int entitlement, int used, int reserved, int available,
                          Long allocationVersion) {}

    public record Preview(int countedDays, List<MonthCount> months, Balance balance, Integer availableAfter) {}

    public record ApprovalsView(List<LeaveRequestView> items, long pendingCount, long overtimePendingCount) {}

    /** A calendar entry: its D-60 type, the mandatory category (MANDATORY only) and, for a derived replacement, its origin. */
    public record HolidayView(UUID id, LocalDate date, String name, long version, HolidayType type,
                              MandatoryKind mandatoryKind, UUID replacesHolidayId, String replacementReason) {}

    public record AllocationRow(UUID employeeId, String employeeNo, String employeeName, Role role, LocalDate joinDate,
                                LocalDate lastWorkingDay, Balance balance) {}

    public record AllocationHistoryEntry(UUID id, int year, Integer previousDays, int newDays, String reason,
                                         String changedByName, Instant changedAt) {}
}
