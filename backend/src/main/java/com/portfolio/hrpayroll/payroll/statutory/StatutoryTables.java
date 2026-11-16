package com.portfolio.hrpayroll.payroll.statutory;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

/**
 * The published table rows of one rule version, exactly as published (exact-sen {@link BigDecimal} at scale 2, no
 * derived or rounded value). A band covers wages {@code over < wage <= upto}; the final row of a SOCSO or EIS table has no
 * {@code upto} (it is the ceiling row).
 */
public final class StatutoryTables {
    private StatutoryTables() {}

    public sealed interface Band permits EpfBand, Act4PreBand, Act4FirstPhaseBand, EisBand, PcbBand {
        int row();

        BigDecimal over();

        /** Null for the unbounded ceiling row. */
        BigDecimal upto();

        default boolean contains(BigDecimal wage) {
            return wage.compareTo(over()) > 0 && (upto() == null || wage.compareTo(upto()) <= 0);
        }
    }

    /** EPF Third Schedule Part A row: whole-ringgit employer and employee shares and their published total. */
    public record EpfBand(int row, BigDecimal over, BigDecimal upto, BigDecimal employer, BigDecimal employee, BigDecimal total)
            implements Band {}

    /** Circular 3/2024 Appendix 1 row (effective 1 Oct 2024, in force to May 2026): no SKBBK; second category is employer only. */
    public record Act4PreBand(
            int row, BigDecimal over, BigDecimal upto, BigDecimal firstEmployer, BigDecimal firstEmployee, BigDecimal secondEmployer)
            implements Band {}

    /** Act A1788 First Phase row: Part I (first category) columns p1*, Part IV (second category) columns p4*. */
    public record Act4FirstPhaseBand(
            int row,
            BigDecimal over,
            BigDecimal upto,
            BigDecimal p1EmployerInvalidity,
            BigDecimal p1EmployerEmploymentInjury,
            BigDecimal p1EmployeeInvalidity,
            BigDecimal p1EmployeeNonEmploymentInjury,
            BigDecimal p1Total,
            BigDecimal p4EmployerEmploymentInjury,
            BigDecimal p4EmployeeNonEmploymentInjury,
            BigDecimal p4Total)
            implements Band {}

    /** Act 800 Second Schedule row: the employer and the employee each pay {@code eachSide}. */
    public record EisBand(int row, BigDecimal over, BigDecimal upto, BigDecimal eachSide, BigDecimal total) implements Band {}

    /**
     * LHDN 2026 Table 1 row: for a chargeable income P above {@code over} up to {@code upto} (null on the last row) the annual
     * tax is {@code (P - m) x rate + b}. {@code bCategory1And3} is the column used for the supported single profile.
     */
    public record PcbBand(int row, BigDecimal over, BigDecimal upto, BigDecimal m, BigDecimal rate, BigDecimal bCategory1And3,
                          BigDecimal bCategory2) implements Band {}

    /** The band holding a positive wage, or empty when the wage is above the final bounded row of a table with no ceiling row. */
    public static <B extends Band> Optional<B> find(List<B> bands, BigDecimal wage) {
        for (B b : bands) {
            if (b.contains(wage)) {
                return Optional.of(b);
            }
        }
        return Optional.empty();
    }
}
