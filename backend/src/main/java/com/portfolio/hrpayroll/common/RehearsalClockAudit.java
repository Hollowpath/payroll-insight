package com.portfolio.hrpayroll.common;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * At every start of a rehearsal runtime: verify the marker now (a missing, foreign or expired marker stops the start) and record BOTH clocks in the
 * audit trail, so the real time of each rehearsal step is never lost. The first start is {@code REHEARSAL_CLOCK_STARTED}; a later start in the same
 * database, with whatever offset it was given, is {@code REHEARSAL_CLOCK_ADVANCED}. Audit timestamps themselves carry business (rehearsal) time.
 */
@Component
@Profile("hosted & rehearsal")
public class RehearsalClockAudit implements ApplicationRunner {
    static final String STARTED = "REHEARSAL_CLOCK_STARTED";
    static final String ADVANCED = "REHEARSAL_CLOCK_ADVANCED";

    private final Clock business;
    private final OperationalClock operational;
    private final AuditService audit;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    public RehearsalClockAudit(Clock business, OperationalClock operational, AuditService audit, JdbcClient jdbc, PlatformTransactionManager txManager) {
        this.business = business;
        this.operational = operational;
        this.audit = audit;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!(business instanceof RehearsalClock rehearsal)) {
            throw new RehearsalTime.Refused("Refusing to start: the 'rehearsal' profile is active but the business clock is not the rehearsal clock.");
        }
        Instant real = operational.clock().instant();
        Instant businessNow = rehearsal.instant();          // validates the marker; throws if it is missing, foreign or expired
        Instant expires = rehearsal.expiresAt();
        tx.executeWithoutResult(s -> {
            long prior = jdbc.sql("select count(*) from audit_event where action in (:a, :b)").param("a", STARTED).param("b", ADVANCED)
                    .query(Long.class).single();
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("runId", rehearsal.runId());
            summary.put("realInstant", real.toString());
            summary.put("businessInstant", businessNow.toString());
            summary.put("offsetSeconds", rehearsal.offset().getSeconds());
            summary.put("markerExpiresAt", expires.toString());
            audit.record(Actor.system("REHEARSAL_CLOCK"), prior == 0 ? STARTED : ADVANCED, "REHEARSAL",
                    UUID.nameUUIDFromBytes(("rehearsal:" + rehearsal.runId()).getBytes(StandardCharsets.UTF_8)), summary);
        });
    }
}
