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
import java.time.Clock;
import java.time.LocalDate;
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
    private final Clock clock;

    CompanyCalendarController(HolidayService holidays, AllocationService allocations, Clock clock) {
        this.holidays = holidays;
        this.allocations = allocations;
        this.clock = clock;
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
        return ResponseEntity.status(201).body(holidays.create(body.date(), body.name(), p.asActor()));
    }

    @PutMapping("/api/leave/holidays/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Rename or move a holiday (Admin only). Moving is refused if existing requests cover either date.")
    HolidayView changeHoliday(@AuthenticationPrincipal AppPrincipal p, @PathVariable UUID id,
                              @Valid @RequestBody SaveHoliday body) {
        return holidays.update(id, body.date(), body.name(), body.version(), p.asActor());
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
        return allocations.listForYear(year != null ? year : LocalDate.now(clock).getYear());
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
