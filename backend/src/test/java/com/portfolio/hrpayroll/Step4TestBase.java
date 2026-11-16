package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.portfolio.hrpayroll.OvertimeTestConfigs.ControllableMonthGuard;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * Shared arrangement for the Step 4 tests: annual leave, substitute entitlements, binding holidays and overtime
 * invalidation. 2025 and 2026 start Complete (as in every overtime test) so a mid-year holiday is the interesting case.
 * "Today" is Tuesday 2026-08-18; leave in the week of 2026-08-24 is in the future and overtime for 10-14 August is in
 * the past.
 */
abstract class Step4TestBase extends OvertimeTestBase {
    @Autowired ControllableMonthGuard guard;

    static final LocalDate L_MON = LocalDate.of(2026, 8, 24), L_TUE = L_MON.plusDays(1), L_WED = L_MON.plusDays(2),
            L_THU = L_MON.plusDays(3), L_FRI = L_MON.plusDays(4);

    @BeforeEach
    void resetGuard() {
        guard.reset();
    }

    @AfterEach
    void unblockEverything() {
        OWNER_JDBC.execute("ALTER TABLE audit_event DROP CONSTRAINT IF EXISTS ck_test_block");
        OWNER_JDBC.execute("ALTER TABLE notification DROP CONSTRAINT IF EXISTS ck_test_block_n");
    }

    // ---- leave ---------------------------------------------------------------------------------------------

    void allocate(UUID employee, int days) throws Exception {
        call(put("/api/leave/allocations/" + employee + "/2026"), admin,
                Map.of("entitlementDays", days, "reason", "synthetic grant"), 200);
    }

    JsonNode leave(String token, String type, LocalDate start, LocalDate end, int expected) throws Exception {
        Map<String, Object> m = new HashMap<>();
        m.put("leaveType", type);
        m.put("startDate", start.toString());
        m.put("endDate", end.toString());
        m.put("reason", "synthetic");
        return call(post("/api/leave/requests"), token, m, expected);
    }

    UUID leaveId(JsonNode v) {
        return UUID.fromString(v.get("id").asText());
    }

    /** The Payroll Officer approves an Employee's request. */
    void approveLeave(UUID id) throws Exception {
        call(post("/api/approvals/" + id + "/approve"), officer, null, 200);
    }

    JsonNode balance(String token) throws Exception {
        return call(get("/api/leave/my/balance?year=2026"), token, null, 200);
    }

    /** counted_days equals the sum of month rows, and a request with no counted day has no month row at all. */
    void assertLeaveInvariants() {
        assertThat(count("SELECT count(*) FROM leave_request r WHERE r.counted_days <> "
                + "coalesce((SELECT sum(m.counted_days) FROM leave_request_month m WHERE m.request_id = r.id), 0)")).isZero();
        assertThat(count("SELECT count(*) FROM leave_request_month m JOIN leave_request r ON r.id = m.request_id "
                + "WHERE r.counted_days = 0")).isZero();
    }

    // ---- substitute entitlements ---------------------------------------------------------------------------

    List<Map<String, Object>> entitlements() {
        return OWNER_JDBC.queryForList("SELECT * FROM employee_substitute_holiday ORDER BY origin_date, id");
    }

    UUID onlyEntitlement() {
        List<Map<String, Object>> rows = entitlements();
        assertThat(rows).hasSize(1);
        return (UUID) rows.get(0).get("id");
    }

    JsonNode schedule(UUID id, LocalDate date, int expected) throws Exception {
        return call(post("/api/substitute-holidays/" + id + "/schedule"), admin, Map.of("scheduledDate", date.toString()),
                expected);
    }

    // ---- binding holidays ----------------------------------------------------------------------------------

    JsonNode bind(LocalDate date, String name, int expected) throws Exception {
        return call(post("/api/leave/holidays/binding-federal"), admin,
                Map.of("date", date.toString(), "name", name, "confirmed", true), expected);
    }

    JsonNode adopt(LocalDate date, String name, int expected) throws Exception {
        return call(post("/api/leave/holidays/optional-adoption"), admin,
                Map.of("date", date.toString(), "name", name, "confirmed", true), expected);
    }

    void blockAudit(String... actions) {
        OWNER_JDBC.execute("ALTER TABLE audit_event ADD CONSTRAINT ck_test_block CHECK (action NOT IN ('"
                + String.join("','", actions) + "')) NOT VALID");
    }

    void unblockAudit2() {
        OWNER_JDBC.execute("ALTER TABLE audit_event DROP CONSTRAINT IF EXISTS ck_test_block");
    }

    void blockNotifications(String... events) {
        OWNER_JDBC.execute("ALTER TABLE notification ADD CONSTRAINT ck_test_block_n CHECK (event_type NOT IN ('"
                + String.join("','", events) + "')) NOT VALID");
    }

    // ---- overtime ------------------------------------------------------------------------------------------

    UUID submitOvertime(String token, LocalDate date) throws Exception {
        return UUID.fromString(submit(token, date, 60, 201).get("id").asText());
    }

    String overtimeStatus(UUID id) {
        return OWNER_JDBC.queryForObject("SELECT status FROM overtime_entry WHERE id = ?", String.class, id);
    }

    static String otApprove(UUID id) { return "/api/overtime/approvals/" + id + "/approve"; }
    static String otReject(UUID id) { return "/api/overtime/approvals/" + id + "/reject"; }

    /** Everything a refused mid-year edit must leave untouched. */
    String worldSnapshot() {
        StringBuilder b = new StringBuilder();
        b.append(OWNER_JDBC.queryForList("SELECT id::text || '|' || holiday_date || '|' || name || '|' || holiday_type "
                + "|| '|' || version FROM holiday ORDER BY id", String.class));
        b.append(OWNER_JDBC.queryForList("SELECT id::text || '|' || status || '|' || counted_days || '|' || version "
                + "FROM leave_request ORDER BY id", String.class));
        b.append(OWNER_JDBC.queryForList("SELECT request_id::text || '|' || month_start || '|' || counted_days "
                + "FROM leave_request_month ORDER BY request_id, month_start", String.class));
        b.append(OWNER_JDBC.queryForList("SELECT id::text || '|' || status || '|' || version FROM overtime_entry ORDER BY id",
                String.class));
        b.append(OWNER_JDBC.queryForList("SELECT id::text || '|' || status || '|' || coalesce(scheduled_date::text, '-') "
                + "FROM employee_substitute_holiday ORDER BY id", String.class));
        b.append(" events=").append(count("SELECT count(*) FROM employee_substitute_holiday_event"));
        b.append(" audits=").append(count("SELECT count(*) FROM audit_event"));
        b.append(" notifications=").append(count("SELECT count(*) FROM notification"));
        return b.toString();
    }
}
