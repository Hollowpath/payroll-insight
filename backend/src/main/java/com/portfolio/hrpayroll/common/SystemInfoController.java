package com.portfolio.hrpayroll.common;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import org.springframework.core.env.Environment;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Clock disclosure for the signed-in user. It reports whether the business date is a local demonstration offset and, if
 * so, the business date and time. It never exposes the operational (real) clock, the configured offset or any secret, EXCEPT during an isolated synthetic
 * rehearsal (RehearsalClock), where it shows the business time, the real time and the rehearsal's real-time end so no screen can be mistaken for real time.
 */
@RestController
@RequestMapping("/api/system")
@Tag(name = "System")
class SystemInfoController {
    /** Safe fields only. {@code businessNow} and {@code businessDate} are null unless demo time is active. */
    record SystemInfo(String timeZone, boolean demoTimeActive, Instant businessNow, LocalDate businessDate,
                      boolean rehearsalActive, Instant realNow, Instant rehearsalExpiresAt) {}

    /** A real offset is shown as demo time only when it exceeds clock jitter between two reads. */
    private static final Duration ACTIVE_THRESHOLD = Duration.ofSeconds(5);

    private final Clock clock;
    private final CompanyTime companyTime;
    private final OperationalClock operational;

    SystemInfoController(Clock clock, CompanyTime companyTime, OperationalClock operational, Environment environment) {
        this.clock = clock;
        this.companyTime = companyTime;
        this.operational = operational;
    }

    @GetMapping("/info")
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "Business-clock disclosure (any signed-in user)",
            description = "demoTimeActive is true only when the business date is a local demonstration offset from real time.")
    SystemInfo info() {
        if (clock instanceof RehearsalClock rehearsal) {
            // The isolated synthetic rehearsal discloses BOTH clocks and its real-time end, on every page. Synthetic data only.
            return new SystemInfo(CompanyTime.ZONE.getId(), false, clock.instant(), companyTime.today(), true,
                    operational.clock().instant(), rehearsal.expiresAt());
        }
        Duration difference = Duration.between(operational.clock().instant(), clock.instant()).abs();
        boolean active = difference.compareTo(ACTIVE_THRESHOLD) > 0;
        return new SystemInfo(CompanyTime.ZONE.getId(), active, active ? clock.instant() : null,
                active ? companyTime.today() : null, false, null, null);
    }
}
