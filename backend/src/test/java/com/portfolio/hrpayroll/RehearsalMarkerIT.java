package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

/** The marker table (V22): empty in an ordinary database, readable but NOT writable by the runtime role, with a lifetime capped at 24 hours. */
class RehearsalMarkerIT extends IntegrationTestBase {
    static final Instant T = Instant.parse("2026-12-12T00:00:00Z");

    @BeforeEach
    @AfterEach
    void clean() {
        OWNER_JDBC.update("DELETE FROM rehearsal_marker");
    }

    @Test
    void itIsEmptyInAnOrdinaryDatabaseAndTheRuntimeRoleCanOnlyRead() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM rehearsal_marker", Long.class)).isZero();
        assertThrows(DataAccessException.class, () -> jdbc.update("INSERT INTO rehearsal_marker (id, run_id, created_at, expires_at) VALUES (1, 'abcdef', now(), now() + interval '1 hour')"));
        OWNER_JDBC.update("INSERT INTO rehearsal_marker (id, run_id, created_at, expires_at) VALUES (1, 'abcdef', ?, ?)", Timestamp.from(T), Timestamp.from(T.plus(Duration.ofHours(1))));
        assertThat(jdbc.queryForObject("SELECT run_id FROM rehearsal_marker WHERE id = 1", String.class)).isEqualTo("abcdef");
        assertThrows(DataAccessException.class, () -> jdbc.update("UPDATE rehearsal_marker SET expires_at = expires_at + interval '20 hours'"));
        assertThrows(DataAccessException.class, () -> jdbc.update("DELETE FROM rehearsal_marker"));
        assertThat(jdbc.queryForObject("SELECT expires_at - created_at = interval '1 hour' FROM rehearsal_marker", Boolean.class)).isTrue();
    }

    @Test
    void theDatabaseItselfRefusesALongerLifetimeAnotherRowOrAnImplausibleRunId() {
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update("INSERT INTO rehearsal_marker (id, run_id, created_at, expires_at) VALUES (1, 'abcdef', ?, ?)",
                Timestamp.from(T), Timestamp.from(T.plus(Duration.ofHours(25)))));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update("INSERT INTO rehearsal_marker (id, run_id, created_at, expires_at) VALUES (2, 'abcdef', ?, ?)",
                Timestamp.from(T), Timestamp.from(T.plus(Duration.ofHours(1)))));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update("INSERT INTO rehearsal_marker (id, run_id, created_at, expires_at) VALUES (1, 'bad id!', ?, ?)",
                Timestamp.from(T), Timestamp.from(T.plus(Duration.ofHours(1)))));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update("INSERT INTO rehearsal_marker (id, run_id, created_at, expires_at) VALUES (1, 'abcdef', ?, ?)",
                Timestamp.from(T), Timestamp.from(T.minus(Duration.ofHours(1)))));
        OWNER_JDBC.update("INSERT INTO rehearsal_marker (id, run_id, created_at, expires_at) VALUES (1, 'abcdef', ?, ?)", Timestamp.from(T), Timestamp.from(T.plus(Duration.ofHours(24))));
    }
}
