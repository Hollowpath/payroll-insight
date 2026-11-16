package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * V8 and V9 applied on top of a database that already holds V1-V7 data (leave, holidays and overtime in every status):
 * nothing is rewritten or back-filled, the old rules keep holding and the new ones start to hold. Own throwaway container.
 */
class V9UpgradeIT {
    static void migrate(DriverManagerDataSource ds, String target) {
        var cfg = Flyway.configure().dataSource(ds).locations("classpath:db/migration");
        if (target != null) cfg.target(target);
        cfg.load().migrate();
    }

    @Test
    void v8AndV9LeaveExistingDataAloneAndTheNewConstraintsHold() {
        try (PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:16-alpine")) {
            pg.start();
            var ds = new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            IntegrationTestBase.provisionRuntimeRole(jdbc, "synthetic-" + UUID.randomUUID());
            migrate(ds, "7");

            UUID emp = UUID.randomUUID(), leave = UUID.randomUUID(), holiday = UUID.randomUUID();
            jdbc.update("INSERT INTO employee (id, employee_no, full_name, identity_number, date_of_birth, join_date, version, "
                    + "created_at, updated_at) VALUES (?, 'EMP-0001', 'Synthetic Person', '900101015555', '1990-01-01', "
                    + "'2025-03-03', 0, now(), now())", emp);
            jdbc.update("INSERT INTO holiday (id, holiday_date, name, holiday_type, version, created_at, updated_at) "
                    + "VALUES (?, '2026-08-26', 'Legacy holiday', 'OPTIONAL_COMPANY_PAID', 0, now(), now())", holiday);
            jdbc.update("INSERT INTO leave_request (id, employee_id, leave_type, start_date, end_date, counted_days, status, "
                    + "submitted_by, submitted_at, decided_by, decided_at, version) VALUES (?, ?, 'ANNUAL', '2026-08-24', "
                    + "'2026-08-28', 4, 'APPROVED', ?, now(), ?, now(), 1)", leave, emp, emp, UUID.randomUUID());
            jdbc.update("INSERT INTO leave_request_month (request_id, month_start, counted_days) VALUES (?, '2026-08-01', 4)", leave);
            String[] statuses = {"PENDING", "APPROVED", "REJECTED"};
            for (int i = 0; i < 3; i++) {
                String s = statuses[i];
                jdbc.update("INSERT INTO overtime_entry (id, employee_id, work_date, minutes, reason, status, month_start, "
                                + "submitted_by, submitted_at, decided_by, decided_at, decision_reason, version) "
                                + "VALUES (?, ?, ?::date, 60, 'synthetic', ?, '2026-08-01', ?, now(), ?, ?, ?, 0)",
                        UUID.randomUUID(), emp, "2026-08-1" + i, s, emp, "PENDING".equals(s) ? null : UUID.randomUUID(),
                        "PENDING".equals(s) ? null : java.time.OffsetDateTime.now(), "REJECTED".equals(s) ? "coverage" : null);
            }

            migrate(ds, "8");
            // V8: the zero-count relaxation, empty entitlement tables (nothing is back-filled), history untouched.
            assertThat(jdbc.queryForObject("SELECT counted_days FROM leave_request WHERE id = ?", Integer.class, leave)).isEqualTo(4);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM employee_substitute_holiday", Long.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM employee_substitute_holiday_event", Long.class)).isZero();
            assertThat(jdbc.update("UPDATE leave_request SET counted_days = 0 WHERE id = ?", leave)).isEqualTo(1);
            assertThatThrownBy(() -> jdbc.update("UPDATE leave_request SET counted_days = -1 WHERE id = ?", leave))
                    .isInstanceOf(DataIntegrityViolationException.class);
            jdbc.update("UPDATE leave_request SET counted_days = 4 WHERE id = ?", leave);

            migrate(ds, null);
            // V9: every old status and decision survives; the new columns are empty; the column holds INVALIDATED.
            assertThat(jdbc.queryForList("SELECT status FROM overtime_entry ORDER BY status", String.class))
                    .containsExactly("APPROVED", "PENDING", "REJECTED");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM overtime_entry WHERE invalidated_by IS NOT NULL "
                    + "OR invalidated_at IS NOT NULL OR invalidation_reason IS NOT NULL", Long.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT character_maximum_length FROM information_schema.columns "
                    + "WHERE table_name = 'overtime_entry' AND column_name = 'status'", Integer.class)).isGreaterThanOrEqualTo(11);
            UUID pending = jdbc.queryForObject("SELECT id FROM overtime_entry WHERE status = 'PENDING'", UUID.class);
            assertThat(jdbc.update("UPDATE overtime_entry SET status = 'INVALIDATED', invalidated_by = ?, invalidated_at = now(), "
                    + "invalidation_reason = 'A holiday was recorded' WHERE id = ?", UUID.randomUUID(), pending)).isEqualTo(1);
            assertThatThrownBy(() -> jdbc.update("UPDATE overtime_entry SET status = 'INVALIDATED' WHERE status = 'APPROVED'"))
                    .isInstanceOf(DataIntegrityViolationException.class);
            // The old rejection rule still holds under the rewritten constraint.
            assertThatThrownBy(() -> jdbc.update("UPDATE overtime_entry SET decision_reason = NULL WHERE status = 'REJECTED'"))
                    .isInstanceOf(DataIntegrityViolationException.class);
            // The released date can be used again by a live entry.
            LocalDateHolder.insertLive(jdbc, emp, "2026-08-10");
            List<String> now = jdbc.queryForList("SELECT status FROM overtime_entry WHERE work_date = '2026-08-10' ORDER BY status", String.class);
            assertThat(now).containsExactly("INVALIDATED", "PENDING");
        }
    }

    /** Tiny helper kept out of the test body. */
    static final class LocalDateHolder {
        static void insertLive(JdbcTemplate jdbc, UUID emp, String date) {
            jdbc.update("INSERT INTO overtime_entry (id, employee_id, work_date, minutes, reason, status, month_start, "
                    + "submitted_by, submitted_at, version) VALUES (?, ?, ?::date, 30, 'again', 'PENDING', '2026-08-01', ?, now(), 0)",
                    UUID.randomUUID(), emp, date, emp);
        }
    }
}
