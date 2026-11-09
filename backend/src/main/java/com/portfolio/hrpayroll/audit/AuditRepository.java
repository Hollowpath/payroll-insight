package com.portfolio.hrpayroll.audit;

import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AuditRepository extends JpaRepository<AuditEvent, UUID> {
    List<AuditEvent> findByTargetTypeAndTargetIdOrderByOccurredAtDesc(String targetType, UUID targetId, Pageable pageable);
}
