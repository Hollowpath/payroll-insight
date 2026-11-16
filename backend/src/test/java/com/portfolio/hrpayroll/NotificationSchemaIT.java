package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

/**
 * Payroll Step 2: the notification table's constraints and the restricted runtime role's privileges, tested directly
 * against PostgreSQL (the migration is applied as the owner; the application uses the restricted role).
 */
class NotificationSchemaIT extends IntegrationTestBase {
    UUID admin, officer, employee;

    @BeforeEach
    void arrange() {
        seedAccounts();
        admin = userId("admin@example.invalid");
        officer = userId("officer@example.invalid");
        employee = userId("a@example.invalid");
    }

    UUID userId(String email) {
        return OWNER_JDBC.queryForObject("SELECT id FROM user_identity WHERE email = ?", UUID.class, email);
    }

    String role(UUID user) {
        return OWNER_JDBC.queryForObject("SELECT role FROM user_identity WHERE id = ?", String.class, user);
    }

    int insert(UUID recipient, String audienceRole, String event, String link, String params, String dedupe) {
        return OWNER_JDBC.update("INSERT INTO notification (id, recipient_user_id, audience_role, event_type, "
                        + "subject_type, subject_id, link_path, params, dedupe_key, created_at) "
                        + "VALUES (gen_random_uuid(), ?, ?, ?, 'LEAVE_REQUEST', gen_random_uuid(), ?, ?::jsonb, ?, now())",
                recipient, audienceRole, event, link, params, dedupe);
    }

    @Test
    void nothingIsCreatedByTheMigrationOrBackfilled() {
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM notification", Long.class)).isZero();
    }

    @Test
    void theRuntimeRoleCanReadCreateAndMarkReadButNeverEditContentOrDelete() {
        for (String priv : List.of("SELECT", "INSERT")) {
            assertThat(OWNER_JDBC.queryForObject("SELECT has_table_privilege('hrpayroll_app', 'notification', '" + priv
                    + "')", Boolean.class)).as(priv).isTrue();
        }
        for (String priv : List.of("UPDATE", "DELETE", "TRUNCATE", "REFERENCES", "TRIGGER")) {
            assertThat(OWNER_JDBC.queryForObject("SELECT has_table_privilege('hrpayroll_app', 'notification', '" + priv
                    + "')", Boolean.class)).as("table " + priv).isFalse();
        }
        assertThat(OWNER_JDBC.queryForObject("SELECT has_column_privilege('hrpayroll_app', 'notification', 'read_at', "
                + "'UPDATE')", Boolean.class)).isTrue();
        for (String column : List.of("id", "recipient_user_id", "audience_role", "event_type", "subject_type",
                "subject_id", "link_path", "params", "dedupe_key", "created_at")) {
            assertThat(OWNER_JDBC.queryForObject("SELECT has_column_privilege('hrpayroll_app', 'notification', '"
                    + column + "', 'UPDATE')", Boolean.class)).as(column).isFalse();
        }
        insert(officer, "PAYROLL_OFFICER", "LEAVE_SUBMITTED", "/approvals", "{}", "k1");
        // As the restricted role: marking read works; editing content or deleting is denied.
        assertThat(jdbc.update("UPDATE notification SET read_at = now()")).isEqualTo(1);
        assertThrows(DataAccessException.class, () -> jdbc.execute("UPDATE notification SET params = '{}'::jsonb"));
        assertThrows(DataAccessException.class, () -> jdbc.execute("UPDATE notification SET link_path = '/leave'"));
        assertThrows(DataAccessException.class, () -> jdbc.execute("UPDATE notification SET event_type = 'LEAVE_APPROVED'"));
        assertThrows(DataAccessException.class, () -> jdbc.execute("DELETE FROM notification"));
        assertThrows(DataAccessException.class, () -> jdbc.execute("TRUNCATE notification"));
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM notification", Long.class)).isEqualTo(1);
    }

    @Test
    void anEmployeeCanNeverHoldAPayrollLifecycleNotificationButMayHoldOtherEvents() {
        for (String event : List.of("PAYROLL_SUBMITTED", "PAYROLL_SENT_BACK", "PAYROLL_APPROVED", "PAYROLL_REOPENED",
                "PAYROLL_PAID")) {
            assertThrows(DataAccessException.class, () -> insert(employee, "EMPLOYEE", event, "/payroll", "{}", "k-" + event),
                    event);
            // The same event is accepted for the roles that may receive it.
            assertThat(insert(officer, "PAYROLL_OFFICER", event, "/payroll", "{}", "o-" + event)).isEqualTo(1);
            assertThat(insert(admin, "ADMIN", event, "/payroll", "{}", "a-" + event)).isEqualTo(1);
        }
        assertThat(insert(employee, "EMPLOYEE", "PAYSLIP_AVAILABLE", "/payslips", "{}", "p1")).isEqualTo(1);
        assertThat(insert(employee, "EMPLOYEE", "SUBSTITUTE_SCHEDULED", "/substitute-days", "{}", "s1")).isEqualTo(1);
        assertThat(insert(employee, "EMPLOYEE", "LEAVE_APPROVED", "/leave", "{}", "l1")).isEqualTo(1);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM notification WHERE audience_role = 'EMPLOYEE' "
                + "AND event_type LIKE 'PAYROLL%'", Long.class)).isZero();
    }

    @Test
    void theDatabaseRejectsUnknownEventsLinksRolesAndMalformedParams() {
        assertThrows(DataAccessException.class, () -> insert(officer, "PAYROLL_OFFICER", "MADE_UP", "/approvals", "{}", "a"));
        assertThrows(DataAccessException.class, () -> insert(officer, "PAYROLL_OFFICER", "LEAVE_SUBMITTED",
                "https://example.invalid/phish", "{}", "b"));
        assertThrows(DataAccessException.class, () -> insert(officer, "PAYROLL_OFFICER", "LEAVE_SUBMITTED", "/anywhere",
                "{}", "c"));
        assertThrows(DataAccessException.class, () -> insert(officer, "MANAGER", "LEAVE_SUBMITTED", "/approvals", "{}", "d"));
        assertThrows(DataAccessException.class, () -> insert(officer, "PAYROLL_OFFICER", "LEAVE_SUBMITTED", "/approvals",
                "[1]", "e"));
        assertThrows(DataAccessException.class, () -> insert(officer, "PAYROLL_OFFICER", "LEAVE_SUBMITTED", "/approvals",
                "{}", ""));
        assertThrows(DataAccessException.class, () -> insert(UUID.randomUUID(), "ADMIN", "LEAVE_SUBMITTED", "/approvals",
                "{}", "f"));
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM notification", Long.class)).isZero();
    }

    @Test
    void aForgedRoleIsRejectedByTheDatabaseEvenOnADirectInsert() {
        assertThrows(DataAccessException.class, () -> insert(officer, "ADMIN", "LEAVE_SUBMITTED", "/approvals", "{}", "f1"));
        assertThrows(DataAccessException.class, () -> insert(employee, "PAYROLL_OFFICER", "LEAVE_APPROVED", "/leave", "{}", "f2"));
        assertThrows(DataAccessException.class, () -> insert(admin, "EMPLOYEE", "LEAVE_SUBMITTED", "/approvals", "{}", "f3"));
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM notification", Long.class)).isZero();
        // The recorded role must equal the recipient's current role.
        assertThat(insert(officer, role(officer), "LEAVE_SUBMITTED", "/approvals", "{}", "ok")).isEqualTo(1);
    }

    @Test
    void anInactiveRecipientIsRejectedAndTheRoleStaysASnapshotAfterwards() {
        OWNER_JDBC.update("UPDATE user_identity SET active = false WHERE id = ?", employee);
        assertThrows(DataAccessException.class, () -> insert(employee, "EMPLOYEE", "LEAVE_APPROVED", "/leave", "{}", "i1"));
        OWNER_JDBC.update("UPDATE user_identity SET active = true WHERE id = ?", employee);
        assertThat(insert(employee, "EMPLOYEE", "LEAVE_APPROVED", "/leave", "{}", "i2")).isEqualTo(1);
        // Deactivating the recipient later does not rewrite the stored snapshot.
        OWNER_JDBC.update("UPDATE user_identity SET active = false WHERE id = ?", employee);
        assertThat(OWNER_JDBC.queryForObject("SELECT audience_role FROM notification", String.class)).isEqualTo("EMPLOYEE");
        // The runtime role still cannot rewrite the snapshot.
        assertThrows(DataAccessException.class, () -> jdbc.execute("UPDATE notification SET audience_role = 'ADMIN'"));
    }

    @Test
    void oneNotificationPerRecipientEventAndDedupeKey() {
        assertThat(insert(officer, "PAYROLL_OFFICER", "LEAVE_SUBMITTED", "/approvals", "{}", "same")).isEqualTo(1);
        assertThrows(DataAccessException.class, () -> insert(officer, "PAYROLL_OFFICER", "LEAVE_SUBMITTED", "/approvals",
                "{}", "same"));
        // A different key, a different event or a different recipient is independent.
        assertThat(insert(officer, "PAYROLL_OFFICER", "LEAVE_SUBMITTED", "/approvals", "{}", "other")).isEqualTo(1);
        assertThat(insert(officer, "PAYROLL_OFFICER", "LEAVE_CANCELLED", "/approvals", "{}", "same")).isEqualTo(1);
        assertThat(insert(admin, "ADMIN", "LEAVE_SUBMITTED", "/approvals", "{}", "same")).isEqualTo(1);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM notification", Long.class)).isEqualTo(4);
    }
}
