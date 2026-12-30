package com.portfolio.hrpayroll.payroll.review;

/**
 * The narrow seam to an optional planning model. It is given the constant system prompt and an allowlisted payload of
 * enum names and booleans, and returns text that {@link ReviewPlanning} validates strictly. Implementations must never put
 * request or response text into an exception or a log line.
 */
public interface ReviewPlanner {
    String reply(String system, String user) throws Exception;
}
