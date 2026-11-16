package com.portfolio.hrpayroll.common;

import java.time.Clock;

/**
 * Real time, always. For future leases, retry backoff, janitors and file ages. It is a distinct type so it can never be
 * injected where the business clock is meant, and it never carries the local demo offset.
 */
public record OperationalClock(Clock clock) {}
