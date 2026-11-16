package com.portfolio.hrpayroll.overtime;

import com.portfolio.hrpayroll.employee.OccupationalClassification;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collection;

/**
 * Who is supported for normal-day overtime (D-35, D-41, D-42) and how effective-dated values are looked up.
 * Pure functions with no state, so the boundaries are unit-testable without a database.
 */
public final class OvertimeSupportRule {
    /** Monthly basic salary above this is unsupported; exactly RM4,000.00 is supported (D-35, D-42). */
    public static final BigDecimal SALARY_THRESHOLD = new BigDecimal("4000.00");

    private OvertimeSupportRule() {}

    /** A value that applies from {@code effectiveFrom} until the next dated value replaces it. */
    public record Dated<T>(LocalDate effectiveFrom, T value) {}

    /**
     * The latest value whose effective date is on or before {@code date}, or {@code null} when none applies yet.
     * On a tie the first one in iteration order wins (callers never hold two values for one date).
     */
    public static <T> T effective(Collection<Dated<T>> history, LocalDate date) {
        Dated<T> best = null;
        for (Dated<T> d : history) {
            if (!d.effectiveFrom().isAfter(date) && (best == null || d.effectiveFrom().isAfter(best.effectiveFrom()))) {
                best = d;
            }
        }
        return best == null ? null : best.value();
    }

    /** Supported only for a declared standard non-manual employee on a salary at or below the threshold. */
    public static boolean supported(OccupationalClassification classification, BigDecimal monthlyBasicSalary) {
        return classification == OccupationalClassification.STANDARD_NON_MANUAL
                && monthlyBasicSalary != null
                && monthlyBasicSalary.compareTo(SALARY_THRESHOLD) <= 0;
    }
}
