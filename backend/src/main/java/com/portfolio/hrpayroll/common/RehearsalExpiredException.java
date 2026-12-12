package com.portfolio.hrpayroll.common;

/**
 * The rehearsal window (the database marker's real-time expiry) ended while the application was running. Every use of the business clock now
 * fails with this, so nothing can silently continue on real time: payroll and every other business write is refused until the environment is
 * torn down. Authentication, tokens and leases are on operational time and are not affected.
 */
public class RehearsalExpiredException extends RuntimeException {
    public RehearsalExpiredException() {
        super("The synthetic rehearsal window has ended. Business operations are refused; tear the environment down.");
    }
}
