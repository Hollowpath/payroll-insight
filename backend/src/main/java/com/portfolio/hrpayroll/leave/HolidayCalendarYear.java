package com.portfolio.hrpayroll.leave;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;

/** Status of one holiday-calendar year. Completion metadata exists exactly when the status is COMPLETE (database check). */
@Entity
@Table(name = "holiday_calendar_year")
public class HolidayCalendarYear {
    @Id
    @Column(name = "calendar_year")
    int calendarYear;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    CalendarYearStatus status = CalendarYearStatus.DRAFT;
    @Column(name = "completed_by")
    UUID completedBy;
    @Column(name = "completed_at")
    Instant completedAt;
    @Version
    long version;
    @Column(name = "updated_at", nullable = false)
    Instant updatedAt;

    protected HolidayCalendarYear() {}

    public HolidayCalendarYear(int calendarYear, CalendarYearStatus status, UUID completedBy, Instant completedAt,
                               Instant now) {
        this.calendarYear = calendarYear;
        this.status = status;
        this.completedBy = completedBy;
        this.completedAt = completedAt;
        this.updatedAt = now;
    }

    public int calendarYear() { return calendarYear; }
    public CalendarYearStatus status() { return status; }
    public UUID completedBy() { return completedBy; }
    public Instant completedAt() { return completedAt; }
    public long version() { return version; }
}
