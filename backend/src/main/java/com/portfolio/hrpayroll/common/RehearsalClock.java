package com.portfolio.hrpayroll.common;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;

/**
 * The business clock during an isolated synthetic rehearsal: real time plus a fixed offset, valid only while the database marker has not expired
 * (in REAL time). On first use it reads and validates the marker (run id, lifetime, expiry); afterwards every read re-checks the cached expiry, so
 * an application that outlives its rehearsal window cannot fall back to real business time: it throws {@link RehearsalExpiredException} instead.
 * It is never used for authentication, tokens, leases or the Bedrock budget, which stay on the {@link OperationalClock}.
 */
public final class RehearsalClock extends Clock {
    private final Clock real;
    private final Duration offset;
    private final String runId;
    private final RehearsalMarkerSource source;
    private final ZoneId zone;
    private volatile RehearsalTime.Marker marker;

    public RehearsalClock(Clock real, Duration offset, String runId, RehearsalMarkerSource source) {
        this(real, offset, runId, source, ZoneId.of("UTC"));
    }

    private RehearsalClock(Clock real, Duration offset, String runId, RehearsalMarkerSource source, ZoneId zone) {
        this.real = real;
        this.offset = offset;
        this.runId = runId;
        this.source = source;
        this.zone = zone;
    }

    @Override
    public Instant instant() {
        Instant now = real.instant();
        RehearsalTime.Marker m = marker;
        if (m == null) {
            synchronized (this) {
                m = marker;
                if (m == null) {
                    m = source.load();
                    RehearsalTime.requireMarker(m, runId, now);   // throws Refused: unreadable, wrong run, too long, or expired
                    marker = m;
                }
            }
        }
        if (!now.isBefore(m.expiresAt())) {
            throw new RehearsalExpiredException();
        }
        return now.plus(offset);
    }

    /** The marker's real-time expiry (validates the marker on first use). */
    public Instant expiresAt() {
        instant();
        return marker.expiresAt();
    }

    public Duration offset() {
        return offset;
    }

    public String runId() {
        return runId;
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId newZone) {
        RehearsalClock c = new RehearsalClock(real, offset, runId, source, newZone);
        c.marker = marker;
        return c;
    }
}
