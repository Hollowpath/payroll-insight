package com.portfolio.hrpayroll.employee;

import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SalaryVersionRepository extends JpaRepository<SalaryVersion, UUID> {
    List<SalaryVersion> findByEmployeeIdOrderByEffectiveFromDesc(UUID employeeId);
    List<SalaryVersion> findByEmployeeIdIn(List<UUID> employeeIds);
}
