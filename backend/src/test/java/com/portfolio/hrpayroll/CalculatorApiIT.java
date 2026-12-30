package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** The calculator API against PostgreSQL: own defaults, parity with a real run, authorization and read-only behaviour. */
class CalculatorApiIT extends PayrollLifecycleTestBase {

    JsonNode defaults(String token, String month) throws Exception {
        return call(get("/api/calculator/defaults?month=" + month), token, null, null, 200);
    }

    JsonNode compare(String token, JsonNode baseline, JsonNode scenario, int expected) throws Exception {
        return call(post("/api/calculator/compare"), token, Map.of("baseline", baseline, "scenario", scenario), null, expected);
    }

    JsonNode result(String token, JsonNode scenario) throws Exception {
        return compare(token, scenario, scenario, 200).get("scenario");
    }

    static String salary(JsonNode defaults) {
        return defaults.at("/scenario/salaries/0/monthlyBasic").asText();
    }

    static String source(JsonNode defaults, String field) {
        for (JsonNode p : defaults.get("provenance")) {
            if (p.get("field").asText().equals(field)) {
                return p.get("source").asText();
            }
        }
        throw new AssertionError(field);
    }

    void changeSalaryOfB() {
        OWNER_JDBC.update("INSERT INTO salary_version (id, employee_id, effective_from, monthly_basic_salary, reason, created_at) "
                + "VALUES (gen_random_uuid(), ?, '2026-01-01', 7777.00, 'r', now())", acc.employeeBId());
    }

    void approvedOvertime(UUID employeeId, String date, int minutes) {
        OWNER_JDBC.update("INSERT INTO overtime_entry (id, employee_id, work_date, minutes, reason, status, month_start, submitted_by, "
                        + "submitted_at, decided_by, decided_at, version) VALUES (gen_random_uuid(), ?, ?::date, ?, 'r', 'APPROVED', "
                        + "date_trunc('month', ?::date)::date, ?, now(), ?, now(), 0)",
                employeeId, date, minutes, date, adminId, adminId);
    }

    @Test
    void employeeAndOfficerGetOnlyTheirOwnDefaults() throws Exception {
        changeSalaryOfB();
        approvedOvertime(acc.employeeBId(), "2026-01-08", 60);
        JsonNode a = defaults(employee, "2026-01");
        assertThat(a.get("source").asText()).isEqualTo("PERSONAL");
        assertThat(salary(a)).isEqualTo("4000.00");
        assertThat(a.at("/scenario/overtime").size()).isZero();
        assertThat(a.at("/scenario/classifications/0/classification").asText()).isEqualTo("STANDARD_NON_MANUAL");
        assertThat(a.at("/scenario/lastWorkingDay").isNull()).isTrue();
        assertThat(source(a, "companyHolidays")).isEqualTo("COMPANY");
        assertThat(source(a, "salaries")).isEqualTo("PERSONAL");
        // missing declarations stay missing
        assertThat(a.at("/scenario/act4History/type").asText()).isEqualTo("UNKNOWN");
        assertThat(source(a, "act4History")).isEqualTo("UNAVAILABLE");
        assertThat(defaults(officer, "2026-01").get("source").asText()).isEqualTo("PERSONAL");

        // No parameter can select somebody else: extras are ignored.
        JsonNode attempt = call(get("/api/calculator/defaults?month=2026-01&employeeId=" + acc.employeeBId() + "&id="
                + acc.employeeBId()), employee, null, null, 200);
        assertThat(attempt).isEqualTo(a);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("baseline", a.get("scenario"));
        body.put("scenario", a.get("scenario"));
        body.put("employeeId", acc.employeeBId());
        JsonNode compared = call(post("/api/calculator/compare"), employee, body, null, 200);
        assertThat(compared.at("/scenario/gross").asText()).isEqualTo("4000.00");
        assertThat(compared.toString()).doesNotContain("7777");
    }

    @Test
    void adminAndCallersWithoutASalaryGetSyntheticValues() throws Exception {
        changeSalaryOfB();
        JsonNode s = defaults(admin, "2026-03");
        assertThat(s.get("source").asText()).isEqualTo("SYNTHETIC");
        assertThat(salary(s)).isEqualTo("3500.00");
        assertThat(source(s, "salaries")).isEqualTo("SYNTHETIC");
        assertThat(source(s, "companyHolidays")).isEqualTo("COMPANY");
        assertThat(s.toString()).doesNotContain("7777").doesNotContain(acc.employeeBId().toString());
        assertThat(result(admin, s.get("scenario")).get("status").asText()).isEqualTo("SUPPORTED");

        OWNER_JDBC.execute("SET session_replication_role = replica; DELETE FROM salary_version WHERE employee_id = '"
                + acc.employeeAId() + "'; SET session_replication_role = origin");
        assertThat(defaults(employee, "2026-03").get("source").asText()).isEqualTo("SYNTHETIC");
    }

    @Test
    void overtimeApprovedBeforeAMidMonthClassificationChangeStillMatchesPayroll() throws Exception {
        approvedOvertime(acc.employeeAId(), "2026-01-08", 90);
        OWNER_JDBC.update("INSERT INTO employee_classification (id, employee_id, effective_from, classification, reason, created_at, "
                + "created_by) VALUES (gen_random_uuid(), ?, '2026-01-19', 'MANUAL_LABOUR', 'r', now(), ?)", acc.employeeAId(), adminId);
        JsonNode d = defaults(employee, "2026-01");
        JsonNode r = result(employee, d.get("scenario"));
        assertThat(r.get("status").asText()).as(r.toString()).isEqualTo("SUPPORTED");

        prepare("2026-01", "2026-01-30", 201);
        calculate("2026-01", 201);
        Map<String, Object> saved = OWNER_JDBC.queryForMap("select net_pay::text n, overtime_pay::text o "
                + "from payroll_employee_result where employee_id = ?", acc.employeeAId());
        assertThat(r.get("netPay").asText()).isEqualTo(saved.get("n"));
        assertThat(r.at("/earnings/1/amount").asText()).isEqualTo(saved.get("o")).isNotEqualTo("0.00");

        // The same hours after the change are not supported.
        ObjectNode later = (ObjectNode) d.get("scenario").deepCopy();
        ((ObjectNode) later.at("/overtime/0")).put("workDate", "2026-01-22");
        assertThat(result(employee, later).get("status").asText()).isEqualTo("UNSUPPORTED");
    }

    @Test
    void januaryMatchesTheSavedPayrollRunIncludingOvertime() throws Exception {
        approvedOvertime(acc.employeeAId(), "2026-01-08", 90);
        JsonNode before = defaults(employee, "2026-01");
        assertThat(before.at("/scenario/overtime/0/minutes").asInt()).isEqualTo(90);
        JsonNode r = result(employee, before.get("scenario"));

        prepare("2026-01", "2026-01-30", 201);
        calculate("2026-01", 201);
        Map<String, Object> saved = OWNER_JDBC.queryForMap("select gross::text g, net_pay::text n, total_deductions::text d, "
                + "employer_total::text e, overtime_pay::text o from payroll_employee_result where employee_id = ?",
                acc.employeeAId());
        assertThat(r.get("gross").asText()).isEqualTo(saved.get("g"));
        assertThat(r.get("netPay").asText()).isEqualTo(saved.get("n"));
        assertThat(r.get("totalDeductions").asText()).isEqualTo(saved.get("d"));
        assertThat(r.get("employerContributions").asText()).isEqualTo(saved.get("e"));
        assertThat(r.at("/earnings/1/amount").asText()).isEqualTo(saved.get("o"));
    }

    @Test
    void yearToDateComesFromPaidMonthsAndIsFlaggedWhenUnavailable() throws Exception {
        JsonNode unpaid = defaults(employee, "2026-02");
        assertThat(unpaid.at("/scenario/yearToDate/gross").asText()).isEqualTo("0.00");
        assertThat(source(unpaid, "yearToDate")).isEqualTo("UNAVAILABLE");
        assertThat(unpaid.get("notes").toString()).contains("0.00 is assumed");

        januaryReadyToSubmit();
        submit("2026-01", "s", 200);
        approve("2026-01", 1, "a", 200);
        pay("2026-01", "2026-01-30", "p", 200);
        JsonNode paid = defaults(employee, "2026-02");
        assertThat(source(paid, "yearToDate")).isEqualTo("PERSONAL");
        assertThat(paid.at("/scenario/yearToDate/gross").asText()).isEqualTo("4000.00");
        assertThat(paid.at("/scenario/yearToDate/epf").asText()).isEqualTo("440.00");
        assertThat(paid.at("/scenario/yearToDate/pcb").asText()).isEqualTo("50.00");
        assertThat(source(defaults(employee, "2026-03"), "yearToDate")).isEqualTo("UNAVAILABLE");

        // and February's simulation equals what payroll then calculates
        clock.set(java.time.Instant.parse("2026-02-10T04:00:00Z"));
        JsonNode r = result(employee, paid.get("scenario"));
        prepare("2026-02", "2026-02-27", 201);
        calculate("2026-02", 201);
        String net = OWNER_JDBC.queryForObject("select e.net_pay::text from payroll_employee_result e join payroll_revision v "
                + "on v.id = e.revision_id join payroll_run p on p.id = v.run_id where p.wage_month = '2026-02-01' "
                + "and e.employee_id = ?", String.class, acc.employeeAId());
        assertThat(r.get("netPay").asText()).isEqualTo(net);
    }

    @Test
    void invalidRequestsAreFieldErrorsOrClientErrorsNeverServerErrors() throws Exception {
        for (String q : List.of("", "?month=", "?month=2025-01", "?month=2026-13", "?month=abc", "?month=%2B999999999-01")) {
            JsonNode error = call(get("/api/calculator/defaults" + q), employee, null, null, 400);
            assertThat(error.at("/errors/month").asText()).as(q).isNotBlank();
        }
        JsonNode scenario = defaults(employee, "2026-01").get("scenario");
        ObjectNode bad = (ObjectNode) scenario.deepCopy();
        ((ObjectNode) bad.at("/salaries/0")).put("monthlyBasic", "-5");
        JsonNode error = compare(employee, scenario, bad, 400);
        assertThat(error.at("/errors").has("scenario.salaries[0].monthlyBasic")).isTrue();

        String valid = json.writeValueAsString(Map.of("baseline", scenario, "scenario", scenario));
        for (String body : List.of("", "null", "[]", "{", "{}", "{\"baseline\":5,\"scenario\":6}",
                valid.replace("\"4000.00\"", "1e999999999"), valid.replace("\"salaries\":[", "\"salaries\":{},\"x\":["),
                valid.replace("\"noOtherItems\":true", "\"noOtherItems\":\"maybe\""),
                "[".repeat(5_000))) {
            int status = mvc.perform(post("/api/calculator/compare").header("Authorization", employee)
                    .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse().getStatus();
            assertThat(status).as(body.substring(0, Math.min(60, body.length()))).isEqualTo(400);
        }
        assertThat(mvc.perform(post("/api/calculator/compare").header("Authorization", employee)
                .contentType(MediaType.TEXT_PLAIN).content(valid)).andReturn().getResponse().getStatus()).isEqualTo(415);
    }

    @Test
    void anonymousCallersAreRefused() throws Exception {
        assertThat(status(get("/api/calculator/defaults?month=2026-01"), null, null, null)).isEqualTo(401);
        assertThat(status(post("/api/calculator/compare"), null, Map.of(), null)).isEqualTo(401);
        assertThat(status(get("/api/calculator/defaults?month=2026-01"), "Bearer nonsense", null, null)).isEqualTo(401);
    }

    /** Every table of the application schema, including audit and notifications, by row count and content. */
    Map<String, String> snapshot() {
        Map<String, String> out = new LinkedHashMap<>();
        for (String table : OWNER_JDBC.queryForList("select tablename from pg_tables where schemaname = 'public' order by 1",
                String.class)) {
            out.put(table, OWNER_JDBC.queryForObject("select count(*) || ':' || coalesce(md5(string_agg(t::text, '|' "
                    + "order by t::text)), '') from \"" + table + "\" t", String.class));
        }
        return out;
    }

    @Test
    void usingTheCalculatorChangesNothing() throws Exception {
        approvedOvertime(acc.employeeAId(), "2026-01-08", 90);
        januaryReadyToSubmit();
        Map<String, String> before = snapshot();
        assertThat(before).containsKeys("audit_event", "payroll_run", "salary_version", "employee", "idempotency_record");
        for (String token : List.of(admin, officer, employee)) {
            for (String month : List.of("2026-01", "2026-02", "2026-12")) {
                JsonNode scenario = defaults(token, month).get("scenario");
                compare(token, scenario, scenario, 200);
            }
        }
        assertThat(snapshot()).isEqualTo(before);
    }
}
