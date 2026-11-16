package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.portfolio.hrpayroll.leave.HolidayService;
import java.sql.Connection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import tools.jackson.databind.JsonNode;

/**
 * Payroll Step 1: effective-dated work-jurisdiction, tax-profile and Act 4 / Act 800 contribution-history
 * declarations. Seeded employees joined 2025-03-03 and were born 1992-04-20. Every request runs through the
 * application as the restricted runtime role.
 */
class EmployeeFactsIT extends PayrollTestBase {
    static final String J = "/jurisdiction", T = "/tax-declaration", C = "/contribution-history";

    String url(UUID id, String kind) {
        return "/api/employees/" + id + kind;
    }

    static Map<String, Object> jur(String jurisdiction, String from, String reason) {
        Map<String, Object> m = new HashMap<>();
        m.put("jurisdiction", jurisdiction);
        m.put("effectiveFrom", from);
        m.put("reason", reason);
        return m;
    }

    static Map<String, Object> tax(String from) {
        Map<String, Object> m = new HashMap<>();
        m.put("effectiveFrom", from);
        m.put("taxResidency", "RESIDENT");
        for (String k : List.of("category1", "priorEmployerIncome", "tp1OptionalClaims", "zakat", "disability",
                "dependants", "benefitsInKind", "livingAccommodation", "additionalRemuneration", "specialTaxRegime")) {
            m.put(k, "NO");
        }
        m.put("reason", "synthetic tax declaration");
        return m;
    }

    static Map<String, Object> contribution(String act, String from, String first, boolean noPrior) {
        Map<String, Object> m = new HashMap<>();
        m.put("act", act);
        m.put("effectiveFrom", from);
        m.put("firstContributionDate", first);
        m.put("noPriorContribution", noPrior);
        m.put("reason", "synthetic contribution history");
        return m;
    }

    // ---- role / read / write matrix and own-only reads ----------------------------------------------------

    @Test
    void roleMatrixForReadsWritesAndOwnReads() throws Exception {
        UUID a = acc.employeeAId();
        Map<String, Map<String, Object>> bodies = Map.of(J, jur("SELANGOR", "2026-01-01", "synthetic"),
                T, tax("2026-01-01"), C, contribution("ACT_4", "2026-01-01", "2025-03-03", false));
        for (String kind : List.of(J, T, C)) {
            assertThat(status(get(url(a, kind)), null, null)).as(kind).isEqualTo(401);
            assertThat(status(get(url(a, kind)), admin, null)).as(kind).isEqualTo(200);
            assertThat(status(get(url(a, kind)), officer, null)).as(kind).isEqualTo(200);
            assertThat(status(get(url(a, kind)), empA, null)).as("employee reads via /me only: " + kind).isEqualTo(403);
            assertThat(status(post(url(a, kind)), null, bodies.get(kind))).as(kind).isEqualTo(401);
            assertThat(status(post(url(a, kind)), officer, bodies.get(kind))).as(kind).isEqualTo(403);
            assertThat(status(post(url(a, kind)), empA, bodies.get(kind))).as(kind).isEqualTo(403);
            String me = "/api/me" + kind;
            assertThat(status(get(me), null, null)).as(me).isEqualTo(401);
            assertThat(status(get(me), empA, null)).as(me).isEqualTo(200);
            assertThat(status(get(me), officer, null)).as(me).isEqualTo(200);
            assertThat(status(get(me), admin, null)).as("the Admin has no employee record: " + me).isEqualTo(403);
        }
        assertThat(count("SELECT count(*) FROM employee_work_jurisdiction")).isZero();
        assertThat(count("SELECT count(*) FROM employee_tax_declaration")).isZero();
        assertThat(count("SELECT count(*) FROM employee_contribution_history")).isZero();
        // Admin writes succeed.
        call(post(url(a, J)), admin, bodies.get(J), 201);
        call(post(url(a, T)), admin, bodies.get(T), 201);
        call(post(url(a, C)), admin, bodies.get(C), 201);
        // An unknown employee is a 404 for reads and writes.
        UUID unknown = UUID.randomUUID();
        for (String kind : List.of(J, T, C)) {
            assertThat(status(get(url(unknown, kind)), admin, null)).isEqualTo(404);
            assertThat(status(post(url(unknown, kind)), admin, bodies.get(kind))).isEqualTo(404);
        }
    }

    @Test
    void anEmployeeAndTheOfficerSeeOnlyTheirOwnDeclarations() throws Exception {
        call(post(url(acc.employeeAId(), J)), admin, jur("SELANGOR", "2026-01-01", "A"), 201);
        call(post(url(acc.employeeBId(), J)), admin, jur("PERAK", "2026-01-01", "B"), 201);
        call(post(url(acc.officerId(), J)), admin, jur("JOHOR", "2026-01-01", "Officer"), 201);
        call(post(url(acc.employeeAId(), C)), admin, contribution("ACT_4", "2026-01-01", "2025-03-03", false), 201);
        assertThat(call(get("/api/me" + J), empA, null, 200).path("current").get("jurisdiction").asText())
                .isEqualTo("SELANGOR");
        assertThat(call(get("/api/me" + J), empB, null, 200).path("current").get("jurisdiction").asText())
                .isEqualTo("PERAK");
        assertThat(call(get("/api/me" + J), officer, null, 200).path("current").get("jurisdiction").asText())
                .isEqualTo("JOHOR");
        // B declared nothing for Act 4 and cannot see A's.
        JsonNode b = call(get("/api/me" + C), empB, null, 200);
        assertThat(b.get("acts").get(0).get("status").asText()).isEqualTo("NOT_DECLARED");
        assertThat(b.get("employeeId").asText()).isEqualTo(acc.employeeBId().toString());
        assertThat(call(get("/api/me" + C), empA, null, 200).get("acts").get(0).get("status").asText())
                .isEqualTo("DECLARED");
        // There is no way to name another employee through /api/me.
        assertThat(status(get("/api/me" + J + "?employeeId=" + acc.employeeAId()), empB, null)).isEqualTo(200);
        assertThat(call(get("/api/me" + J + "?employeeId=" + acc.employeeAId()), empB, null, 200)
                .path("current").get("jurisdiction").asText()).isEqualTo("PERAK");
    }

    @Test
    void noViewExposesIdentityNumbersContactsOrBankDetails() throws Exception {
        UUID a = acc.employeeAId();
        call(post(url(a, J)), admin, jur("SELANGOR", "2026-01-01", "synthetic"), 201);
        call(post(url(a, T)), admin, tax("2026-01-01"), 201);
        call(post(url(a, C)), admin, contribution("ACT_800", "2026-01-01", null, true), 201);
        for (String token : List.of(admin, officer)) {
            for (String kind : List.of(J, T, C)) {
                String body = rawBody(get(url(a, kind)), token, null);
                assertThat(body).doesNotContain(EMPLOYEE_A_IDENTITY).doesNotContain("a@example.invalid")
                        .doesNotContain("222 3333").doesNotContain("identityNumber").doesNotContain("bank");
            }
        }
        for (String kind : List.of(J, T, C)) {
            assertThat(rawBody(get("/api/me" + kind), empA, null)).doesNotContain(EMPLOYEE_A_IDENTITY)
                    .doesNotContain("identityNumber");
        }
    }

    // ---- nothing is inferred -------------------------------------------------------------------------------

    @Test
    void existingEmployeesAreNotBackfilledAndMissingDeclarationsAreExplicitlyNotDeclared() throws Exception {
        UUID a = acc.employeeAId();
        assertThat(call(get(url(a, J)), admin, null, 200).get("status").asText()).isEqualTo("NOT_DECLARED");
        assertThat(call(get(url(a, J)), admin, null, 200).get("current").isNull()).isTrue();
        assertThat(call(get(url(a, T)), admin, null, 200).get("status").asText()).isEqualTo("NOT_DECLARED");
        JsonNode c = call(get(url(a, C)), officer, null, 200);
        assertThat(c.get("acts")).hasSize(2);
        assertThat(c.get("acts").get(0).get("act").asText()).isEqualTo("ACT_4");
        assertThat(c.get("acts").get(1).get("act").asText()).isEqualTo("ACT_800");
        assertThat(c.get("acts").get(0).get("status").asText()).isEqualTo("NOT_DECLARED");
        assertThat(c.get("acts").get(1).get("status").asText()).isEqualTo("NOT_DECLARED");
        assertThat(count("SELECT count(*) FROM employee_work_jurisdiction")).isZero();
        assertThat(count("SELECT count(*) FROM employee_tax_declaration")).isZero();
        assertThat(count("SELECT count(*) FROM employee_contribution_history")).isZero();
        assertThat(count("SELECT count(*) FROM company_payroll_settings")).isZero();
        assertThat(count("SELECT count(*) FROM company_forfeiture_policy")).isZero();
    }

    @Test
    void declarationsDoNotChangeTheEmployeeRecord() throws Exception {
        UUID a = acc.employeeAId();
        Map<String, Object> before = OWNER_JDBC.queryForMap("SELECT version, tax_residency, marital_status, dependants, "
                + "join_date, updated_at FROM employee WHERE id = ?", a);
        call(post(url(a, J)), admin, jur("SELANGOR", "2026-01-01", "synthetic"), 201);
        Map<String, String> notResident = new HashMap<>();
        call(post(url(a, T)), admin, tax("2026-01-01"), 201);
        call(post(url(a, C)), admin, contribution("ACT_4", "2026-01-01", "2025-03-03", false), 201);
        assertThat(OWNER_JDBC.queryForMap("SELECT version, tax_residency, marital_status, dependants, join_date, "
                + "updated_at FROM employee WHERE id = ?", a)).isEqualTo(before);
    }

    // ---- jurisdiction --------------------------------------------------------------------------------------

    @Test
    void jurisdictionHistoryIsEffectiveDatedTrimmedAndAppendOnly() throws Exception {
        UUID a = acc.employeeAId();
        call(post(url(a, J)), admin, jur("PERAK", "2025-03-03", "  initial posting  "), 201);
        JsonNode v = call(post(url(a, J)), admin, jur("SELANGOR", "2026-01-01", "transfer"), 201);
        assertThat(v.get("status").asText()).isEqualTo("DECLARED");
        assertThat(v.get("current").get("jurisdiction").asText()).isEqualTo("SELANGOR");
        assertThat(v.get("history")).hasSize(2);
        assertThat(v.get("history").get(0).get("effectiveFrom").asText()).isEqualTo("2026-01-01");
        assertThat(v.get("history").get(1).get("reason").asText()).isEqualTo("initial posting");
        // A future declaration appears in the history but is not in force today.
        JsonNode f = call(post(url(a, J)), admin, jur("JOHOR", "2099-01-01", "future"), 201);
        assertThat(f.get("current").get("jurisdiction").asText()).isEqualTo("SELANGOR");
        assertThat(f.get("history")).hasSize(3);
        // A declaration that starts only in the future leaves the status NOT_DECLARED today.
        call(post(url(acc.employeeBId(), J)), admin, jur("JOHOR", "2099-01-01", "future only"), 201);
        assertThat(call(get(url(acc.employeeBId(), J)), admin, null, 200).get("status").asText())
                .isEqualTo("NOT_DECLARED");
        JsonNode summary = json.readTree(OWNER_JDBC.queryForObject("SELECT summary::text FROM audit_event WHERE "
                + "action = 'EMPLOYEE_JURISDICTION_DECLARED' AND summary ->> 'jurisdiction' = 'SELANGOR'", String.class));
        assertThat(summary.get("previous").asText()).isEqualTo("PERAK");
        assertThat(summary.get("reason").asText()).isEqualTo("transfer");
        assertThat(auditCount("EMPLOYEE_JURISDICTION_DECLARED")).isEqualTo(4);
    }

    @Test
    void jurisdictionValidationAndDuplicateEffectiveDates() throws Exception {
        UUID a = acc.employeeAId();
        assertThat(call(post(url(a, J)), admin, jur("SELANGOR", "2025-03-02", "before join"), 400)
                .path("errors").has("effectiveFrom")).isTrue();
        assertThat(call(post(url(a, J)), admin, jur("SELANGOR", "2101-01-01", "too late"), 400)
                .path("errors").has("effectiveFrom")).isTrue();
        assertThat(call(post(url(a, J)), admin, jur("SELANGOR", "2026-01-01", "   "), 400)
                .path("errors").has("reason")).isTrue();
        assertThat(call(post(url(a, J)), admin, jur("SELANGOR", "2026-01-01", "r".repeat(201)), 400)
                .path("errors").has("reason")).isTrue();
        assertThat(status(post(url(a, J)), admin, jur("LABUAN", "2026-01-01", "unsupported"))).isEqualTo(400);
        assertThat(status(post(url(a, J)), admin, jur(null, "2026-01-01", "missing"))).isEqualTo(400);
        assertThat(status(post(url(a, J)), admin, jur("SELANGOR", null, "missing date"))).isEqualTo(400);
        assertThat(count("SELECT count(*) FROM employee_work_jurisdiction")).isZero();
        call(post(url(a, J)), admin, jur("SELANGOR", "2025-03-03", "the join date itself is allowed"), 201);
        call(post(url(a, J)), admin, jur("SELANGOR", "2026-01-01", "x".repeat(200)), 201);
        assertThat(call(post(url(a, J)), admin, jur("PERAK", "2026-01-01", "same date"), 409)
                .path("errors").has("effectiveFrom")).isTrue();
        assertThat(count("SELECT count(*) FROM employee_work_jurisdiction WHERE employee_id = ?", a)).isEqualTo(2);
    }

    // ---- tax profile ---------------------------------------------------------------------------------------

    @Test
    void taxProfileStoresEveryExplicitItemAndAuditsIt() throws Exception {
        UUID a = acc.employeeAId();
        Map<String, Object> body = tax("2026-01-01");
        body.put("zakat", "NOT_DECLARED");
        body.put("category1", "YES");
        body.put("reason", "  supported profile  ");
        JsonNode v = call(post(url(a, T)), admin, body, 201);
        assertThat(v.get("status").asText()).isEqualTo("DECLARED");
        JsonNode cur = v.get("current");
        assertThat(cur.get("taxResidency").asText()).isEqualTo("RESIDENT");
        assertThat(cur.get("category1").asText()).isEqualTo("YES");
        assertThat(cur.get("zakat").asText()).as("NOT_DECLARED stays NOT_DECLARED").isEqualTo("NOT_DECLARED");
        assertThat(cur.get("dependants").asText()).isEqualTo("NO");
        assertThat(cur.get("reason").asText()).isEqualTo("supported profile");
        JsonNode summary = auditSummary("EMPLOYEE_TAX_DECLARATION_RECORDED");
        assertThat(summary.get("category1").asText()).isEqualTo("YES");
        assertThat(summary.get("zakat").asText()).isEqualTo("NOT_DECLARED");
        assertThat(summary.get("previouslyDeclared").asBoolean()).isFalse();
        // A later declaration supersedes it from its effective date, and the history keeps both.
        Map<String, Object> second = tax("2026-07-01");
        second.put("taxResidency", "NOT_RESIDENT");
        JsonNode v2 = call(post(url(a, T)), admin, second, 201);
        assertThat(v2.get("history")).hasSize(2);
        assertThat(v2.get("current").get("taxResidency").asText()).isEqualTo("NOT_RESIDENT");
    }

    @Test
    void everyTaxItemMustBeSentExplicitlyAndContradictionsAreRefused() throws Exception {
        UUID a = acc.employeeAId();
        for (String field : List.of("taxResidency", "category1", "priorEmployerIncome", "tp1OptionalClaims", "zakat",
                "disability", "dependants", "benefitsInKind", "livingAccommodation", "additionalRemuneration",
                "specialTaxRegime", "effectiveFrom", "reason")) {
            Map<String, Object> body = tax("2026-01-01");
            body.remove(field);
            assertThat(call(post(url(a, T)), admin, body, 400).path("errors").has(field)).as(field).isTrue();
        }
        Map<String, Object> badValue = tax("2026-01-01");
        badValue.put("zakat", "MAYBE");
        assertThat(status(post(url(a, T)), admin, badValue)).isEqualTo(400);
        Map<String, Object> badResidency = tax("2026-01-01");
        badResidency.put("taxResidency", "ABROAD");
        assertThat(status(post(url(a, T)), admin, badResidency)).isEqualTo(400);
        // Category 1 contradicts declared dependants and a non-resident status.
        Map<String, Object> dependants = tax("2026-01-01");
        dependants.put("category1", "YES");
        dependants.put("dependants", "YES");
        assertThat(call(post(url(a, T)), admin, dependants, 400).path("errors").has("category1")).isTrue();
        Map<String, Object> nonResident = tax("2026-01-01");
        nonResident.put("category1", "YES");
        nonResident.put("taxResidency", "NOT_RESIDENT");
        assertThat(call(post(url(a, T)), admin, nonResident, 400).path("errors").has("taxResidency")).isTrue();
        assertThat(count("SELECT count(*) FROM employee_tax_declaration")).isZero();
        // Combinations that are not contradictions are accepted, including explicit NOT_DECLARED.
        Map<String, Object> ok1 = tax("2026-01-01");
        ok1.put("category1", "NO");
        ok1.put("dependants", "YES");
        call(post(url(a, T)), admin, ok1, 201);
        Map<String, Object> ok2 = tax("2026-02-01");
        ok2.put("category1", "NOT_DECLARED");
        ok2.put("dependants", "YES");
        call(post(url(a, T)), admin, ok2, 201);
        Map<String, Object> ok3 = tax("2026-03-01");
        ok3.put("category1", "YES");
        ok3.put("dependants", "NOT_DECLARED");
        ok3.put("taxResidency", "NOT_DECLARED");
        call(post(url(a, T)), admin, ok3, 201);
    }

    @Test
    void taxDeclarationDateAndReasonRulesAndDuplicates() throws Exception {
        UUID a = acc.employeeAId();
        assertThat(call(post(url(a, T)), admin, tax("2025-03-02"), 400).path("errors").has("effectiveFrom")).isTrue();
        assertThat(call(post(url(a, T)), admin, tax("2101-01-01"), 400).path("errors").has("effectiveFrom")).isTrue();
        Map<String, Object> blank = tax("2026-01-01");
        blank.put("reason", "  ");
        assertThat(call(post(url(a, T)), admin, blank, 400).path("errors").has("reason")).isTrue();
        call(post(url(a, T)), admin, tax("2026-01-01"), 201);
        assertThat(call(post(url(a, T)), admin, tax("2026-01-01"), 409).path("errors").has("effectiveFrom")).isTrue();
        assertThat(count("SELECT count(*) FROM employee_tax_declaration")).isEqualTo(1);
    }

    // ---- contribution history ------------------------------------------------------------------------------

    @Test
    void contributionHistoryIsExclusiveAndKeptPerScheme() throws Exception {
        UUID a = acc.employeeAId();
        JsonNode v = call(post(url(a, C)), admin, contribution("ACT_4", "2026-01-01", "2025-03-03", false), 201);
        assertThat(v.get("acts").get(0).get("status").asText()).isEqualTo("DECLARED");
        assertThat(v.get("acts").get(0).get("current").get("firstContributionDate").asText()).isEqualTo("2025-03-03");
        assertThat(v.get("acts").get(0).get("current").get("noPriorContribution").asBoolean()).isFalse();
        assertThat(v.get("acts").get(1).get("status").asText()).isEqualTo("NOT_DECLARED");
        JsonNode v2 = call(post(url(a, C)), admin, contribution("ACT_800", "2026-01-01", null, true), 201);
        assertThat(v2.get("acts").get(1).get("current").get("noPriorContribution").asBoolean()).isTrue();
        assertThat(v2.get("acts").get(1).get("current").get("firstContributionDate").isNull()).isTrue();
        // The same date for the other scheme is independent; the same scheme and date is a duplicate.
        assertThat(call(post(url(a, C)), admin, contribution("ACT_4", "2026-01-01", null, true), 409)
                .path("errors").has("effectiveFrom")).isTrue();
        JsonNode v3 = call(post(url(a, C)), admin, contribution("ACT_4", "2026-06-01", "2025-03-03", false), 201);
        assertThat(v3.get("acts").get(0).get("history")).hasSize(2);
        assertThat(v3.get("acts").get(1).get("history")).hasSize(1);
        assertThat(auditCount("EMPLOYEE_CONTRIBUTION_HISTORY_DECLARED")).isEqualTo(3);
        JsonNode summary = json.readTree(OWNER_JDBC.queryForObject("SELECT summary::text FROM audit_event WHERE action = "
                + "'EMPLOYEE_CONTRIBUTION_HISTORY_DECLARED' AND summary ->> 'act' = 'ACT_800'", String.class));
        assertThat(summary.get("noPriorContribution").asBoolean()).isTrue();
        assertThat(summary.has("firstContributionDate")).isFalse();
    }

    @Test
    void contributionExclusivityDateAndTypeValidation() throws Exception {
        UUID a = acc.employeeAId();
        assertThat(call(post(url(a, C)), admin, contribution("ACT_4", "2026-01-01", "2025-03-03", true), 400)
                .path("errors").has("firstContributionDate")).as("both a date and no-prior").isTrue();
        assertThat(call(post(url(a, C)), admin, contribution("ACT_4", "2026-01-01", null, false), 400)
                .path("errors").has("firstContributionDate")).as("neither").isTrue();
        assertThat(call(post(url(a, C)), admin, contribution("ACT_4", "2026-01-01", "1992-04-19", false), 400)
                .path("errors").has("firstContributionDate")).as("before the date of birth").isTrue();
        assertThat(call(post(url(a, C)), admin, contribution("ACT_4", "2026-01-01", "2101-01-01", false), 400)
                .path("errors").has("firstContributionDate")).isTrue();
        assertThat(call(post(url(a, C)), admin, contribution("ACT_4", "2025-03-02", null, true), 400)
                .path("errors").has("effectiveFrom")).isTrue();
        assertThat(status(post(url(a, C)), admin, contribution("ACT_5", "2026-01-01", null, true))).isEqualTo(400);
        assertThat(status(post(url(a, C)), admin, contribution(null, "2026-01-01", null, true))).isEqualTo(400);
        Map<String, Object> missingFlag = contribution("ACT_4", "2026-01-01", null, true);
        missingFlag.remove("noPriorContribution");
        assertThat(status(post(url(a, C)), admin, missingFlag)).isEqualTo(400);
        Map<String, Object> blank = contribution("ACT_4", "2026-01-01", null, true);
        blank.put("reason", " ");
        assertThat(call(post(url(a, C)), admin, blank, 400).path("errors").has("reason")).isTrue();
        assertThat(count("SELECT count(*) FROM employee_contribution_history")).isZero();
        // The date of birth itself is the earliest accepted first-contribution date.
        call(post(url(a, C)), admin, contribution("ACT_4", "2026-01-01", "1992-04-20", false), 201);
    }

    @Test
    void aFirstContributionDateMayEqualButNeverFollowTheEffectiveDate() throws Exception {
        UUID a = acc.employeeAId();
        // Equal to the effective date: accepted.
        JsonNode ok = call(post(url(a, C)), admin, contribution("ACT_4", "2026-01-01", "2026-01-01", false), 201);
        assertThat(ok.get("acts").get(0).get("current").get("firstContributionDate").asText()).isEqualTo("2026-01-01");
        long rows = count("SELECT count(*) FROM employee_contribution_history");
        long audits = auditCount("EMPLOYEE_CONTRIBUTION_HISTORY_DECLARED");
        // One day after the effective date: 400 on firstContributionDate, nothing stored, nothing audited.
        JsonNode bad = call(post(url(a, C)), admin, contribution("ACT_800", "2026-01-01", "2026-01-02", false), 400);
        assertThat(bad.path("errors").has("firstContributionDate")).isTrue();
        assertThat(count("SELECT count(*) FROM employee_contribution_history")).isEqualTo(rows);
        assertThat(auditCount("EMPLOYEE_CONTRIBUTION_HISTORY_DECLARED")).isEqualTo(audits);
        assertThat(count("SELECT count(*) FROM employee_contribution_history WHERE act = 'ACT_800'")).isZero();
        // The database enforces the same rule on a direct insert.
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update("INSERT INTO employee_contribution_history "
                + "(id, employee_id, act, effective_from, first_contribution_date, no_prior_contribution, reason, "
                + "created_at) VALUES (gen_random_uuid(), ?, 'ACT_800', DATE '2026-01-01', DATE '2026-01-02', false, "
                + "'later first contribution', now())", a));
        OWNER_JDBC.update("INSERT INTO employee_contribution_history (id, employee_id, act, effective_from, "
                + "first_contribution_date, no_prior_contribution, reason, created_at) VALUES (gen_random_uuid(), ?, "
                + "'ACT_800', DATE '2026-01-01', DATE '2026-01-01', false, 'equal is allowed', now())", a);
        assertThat(count("SELECT count(*) FROM employee_contribution_history WHERE act = 'ACT_800'")).isEqualTo(1);
    }

    // ---- audit and rollback --------------------------------------------------------------------------------

    @Test
    void eachDeclarationIsAuditedByTheAdminAgainstTheEmployee() throws Exception {
        UUID a = acc.employeeAId();
        call(post(url(a, J)), admin, jur("SELANGOR", "2026-01-01", "synthetic"), 201);
        call(post(url(a, T)), admin, tax("2026-01-01"), 201);
        call(post(url(a, C)), admin, contribution("ACT_4", "2026-01-01", "2025-03-03", false), 201);
        for (String action : List.of("EMPLOYEE_JURISDICTION_DECLARED", "EMPLOYEE_TAX_DECLARATION_RECORDED",
                "EMPLOYEE_CONTRIBUTION_HISTORY_DECLARED")) {
            Map<String, Object> row = OWNER_JDBC.queryForMap("SELECT actor_label, target_type, target_id FROM audit_event "
                    + "WHERE action = ?", action);
            assertThat(row.get("actor_label")).as(action).isEqualTo("ADMIN");
            assertThat(row.get("target_type")).as(action).isEqualTo("EMPLOYEE");
            assertThat(row.get("target_id").toString()).as(action).isEqualTo(a.toString());
            assertThat(auditSummary(action).get("employeeNo").asText()).as(action).startsWith("E");
        }
    }

    @Test
    void anAuditFailureRollsEachDeclarationBack() throws Exception {
        UUID a = acc.employeeAId();
        blockAudit("EMPLOYEE_JURISDICTION_DECLARED", "EMPLOYEE_TAX_DECLARATION_RECORDED",
                "EMPLOYEE_CONTRIBUTION_HISTORY_DECLARED");
        assertThat(status(post(url(a, J)), admin, jur("SELANGOR", "2026-01-01", "x"))).isEqualTo(500);
        assertThat(status(post(url(a, T)), admin, tax("2026-01-01"))).isEqualTo(500);
        assertThat(status(post(url(a, C)), admin, contribution("ACT_4", "2026-01-01", null, true))).isEqualTo(500);
        assertThat(count("SELECT count(*) FROM employee_work_jurisdiction")).isZero();
        assertThat(count("SELECT count(*) FROM employee_tax_declaration")).isZero();
        assertThat(count("SELECT count(*) FROM employee_contribution_history")).isZero();
        OWNER_JDBC.execute("ALTER TABLE audit_event DROP CONSTRAINT ck_test_block");
        // The failures left nothing behind: the same dates can be declared now.
        call(post(url(a, J)), admin, jur("SELANGOR", "2026-01-01", "x"), 201);
        call(post(url(a, T)), admin, tax("2026-01-01"), 201);
        call(post(url(a, C)), admin, contribution("ACT_4", "2026-01-01", null, true), 201);
    }

    // ---- locking and concurrency ---------------------------------------------------------------------------

    @Test
    void declarationsWaitForTheEmployeeRowLock() throws Exception {
        UUID e = acc.employeeAId();
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try (Connection holder = OWNER_JDBC.getDataSource().getConnection()) {
            holder.setAutoCommit(false);
            try (var st = holder.createStatement()) {
                st.execute("SELECT 1 FROM employee WHERE id = '" + e + "' FOR UPDATE");
            }
            Future<Integer> j = pool.submit(() -> status(post(url(e, J)), admin, jur("SELANGOR", "2026-01-01", "x")));
            Future<Integer> t = pool.submit(() -> status(post(url(e, T)), admin, tax("2026-01-01")));
            Future<Integer> c = pool.submit(() -> status(post(url(e, C)), admin,
                    contribution("ACT_4", "2026-01-01", null, true)));
            Thread.sleep(800);
            assertThat(j.isDone() || t.isDone() || c.isDone()).as("all three wait for the employee row lock").isFalse();
            assertThat(count("SELECT count(*) FROM employee_work_jurisdiction")).isZero();
            holder.commit();
            assertThat(j.get(15, TimeUnit.SECONDS)).isEqualTo(201);
            assertThat(t.get(15, TimeUnit.SECONDS)).isEqualTo(201);
            assertThat(c.get(15, TimeUnit.SECONDS)).isEqualTo(201);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aJurisdictionDeclarationWaitsForTheExclusiveCalendarLockButTheOthersDoNot() throws Exception {
        UUID e = acc.employeeAId();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (Connection holder = OWNER_JDBC.getDataSource().getConnection()) {
            holder.setAutoCommit(false);
            try (var st = holder.createStatement()) {
                st.execute("SELECT pg_advisory_xact_lock(" + HolidayService.CALENDAR_LOCK_KEY + ")");
            }
            Future<Integer> j = pool.submit(() -> status(post(url(e, J)), admin, jur("SELANGOR", "2026-01-01", "x")));
            Future<Integer> t = pool.submit(() -> status(post(url(e, T)), admin, tax("2026-01-01")));
            assertThat(t.get(15, TimeUnit.SECONDS)).as("the tax declaration takes no calendar lock").isEqualTo(201);
            Thread.sleep(700);
            assertThat(j.isDone()).as("the jurisdiction declaration waits for the calendar lock").isFalse();
            holder.commit();
            assertThat(j.get(15, TimeUnit.SECONDS)).isEqualTo(201);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentDeclarationsForTheSameDateCreateExactlyOneRow() throws Exception {
        UUID e = acc.employeeAId();
        List<Integer> jur = parallel(6, i -> () -> status(post(url(e, J)), admin,
                jur(i % 2 == 0 ? "SELANGOR" : "PERAK", "2026-01-01", "race " + i)));
        assertThat(jur.stream().filter(s -> s == 201)).hasSize(1);
        assertThat(jur.stream().filter(s -> s == 409)).hasSize(5);
        List<Integer> con = parallel(6, i -> () -> status(post(url(e, C)), admin,
                contribution("ACT_800", "2026-01-01", null, true)));
        assertThat(con.stream().filter(s -> s == 201)).hasSize(1);
        assertThat(con.stream().filter(s -> s == 409)).hasSize(5);
        assertThat(count("SELECT count(*) FROM employee_work_jurisdiction")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM employee_contribution_history")).isEqualTo(1);
        assertThat(auditCount("EMPLOYEE_JURISDICTION_DECLARED")).isEqualTo(1);
    }

    // ---- schema, constraints and privileges ----------------------------------------------------------------

    @Test
    void theHistoryTablesAreAppendOnlyForEveryoneAndTheRuntimeRoleHasNoUpdateOrDelete() throws Exception {
        UUID a = acc.employeeAId();
        call(post(url(a, J)), admin, jur("SELANGOR", "2026-01-01", "synthetic"), 201);
        call(post(url(a, T)), admin, tax("2026-01-01"), 201);
        call(post(url(a, C)), admin, contribution("ACT_4", "2026-01-01", "2025-03-03", false), 201);
        for (String table : List.of("employee_work_jurisdiction", "employee_tax_declaration",
                "employee_contribution_history")) {
            assertThrows(DataAccessException.class, () -> OWNER_JDBC.update("UPDATE " + table + " SET reason = 'x'"), table);
            assertThrows(DataAccessException.class, () -> OWNER_JDBC.update("DELETE FROM " + table), table);
            assertThrows(DataAccessException.class, () -> jdbc.execute("UPDATE " + table + " SET reason = 'x'"), table);
            assertThrows(DataAccessException.class, () -> jdbc.execute("DELETE FROM " + table), table);
            for (String priv : List.of("SELECT", "INSERT")) {
                assertThat(OWNER_JDBC.queryForObject("SELECT has_table_privilege('hrpayroll_app', '" + table + "', '"
                        + priv + "')", Boolean.class)).as(table + " " + priv).isTrue();
            }
            for (String priv : List.of("UPDATE", "DELETE", "TRUNCATE", "REFERENCES", "TRIGGER")) {
                assertThat(OWNER_JDBC.queryForObject("SELECT has_table_privilege('hrpayroll_app', '" + table + "', '"
                        + priv + "')", Boolean.class)).as(table + " " + priv).isFalse();
            }
        }
        assertThat(count("SELECT count(*) FROM employee_work_jurisdiction")).isEqualTo(1);
    }

    @Test
    void theDatabaseRejectsInvalidRowsEvenWhenInsertedDirectly() {
        UUID e = acc.employeeAId();
        String insertTax = "INSERT INTO employee_tax_declaration (id, employee_id, effective_from, tax_residency, "
                + "category_1, prior_employer_income, tp1_optional_claims, zakat, disability, dependants, "
                + "benefits_in_kind, living_accommodation, additional_remuneration, special_tax_regime, reason, "
                + "created_at) VALUES (gen_random_uuid(), ?, DATE '2026-01-01', ?, ?, 'NO', 'NO', 'NO', 'NO', ?, "
                + "'NO', 'NO', 'NO', 'NO', ?, now())";
        OWNER_JDBC.update(insertTax, e, "RESIDENT", "YES", "NO", "ok");
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(insertTax.replace("2026-01-01", "2026-02-01"),
                e, "RESIDENT", "YES", "YES", "category 1 with dependants"));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(insertTax.replace("2026-01-01", "2026-03-01"),
                e, "NOT_RESIDENT", "YES", "NO", "category 1 non-resident"));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(insertTax.replace("2026-01-01", "2026-04-01"),
                e, "ABROAD", "NO", "NO", "bad residency"));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(insertTax.replace("2026-01-01", "2026-05-01"),
                e, "RESIDENT", "NO", "NO", " padded "));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(insertTax, e, "RESIDENT", "NO", "NO", "dup date"));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(insertTax.replace("2026-01-01", "1999-01-01"),
                e, "RESIDENT", "NO", "NO", "year out of range"));
        String insertContribution = "INSERT INTO employee_contribution_history (id, employee_id, act, effective_from, "
                + "first_contribution_date, no_prior_contribution, reason, created_at) "
                + "VALUES (gen_random_uuid(), ?, ?, DATE '2026-01-01', ?::date, ?, 'ok', now())";
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(insertContribution, e, "ACT_4", "2025-03-03", true));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(insertContribution, e, "ACT_4", null, false));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(insertContribution, e, "ACT_9", null, true));
        OWNER_JDBC.update(insertContribution, e, "ACT_4", "2025-03-03", false);
        OWNER_JDBC.update(insertContribution, e, "ACT_800", null, true);
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(insertContribution, e, "ACT_4", null, true));
        String insertJurisdiction = "INSERT INTO employee_work_jurisdiction (id, employee_id, effective_from, "
                + "jurisdiction, reason, created_at) VALUES (gen_random_uuid(), ?, DATE '2026-01-01', ?, ?, now())";
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(insertJurisdiction, e, "LABUAN", "ok"));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(insertJurisdiction, e, "SELANGOR", ""));
        OWNER_JDBC.update(insertJurisdiction, e, "SELANGOR", "ok");
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(insertJurisdiction, e, "PERAK", "dup"));
        // A declaration needs a real employee.
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update(insertJurisdiction, UUID.randomUUID(),
                "SELANGOR", "no such employee"));
    }
}
