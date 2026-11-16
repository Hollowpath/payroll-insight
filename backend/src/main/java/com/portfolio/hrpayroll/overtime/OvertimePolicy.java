package com.portfolio.hrpayroll.overtime;

/**
 * Overtime limits (D-38). The production values are constants in code: there is deliberately no application property,
 * environment variable or profile that can change them, so deployment configuration cannot weaken the limits.
 * Tests may supply a lower policy through a test-only bean; production wiring always uses {@link #PRODUCTION}.
 *
 * @param dailyLimitMinutes   most minutes one entry may claim (four hours)
 * @param monthlyLimitMinutes most minutes pending plus approved entries may reserve in a calendar month (104 hours)
 */
public record OvertimePolicy(int dailyLimitMinutes, int monthlyLimitMinutes) {
    public static final OvertimePolicy PRODUCTION = new OvertimePolicy(240, 6_240);

    public OvertimePolicy {
        if (dailyLimitMinutes < 1 || monthlyLimitMinutes < 1) {
            throw new IllegalArgumentException("Overtime limits must be positive.");
        }
    }
}
