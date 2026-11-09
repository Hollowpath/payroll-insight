package com.portfolio.hrpayroll.leave;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;

public final class LeaveRequests {
    private LeaveRequests() {}

    public record SubmitLeave(@NotNull LeaveType leaveType, @NotNull LocalDate startDate, @NotNull LocalDate endDate,
                              @Size(max = 500) String reason) {}

    /** The rejection reason is optional: whether it must be mandatory is an open product decision ([P] in the specs). */
    public record Decision(@Size(max = 500) String reason) {}

    public record SaveHoliday(@NotNull LocalDate date, @NotBlank @Size(max = 100) String name, Long version) {}

    public record SaveAllocation(@NotNull Integer entitlementDays, @NotBlank @Size(max = 300) String reason,
                                 Long expectedVersion) {}
}
