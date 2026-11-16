package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.payroll.run.CanonicalJson;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

/**
 * Shared arrangement for the payroll lifecycle tests: three supported employees (the Officer, A and B, each RM4,000 basic
 * from March 2025), complete 2026 calendar, forfeiture declaration, jurisdiction, classification and tax declarations,
 * company settings, and a controllable business clock. With nothing else, January 2026 calculates to three INCLUDED
 * results (each: EPF 440, SOCSO 19.75, EIS 7.90, PCB 50.00, deductions 517.65, net 3,482.35; employer 597.05).
 */
@Import(OvertimeTestConfigs.TestClockConfig.class)
abstract class PayrollLifecycleTestBase extends IntegrationTestBase {
    @org.springframework.beans.factory.annotation.Autowired OvertimeTestConfigs.TestClock clock;

    static final Instant JAN_MID = Instant.parse("2026-01-15T04:00:00Z");          // 12:00 KL
    static final Instant JAN_30_1759 = Instant.parse("2026-01-30T09:59:00Z");      // 17:59 KL
    static final Instant JAN_30_1800 = Instant.parse("2026-01-30T10:00:00Z");      // 18:00 KL
    static final Instant JAN_30_1830 = Instant.parse("2026-01-30T10:30:00Z");      // 18:30 KL
    static final Instant JAN_31_NOON = Instant.parse("2026-01-31T04:00:00Z");
    static final Instant FEB_1_0000 = Instant.parse("2026-01-31T16:00:00Z");       // 00:00 KL on 1 Feb

    Accounts acc;
    String admin, officer, employee;
    UUID adminId;

    @BeforeEach
    void arrangeLifecycle() throws Exception {
        clock.set(JAN_MID);
        acc = seedAccounts();
        admin = bearer(login(acc.adminEmail(), acc.adminPassword()));
        officer = bearer(login(acc.officerEmail(), acc.officerPassword()));
        employee = bearer(login(acc.employeeAEmail(), acc.employeeAPassword()));
        adminId = OWNER_JDBC.queryForObject("select id from user_identity where email = 'admin@example.invalid'", UUID.class);
        OWNER_JDBC.update("INSERT INTO company_payroll_settings (id, employer_name, work_jurisdiction, payroll_year, version, created_at, updated_at) "
                + "VALUES (1, 'Example Sdn Bhd (synthetic)', 'SELANGOR', 2026, 0, now(), now())");
        OWNER_JDBC.update("INSERT INTO company_forfeiture_policy (policy_year, applies, declared_by, declared_at) VALUES (2026, false, ?, now())", adminId);
        OWNER_JDBC.update("INSERT INTO holiday_calendar_year (calendar_year, status, completed_by, completed_at, jurisdiction, notice_declared_by, "
                + "notice_declared_at, completion_rules_version, version, updated_at) VALUES (2026, 'COMPLETE', ?, now(), 'SELANGOR', ?, now(), 1, 0, now())",
                adminId, adminId);
        for (UUID e : List.of(acc.officerId(), acc.employeeAId(), acc.employeeBId())) {
            OWNER_JDBC.update("INSERT INTO employee_tax_declaration (id, employee_id, effective_from, tax_residency, category_1, "
                    + "prior_employer_income, tp1_optional_claims, zakat, disability, dependants, benefits_in_kind, living_accommodation, "
                    + "additional_remuneration, special_tax_regime, reason, created_at) VALUES (gen_random_uuid(), ?, '2025-03-03', 'RESIDENT', "
                    + "'YES', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'r', now())", e);
            OWNER_JDBC.update("INSERT INTO employee_work_jurisdiction (id, employee_id, effective_from, jurisdiction, reason, created_at) "
                    + "VALUES (gen_random_uuid(), ?, '2025-03-03', 'SELANGOR', 'r', now())", e);
            OWNER_JDBC.update("INSERT INTO employee_classification (id, employee_id, effective_from, classification, reason, created_at) "
                    + "VALUES (gen_random_uuid(), ?, '2025-03-03', 'STANDARD_NON_MANUAL', 'r', now())", e);
        }
    }

    @AfterEach
    void unblockAudit() {
        OWNER_JDBC.execute("ALTER TABLE audit_event DROP CONSTRAINT IF EXISTS ck_test_block");
    }

    // ---- HTTP

    JsonNode call(MockHttpServletRequestBuilder b, String token, Object body, String key, int expected) throws Exception {
        if (token != null) b.header("Authorization", token);
        if (key != null) b.header("Idempotency-Key", key);
        if (body != null) b.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        var res = mvc.perform(b).andReturn().getResponse();
        assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(expected);
        String text = res.getContentAsString();
        return text.isBlank() ? json.nullNode() : json.readTree(text);
    }

    int status(MockHttpServletRequestBuilder b, String token, Object body, String key) throws Exception {
        if (token != null) b.header("Authorization", token);
        if (key != null) b.header("Idempotency-Key", key);
        if (body != null) b.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        return mvc.perform(b).andReturn().getResponse().getStatus();
    }

    static String path(String month, String tail) {
        return "/api/payroll/runs/" + month + tail;
    }

    JsonNode prepare(String month, String date, int expected) throws Exception {
        return call(MockMvcRequestBuilders.post(path(month, "")), officer, Map.of("intendedPaymentDate", date), null, expected);
    }

    JsonNode calculate(String month, int expected) throws Exception {
        return call(MockMvcRequestBuilders.post(path(month, "/calculate")), officer, null, null, expected);
    }

    JsonNode readiness(String month) throws Exception {
        return call(MockMvcRequestBuilders.get(path(month, "/readiness")), admin, null, null, 200);
    }

    void declareBoth(String month) throws Exception {
        call(MockMvcRequestBuilders.post(path(month, "/declarations/month-end-inputs")), officer, null, null, 201);
        call(MockMvcRequestBuilders.post(path(month, "/declarations/unsupported-wage-items")), admin, null, null, 201);
    }

    JsonNode submit(String month, String key, int expected) throws Exception {
        return call(MockMvcRequestBuilders.post(path(month, "/submit")), officer, null, key, expected);
    }

    JsonNode sendBack(String month, String reason, String key, int expected) throws Exception {
        return call(MockMvcRequestBuilders.post(path(month, "/send-back")), admin, Map.of("reason", reason), key, expected);
    }

    JsonNode approve(String month, int revisionNo, String key, int expected) throws Exception {
        return call(MockMvcRequestBuilders.post(path(month, "/approve")), admin, Map.of("reviewedRevisionNo", revisionNo), key, expected);
    }

    JsonNode reopen(String month, String reason, String key, int expected) throws Exception {
        return call(MockMvcRequestBuilders.post(path(month, "/reopen")), admin, Map.of("reason", reason), key, expected);
    }

    JsonNode pay(String month, String date, String key, int expected) throws Exception {
        return call(MockMvcRequestBuilders.post(path(month, "/record-payment")), admin, Map.of("actualPaymentDate", date), key, expected);
    }

    // ---- state helpers

    String runStatus(String month) {
        return OWNER_JDBC.queryForObject("select status from payroll_run where wage_month = ?::date", String.class, month + "-01");
    }

    long count(String sql, Object... args) {
        return OWNER_JDBC.queryForObject(sql, Long.class, args);
    }

    long events(String month, String type) {
        return count("select count(*) from payroll_run_event e join payroll_run r on r.id = e.run_id where r.wage_month = ?::date and e.event_type = ?",
                month + "-01", type);
    }

    long auditCount(String action) {
        return count("select count(*) from audit_event where action = ?", action);
    }

    /** January prepared, calculated and declared, with the clock at 18:00 on the final working day (ready to submit). */
    void januaryReadyToSubmit() throws Exception {
        prepare("2026-01", "2026-01-30", 201);
        calculate("2026-01", 201);
        declareBoth("2026-01");
        clock.set(JAN_30_1800);
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> registerPayload(String month) {
        String text = OWNER_JDBC.queryForObject("select w.register_payload from wage_register_record w join payroll_run r on r.id = w.run_id "
                + "where r.wage_month = ?::date and w.superseded_at is null", String.class, month + "-01");
        return (Map<String, Object>) CanonicalJson.parse(text);
    }

    void blockAudit(String... actions) {
        String list = String.join("', '", actions);
        OWNER_JDBC.execute("ALTER TABLE audit_event DROP CONSTRAINT IF EXISTS ck_test_block");
        OWNER_JDBC.execute("ALTER TABLE audit_event ADD CONSTRAINT ck_test_block CHECK (action NOT IN ('" + list + "'))");
    }

    /** Inserts a run with a minimal revision as the owner (a source-writer test needs a month in a given status). */
    void insertRun(String month, String status) {
        UUID run = UUID.randomUUID();
        UUID rev = UUID.randomUUID();
        String payload = "{\"seed\":\"" + month + "\"}";
        String sha = OWNER_JDBC.queryForObject("select encode(sha256(convert_to(?::text, 'UTF8')), 'hex')", String.class, payload);
        OWNER_JDBC.update("INSERT INTO payroll_run (id, wage_month, status, intended_payment_date, created_by, created_at, version) VALUES (?, ?::date, 'DRAFT', "
                + "(?::date + interval '27 days')::date, ?, now(), 0)", run, month + "-01", month + "-01", adminId);
        OWNER_JDBC.update("INSERT INTO payroll_revision (id, run_id, revision_no, created_by, created_at, source_fingerprint, calculation_version, "
                + "canonical_schema_version, canonical_payload, payload_checksum) VALUES (?, ?, 1, ?, now(), ?, 1, 1, ?, ?)", rev, run, adminId, "f".repeat(64), payload, sha);
        switch (status) {
            case "DRAFT" -> OWNER_JDBC.update("UPDATE payroll_run SET current_revision_id = ? WHERE id = ?", rev, run);
            case "SUBMITTED" -> OWNER_JDBC.update("UPDATE payroll_run SET status = 'SUBMITTED', current_revision_id = ?, submitted_by = ?, submitted_at = now() WHERE id = ?", rev, adminId, run);
            case "APPROVED" -> OWNER_JDBC.update("UPDATE payroll_run SET status = 'APPROVED', current_revision_id = ?, approved_revision_id = ?, submitted_by = ?, "
                    + "submitted_at = now(), approved_by = ?, approved_at = now() WHERE id = ?", rev, rev, adminId, adminId, run);
            case "PAID" -> OWNER_JDBC.update("UPDATE payroll_run SET status = 'PAID', current_revision_id = ?, approved_revision_id = ?, submitted_by = ?, "
                    + "submitted_at = now(), approved_by = ?, approved_at = now(), paid_at = now() WHERE id = ?", rev, rev, adminId, adminId, run);
            default -> throw new IllegalArgumentException(status);
        }
    }
}
