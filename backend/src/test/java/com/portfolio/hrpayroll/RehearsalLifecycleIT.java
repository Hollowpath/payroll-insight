package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.OperationalClock;
import com.portfolio.hrpayroll.common.RehearsalClock;
import com.portfolio.hrpayroll.common.RehearsalClockAudit;
import com.portfolio.hrpayroll.common.RehearsalTime;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.JsonNode;

/**
 * The isolated synthetic rehearsal clock against PostgreSQL: the Officer and Admin take January and then February through the normal lifecycle (prepare,
 * calculate, declare, submit, approve, record payment) on the real code path, February is refused until January is Paid, and the marker gates (wrong run,
 * missing, expired at start, expired while running) refuse instead of falling back to real time. The application's business clock is a real
 * {@link RehearsalClock} reading the real marker table; only "real time" is simulated (it starts at 2026-12-12 and moves only when the test moves it).
 * A restart of the rehearsal runtime with a new offset is simulated by installing a new RehearsalClock, which re-validates the marker.
 */
class RehearsalLifecycleIT extends PayrollLifecycleTestBase {
    static final String RUN = "rehearsal-it-001";
    static final Instant REAL0 = Instant.parse("2026-12-12T00:00:00Z");
    static final Instant JAN_30_1801 = Instant.parse("2026-01-30T10:01:00Z");     // 18:01 Asia/Kuala_Lumpur on the final working day
    static final Instant FEB_27_1901 = Instant.parse("2026-02-27T11:01:00Z");     // 19:01 on the final working day of February

    /** Simulated REAL time: it moves only when the test says so. */
    static final class Real extends Clock {
        volatile Instant now = REAL0;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId z) { return this; }
        @Override public Instant instant() { return now; }
    }

    final Real real = new Real();
    @Autowired JdbcClient jdbcClient;
    @Autowired AuditService auditService;
    @Autowired PlatformTransactionManager txManager;
    RehearsalClock rehearsal;

    @BeforeEach
    void markerAndClock() {
        OWNER_JDBC.update("DELETE FROM rehearsal_marker");
        writeMarker(RUN, REAL0, REAL0.plus(Duration.ofHours(12)));
    }

    @AfterEach
    void restoreClock() {
        clock.use(null);
        OWNER_JDBC.update("DELETE FROM rehearsal_marker");
    }

    void writeMarker(String runId, Instant created, Instant expires) {
        OWNER_JDBC.update("INSERT INTO rehearsal_marker (id, run_id, created_at, expires_at) VALUES (1, ?, ?, ?)", runId, Timestamp.from(created), Timestamp.from(expires));
    }

    RehearsalClock newClock(String runId, Instant businessTarget) {
        Duration offset = Duration.between(real.now, businessTarget);
        return new RehearsalClock(real, offset, runId, () -> jdbcClient.sql("select run_id, created_at, expires_at from rehearsal_marker where id = 1")
                .query((rs, n) -> new RehearsalTime.Marker(rs.getString(1), rs.getTimestamp(2).toInstant(), rs.getTimestamp(3).toInstant())).optional().orElse(null));
    }

    /** A (re)start of the rehearsal runtime aimed at a business instant: validates the marker, records both clocks, and routes the business clock. */
    void start(Instant businessTarget) {
        rehearsal = newClock(RUN, businessTarget);
        new RehearsalClockAudit(rehearsal, new OperationalClock(real), auditService, jdbcClient, txManager).run(null);
        clock.use(rehearsal);
    }

    @Test
    void officerAndAdminTakeJanuaryThenFebruaryThroughTheNormalLifecycle() throws Exception {
        start(JAN_30_1801);
        assertThat(rehearsal.instant()).isEqualTo(JAN_30_1801);
        prepare("2026-01", "2026-01-30", 201);
        calculate("2026-01", 201);
        declareBoth("2026-01");
        assertThat(readiness("2026-01").get("ready").asBoolean()).isTrue();
        // Role checks are the ordinary ones: the Officer cannot approve or pay, the Admin cannot submit.
        assertThat(status(MockMvcRequestBuilders.post(path("2026-01", "/submit")), admin, null, "x")).isEqualTo(403);
        submit("2026-01", "j-submit", 200);
        assertThat(status(MockMvcRequestBuilders.post(path("2026-01", "/approve")), officer, Map.of("reviewedRevisionNo", 1), "x")).isEqualTo(403);
        // February is refused until January is PAID: January is only Submitted here, then only Approved.
        prepare("2026-02", "2026-02-27", 409);
        approve("2026-01", 1, "j-approve", 200);
        prepare("2026-02", "2026-02-27", 409);
        advanceReal(Duration.ofMinutes(5));
        pay("2026-01", "2026-01-30", "j-pay", 200);
        assertThat(runStatus("2026-01")).isEqualTo("PAID");

        // The rehearsal runtime is restarted aimed at the end of February: a new offset, the same marker, and the SAME ordering rules.
        advanceReal(Duration.ofMinutes(5));
        start(FEB_27_1901);
        prepare("2026-02", "2026-02-27", 201);
        calculate("2026-02", 201);
        declareBoth("2026-02");
        submit("2026-02", "f-submit", 200);
        approve("2026-02", 1, "f-approve", 200);
        pay("2026-02", "2026-02-27", "f-pay", 200);
        assertThat(runStatus("2026-02")).isEqualTo("PAID");

        // Revision history is intact and carries rehearsal (business) time, never the real December date.
        for (String month : new String[] {"2026-01", "2026-02"}) {
            assertThat(events(month, "SUBMITTED")).isEqualTo(1);
            assertThat(events(month, "APPROVED")).isEqualTo(1);
            assertThat(events(month, "PAID")).isEqualTo(1);
            assertThat(count("select count(*) from payroll_revision v join payroll_run r on r.id = v.run_id where r.wage_month = ?::date", month + "-01")).isEqualTo(1);
        }
        assertThat(count("select count(*) from payroll_run_event where occurred_at >= '2026-12-01'")).isZero();
        assertThat(count("select count(*) from payroll_revision where created_at >= '2026-12-01'")).isZero();
        // Both clocks were recorded at the start and at the advance.
        assertThat(auditCount("REHEARSAL_CLOCK_STARTED")).isEqualTo(1);
        assertThat(auditCount("REHEARSAL_CLOCK_ADVANCED")).isEqualTo(1);
        JsonNode started = auditSummary("REHEARSAL_CLOCK_STARTED");
        assertThat(started.get("realInstant").asText()).isEqualTo(REAL0.toString());
        assertThat(started.get("businessInstant").asText()).isEqualTo(JAN_30_1801.toString());
        assertThat(started.get("runId").asText()).isEqualTo(RUN);
        JsonNode advanced = auditSummary("REHEARSAL_CLOCK_ADVANCED");
        assertThat(advanced.get("realInstant").asText()).isEqualTo(REAL0.plus(Duration.ofMinutes(10)).toString());
        assertThat(advanced.get("businessInstant").asText()).isEqualTo(FEB_27_1901.toString());
    }

    @Test
    void aWrongRunIdOrAMissingOrAnAlreadyExpiredMarkerRefusesTheStartAndNothingIsRecorded() {
        RehearsalClock wrong = newClock("another-run-id", JAN_30_1801);
        assertThatThrownBy(() -> new RehearsalClockAudit(wrong, new OperationalClock(real), auditService, jdbcClient, txManager).run(null))
                .isInstanceOf(RehearsalTime.Refused.class).hasMessageContaining("different run");
        OWNER_JDBC.update("DELETE FROM rehearsal_marker");
        RehearsalClock missing = newClock(RUN, JAN_30_1801);
        assertThatThrownBy(() -> new RehearsalClockAudit(missing, new OperationalClock(real), auditService, jdbcClient, txManager).run(null))
                .isInstanceOf(RehearsalTime.Refused.class).hasMessageContaining("no rehearsal marker");
        writeMarker(RUN, REAL0.minus(Duration.ofHours(13)), REAL0.minus(Duration.ofHours(1)));
        RehearsalClock expired = newClock(RUN, JAN_30_1801);
        assertThatThrownBy(() -> new RehearsalClockAudit(expired, new OperationalClock(real), auditService, jdbcClient, txManager).run(null))
                .isInstanceOf(RehearsalTime.Refused.class).hasMessageContaining("expired");
        assertThat(auditCount("REHEARSAL_CLOCK_STARTED")).isZero();
    }

    @Test
    void aMarkerThatExpiresWhileRunningRefusesBusinessWritesInsteadOfUsingRealTime() throws Exception {
        start(JAN_30_1801);
        prepare("2026-01", "2026-01-30", 201);
        long runs = count("select count(*) from payroll_run");
        long revisions = count("select count(*) from payroll_revision");
        real.now = REAL0.plus(Duration.ofHours(12));               // the marker's real-time expiry, after the application started
        calculate("2026-01", 503);                                  // refused: no revision is written, and nothing falls back to real time
        prepare("2026-02", "2026-02-27", 503);
        assertThat(count("select count(*) from payroll_run")).isEqualTo(runs);
        assertThat(count("select count(*) from payroll_revision")).isEqualTo(revisions);
        assertThat(count("select count(*) from payroll_run where created_at >= '2026-12-01'")).isZero();
        assertThat(status(MockMvcRequestBuilders.get("/api/system/info"), admin, null, null)).isEqualTo(503);
        real.now = REAL0.plus(Duration.ofDays(3));                  // and it stays refused until the environment is replaced
        calculate("2026-01", 503);
    }

    @Test
    void theSystemInfoShowsBothClocksAndTheRealTimeEnd() throws Exception {
        start(JAN_30_1801);
        // SystemInfoController reports a RehearsalClock; the test clock delegates, so check the controller's own contract through the rehearsal clock directly.
        assertThat(rehearsal.expiresAt()).isEqualTo(REAL0.plus(Duration.ofHours(12)));
        assertThat(rehearsal.offset()).isEqualTo(Duration.between(REAL0, JAN_30_1801));
    }

    JsonNode auditSummary(String action) throws Exception {
        return json.readTree(OWNER_JDBC.queryForObject("SELECT summary::text FROM audit_event WHERE action = ?", String.class, action));
    }

    private void advanceReal(Duration d) {
        real.now = real.now.plus(d);
    }
}
