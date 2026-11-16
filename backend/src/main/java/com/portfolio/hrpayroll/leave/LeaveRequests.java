package com.portfolio.hrpayroll.leave;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;

public final class LeaveRequests {
    private LeaveRequests() {}

    public record SubmitLeave(@NotNull LeaveType leaveType, @NotNull LocalDate startDate, @NotNull LocalDate endDate,
                              @Size(max = 500) String reason) {}

    /** Shared by approve and reject. The note is optional on approval; LeaveService requires a nonblank one on rejection. */
    public record Decision(@Size(max = 500) String reason) {}

    /** {@code type} is required when adding; {@code mandatoryKind} only for MANDATORY. Both are optional when editing. */
    public record SaveHoliday(@NotNull LocalDate date, @NotBlank @Size(max = 100) String name, Long version,
                              HolidayType type, MandatoryKind mandatoryKind) {}

    /** Classifies a legacy UNCLASSIFIED holiday (Draft years only). */
    public record ClassifyHoliday(@NotNull HolidayType type, MandatoryKind mandatoryKind, Long version) {}

    /** Completing a year needs the Admin's explicit confirmation that the annual notice was displayed (D-60). */
    public record CompleteCalendarYear(Boolean noticeConfirmed) {}

    /** A mid-year binding Federal holiday or an adopted optional event; {@code confirmed} must be true (D-63, D-69). */
    public record BindingHoliday(@NotNull LocalDate date, @NotBlank @Size(max = 100) String name, Boolean confirmed) {}

    /** The Admin's choice of date for a substitute day; {@code version} guards against a concurrent change. */
    public record ScheduleSubstitute(@NotNull LocalDate scheduledDate, Long version) {}

    public record SaveAllocation(@NotNull Integer entitlementDays, @NotBlank @Size(max = 300) String reason,
                                 Long expectedVersion) {}
}
