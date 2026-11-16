package com.portfolio.hrpayroll.leave;

import com.portfolio.hrpayroll.leave.LeaveRequests.SaveAllocation;
import com.portfolio.hrpayroll.leave.LeaveRequests.SaveHoliday;
import com.portfolio.hrpayroll.leave.LeaveViews.AllocationHistoryEntry;
import com.portfolio.hrpayroll.leave.LeaveViews.AllocationRow;
import com.portfolio.hrpayroll.leave.LeaveViews.Balance;
import com.portfolio.hrpayroll.leave.LeaveViews.HolidayView;
import com.portfolio.hrpayroll.security.AppPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import com.portfolio.hrpayroll.common.CompanyTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Admin-managed company holidays and yearly annual-leave allocations. Everyone signed in may read holidays. */
@RestController
@Tag(name = "Company calendar and allocations")
class CompanyCalendarController {
    private final HolidayService holidays;
    private final AllocationService allocations;
    private final CalendarYearService calendarYears;
    private final CompanyTime companyTime;

    CompanyCalendarController(HolidayService holidays, AllocationService allocations, CalendarYearService calendarYears,
                              CompanyTime companyTime) {
        this.holidays = holidays;
        this.allocations = allocations;
        this.calendarYears = calendarYears;
        this.companyTime = companyTime;
    }

    /** The Reopen reason is trimmed and checked by the service (1..500 characters after trimming). */
    record ReopenCalendarYear(String reason) {}

    @GetMapping("/api/leave/calendar-years/{year}")
    @Operation(summary = "Draft/Complete status of a holiday-calendar year (anyone signed in; no row means Draft)")
    CalendarYearService.CalendarYearView calendarYear(@PathVariable int year) {
        return calendarYears.view(year);
    }

    @PostMapping("/api/leave/calendar-years/{year}/complete")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Mark a calendar year Complete under the D-60 rules (Admin only).",
            description = "Needs the company jurisdiction, no unclassified holiday, exactly one of each mandatory "
                    + "category, exactly six selected holidays, the replacement rows and noticeConfirmed = true. "
                    + "Overtime for the year can then be submitted.")
    CalendarYearService.CalendarYearView completeYear(@AuthenticationPrincipal AppPrincipal p, @PathVariable int year,
                                                       @RequestBody(required = false) LeaveRequests.CompleteCalendarYear body) {
        return calendarYears.complete(year, body == null ? null : body.noticeConfirmed(), p.asActor());
    }

    @PostMapping("/api/leave/calendar-years/{year}/reopen")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Reopen a Complete calendar year to Draft (Admin only, reason required)",
            description = "Existing overtime entries are left unchanged; submission is blocked while the year is Draft.")
    CalendarYearService.CalendarYearView reopenYear(@AuthenticationPrincipal AppPrincipal p, @PathVariable int year,
                                                    @RequestBody ReopenCalendarYear body) {
        return calendarYears.reopen(year, body.reason(), p.asActor());
    }

    @GetMapping("/api/leave/holidays")
    @Operation(summary = "Company holidays (optionally for one year)")
    List<HolidayView> listHolidays(@RequestParam(required = false) Integer year) {
        return holidays.list(year);
    }

    @PostMapping("/api/leave/holidays")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Add a holiday (Admin only). Refused if pending/approved requests already cover the date.")
    ResponseEntity<HolidayView> addHoliday(@AuthenticationPrincipal AppPrincipal p, @Valid @RequestBody SaveHoliday body) {
        return ResponseEntity.status(201).body(holidays.create(body.date(), body.name(), body.type(),
                body.mandatoryKind(), p.asActor()));
    }

    @PutMapping("/api/leave/holidays/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Rename or move a holiday (Admin only). Moving is refused if existing requests cover either date.")
    HolidayView changeHoliday(@AuthenticationPrincipal AppPrincipal p, @PathVariable UUID id,
                              @Valid @RequestBody SaveHoliday body) {
        return holidays.update(id, body.date(), body.name(), body.version(), body.type(), body.mandatoryKind(),
                p.asActor());
    }

    @PostMapping("/api/leave/holidays/binding-federal")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Record a binding additional Federal holiday mid-year (Admin only, explicit confirmation)",
            description = "Always recordable (D-63). Affected pending and approved leave is recounted, missing substitute "
                    + "entitlements are created and conflicting overtime is administratively invalidated, atomically.")
    ResponseEntity<HolidayService.BindingResult> bindingFederal(@AuthenticationPrincipal AppPrincipal p,
                                                                @Valid @RequestBody LeaveRequests.BindingHoliday body) {
        return ResponseEntity.status(201).body(holidays.recordBindingFederal(body.date(), body.name(), body.confirmed(),
                p.asActor()));
    }

    @PostMapping("/api/leave/holidays/optional-adoption")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Adopt an optional State event as a company-paid holiday (Admin only, year reopened, confirmed)",
            description = "D-69: the year must be Draft and every affected payroll month open. Same effects as a binding holiday.")
    ResponseEntity<HolidayService.BindingResult> optionalAdoption(@AuthenticationPrincipal AppPrincipal p,
                                                                  @Valid @RequestBody LeaveRequests.BindingHoliday body) {
        return ResponseEntity.status(201).body(holidays.adoptOptional(body.date(), body.name(), body.confirmed(),
                p.asActor()));
    }

    @PostMapping("/api/leave/holidays/{id}/classify")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Classify a legacy unclassified holiday (Admin only, Draft years only, audited)")
    HolidayView classifyHoliday(@AuthenticationPrincipal AppPrincipal p, @PathVariable UUID id,
                                @Valid @RequestBody LeaveRequests.ClassifyHoliday body) {
        return holidays.classify(id, body.type(), body.mandatoryKind(), body.version(), p.asActor());
    }

    @DeleteMapping("/api/leave/holidays/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Remove a holiday (Admin only). Refused if existing requests cover the date.")
    ResponseEntity<Void> removeHoliday(@AuthenticationPrincipal AppPrincipal p, @PathVariable UUID id,
                                       @RequestParam(required = false) Long version) {
        holidays.delete(id, version, p.asActor());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/api/leave/allocations")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Every employee's annual-leave entitlement and balance for a year (Admin only)")
    List<AllocationRow> listAllocations(@RequestParam(required = false) Integer year) {
        return allocations.listForYear(year != null ? year : companyTime.today().getYear());
    }

    @PutMapping("/api/leave/allocations/{employeeId}/{year}")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Assign or change a yearly entitlement (Admin only; reason required; audited)")
    Balance setAllocation(@AuthenticationPrincipal AppPrincipal p, @PathVariable UUID employeeId, @PathVariable int year,
                          @Valid @RequestBody SaveAllocation body) {
        return allocations.set(employeeId, year, body.entitlementDays(), body.reason(), body.expectedVersion(),
                p.asActor());
    }

    @GetMapping("/api/leave/allocations/{employeeId}/{year}/history")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Entitlement change history (Admin only)")
    List<AllocationHistoryEntry> allocationHistory(@PathVariable UUID employeeId, @PathVariable int year) {
        return allocations.history(employeeId, year);
    }
}
