package com.portfolio.hrpayroll.common;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import org.springframework.stereotype.Component;

/**
 * The company's calendar and wall-clock time: Asia/Kuala_Lumpur, derived from the business clock. This replaces the
 * private zone constants that individual services used to keep.
 */
@Component
public class CompanyTime {
    public static final ZoneId ZONE = ZoneId.of("Asia/Kuala_Lumpur");

    private final Clock clock;

    public CompanyTime(Clock clock) {
        this.clock = clock;
    }

    public ZoneId zone() {
        return ZONE;
    }

    /** The company's local date now. */
    public LocalDate today() {
        return LocalDate.now(clock.withZone(ZONE));
    }

    /** The business instant now. */
    public Instant now() {
        return clock.instant();
    }

    /** The company's local date and time now. */
    public ZonedDateTime nowLocal() {
        return ZonedDateTime.ofInstant(clock.instant(), ZONE);
    }
}
