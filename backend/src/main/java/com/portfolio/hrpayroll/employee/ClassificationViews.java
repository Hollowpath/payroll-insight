package com.portfolio.hrpayroll.employee;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public final class ClassificationViews {
    private ClassificationViews() {}

    /** One declaration in the append-only history. */
    public record ClassificationEntry(UUID id, LocalDate effectiveFrom, OccupationalClassification classification,
                                      String reason, Instant createdAt) {}

    /**
     * An employee's classification. {@code status} is {@code NOT_DECLARED} (with null classification and date) when no
     * declaration is effective today; "not declared" is never presented as a classification. {@code history} lists every
     * declaration, newest effective date first, including ones that start in the future.
     */
    public record ClassificationView(UUID employeeId, String status, OccupationalClassification classification,
                                     LocalDate effectiveFrom, List<ClassificationEntry> history) {}
}
