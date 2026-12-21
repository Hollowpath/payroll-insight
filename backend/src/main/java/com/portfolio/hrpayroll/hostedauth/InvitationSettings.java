package com.portfolio.hrpayroll.hostedauth;

import java.time.Duration;
import java.time.format.DateTimeParseException;
import org.springframework.core.env.Environment;

/**
 * Optional, default-off configuration for Admin-sent Employee invitations ({@code app.hosted.invitations.*}). When enabled, the user
 * pool must be the one that issues this deployment's ID tokens: {@code app.hosted.issuer} has to equal the pool's own issuer address,
 * so a subject the provider returns can only ever be bound to the issuer that issued it. A refusal names the setting and the rule,
 * never a value.
 */
public record InvitationSettings(boolean enabled, String userPoolId, String region, Duration validity, Duration timeout) {
    public static final String PREFIX = "app.hosted.invitations.";
    public static final Duration MAX_VALIDITY = Duration.ofDays(365);
    public static final Duration MAX_TIMEOUT = Duration.ofSeconds(10);

    public static InvitationSettings disabled() {
        return new InvitationSettings(false, "", "", Duration.ofDays(7), Duration.ofSeconds(5));
    }

    public static InvitationSettings from(Environment env, String issuer) {
        if (!"true".equalsIgnoreCase(value(env, "enabled"))) {
            if (!value(env, "enabled").isEmpty() && !"false".equalsIgnoreCase(value(env, "enabled"))) {
                throw new IllegalStateException("Refusing to start: invalid hosted setting: " + PREFIX + "enabled must be true or false");
            }
            return disabled();
        }
        String pool = value(env, "user-pool-id");
        String region = value(env, "region");
        if (pool.isEmpty() || region.isEmpty()) {
            throw new IllegalStateException("Refusing to start: hosted invitations are enabled but " + PREFIX + "user-pool-id or " + PREFIX
                    + "region is missing or blank.");
        }
        if (!region.matches("[a-z]{2}(-[a-z]+)+-[0-9]")) throw new IllegalStateException("Refusing to start: invalid hosted setting: " + PREFIX + "region is not an AWS region");
        if (!pool.matches("[a-z]{2}(-[a-z]+)+-[0-9]_[0-9A-Za-z]+") || !pool.startsWith(region + "_")) {
            throw new IllegalStateException("Refusing to start: invalid hosted setting: " + PREFIX + "user-pool-id must be a pool id in " + PREFIX + "region");
        }
        if (!issuer.equals("https://cognito-idp." + region + ".amazonaws.com/" + pool)) {
            throw new IllegalStateException("Refusing to start: invalid hosted setting: " + PREFIX + "user-pool-id and region must be the pool that is app.hosted.issuer");
        }
        Duration validity = duration(env, "validity", "P7D");
        Duration timeout = duration(env, "timeout", "PT5S");
        if (validity.compareTo(Duration.ofHours(1)) < 0 || validity.compareTo(MAX_VALIDITY) > 0) {
            throw new IllegalStateException("Refusing to start: invalid hosted setting: " + PREFIX + "validity must be between 1 hour and 365 days");
        }
        if (timeout.isNegative() || timeout.isZero() || timeout.compareTo(MAX_TIMEOUT) > 0) {
            throw new IllegalStateException("Refusing to start: invalid hosted setting: " + PREFIX + "timeout must be positive and at most 10 seconds");
        }
        return new InvitationSettings(true, pool, region, validity, timeout);
    }

    private static String value(Environment env, String name) {
        String v = env.getProperty(PREFIX + name);
        return v == null ? "" : v.trim();
    }

    private static Duration duration(Environment env, String name, String fallback) {
        String v = value(env, name);
        try {
            return Duration.parse(v.isEmpty() ? fallback : v);
        } catch (DateTimeParseException e) {
            throw new IllegalStateException("Refusing to start: invalid hosted setting: " + PREFIX + name + " is not an ISO-8601 duration");
        }
    }
}
