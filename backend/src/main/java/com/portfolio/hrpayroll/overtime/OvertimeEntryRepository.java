package com.portfolio.hrpayroll.overtime;

import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface OvertimeEntryRepository extends JpaRepository<OvertimeEntry, UUID> {
    List<OvertimeEntry> findByEmployeeIdOrderByWorkDateDesc(UUID employeeId);
}
