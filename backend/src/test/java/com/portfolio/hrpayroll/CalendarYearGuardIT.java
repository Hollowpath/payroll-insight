package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.portfolio.hrpayroll.OvertimeTestConfigs.ControllableMonthGuard;
import com.portfolio.hrpayroll.OvertimeTestConfigs.StubMonthGuardConfig;
import com.portfolio.hrpayroll.OvertimeTestConfigs.TestClockConfig;
import com.portfolio.hrpayroll.leave.PayrollMonthGuard.Change;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;

/** The existing payroll-month guard still governs holiday add, move and delete, and status changes do not consult it. */
@Import({TestClockConfig.class, StubMonthGuardConfig.class})
class CalendarYearGuardIT extends OvertimeTestBase {
    @Autowired ControllableMonthGuard guard;

    @BeforeEach
    void resetGuard() {
        guard.reset();
        draftYear(2026);
    }

    @Test
    void aLockedMonthStillRefusesHolidayAddMoveAndDeleteAndNothingIsWritten() throws Exception {
        JsonNode h = call(post("/api/leave/holidays"), admin, Map.of("date", "2026-08-13", "name", "Synthetic", "type", "OPTIONAL_COMPANY_PAID"), 201);
        assertThat(guard.callsFor(Change.CALENDAR_EDIT)).isEqualTo(1);
        guard.lock(YearMonth.of(2026, 8));
        long audits = count("SELECT count(*) FROM audit_event");

        call(post("/api/leave/holidays"), admin, Map.of("date", "2026-08-12", "name", "Synthetic", "type", "OPTIONAL_COMPANY_PAID"), 409);
        call(put("/api/leave/holidays/" + h.get("id").asText()), admin,
                Map.of("date", "2026-08-14", "name", "Synthetic", "version", 0), 409);
        call(delete("/api/leave/holidays/" + h.get("id").asText()), admin, null, 409);
        assertThat(count("SELECT count(*) FROM holiday")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM audit_event")).isEqualTo(audits);

        // A name-only correction never touches the calendar, so the guard is not consulted for it.
        int calls = guard.callsFor(Change.CALENDAR_EDIT);
        call(put("/api/leave/holidays/" + h.get("id").asText()), admin,
                Map.of("date", "2026-08-13", "name", "Renamed", "version", 0), 200);
        assertThat(guard.callsFor(Change.CALENDAR_EDIT)).isEqualTo(calls);
    }

    /**
     * Payroll Step 10 (plan 5.3, CALENDAR_COMPLETE): completing or reopening the payroll year's calendar changes an input of
     * every month, so it consults the guard naming all twelve months; a locked (Submitted, Approved or Paid) month refuses it
     * and nothing changes. This replaces the pre-payroll assumption that status changes never consult the guard.
     */
    @Test
    void completeAndReopenConsultTheGuardForEveryMonthOfThePayrollYear() throws Exception {
        guard.lock(YearMonth.of(2026, 8));
        call(post("/api/leave/calendar-years/2026/complete"), admin, Map.of("noticeConfirmed", true), 409);
        assertThat(statusOf(2026)).isEqualTo("DRAFT");
        assertThat(guard.callsFor(Change.CALENDAR_COMPLETE)).isEqualTo(1);
        guard.reset();
        completeOk(2026);
        assertThat(guard.callsFor(Change.CALENDAR_COMPLETE)).isEqualTo(1);
        // A month locked after completion refuses the reopen and the year stays Complete.
        guard.lock(YearMonth.of(2026, 12));
        call(post("/api/leave/calendar-years/2026/reopen"), admin, Map.of("reason", "x"), 409);
        assertThat(statusOf(2026)).isEqualTo("COMPLETE");
        guard.reset();
        call(post("/api/leave/calendar-years/2026/reopen"), admin, Map.of("reason", "x"), 200);
        assertThat(statusOf(2026)).isEqualTo("DRAFT");
        assertThat(guard.callsFor(Change.CALENDAR_COMPLETE)).isEqualTo(1);
        // Another year has no payroll month, so the guard is not consulted for it.
        guard.reset();
        draftYear(2025);
        completeOk(2025);
        assertThat(guard.callsFor(Change.CALENDAR_COMPLETE)).isZero();
        assertThat(LocalDate.of(2026, 8, 13)).isNotNull();
    }

    private String statusOf(int year) {
        return OWNER_JDBC.queryForObject("SELECT coalesce((SELECT status FROM holiday_calendar_year WHERE calendar_year = ?), 'DRAFT')", String.class, year);
    }
}
