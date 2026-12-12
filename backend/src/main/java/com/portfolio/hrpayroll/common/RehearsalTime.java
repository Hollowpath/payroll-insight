package com.portfolio.hrpayroll.common;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The rules for the isolated synthetic rehearsal clock, as pure functions. This is NOT the local demonstration clock ({@link DemoTimeSettings}),
 * which hosted mode still refuses. The rehearsal clock exists only for a disposable hosted rehearsal and is allowed only when ALL of these hold:
 * the {@code hosted} and {@code rehearsal} profiles are both active (and {@code local} is not); the app origin is a reserved name (the domain-free,
 * restricted-ingress launch); the offset is a well-formed ISO-8601 duration within the bound; a run id is configured; and the database holds a
 * marker row for that run id that has not expired (real time) and lives at most {@link #MAX_LIFETIME}. The marker is written with owner
 * credentials; the runtime role can only read it. Every refusal names the setting, never a value.
 */
public final class RehearsalTime {
    public static final Duration MAX_OFFSET = Duration.ofDays(400);
    public static final Duration MAX_LIFETIME = Duration.ofHours(24);
    private static final List<String> RESERVED_SUFFIXES = List.of(".test", ".example", ".internal");
    private static final Pattern RUN_ID = Pattern.compile("^[A-Za-z0-9._-]{6,40}$");

    private RehearsalTime() {}

    /** What the database says about this rehearsal; read-only for the application. */
    public record Marker(String runId, Instant createdAt, Instant expiresAt) {}

    /** The validated configuration. */
    public record Settings(Duration offset, String runId) {}

    /** The marker could not be read at all, or does not match: refused at startup. */
    public static final class Refused extends IllegalStateException {
        public Refused(String message) {
            super(message);
        }
    }

    /**
     * @return the settings, or {@code null} when the rehearsal clock is not configured at all
     * @throws Refused when anything is half-configured or not allowed
     */
    public static Settings resolve(boolean enabled, String rawOffset, String rawRunId, boolean hosted, boolean rehearsalProfile,
                                   boolean localProfile, String appOrigin) {
        String offsetText = rawOffset == null ? "" : rawOffset.trim();
        String runId = rawRunId == null ? "" : rawRunId.trim();
        if (!enabled) {
            if (rehearsalProfile) {
                throw new Refused("Refusing to start: the 'rehearsal' profile is active but app.rehearsal.time.enabled is not true.");
            }
            if (!offsetText.isEmpty() || !runId.isEmpty()) {
                throw new Refused("Refusing to start: app.rehearsal.time.offset or app.rehearsal.run-id is set but app.rehearsal.time.enabled is not true.");
            }
            return null;
        }
        if (localProfile) {
            throw new Refused("Refusing to start: the rehearsal clock cannot be combined with the 'local' profile.");
        }
        if (!hosted || !rehearsalProfile) {
            throw new Refused("Refusing to start: the rehearsal clock needs both the 'hosted' and the 'rehearsal' profiles.");
        }
        if (!reservedOrigin(appOrigin)) {
            throw new Refused("Refusing to start: the rehearsal clock is allowed only when app.hosted.app-origin uses a reserved name (.test, .example or .internal), "
                    + "that is, the domain-free rehearsal launch.");
        }
        if (!RUN_ID.matcher(runId).matches()) {
            throw new Refused("Refusing to start: app.rehearsal.run-id is missing or not a plain token of 6 to 40 characters.");
        }
        if (offsetText.isEmpty()) {
            throw new Refused("Refusing to start: app.rehearsal.time.offset is missing (an ISO-8601 duration such as -P320D).");
        }
        Duration offset;
        try {
            offset = Duration.parse(offsetText);
        } catch (DateTimeParseException e) {
            throw new Refused("Refusing to start: app.rehearsal.time.offset is not a valid ISO-8601 duration.");
        }
        if (offset.abs().compareTo(MAX_OFFSET) > 0) {
            throw new Refused("Refusing to start: app.rehearsal.time.offset is outside the safe bound of " + MAX_OFFSET.toDays() + " days either way.");
        }
        return new Settings(offset, runId);
    }

    static boolean reservedOrigin(String origin) {
        if (origin == null || origin.isBlank()) return false;
        try {
            String host = URI.create(origin.trim()).getHost();
            if (host == null) return false;
            String h = host.toLowerCase(Locale.ROOT);
            return RESERVED_SUFFIXES.stream().anyMatch(h::endsWith);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Startup and first-use check of the database marker against the configured run id and real time. */
    public static void requireMarker(Marker marker, String configuredRunId, Instant realNow) {
        if (marker == null) {
            throw new Refused("Refusing to start: the database has no rehearsal marker (it is written with owner credentials by the rehearsal launch).");
        }
        if (!marker.runId().equals(configuredRunId)) {
            throw new Refused("Refusing to start: the database's rehearsal marker belongs to a different run than app.rehearsal.run-id.");
        }
        if (marker.expiresAt() == null || marker.createdAt() == null || marker.expiresAt().isAfter(marker.createdAt().plus(MAX_LIFETIME))) {
            throw new Refused("Refusing to start: the rehearsal marker's lifetime is missing or longer than " + MAX_LIFETIME.toHours() + " hours.");
        }
        if (!realNow.isBefore(marker.expiresAt())) {
            throw new Refused("Refusing to start: the rehearsal marker has expired (real time).");
        }
    }
}
