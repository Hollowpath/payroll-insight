package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * V7 applied on top of a database that already holds V1-V6 data: legacy holidays become UNCLASSIFIED, a Complete year
 * stays Complete (legacy, no D-60 record) and nothing in the history changes. Uses its own throwaway container.
 */
class V7UpgradeIT {
    @Test
    void v7BackfillsLegacyHolidaysAsUnclassifiedAndLeavesCompleteYearsComplete() {
        try (PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:16-alpine")) {
            pg.start();
            var ds = new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            // The runtime role the migrations grant to must exist before V2 runs.
            IntegrationTestBase.provisionRuntimeRole(jdbc, "synthetic-" + UUID.randomUUID());
            Flyway.configure().dataSource(ds).locations("classpath:db/migration").target("6").load().migrate();

            UUID completedBy = UUID.randomUUID();
            jdbc.update("INSERT INTO holiday_calendar_year (calendar_year, status, completed_by, completed_at, version, "
                    + "updated_at) VALUES (2026, 'COMPLETE', ?, now(), 3, now())", completedBy);
            jdbc.update("INSERT INTO holiday_calendar_year (calendar_year, status, version, updated_at) "
                    + "VALUES (2027, 'DRAFT', 0, now())");
            jdbc.update("INSERT INTO holiday (id, holiday_date, name, version, created_at, updated_at) "
                    + "VALUES (?, '2026-08-31', 'National day (legacy)', 5, now(), now())", UUID.randomUUID());
            jdbc.update("INSERT INTO holiday (id, holiday_date, name, version, created_at, updated_at) "
                    + "VALUES (?, '2027-01-01', 'New year (legacy)', 0, now(), now())", UUID.randomUUID());

            Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();

            assertThat(jdbc.queryForObject("SELECT count(*) FROM holiday WHERE holiday_type = 'UNCLASSIFIED'", Long.class))
                    .isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT version FROM holiday WHERE name = 'National day (legacy)'", Long.class))
                    .isEqualTo(5);                                                   // history untouched
            var done = jdbc.queryForMap("SELECT status, version, completed_by, completion_rules_version, jurisdiction, "
                    + "notice_declared_at FROM holiday_calendar_year WHERE calendar_year = 2026");
            assertThat(done.get("status")).isEqualTo("COMPLETE");                   // not reopened
            assertThat(done.get("version")).isEqualTo(3L);
            assertThat(done.get("completed_by").toString()).isEqualTo(completedBy.toString());
            assertThat(done.get("completion_rules_version")).isNull();              // legacy-complete
            assertThat(done.get("jurisdiction")).isNull();
            assertThat(jdbc.queryForObject("SELECT status FROM holiday_calendar_year WHERE calendar_year = 2027",
                    String.class)).isEqualTo("DRAFT");

            // The new constraints hold: a typed row needs its kind, rules version 1 needs a notice, and the default is gone.
            assertThatThrownBy(() -> jdbc.update("INSERT INTO holiday (id, holiday_date, name, version, created_at, "
                    + "updated_at) VALUES (?, '2027-02-01', 'No type', 0, now(), now())", UUID.randomUUID()))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThatThrownBy(() -> jdbc.update("INSERT INTO holiday (id, holiday_date, name, holiday_type, version, "
                    + "created_at, updated_at) VALUES (?, '2027-02-01', 'No kind', 'MANDATORY', 0, now(), now())",
                    UUID.randomUUID())).isInstanceOf(DataIntegrityViolationException.class);
            assertThatThrownBy(() -> jdbc.update("UPDATE holiday_calendar_year SET completion_rules_version = 1 "
                    + "WHERE calendar_year = 2026")).isInstanceOf(DataIntegrityViolationException.class);
            // The same date with a different name is now allowed; the same date and name is not.
            jdbc.update("INSERT INTO holiday (id, holiday_date, name, holiday_type, version, created_at, updated_at) "
                    + "VALUES (?, '2026-08-31', 'Second', 'OPTIONAL_COMPANY_PAID', 0, now(), now())", UUID.randomUUID());
            assertThatThrownBy(() -> jdbc.update("INSERT INTO holiday (id, holiday_date, name, holiday_type, version, "
                    + "created_at, updated_at) VALUES (?, '2026-08-31', 'Second', 'OPTIONAL_COMPANY_PAID', 0, now(), now())",
                    UUID.randomUUID())).isInstanceOf(DataIntegrityViolationException.class);
        }
    }
}
