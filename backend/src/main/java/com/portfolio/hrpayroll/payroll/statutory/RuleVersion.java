package com.portfolio.hrpayroll.payroll.statutory;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Objects;

/**
 * Metadata of one published statutory schedule (a row of {@code statutory_rule_versions}, V10). The period is whole wage
 * months: {@code effectiveFrom} is the first day of the first wage month and {@code effectiveTo}, when present, the last
 * day of the last wage month. A null {@code effectiveTo} means active until a later row for the same scheme supersedes it,
 * so a successor is added as a new row and the historical row, its identifier and its checksum never change. An explicit
 * end leaves a gap that has no rule version; nothing falls back to an older one.
 */
public record RuleVersion(
        String ruleId,
        Scheme scheme,
        TableFormat format,
        String regime,
        LocalDate effectiveFrom,
        LocalDate effectiveTo,
        String sourceTitle,
        String sourceUrl,
        String sourceDocumentSha256,
        String resourcePath,
        String resourceSha256,
        String reviewNote) {

    public enum Scheme { EPF, SOCSO, EIS, PCB }

    public enum TableFormat { EPF_PART_A, ACT4_PRE_SKBBK, ACT4_A1788_FIRST_PHASE, EIS_ACT800, PCB_MTD_TABLE_1 }

    public RuleVersion {
        Objects.requireNonNull(ruleId, "ruleId");
        Objects.requireNonNull(scheme, "scheme");
        Objects.requireNonNull(format, "format");
        Objects.requireNonNull(regime, "regime");
        Objects.requireNonNull(effectiveFrom, "effectiveFrom");
        Objects.requireNonNull(resourcePath, "resourcePath");
        Objects.requireNonNull(resourceSha256, "resourceSha256");
        if (effectiveFrom.getDayOfMonth() != 1) {
            throw new IllegalArgumentException(ruleId + ": effectiveFrom must be the first day of a month");
        }
        if (effectiveTo != null
                && (effectiveTo.isBefore(effectiveFrom) || !effectiveTo.equals(YearMonth.from(effectiveTo).atEndOfMonth()))) {
            throw new IllegalArgumentException(ruleId + ": effectiveTo must be the last day of a month not before effectiveFrom");
        }
        if (!resourceSha256.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(ruleId + ": resource checksum must be 64 lowercase hex characters");
        }
        if (!scheme.equals(expectedScheme(format))) {
            throw new IllegalArgumentException(ruleId + ": format " + format + " does not belong to scheme " + scheme);
        }
    }

    private static Scheme expectedScheme(TableFormat f) {
        return switch (f) {
            case EPF_PART_A -> Scheme.EPF;
            case ACT4_PRE_SKBBK, ACT4_A1788_FIRST_PHASE -> Scheme.SOCSO;
            case EIS_ACT800 -> Scheme.EIS;
            case PCB_MTD_TABLE_1 -> Scheme.PCB;
        };
    }
}
