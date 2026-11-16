package com.portfolio.hrpayroll.employee;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface EmployeeClassificationRepository extends JpaRepository<EmployeeClassification, UUID> {
    boolean existsByEmployeeId(UUID employeeId);

    boolean existsByEmployeeIdAndEffectiveFrom(UUID employeeId, LocalDate effectiveFrom);

    List<EmployeeClassification> findByEmployeeIdOrderByEffectiveFromDesc(UUID employeeId);

    /** The declaration in force on a date: the latest one whose effective date is on or before it. */
    Optional<EmployeeClassification> findFirstByEmployeeIdAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
            UUID employeeId, LocalDate date);
}
