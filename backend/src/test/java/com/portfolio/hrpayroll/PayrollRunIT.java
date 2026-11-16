package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.portfolio.hrpayroll.payroll.run.CanonicalJson;
import com.portfolio.hrpayroll.payroll.run.PayrollRunService;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryRuleCatalog;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

/**
 * Payroll Step 9 against PostgreSQL: V11's constraints, privileges and immutability, the Draft endpoints and their
 * authorization, calculation into immutable revisions with the section 2.1 facts, recalculation and comparison, the
 * source fingerprint, scoped idempotency, and year-to-date PCB inputs read from a Paid prior month. January 2026 uses the
 * Officer and Employee A (supported declarations) and Employee B (deliberately undeclared, so BLOCKED, never zero).
 * Expected amounts are typed literals from the reviewed fixtures (PB-08 for the overtime case).
 */
@Import(OvertimeTestConfigs.TestClockConfig.class)
class PayrollRunIT extends IntegrationTestBase {
    @Autowired OvertimeTestConfigs.TestClock clock;
    @Autowired PayrollRunService service;
    @Autowired StatutoryRuleCatalog catalog;

    Accounts acc;
    String admin, officer, employee;

    @BeforeEach
    void arrange() throws Exception {
        // Inside January 2026 (the payment window is the wage month, D-84).
        clock.set(java.time.Instant.parse("2026-01-15T04:00:00Z"));
        acc = seedAccounts();
        admin = bearer(login(acc.adminEmail(), acc.adminPassword()));
        officer = bearer(login(acc.officerEmail(), acc.officerPassword()));
        employee = bearer(login(acc.employeeAEmail(), acc.employeeAPassword()));
        OWNER_JDBC.update("INSERT INTO company_payroll_settings (id, employer_name, work_jurisdiction, payroll_year, version, created_at, updated_at) "
                + "VALUES (1, 'Example Sdn Bhd (synthetic)', 'SELANGOR', 2026, 0, now(), now())");
        for (UUID e : List.of(acc.officerId(), acc.employeeAId())) {
            OWNER_JDBC.update("INSERT INTO employee_tax_declaration (id, employee_id, effective_from, tax_residency, category_1, "
                    + "prior_employer_income, tp1_optional_claims, zakat, disability, dependants, benefits_in_kind, living_accommodation, "
                    + "additional_remuneration, special_tax_regime, reason, created_at) VALUES (gen_random_uuid(), ?, '2025-03-03', 'RESIDENT', "
                    + "'YES', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'r', now())", e);
        }
    }

    // ---- HTTP helpers

    JsonNode call(MockHttpServletRequestBuilder b, String token, Object body, String key, int expected) throws Exception {
        if (token != null) b.header("Authorization", token);
        if (key != null) b.header("Idempotency-Key", key);
        if (body != null) b.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        var res = mvc.perform(b).andReturn().getResponse();
        assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(expected);
        String text = res.getContentAsString();
        return text.isBlank() ? json.nullNode() : json.readTree(text);
    }

    JsonNode prepare(String month, String date, String token, String key, int expected) throws Exception {
        return call(MockMvcRequestBuilders.post("/api/payroll/runs/" + month), token, Map.of("intendedPaymentDate", date), key, expected);
    }

    JsonNode calculate(String month, String token, String key, int expected) throws Exception {
        return call(MockMvcRequestBuilders.post("/api/payroll/runs/" + month + "/calculate"), token, null, key, expected);
    }

    JsonNode get(String path, String token, int expected) throws Exception {
        return call(MockMvcRequestBuilders.get(path), token, null, null, expected);
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> payload(String month, int revisionNo) {
        String text = OWNER_JDBC.queryForObject("select v.canonical_payload from payroll_revision v join payroll_run r on r.id = v.run_id "
                + "where r.wage_month = ?::date and v.revision_no = ?", String.class, month + "-01", revisionNo);
        return (Map<String, Object>) CanonicalJson.parse(text);
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> resultOf(Map<String, Object> payload, UUID employeeId) {
        for (Object o : (List<Object>) payload.get("results")) {
            Map<String, Object> m = (Map<String, Object>) o;
            if (m.get("employeeId").equals(employeeId.toString())) return m;
        }
        throw new AssertionError("no result for " + employeeId);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> sub(Map<String, Object> m, String... path) {
        Object cur = m;
        for (String p : path) cur = ((Map<String, Object>) cur).get(p);
        return (Map<String, Object>) cur;
    }

    void approvedOvertime(UUID employeeId, String date, int minutes) {
        OWNER_JDBC.update("INSERT INTO overtime_entry (id, employee_id, work_date, minutes, reason, status, month_start, submitted_by, "
                        + "submitted_at, decided_by, decided_at, version) VALUES (gen_random_uuid(), ?, ?::date, ?, 'r', 'APPROVED', "
                        + "date_trunc('month', ?::date)::date, ?, now(), ?, now(), 0)",
                employeeId, date, minutes, date, adminUser(), adminUser());
    }

    static List<String> values(JsonNode array, String field) {
        List<String> out = new java.util.ArrayList<>();
        for (JsonNode n : array) out.add(n.get(field).asText());
        return out;
    }

    UUID adminUser() {
        return OWNER_JDBC.queryForObject("select id from user_identity where email = 'admin@example.invalid'", UUID.class);
    }

    // ---- authorization

    @Test
    void onlyTheOfficerPreparesAndCalculatesAndAdminAndOfficerRead() throws Exception {
        prepare("2026-01", "2026-01-30", admin, null, 403);
        prepare("2026-01", "2026-01-30", employee, null, 403);
        prepare("2026-01", "2026-01-30", null, null, 401);
        prepare("2026-01", "2026-01-30", officer, null, 201);
        calculate("2026-01", admin, null, 403);
        calculate("2026-01", employee, null, 403);
        calculate("2026-01", officer, null, 201);
        get("/api/payroll/runs/2026-01/revisions", admin, 200);
        get("/api/payroll/runs/2026-01/revisions", officer, 200);
        get("/api/payroll/runs/2026-01/revisions", employee, 403);
        get("/api/payroll/runs/2026-01/compare/1/1", employee, 403);
        get("/api/payroll/runs/2026-01/compare/1/1", admin, 200);
    }

    // ---- the January flow and what a revision preserves

    @Test
    void januaryCalculationPersistsAnImmutableRevisionWithEverySection21Fact() throws Exception {
        JsonNode prepared = prepare("2026-01", "2026-01-30", officer, null, 201);
        assertThat(prepared.at("/run/status").asText()).isEqualTo("DRAFT");
        assertThat(prepared.at("/run/wageMonth").asText()).isEqualTo("2026-01");
        assertThat(prepared.at("/run/currentRevisionNo").isNull() || prepared.at("/run/currentRevisionNo").isMissingNode()).isTrue();
        JsonNode calc = calculate("2026-01", officer, null, 201);
        assertThat(calc.get("revisionNo").asInt()).isEqualTo(1);
        String checksum = calc.get("payloadChecksum").asText();

        // The database recomputes the checksum of the stored canonical bytes.
        Map<String, Object> row = OWNER_JDBC.queryForMap("select payload_checksum, encode(sha256(convert_to(canonical_payload, 'UTF8')), 'hex') as c, "
                + "calculation_version, canonical_schema_version, source_fingerprint, superseded_at from payroll_revision");
        assertThat(row.get("payload_checksum")).isEqualTo(checksum).isEqualTo(row.get("c"));
        assertThat(row.get("calculation_version")).isEqualTo(1);
        assertThat(row.get("canonical_schema_version")).isEqualTo(1);
        assertThat(row.get("superseded_at")).isNull();

        Map<String, Object> payload = payload("2026-01", 1);
        assertThat(payload.get("sourceFingerprint")).isEqualTo(row.get("source_fingerprint"));
        Map<String, Object> source = sub(payload, "source");
        // Company, calendar, forfeiture and the rule identifiers with their resource checksums (D-49).
        assertThat(sub(source, "company").get("employerName")).isEqualTo("Example Sdn Bhd (synthetic)");
        assertThat(sub(source, "rules", "pcb").get("ruleId")).isEqualTo("PCB_MTD_2026_TABLE_1");
        assertThat(sub(source, "rules", "act4").get("ruleId")).isEqualTo("ACT4_PRE_SKBBK_2024_10");
        for (String scheme : List.of("epf", "act4", "eis", "pcb")) {
            String id = (String) sub(source, "rules", scheme).get("ruleId");
            assertThat(sub(source, "rules", scheme).get("resourceSha256"))
                    .isEqualTo(OWNER_JDBC.queryForObject("select resource_sha256 from statutory_rule_versions where rule_id = ?", String.class, id));
        }

        // Employee A: RM4,000 basic, no overtime. EPF 520/440; SOCSO row 44 69.15/19.75; EIS 7.90; PCB 50.00 (K2 323.63, P 35,000.07).
        Map<String, Object> a = resultOf(payload, acc.employeeAId());
        assertThat(a.get("status")).isEqualTo("INCLUDED");
        Map<String, Object> totals = sub(a, "totals");
        assertThat(totals.get("gross")).isEqualTo("4000.00");
        assertThat(totals.get("totalDeductions")).isEqualTo("517.65");
        assertThat(totals.get("netPay")).isEqualTo("3482.35");
        assertThat(totals.get("employerTotal")).isEqualTo("597.05");
        assertThat(sub(a, "pcb").get("pcb")).isEqualTo("50.00");
        assertThat(sub(a, "pcb").get("k2")).isEqualTo("323.63");
        assertThat(sub(a, "pcb").get("p")).isEqualTo("35000.07");
        assertThat(sub(a, "pcb").get("annualTax")).isEqualTo("600.0042");
        assertThat(sub(a, "statutory", "epf").get("employee")).isEqualTo("440.00");
        assertThat(sub(a, "statutory", "socso").get("row")).isEqualTo(java.math.BigInteger.valueOf(44));
        assertThat(sub(a, "basicPay").get("unroundedPayableSen")).isEqualTo("400000");
        // A source fact preserved: the employee's facts and salary versions used.
        Map<String, Object> aSource = employeeSource(source, acc.employeeAId());
        assertThat((String) sub(aSource, "facts").get("identitySuffix")).matches("\\d{4}");
        assertThat(sub(aSource, "facts").get("fullName")).isEqualTo("Test Employee A");
        assertThat(sub(aSource, "facts").keySet()).doesNotContain("identityNumber");
        assertThat(sub(aSource, "facts", "taxDeclaration").get("category_1")).isEqualTo("YES");
        assertThat(sub(aSource, "yearToDate").get("gross")).isEqualTo("0.00");

        // Employee B has no tax declaration: BLOCKED with its reasons, never zero amounts.
        Map<String, Object> b = resultOf(payload, acc.employeeBId());
        assertThat(b.get("status")).isEqualTo("BLOCKED");
        assertThat(b.toString()).contains("PCB");
        Map<String, Object> blockedRow = OWNER_JDBC.queryForMap("select status, blocked_reason_code, gross, net_pay, basic_payable from payroll_employee_result "
                + "where employee_id = ?", acc.employeeBId());
        assertThat(blockedRow.get("status")).isEqualTo("BLOCKED");
        assertThat(blockedRow.get("gross")).isNull();
        assertThat(blockedRow.get("net_pay")).isNull();

        // Normalized rows: A has ten component lines; results balance exactly.
        UUID resultA = OWNER_JDBC.queryForObject("select id from payroll_employee_result where employee_id = ?", UUID.class, acc.employeeAId());
        assertThat(OWNER_JDBC.queryForObject("select count(*) from payroll_component_line where result_id = ?", Long.class, resultA)).isEqualTo(10);
        assertThat(OWNER_JDBC.queryForObject("select amount from payroll_component_line where result_id = ? and code = 'PCB'", BigDecimal.class, resultA))
                .isEqualByComparingTo("50.00");
        assertThat(OWNER_JDBC.queryForObject("select count(*) from payroll_component_line where result_id = ? and code in ('EPF','SOCSO','EIS') and side = 'EMPLOYER'",
                Long.class, resultA)).isEqualTo(3);
        assertThat(OWNER_JDBC.queryForObject("select facts->>'ruleId' from payroll_component_line where result_id = ? and code = 'EPF' and side = 'EMPLOYEE'",
                String.class, resultA)).isEqualTo("EPF_THIRD_SCHEDULE_PART_A_2025_10");

        // Revision totals are whole-run sums of the included employees only (Officer and A: 2 x 4,000.00).
        JsonNode revisions = get("/api/payroll/runs/2026-01/revisions", admin, 200);
        assertThat(revisions.at("/revisions/0/includedEmployees").asInt()).isEqualTo(2);
        assertThat(revisions.at("/revisions/0/blockedEmployees").asInt()).isEqualTo(1);
        assertThat(revisions.at("/revisions/0/totals/gross").decimalValue()).isEqualByComparingTo("8000.00");
        assertThat(revisions.at("/revisions/0/current").asBoolean()).isTrue();

        // Audited in the same transaction, without amounts.
        assertThat(OWNER_JDBC.queryForObject("select count(*) from audit_event where action in ('PAYROLL_DRAFT_PREPARED','PAYROLL_CALCULATED')", Long.class))
                .isEqualTo(2);
        assertThat(OWNER_JDBC.queryForObject("select summary::text from audit_event where action = 'PAYROLL_CALCULATED'", String.class))
                .doesNotContain("4000").doesNotContain("3482");
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> employeeSource(Map<String, Object> source, UUID employeeId) {
        for (Object o : (List<Object>) source.get("employees")) {
            Map<String, Object> m = (Map<String, Object>) o;
            if (m.get("employeeId").equals(employeeId.toString())) return m;
        }
        throw new AssertionError("no source for " + employeeId);
    }

    // ---- recalculation, comparison and freshness

    @Test
    void recalculationSupersedesNeverEditsAndComparisonExplainsTheChange() throws Exception {
        prepare("2026-01", "2026-01-30", officer, null, 201);
        calculate("2026-01", officer, null, 201);
        String fp1 = service.currentSourceFingerprint("2026-01");
        assertThat(fp1).isEqualTo(OWNER_JDBC.queryForObject("select source_fingerprint from payroll_revision where revision_no = 1", String.class));

        // Unchanged sources: the same fingerprint and a byte-identical payload checksum, in a new revision.
        calculate("2026-01", officer, null, 201);
        JsonNode same = get("/api/payroll/runs/2026-01/compare/1/2", admin, 200);
        assertThat(same.get("sameSourceFingerprint").asBoolean()).isTrue();
        assertThat(same.get("samePayloadChecksum").asBoolean()).isTrue();
        assertThat(values(same.get("employees"), "change")).containsOnly("SAME");

        // An approved overtime entry for A (two hours on Monday 12 January) changes the inputs: PB-08 figures.
        approvedOvertime(acc.employeeAId(), "2026-01-12", 120);
        String fp2 = service.currentSourceFingerprint("2026-01");
        assertThat(fp2).isNotEqualTo(fp1);
        calculate("2026-01", officer, null, 201);
        assertThat(service.currentSourceFingerprint("2026-01")).isEqualTo(fp2);
        assertThat(OWNER_JDBC.queryForObject("select source_fingerprint from payroll_revision where revision_no = 3", String.class)).isEqualTo(fp2);

        JsonNode diff = get("/api/payroll/runs/2026-01/compare/2/3", officer, 200);
        assertThat(diff.get("sameSourceFingerprint").asBoolean()).isFalse();
        assertThat(diff.get("samePayloadChecksum").asBoolean()).isFalse();
        JsonNode a = null;
        for (JsonNode e : diff.get("employees")) {
            if (e.get("employeeId").asText().equals(acc.employeeAId().toString())) a = e;
            else assertThat(e.get("change").asText()).isEqualTo("SAME");
        }
        assertThat(a.get("change").asText()).isEqualTo("CHANGED");
        List<String> fields = values(a.get("changes"), "field");
        assertThat(fields).contains("overtimeMinutes", "overtimePay", "gross", "totalDeductions", "netPay", "employerTotal");
        Map<String, Object> p3 = payload("2026-01", 3);
        Map<String, Object> totals = sub(resultOf(p3, acc.employeeAId()), "totals");
        // PB-08 and the SOCSO/EIS rows at 4,057.70: overtime 57.70, PCB 53.50, deductions 521.85, net 3,535.85, employer 598.95.
        assertThat(totals.get("overtimePay")).isEqualTo("57.70");
        assertThat(totals.get("gross")).isEqualTo("4057.70");
        assertThat(sub(resultOf(p3, acc.employeeAId()), "pcb").get("pcb")).isEqualTo("53.50");
        assertThat(totals.get("totalDeductions")).isEqualTo("521.85");
        assertThat(totals.get("netPay")).isEqualTo("3535.85");
        assertThat(totals.get("employerTotal")).isEqualTo("598.95");
        Map<String, Object> ot = sub(resultOf(p3, acc.employeeAId()), "overtime");
        assertThat(ot.get("unroundedPaySen")).isEqualTo("75000/13"); // 400000 x 3 x 120 / 24,960 in sen: an exact ratio, never a decimal
        assertThat(ot.get("pay")).isEqualTo("57.70");

        // Only the latest revision is current; earlier ones are superseded and kept.
        JsonNode revisions = get("/api/payroll/runs/2026-01/revisions", admin, 200);
        assertThat(revisions.get("revisions")).hasSize(3);
        assertThat(values(revisions.get("revisions"), "current")).containsExactly("false", "false", "true");
        assertThat(OWNER_JDBC.queryForObject("select count(*) from payroll_revision where superseded_at is not null", Long.class)).isEqualTo(2);
        assertThat(revisions.at("/run/currentRevisionNo").asInt()).isEqualTo(3);
        // Unknown revisions are 404; bad months are 400.
        get("/api/payroll/runs/2026-01/compare/1/9", admin, 404);
        get("/api/payroll/runs/2026-13/revisions", admin, 400);
        get("/api/payroll/runs/2027-01/revisions", admin, 400);
        get("/api/payroll/runs/2026-02/revisions", admin, 404);
    }

    // ---- idempotency (section 5.4)

    @Test
    void scopedIdempotencyReplaysSameRequestConflictsOnDifferentAndIsIndependentPerActorAndScope() throws Exception {
        JsonNode first = prepare("2026-01", "2026-01-30", officer, "key-1", 201);
        JsonNode replay = prepare("2026-01", "2026-01-30", officer, "key-1", 201);
        assertThat(replay).isEqualTo(first);
        assertThat(OWNER_JDBC.queryForObject("select count(*) from payroll_run", Long.class)).isEqualTo(1);
        // The same key with a different request is a conflict.
        prepare("2026-01", "2026-01-29", officer, "key-1", 409);
        // A different scope (calculate) with the same key text is an independent key.
        JsonNode c1 = calculate("2026-01", officer, "key-1", 201);
        JsonNode c2 = calculate("2026-01", officer, "key-1", 201);
        assertThat(c2).isEqualTo(c1);
        assertThat(OWNER_JDBC.queryForObject("select count(*) from payroll_revision", Long.class)).isEqualTo(1);
        // Without a key each call executes.
        calculate("2026-01", officer, null, 201);
        assertThat(OWNER_JDBC.queryForObject("select count(*) from payroll_revision", Long.class)).isEqualTo(2);
        // Another actor's record for the same scope and key neither replays nor conflicts for this actor.
        UUID otherActor = OWNER_JDBC.queryForObject("select id from user_identity where email = 'admin@example.invalid'", UUID.class);
        OWNER_JDBC.update("INSERT INTO idempotency_record (id, actor_user_id, action_scope, idempotency_key, request_hash, response_status, "
                + "response_body, created_at) VALUES (gen_random_uuid(), ?, 'PAYROLL_CALCULATE:2026-01', 'key-2', ?, 201, '{}'::jsonb, now())",
                otherActor, "a".repeat(64));
        JsonNode mine = calculate("2026-01", officer, "key-2", 201);
        assertThat(mine.get("revisionNo").asInt()).isEqualTo(3);
        // The stored body is the non-sensitive run view: no per-employee amounts.
        assertThat(OWNER_JDBC.queryForObject("select response_body::text from idempotency_record where idempotency_key = 'key-2' and actor_user_id <> ?",
                String.class, otherActor)).doesNotContain("4000").doesNotContain("gross");
        // The record itself is append-only and unique per (actor, scope, key).
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update("UPDATE idempotency_record SET response_status = 200"));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update("DELETE FROM idempotency_record"));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update("INSERT INTO idempotency_record (id, actor_user_id, action_scope, idempotency_key, "
                + "request_hash, response_status, response_body, created_at) VALUES (gen_random_uuid(), ?, 'PAYROLL_CALCULATE:2026-01', 'key-2', ?, 201, '{}'::jsonb, now())",
                otherActor, "b".repeat(64)));
        // A malformed key is rejected.
        prepare("2026-02", "2026-02-27", officer, "x".repeat(81), 400);
    }

    // ---- preconditions

    @Test
    void prepareAndCalculateEnforceTheirPreconditions() throws Exception {
        prepare("2026-01", "2026-02-01", officer, null, 400);          // intended date outside the wage month (D-56)
        prepare("2025-12", "2025-12-30", officer, null, 400);          // only 2026
        prepare("2026-1", "2026-01-30", officer, null, 400);           // malformed month
        call(MockMvcRequestBuilders.post("/api/payroll/runs/2026-01"), officer, Map.of(), null, 400);
        calculate("2026-01", officer, null, 404);                      // no run yet
        prepare("2026-02", "2026-02-27", officer, null, 409);          // January is not Paid
        prepare("2026-01", "2026-01-30", officer, null, 201);
        prepare("2026-01", "2026-01-30", officer, null, 409);          // one run per month
        // Missing company settings refuse calculation.
        OWNER_JDBC.execute("DELETE FROM company_payroll_settings");
        calculate("2026-01", officer, null, 409);
        prepare("2026-03", "2026-03-30", officer, null, 409);
    }

    // ---- a Paid January feeds February's PCB inputs

    @Test
    void februaryReadsYearToDateFromThePaidJanuaryRevisionAndBlocksWhoHasNone() throws Exception {
        prepare("2026-01", "2026-01-30", officer, null, 201);
        approvedOvertime(acc.employeeAId(), "2026-01-12", 120);
        calculate("2026-01", officer, null, 201);
        // The lifecycle does not exist yet: mark January Paid as the owner with its current revision as the approved one.
        OWNER_JDBC.update("UPDATE payroll_run SET status = 'PAID', approved_revision_id = current_revision_id, approved_by = ?, "
                + "approved_at = now(), paid_at = now() WHERE wage_month = '2026-01-01'", adminUser());
        clock.set(java.time.Instant.parse("2026-02-10T04:00:00Z"));
        UUID janRevision = OWNER_JDBC.queryForObject("select approved_revision_id from payroll_run", UUID.class);
        // A Paid run cannot be recalculated.
        calculate("2026-01", officer, null, 409);

        prepare("2026-02", "2026-02-27", officer, null, 201);
        calculate("2026-02", officer, null, 201);
        Map<String, Object> feb = payload("2026-02", 1);
        Map<String, Object> source = sub(feb, "source");
        // The prior Paid revision is recorded by id and checksum in the inputs.
        @SuppressWarnings("unchecked")
        List<Object> priors = (List<Object>) source.get("priorPaidRevisions");
        assertThat(priors).hasSize(1);
        assertThat(sub(Map.of("p", priors.get(0)), "p").get("revisionId")).isEqualTo(janRevision.toString());
        assertThat(sub(Map.of("p", priors.get(0)), "p").get("payloadChecksum"))
                .isEqualTo(OWNER_JDBC.queryForObject("select payload_checksum from payroll_revision where id = ?", String.class, janRevision));

        // Employee A: Y 4,057.70, K 440.00, X 53.50 from January; February PCB 50.00 (P 35,057.70).
        Map<String, Object> aSource = employeeSource(source, acc.employeeAId());
        assertThat(sub(aSource, "yearToDate").get("gross")).isEqualTo("4057.70");
        assertThat(sub(aSource, "yearToDate").get("epfK")).isEqualTo("440.00");
        assertThat(sub(aSource, "yearToDate").get("pcb")).isEqualTo("53.50");
        Map<String, Object> a = resultOf(feb, acc.employeeAId());
        assertThat(sub(a, "pcb").get("p")).isEqualTo("35057.70");
        assertThat(sub(a, "pcb").get("pcb")).isEqualTo("50.00");
        // The Officer: Y 4,000.00, K 440.00, X 50.00; February P 35,000.00 (top of band 2) and PCB 13.65.
        Map<String, Object> o = resultOf(feb, acc.officerId());
        assertThat(sub(o, "pcb").get("p")).isEqualTo("35000.00");
        assertThat(sub(o, "pcb").get("annualTax")).isEqualTo("200.0000");
        assertThat(sub(o, "pcb").get("pcb")).isEqualTo("13.65");
        // B was BLOCKED in January, so its February year-to-date is unavailable: BLOCKED, not computed from zeros.
        Map<String, Object> b = resultOf(feb, acc.employeeBId());
        assertThat(b.get("status")).isEqualTo("BLOCKED");
        assertThat(b.toString()).contains("No included result for 2026-01");
    }

    // ---- V11 constraints, privileges and immutability

    @Test
    void revisionsResultsAndLinesAreImmutableAndTheRuntimeRoleHasNoWritePathBeyondItsGrants() throws Exception {
        prepare("2026-01", "2026-01-30", officer, null, 201);
        calculate("2026-01", officer, null, 201);
        calculate("2026-01", officer, null, 201);
        for (String table : List.of("payroll_run", "payroll_revision", "payroll_employee_result", "payroll_component_line", "idempotency_record")) {
            assertThat(OWNER_JDBC.queryForObject("select has_table_privilege('hrpayroll_app', '" + table + "', 'SELECT')", Boolean.class)).as(table).isTrue();
            assertThat(OWNER_JDBC.queryForObject("select has_table_privilege('hrpayroll_app', '" + table + "', 'INSERT')", Boolean.class)).as(table).isTrue();
            for (String priv : List.of("DELETE", "TRUNCATE", "REFERENCES", "TRIGGER")) {
                assertThat(OWNER_JDBC.queryForObject("select has_table_privilege('hrpayroll_app', '" + table + "', '" + priv + "')", Boolean.class))
                        .as(table + " " + priv).isFalse();
            }
            assertThat(OWNER_JDBC.queryForObject("select has_table_privilege('hrpayroll_app', '" + table + "', 'UPDATE')", Boolean.class))
                    .as(table + " table-level UPDATE").isFalse();
        }
        assertThat(OWNER_JDBC.queryForObject("select has_column_privilege('hrpayroll_app', 'payroll_revision', 'superseded_at', 'UPDATE')", Boolean.class)).isTrue();
        for (String column : List.of("canonical_payload", "payload_checksum", "source_fingerprint", "revision_no", "run_id")) {
            assertThat(OWNER_JDBC.queryForObject("select has_column_privilege('hrpayroll_app', 'payroll_revision', '" + column + "', 'UPDATE')", Boolean.class))
                    .as(column).isFalse();
        }
        for (String column : List.of("status", "current_revision_id", "version", "intended_payment_date")) {
            assertThat(OWNER_JDBC.queryForObject("select has_column_privilege('hrpayroll_app', 'payroll_run', '" + column + "', 'UPDATE')", Boolean.class))
                    .as(column).isTrue();
        }
        for (String column : List.of("wage_month", "created_by", "created_at", "id")) {
            assertThat(OWNER_JDBC.queryForObject("select has_column_privilege('hrpayroll_app', 'payroll_run', '" + column + "', 'UPDATE')", Boolean.class))
                    .as(column).isFalse();
        }
        // As the restricted role.
        assertThrows(DataAccessException.class, () -> jdbc.execute("UPDATE payroll_revision SET canonical_payload = 'x'"));
        assertThrows(DataAccessException.class, () -> jdbc.execute("DELETE FROM payroll_revision"));
        assertThrows(DataAccessException.class, () -> jdbc.execute("DELETE FROM payroll_employee_result"));
        assertThrows(DataAccessException.class, () -> jdbc.execute("UPDATE payroll_component_line SET amount = 0"));
        // Triggers protect against every role, including the owner.
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.execute("UPDATE payroll_revision SET canonical_payload = 'x' WHERE revision_no = 2"));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.execute("UPDATE payroll_revision SET payload_checksum = repeat('0', 64) WHERE revision_no = 2"));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.execute("UPDATE payroll_revision SET revision_no = 9 WHERE revision_no = 2"));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.execute("DELETE FROM payroll_revision"));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.execute("UPDATE payroll_employee_result SET gross = 1"));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.execute("DELETE FROM payroll_employee_result"));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.execute("UPDATE payroll_component_line SET amount = 0"));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.execute("DELETE FROM payroll_component_line"));
        // superseded_at may be set once, and only superseded_at.
        assertThat(OWNER_JDBC.queryForObject("select count(*) from payroll_revision where superseded_at is not null", Long.class)).isEqualTo(1);
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.execute("UPDATE payroll_revision SET superseded_at = now() WHERE revision_no = 1"));
        OWNER_JDBC.execute("UPDATE payroll_revision SET superseded_at = now() WHERE revision_no = 2");
        assertThat(OWNER_JDBC.queryForObject("select count(*) from payroll_revision where superseded_at is not null", Long.class)).isEqualTo(2);
        // The runtime role can mark a revision superseded (its one column) and change the run's state columns.
        assertThat(jdbc.update("UPDATE payroll_run SET version = version + 1")).isEqualTo(1);
    }

    @Test
    void v11ConstraintsRefuseMalformedRowsAndForgedChecksums() throws Exception {
        UUID user = OWNER_JDBC.queryForObject("select id from user_identity where email = 'admin@example.invalid'", UUID.class);
        String run = "INSERT INTO payroll_run (id, wage_month, status, intended_payment_date, created_by, created_at, version) VALUES (gen_random_uuid(), ?::date, ?, ?::date, ?, now(), 0)";
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(run, "2027-01-01", "DRAFT", "2027-01-30", user));      // not 2026
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(run, "2026-01-15", "DRAFT", "2026-01-30", user));      // not first of month
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(run, "2026-01-01", "DRAFT", "2026-02-01", user));      // payment date outside month
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(run, "2026-01-01", "OPEN", "2026-01-30", user));       // unknown status
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(
                "INSERT INTO payroll_run (id, wage_month, status, intended_payment_date, approved_by, created_by, created_at, version) "
                        + "VALUES (gen_random_uuid(), '2026-01-01', 'DRAFT', '2026-01-30', ?, ?, now(), 0)", user, user));    // draft shape
        prepare("2026-01", "2026-01-30", officer, null, 201);
        UUID runId = OWNER_JDBC.queryForObject("select id from payroll_run", UUID.class);
        String rev = "INSERT INTO payroll_revision (id, run_id, revision_no, created_by, created_at, source_fingerprint, calculation_version, "
                + "canonical_schema_version, canonical_payload, payload_checksum) VALUES (gen_random_uuid(), ?, ?, ?, now(), ?, 1, 1, ?, ?)";
        String ok = "{\"a\":1}";
        String sha = OWNER_JDBC.queryForObject("select encode(sha256(convert_to(?::text, 'UTF8')), 'hex')", String.class, ok);
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(rev, runId, 1, user, "f".repeat(64), ok, "0".repeat(64)));        // checksum does not match the bytes
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(rev, runId, 1, user, "XYZ", ok, sha));                              // bad fingerprint
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(rev, runId, 0, user, "f".repeat(64), ok, sha));                     // revision_no < 1
        assertThat(OWNER_JDBC.update(rev, runId, 1, user, "f".repeat(64), ok, sha)).isEqualTo(1);
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(rev, runId, 1, user, "f".repeat(64), ok, sha));                     // unique (run, revision_no)
        UUID revId = OWNER_JDBC.queryForObject("select id from payroll_revision", UUID.class);
        String res = "INSERT INTO payroll_employee_result (id, revision_id, employee_id, status%s) VALUES (gen_random_uuid(), ?, ?, '%s'%s)";
        // INCLUDED must carry every amount; BLOCKED must carry none and a reason.
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(String.format(res, "", "INCLUDED", ""), revId, acc.employeeAId()));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(String.format(res, "", "BLOCKED", ""), revId, acc.employeeAId()));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(String.format(res, ", blocked_reason_code, blocked_reasons, gross", "BLOCKED",
                ", 'X', '[]'::jsonb, 1.00"), revId, acc.employeeAId()));
        assertThat(OWNER_JDBC.update(String.format(res, ", blocked_reason_code, blocked_reasons", "BLOCKED", ", 'X', '[]'::jsonb"), revId, acc.employeeAId())).isEqualTo(1);
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(String.format(res, ", blocked_reason_code, blocked_reasons", "BLOCKED", ", 'X', '[]'::jsonb"),
                revId, acc.employeeAId())); // unique (revision, employee)
        UUID resId = OWNER_JDBC.queryForObject("select id from payroll_employee_result", UUID.class);
        String line = "INSERT INTO payroll_component_line (id, result_id, code, side, amount, facts) VALUES (gen_random_uuid(), ?, ?, ?, 1.00, ?::jsonb)";
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(line, resId, "BONUS", "EMPLOYEE", "{}"));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(line, resId, "EPF", "COMPANY", "{}"));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(line, resId, "EPF", "EMPLOYEE", "[]"));
        assertThat(OWNER_JDBC.update(line, resId, "EPF", "EMPLOYEE", "{}")).isEqualTo(1);
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(line, resId, "EPF", "EMPLOYEE", "{}"));
    }


    // ---- V11: a run's revision references stay inside the run

    @Test
    void currentAndApprovedRevisionsCanOnlyBeRevisionsOfTheSameRun() throws Exception {
        UUID user = adminUser();
        prepare("2026-01", "2026-01-30", officer, null, 201);
        calculate("2026-01", officer, null, 201);
        UUID janRun = OWNER_JDBC.queryForObject("select id from payroll_run where wage_month = '2026-01-01'", UUID.class);
        UUID janRevision = OWNER_JDBC.queryForObject("select id from payroll_revision where run_id = ?", UUID.class, janRun);
        // A second run (inserted as the owner) with its own revision.
        UUID febRun = UUID.randomUUID();
        OWNER_JDBC.update("INSERT INTO payroll_run (id, wage_month, status, intended_payment_date, created_by, created_at, version) "
                + "VALUES (?, '2026-02-01', 'DRAFT', '2026-02-27', ?, now(), 0)", febRun, user);
        String payload = "{\"a\":1}";
        String sha = OWNER_JDBC.queryForObject("select encode(sha256(convert_to(?::text, 'UTF8')), 'hex')", String.class, payload);
        UUID febRevision = UUID.randomUUID();
        OWNER_JDBC.update("INSERT INTO payroll_revision (id, run_id, revision_no, created_by, created_at, source_fingerprint, calculation_version, "
                + "canonical_schema_version, canonical_payload, payload_checksum) VALUES (?, ?, 1, ?, now(), ?, 1, 1, ?, ?)",
                febRevision, febRun, user, "f".repeat(64), payload, sha);

        // Valid same-run references succeed (current and approved).
        assertThat(OWNER_JDBC.update("UPDATE payroll_run SET current_revision_id = ? WHERE id = ?", febRevision, febRun)).isEqualTo(1);
        assertThat(OWNER_JDBC.update("UPDATE payroll_run SET current_revision_id = ? WHERE id = ?", janRevision, janRun)).isEqualTo(1);
        // The approved reference (the run must be APPROVED for the lifecycle shape): the same run's revision succeeds.
        assertThat(OWNER_JDBC.update("UPDATE payroll_run SET status = 'APPROVED', approved_revision_id = ?, submitted_by = ?, submitted_at = now(), "
                + "approved_by = ?, approved_at = now() WHERE id = ?", febRevision, user, user, febRun)).isEqualTo(1);
        // Cross-run references fail, for both columns, for the owner and for the runtime role.
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update("UPDATE payroll_run SET current_revision_id = ? WHERE id = ?", janRevision, febRun));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update("UPDATE payroll_run SET approved_revision_id = ? WHERE id = ?", janRevision, febRun));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update("UPDATE payroll_run SET current_revision_id = ? WHERE id = ?", febRevision, janRun));
        assertThrows(DataAccessException.class, () -> jdbc.update("UPDATE payroll_run SET current_revision_id = ? WHERE id = ?", febRevision, janRun));
        assertThrows(DataAccessException.class, () -> jdbc.update("UPDATE payroll_run SET approved_revision_id = ? WHERE id = ?", janRevision, febRun));
        // A run inserted already pointing at another run's revision is refused too.
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update("INSERT INTO payroll_run (id, wage_month, status, intended_payment_date, "
                + "current_revision_id, created_by, created_at, version) VALUES (gen_random_uuid(), '2026-03-01', 'DRAFT', '2026-03-31', ?, ?, now(), 0)",
                janRevision, user));
        // Nothing changed.
        assertThat(OWNER_JDBC.queryForObject("select current_revision_id from payroll_run where id = ?", UUID.class, janRun)).isEqualTo(janRevision);
        assertThat(OWNER_JDBC.queryForObject("select current_revision_id from payroll_run where id = ?", UUID.class, febRun)).isEqualTo(febRevision);
    }

    @Test
    void theCatalogIsUsedAndTheServiceRefusesAFingerprintForAMissingRun() {
        assertThat(catalog.rules().versions()).hasSize(5);
        assertThrows(RuntimeException.class, () -> service.currentSourceFingerprint("2026-01"));
    }
}
