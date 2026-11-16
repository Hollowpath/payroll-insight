package com.portfolio.hrpayroll.seed;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Fails closed unless the connected database is exactly {@code hrpayroll_demo}. The name is resolved from the live connection
 * ({@code current_database()}), not from configuration, and it cannot be overridden: any other database, including the owner's,
 * makes the demo plan refuse before it reads or writes anything.
 */
@Component
@Profile("local")
public class DemoDatabaseGuard {
    public static final String REQUIRED = "hrpayroll_demo";

    private final JdbcClient jdbc;

    public DemoDatabaseGuard(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void requireDemoDatabase() {
        String actual = jdbc.sql("select current_database()").query(String.class).single();
        if (!REQUIRED.equals(actual)) {
            throw new IllegalStateException("The payroll demo plan runs only against the database named '" + REQUIRED + "'; the connected database is '"
                    + actual + "'. Nothing was read or changed. Use scripts/demo-db.ps1 to create and start the demo database.");
        }
    }
}
