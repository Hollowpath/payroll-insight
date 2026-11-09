package com.portfolio.hrpayroll.audit;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuditService {
    private final AuditRepository repository;
    private final Clock clock;

    public AuditService(AuditRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    /**
     * Writes an audit row in the caller's transaction. MANDATORY propagation guarantees the audit entry
     * commits or rolls back together with the business change and can never be written on its own.
     * The summary must not contain secrets or full sensitive identifiers.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(Actor actor, String action, String targetType, UUID targetId, Map<String, Object> summary) {
        repository.saveAndFlush(new AuditEvent(UUID.randomUUID(), Instant.now(clock), actor, action,
                targetType, targetId, summary));
    }

    @Transactional(readOnly = true)
    public List<AuditEvent> recentFor(String targetType, UUID targetId, int limit) {
        return repository.findByTargetTypeAndTargetIdOrderByOccurredAtDesc(targetType, targetId,
                PageRequest.of(0, Math.min(Math.max(limit, 1), 100)));
    }
}
