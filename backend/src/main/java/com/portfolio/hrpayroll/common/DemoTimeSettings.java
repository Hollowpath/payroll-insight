package com.portfolio.hrpayroll.common;

import java.time.Duration;
import java.time.format.DateTimeParseException;

/**
 * Validation of the local demo business-time setting. The business clock normally follows real time. For a local
 * demonstration it may run as an <em>advancing offset</em> from real time chosen once at startup (never frozen). The
 * setting is rejected unless it is explicitly enabled on the {@code local} profile, is a well-formed ISO-8601 duration and
 * lies within {@link #MAX_OFFSET} either way. It is configuration of the demonstration only and never reaches the
 * operational clock.
 */
public final class DemoTimeSettings {
    /** The documented safe bound: a year and a little more, so any 2026 month can be reached from any other. */
    public static final Duration MAX_OFFSET = Duration.ofDays(400);

    private DemoTimeSettings() {}

    /**
     * @return the offset to apply, or {@code null} when the business clock follows real time
     * @throws IllegalStateException with a safe message when the configuration is not allowed
     */
    public static Duration resolve(boolean enabled, String rawOffset, boolean localProfile) {
        String raw = rawOffset == null ? "" : rawOffset.trim();
        if (!enabled) {
            if (!raw.isEmpty()) {
                throw new IllegalStateException("app.demo.time.offset is set but app.demo.time.enabled is not true. "
                        + "Remove the offset, or enable demo time explicitly on the local profile.");
            }
            return null;
        }
        if (!localProfile) {
            throw new IllegalStateException("Demo business time can be enabled only on the 'local' profile.");
        }
        if (raw.isEmpty()) {
            throw new IllegalStateException("app.demo.time.enabled is true but app.demo.time.offset is missing. "
                    + "Use an ISO-8601 duration such as -P320D.");
        }
        Duration offset;
        try {
            offset = Duration.parse(raw);
        } catch (DateTimeParseException e) {
            throw new IllegalStateException("app.demo.time.offset is not a valid ISO-8601 duration (for example -P320D "
                    + "or PT36H).");
        }
        if (offset.abs().compareTo(MAX_OFFSET) > 0) {
            throw new IllegalStateException("app.demo.time.offset is outside the safe bound of " + MAX_OFFSET.toDays()
                    + " days either way.");
        }
        return offset;
    }
}
