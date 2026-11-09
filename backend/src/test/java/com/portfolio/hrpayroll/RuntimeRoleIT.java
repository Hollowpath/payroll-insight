package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;

/**
 * Every test in this suite already runs the application as the restricted role (see IntegrationTestBase), so the
 * business-write and rollback tests elsewhere prove the role is sufficient. These tests prove what it cannot do.
 */
class RuntimeRoleIT extends IntegrationTestBase {

    @Value("${spring.datasource.username}") String configuredUser;
    @Value("${spring.datasource.password}") String configuredPassword;
    @Autowired Environment environment;

    @Test
    void applicationConnectsAsTheRestrictedRoleNotTheOwner() {
        assertThat(configuredUser).isEqualTo(RUNTIME_ROLE).isNotEqualTo(POSTGRES.getUsername());
        assertThat(configuredPassword).isEqualTo(RUNTIME_PASSWORD).isNotEqualTo(POSTGRES.getPassword());
        assertThat(jdbc.queryForObject("SELECT current_user", String.class)).isEqualTo(RUNTIME_ROLE);
        Map<String, Object> attrs = jdbc.queryForMap(
                "SELECT rolsuper, rolcreatedb, rolcreaterole, rolreplication, rolbypassrls, rolinherit "
                        + "FROM pg_roles WHERE rolname = current_user");
        assertThat(attrs.values()).containsOnly(false);
        // It owns nothing in the schema.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE n.nspname = 'public' AND pg_get_userbyid(c.relowner) = current_user", Long.class)).isZero();
        // The application never migrates: the owner-credential step is separate.
        assertThat(environment.getProperty("spring.flyway.enabled")).isEqualTo("false");
    }

    @Test
    void auditAndSchemaAreProtectedFromTheRuntimeRole() {
        seedAccounts(); // audit rows exist, written through the restricted role
        List<String> mustBeDenied = List.of(
                "UPDATE audit_event SET action = 'TAMPERED'",
                "DELETE FROM audit_event",
                "TRUNCATE audit_event",
                "TRUNCATE employee CASCADE",
                "ALTER TABLE audit_event DISABLE TRIGGER audit_event_no_update_delete",
                "ALTER TABLE audit_event DISABLE TRIGGER ALL",
                "DROP TRIGGER audit_event_no_update_delete ON audit_event",
                "CREATE TRIGGER sneaky BEFORE INSERT ON audit_event FOR EACH ROW EXECUTE FUNCTION audit_event_immutable()",
                "DROP FUNCTION audit_event_immutable()",
                "CREATE OR REPLACE FUNCTION audit_event_immutable() RETURNS trigger AS $$ BEGIN RETURN NEW; END $$ LANGUAGE plpgsql",
                "ALTER TABLE employee ADD COLUMN extra int",
                "DROP TABLE employee",
                "CREATE TABLE intruder (id int)",
                "UPDATE salary_version SET reason = 'changed'",
                "DELETE FROM salary_version",
                "DELETE FROM employee",
                "DELETE FROM user_identity",
                "SELECT * FROM flyway_schema_history",
                "CREATE ROLE intruder",
                "ALTER ROLE " + RUNTIME_ROLE + " SUPERUSER",
                "SET ROLE " + POSTGRES.getUsername());
        for (String sql : mustBeDenied) {
            assertDenied(sql);
        }
        // Nothing above had any effect.
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM audit_event", Long.class)).isGreaterThan(0);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM audit_event WHERE action = 'TAMPERED'", Long.class)).isZero();
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM pg_trigger WHERE tgname = 'audit_event_no_update_delete'",
                Long.class)).isEqualTo(1);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM pg_tables WHERE tablename = 'intruder'", Long.class)).isZero();
    }

    @Test
    void businessWritesAndTransactionalAuditWorkThroughTheRestrictedRole() throws Exception {
        Accounts acc = seedAccounts();
        String auth = bearer(login(acc.adminEmail(), acc.adminPassword()));
        long audits = jdbc.queryForObject("SELECT count(*) FROM audit_event", Long.class);
        mvc.perform(post("/api/employees").header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(validCreateBody("Role Check", "000000474747", "role.check@example.invalid", "EMPLOYEE"))))
                .andExpect(status().isCreated());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_event", Long.class)).isEqualTo(audits + 1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM employee WHERE full_name = 'Role Check'", Long.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM salary_version", Long.class)).isEqualTo(4);
    }

    private void assertDenied(String sql) {
        Throwable thrown = assertThrows(DataAccessException.class, () -> jdbc.execute(sql), sql);
        Throwable root = NestedExceptionUtils.getRootCause(thrown);
        assertThat(root).as(sql).isInstanceOf(PSQLException.class);
        assertThat(((PSQLException) root).getSQLState()).as("SQLSTATE for: " + sql).isEqualTo("42501");
    }
}
