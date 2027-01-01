package com.portfolio.hrpayroll;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * The synthetic two-month rehearsal for the AI Payroll Review, produced by the real workflow and engine: the Officer on
 * RM 4,000.00 and Employee A on RM 3,500.00 with 90 minutes of approved overtime in January; A moves to RM 3,900.00 from
 * February. Employee B is not employed in 2026 in this arrangement.
 */
abstract class PayrollReviewTestBase extends PayrollLifecycleTestBase {
    static final Instant JAN_20 = Instant.parse("2026-01-20T04:00:00Z");
    static final Instant FEB_MID = Instant.parse("2026-02-16T04:00:00Z");
    static final Instant FEB_27_1800 = Instant.parse("2026-02-27T10:00:00Z");

    void arrangeSalaries() {
        OWNER_JDBC.update("UPDATE employee SET last_working_day = '2025-12-31' WHERE id = ?", acc.employeeBId());
        OWNER_JDBC.update("DELETE FROM salary_version WHERE employee_id = ?", acc.employeeAId());
        salaryVersion(acc.employeeAId(), "2025-03-01", "3500.00");
    }

    void salaryVersion(UUID employee, String from, String amount) {
        OWNER_JDBC.update("INSERT INTO salary_version (id, employee_id, effective_from, monthly_basic_salary, reason, created_at) "
                + "VALUES (?, ?, ?, ?::numeric, 'synthetic', now())", UUID.randomUUID(), employee, LocalDate.parse(from), amount);
    }

    void januaryPaid() throws Exception {
        clock.set(JAN_20);
        JsonNode entry = call(post("/api/overtime/requests"), employee,
                Map.of("workDate", "2026-01-14", "minutes", 90, "reason", "synthetic month-end support"), null, 201);
        call(post("/api/overtime/approvals/" + entry.get("id").asText() + "/approve"), officer, null, null, 200);
        januaryReadyToSubmit();
        submit("2026-01", "j1", 200);
        clock.set(JAN_30_1830);
        approve("2026-01", 1, "j2", 200);
        pay("2026-01", "2026-01-30", "j3", 200);
    }

    void februaryDraft() throws Exception {
        clock.set(FEB_MID);
        prepare("2026-02", "2026-02-27", 201);
        calculate("2026-02", 201);
    }

    void februaryPaid() throws Exception {
        februaryDraft();
        declareBoth("2026-02");
        clock.set(FEB_27_1800);
        submit("2026-02", "f1", 200);
        approve("2026-02", 1, "f2", 200);
        pay("2026-02", "2026-02-27", "f3", 200);
    }

    /** January Paid; February a Draft at revision 3: revision 2 raises the Officer's salary, revision 3 Employee A's. */
    void threeRevisions() throws Exception {
        arrangeSalaries();
        januaryPaid();
        februaryDraft();
        salaryVersion(acc.officerId(), "2026-02-01", "4100.00");
        calculate("2026-02", 201);
        salaryVersion(acc.employeeAId(), "2026-02-01", "3900.00");
        calculate("2026-02", 201);
    }

    /** January and February both Paid: the rehearsal. */
    void rehearsal() throws Exception {
        arrangeSalaries();
        januaryPaid();
        salaryVersion(acc.employeeAId(), "2026-02-01", "3900.00");
        februaryPaid();
    }

    // ---- the API

    static String review(String month) {
        return "/api/payroll/runs/" + month + "/review";
    }

    static Map<String, Object> body(String question, JsonNode context) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("question", question);
        if (context != null && !context.isNull()) m.put("context", context);
        return m;
    }

    JsonNode ask(String month, String question) throws Exception {
        return ask(month, question, (JsonNode) null);
    }

    JsonNode ask(String month, String question, JsonNode context) throws Exception {
        return call(post(review(month)), officer, body(question, context), null, 200);
    }

    JsonNode options(String month) throws Exception {
        return call(get(review(month)), admin, null, null, 200);
    }

    static List<String> ids(JsonNode answer) {
        List<String> out = new java.util.ArrayList<>();
        answer.get("findings").forEach(f -> out.add(f.get("id").asText()));
        return out;
    }

    static JsonNode finding(JsonNode answer, String id) {
        for (JsonNode f : answer.get("findings")) {
            if (f.get("id").asText().equals(id)) return f;
        }
        throw new AssertionError("No finding " + id + " in " + ids(answer));
    }

    static JsonNode row(JsonNode answer, String key) {
        for (JsonNode r : answer.at("/reconciliation/rows")) {
            if (r.get("key").asText().equals(key)) return r;
        }
        throw new AssertionError("No row " + key);
    }

    static JsonNode contributor(JsonNode answer, UUID id) {
        for (JsonNode c : answer.get("contributors")) {
            if (c.get("employeeId").asText().equals(id.toString())) return c;
        }
        throw new AssertionError("No contributor " + id);
    }
}
