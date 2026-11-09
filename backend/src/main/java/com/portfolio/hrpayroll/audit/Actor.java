package com.portfolio.hrpayroll.audit;

import java.util.UUID;

/** Who performed an action: a signed-in user, or a named system process (e.g. local seeding). */
public record Actor(UUID userId, String label) {
    public static Actor user(UUID userId, String roleLabel) {
        return new Actor(userId, roleLabel);
    }

    public static Actor system(String processName) {
        return new Actor(null, processName);
    }
}
