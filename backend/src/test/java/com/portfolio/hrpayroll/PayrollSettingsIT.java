package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.portfolio.hrpayroll.leave.HolidayService;
import java.sql.Connection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import tools.jackson.databind.JsonNode;

/**
 * Payroll Step 1: company payroll settings (employer name, one work jurisdiction) and the one immutable 2026 s.60D(2)
 * forfeiture-policy declaration. Every request runs through the application as the restricted runtime role.
 */
class PayrollSettingsIT extends PayrollTestBase {
    static final String EMPLOYER = "Example Sdn Bhd (synthetic)";
    static final String SETTINGS = "/api/payroll/settings";
    static final String POLICY = "/api/payroll/forfeiture-policy";

    static Map<String, Object> settings(String employer, String jurisdiction, Long version) {
        Map<String, Object> m = new HashMap<>();
        m.put("employerName", employer);
        m.put("workJurisdiction", jurisdiction);
        if (version != null) m.put("version", version);
        return m;
    }

    JsonNode create() throws Exception {
        return call(put(SETTINGS), admin, settings(EMPLOYER, "SELANGOR", null), 200);
    }

    // ---- authorization -------------------------------------------------------------------------------------

    @Test
    void roleMatrixForSettingsAndPolicy() throws Exception {
        assertThat(status(get(SETTINGS), null, null)).isEqualTo(401);
        assertThat(status(get(SETTINGS), admin, null)).isEqualTo(200);
        assertThat(status(get(SETTINGS), officer, null)).isEqualTo(200);
        assertThat(status(get(SETTINGS), empA, null)).isEqualTo(403);
        assertThat(status(put(SETTINGS), null, settings(EMPLOYER, "SELANGOR", null))).isEqualTo(401);
        assertThat(status(put(SETTINGS), officer, settings(EMPLOYER, "SELANGOR", null))).isEqualTo(403);
        assertThat(status(put(SETTINGS), empA, settings(EMPLOYER, "SELANGOR", null))).isEqualTo(403);
        assertThat(status(get(POLICY), null, null)).isEqualTo(401);
        assertThat(status(get(POLICY), admin, null)).isEqualTo(200);
        assertThat(status(get(POLICY), officer, null)).isEqualTo(200);
        assertThat(status(get(POLICY), empA, null)).isEqualTo(403);
        assertThat(status(post(POLICY), null, Map.of("applies", false))).isEqualTo(401);
        assertThat(status(post(POLICY), officer, Map.of("applies", false))).isEqualTo(403);
        assertThat(status(post(POLICY), empA, Map.of("applies", false))).isEqualTo(403);
        assertThat(count("SELECT count(*) FROM company_payroll_settings")).isZero();
        assertThat(count("SELECT count(*) FROM company_forfeiture_policy")).isZero();
        // Unplanned payroll paths are Admin-only (deny by default) until a later step names their rules.
        // (/api/payroll/runs named its own rules in Steps 9-11; document endpoints are Step 12.)
        assertThat(status(get("/api/payroll/documents"), officer, null)).isEqualTo(403);
        assertThat(status(get("/api/payroll/documents"), empA, null)).isEqualTo(403);
    }

    // ---- settings ------------------------------------------------------------------------------------------

    @Test
    void nothingIsSeededAndMissingSettingsAreExplicitlyNotConfigured() throws Exception {
        JsonNode s = call(get(SETTINGS), admin, null, 200);
        assertThat(s.get("status").asText()).isEqualTo("NOT_CONFIGURED");
        assertThat(s.get("employerName").isNull()).isTrue();
        assertThat(s.get("workJurisdiction").isNull()).isTrue();
        assertThat(s.get("payrollYear").asInt()).isEqualTo(2026);
        assertThat(count("SELECT count(*) FROM company_payroll_settings")).isZero();
        JsonNode p = call(get(POLICY), officer, null, 200);
        assertThat(p.get("status").asText()).isEqualTo("NOT_DECLARED");
        assertThat(p.get("applies").isNull()).isTrue();
    }

    @Test
    void creatingTrimsTheEmployerNameStoresItAndAuditsOnce() throws Exception {
        JsonNode s = call(put(SETTINGS), admin, settings("  " + EMPLOYER + "  ", "SELANGOR", null), 200);
        assertThat(s.get("status").asText()).isEqualTo("CONFIGURED");
        assertThat(s.get("employerName").asText()).isEqualTo(EMPLOYER);
        assertThat(s.get("workJurisdiction").asText()).isEqualTo("SELANGOR");
        assertThat(s.get("version").asLong()).isZero();
        assertThat(OWNER_JDBC.queryForObject("SELECT employer_name FROM company_payroll_settings", String.class))
                .isEqualTo(EMPLOYER);
        // The Officer reads the same configuration.
        assertThat(call(get(SETTINGS), officer, null, 200).get("employerName").asText()).isEqualTo(EMPLOYER);
        assertThat(auditCount("PAYROLL_SETTINGS_SAVED")).isEqualTo(1);
        JsonNode summary = auditSummary("PAYROLL_SETTINGS_SAVED");
        assertThat(summary.get("created").asBoolean()).isTrue();
        assertThat(summary.get("workJurisdiction").asText()).isEqualTo("SELANGOR");
        Map<String, Object> row = OWNER_JDBC.queryForMap("SELECT actor_label, target_type FROM audit_event "
                + "WHERE action = 'PAYROLL_SETTINGS_SAVED'");
        assertThat(row.get("actor_label")).isEqualTo("ADMIN");
        assertThat(row.get("target_type")).isEqualTo("COMPANY");
    }

    @Test
    void invalidValuesAreRefusedWithFieldErrorsAndNothingIsWritten() throws Exception {
        for (Object name : new Object[]{"", "   ", null}) {
            JsonNode e = call(put(SETTINGS), admin, settings((String) name, "SELANGOR", null), 400);
            assertThat(e.path("errors").has("employerName")).as("name=" + name).isTrue();
        }
        assertThat(call(put(SETTINGS), admin, settings("x".repeat(151), "SELANGOR", null), 400)
                .path("errors").has("employerName")).isTrue();
        // Labuan and any unknown value are unsupported (D-59); a missing jurisdiction is refused.
        assertThat(status(put(SETTINGS), admin, settings(EMPLOYER, "LABUAN", null))).isEqualTo(400);
        assertThat(status(put(SETTINGS), admin, settings(EMPLOYER, "MIXED", null))).isEqualTo(400);
        assertThat(status(put(SETTINGS), admin, settings(EMPLOYER, null, null))).isEqualTo(400);
        assertThat(count("SELECT count(*) FROM company_payroll_settings")).isZero();
        assertThat(auditCount("PAYROLL_SETTINGS_SAVED")).isZero();
        // The 150-character boundary is accepted.
        call(put(SETTINGS), admin, settings("y".repeat(150), "KUALA_LUMPUR", null), 200);
    }

    @Test
    void everySupportedJurisdictionIsAcceptedAndOptimisticVersionsAreEnforced() throws Exception {
        List<String> all = List.of("JOHOR", "KEDAH", "KELANTAN", "MELAKA", "NEGERI_SEMBILAN", "PAHANG", "PERAK",
                "PERLIS", "PULAU_PINANG", "SELANGOR", "TERENGGANU", "KUALA_LUMPUR", "PUTRAJAYA");
        long version = -1;
        for (String j : all) {
            JsonNode s = call(put(SETTINGS), admin, settings(EMPLOYER, j, version < 0 ? null : version), 200);
            assertThat(s.get("workJurisdiction").asText()).isEqualTo(j);
            version = s.get("version").asLong();
        }
        assertThat(version).isEqualTo(all.size() - 1);
        // Creating twice, updating without a version, and a stale version are all conflicts.
        assertThat(status(put(SETTINGS), admin, settings(EMPLOYER, "JOHOR", null))).isEqualTo(409);
        assertThat(status(put(SETTINGS), admin, settings(EMPLOYER, "JOHOR", version - 1))).isEqualTo(409);
        assertThat(OWNER_JDBC.queryForObject("SELECT work_jurisdiction FROM company_payroll_settings", String.class))
                .isEqualTo("PUTRAJAYA");
        // The current version updates, audits the previous values and increments the version.
        JsonNode s = call(put(SETTINGS), admin, settings("Renamed Sdn Bhd (synthetic)", "SELANGOR", version), 200);
        assertThat(s.get("version").asLong()).isEqualTo(version + 1);
        JsonNode last = json.readTree(OWNER_JDBC.queryForObject("SELECT summary::text FROM audit_event "
                + "WHERE action = 'PAYROLL_SETTINGS_SAVED' ORDER BY occurred_at DESC, id LIMIT 1", String.class));
        assertThat(last.get("created").asBoolean()).isFalse();
        assertThat(last.get("previousWorkJurisdiction").asText()).isEqualTo("PUTRAJAYA");
        assertThat(last.get("previousEmployerName").asText()).isEqualTo(EMPLOYER);
        // A creation attempt that carries a version is refused when nothing exists yet.
        OWNER_JDBC.execute("DELETE FROM company_payroll_settings");
        assertThat(status(put(SETTINGS), admin, settings(EMPLOYER, "SELANGOR", 0L))).isEqualTo(409);
    }

    @Test
    void anAuditFailureRollsTheSettingsChangeBack() throws Exception {
        blockAudit("PAYROLL_SETTINGS_SAVED");
        assertThat(status(put(SETTINGS), admin, settings(EMPLOYER, "SELANGOR", null))).isEqualTo(500);
        assertThat(count("SELECT count(*) FROM company_payroll_settings")).isZero();
        OWNER_JDBC.execute("ALTER TABLE audit_event DROP CONSTRAINT ck_test_block");
        JsonNode created = create();
        blockAudit("PAYROLL_SETTINGS_SAVED");
        assertThat(status(put(SETTINGS), admin, settings("Other", "JOHOR", created.get("version").asLong())))
                .isEqualTo(500);
        assertThat(OWNER_JDBC.queryForObject("SELECT work_jurisdiction FROM company_payroll_settings", String.class))
                .isEqualTo("SELANGOR");
        assertThat(OWNER_JDBC.queryForObject("SELECT version FROM company_payroll_settings", Long.class)).isZero();
    }

    @Test
    void aSettingsWriteWaitsForTheExclusiveCalendarLock() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection holder = OWNER_JDBC.getDataSource().getConnection()) {
            holder.setAutoCommit(false);
            try (var st = holder.createStatement()) {
                st.execute("SELECT pg_advisory_xact_lock(" + HolidayService.CALENDAR_LOCK_KEY + ")");
            }
            Future<Integer> blocked = pool.submit(() -> status(put(SETTINGS), admin,
                    settings(EMPLOYER, "SELANGOR", null)));
            Thread.sleep(700);
            assertThat(blocked.isDone()).as("the write waits for the calendar lock").isFalse();
            holder.commit();
            assertThat(blocked.get(15, TimeUnit.SECONDS)).isEqualTo(200);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("SELECT count(*) FROM company_payroll_settings")).isEqualTo(1);
    }

    @Test
    void concurrentFirstSavesCreateExactlyOneRow() throws Exception {
        List<Integer> results = parallel(6, i -> () -> status(put(SETTINGS), admin,
                settings(EMPLOYER + " " + i, "SELANGOR", null)));
        assertThat(results.stream().filter(s -> s == 200)).hasSize(1);
        assertThat(results.stream().filter(s -> s == 409)).hasSize(5);
        assertThat(count("SELECT count(*) FROM company_payroll_settings")).isEqualTo(1);
        assertThat(auditCount("PAYROLL_SETTINGS_SAVED")).isEqualTo(1);
    }

    @Test
    void theRuntimeRoleCanChangeOnlyTheMutableSettingsColumns() throws Exception {
        assertThat(OWNER_JDBC.queryForObject("SELECT has_column_privilege('hrpayroll_app', "
                + "'company_payroll_settings', 'employer_name', 'UPDATE')", Boolean.class)).isTrue();
        assertThat(OWNER_JDBC.queryForObject("SELECT has_column_privilege('hrpayroll_app', "
                + "'company_payroll_settings', 'payroll_year', 'UPDATE')", Boolean.class)).isFalse();
        assertThat(OWNER_JDBC.queryForObject("SELECT has_column_privilege('hrpayroll_app', "
                + "'company_payroll_settings', 'created_at', 'UPDATE')", Boolean.class)).isFalse();
        assertThat(OWNER_JDBC.queryForObject("SELECT has_table_privilege('hrpayroll_app', "
                + "'company_payroll_settings', 'DELETE')", Boolean.class)).isFalse();
        assertThrows(DataAccessException.class, () -> jdbc.execute("DELETE FROM company_payroll_settings"));
        assertThrows(DataAccessException.class, () -> jdbc.execute("UPDATE company_payroll_settings SET payroll_year = 2026"));
        // The database itself rejects a second company, an untrimmed name, Labuan and another payroll year.
        create();
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update("INSERT INTO company_payroll_settings "
                + "(id, employer_name, work_jurisdiction, version, created_at, updated_at) "
                + "VALUES (2, 'Other', 'JOHOR', 0, now(), now())"));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update("UPDATE company_payroll_settings "
                + "SET employer_name = ' padded '"));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update("UPDATE company_payroll_settings "
                + "SET work_jurisdiction = 'LABUAN'"));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update("UPDATE company_payroll_settings "
                + "SET payroll_year = 2027"));
    }

    // ---- forfeiture policy ---------------------------------------------------------------------------------

    @Test
    void thePolicyIsDeclaredOnceAndIsImmutableWhateverTheSecondValue() throws Exception {
        JsonNode p = call(post(POLICY), admin, Map.of("applies", false), 201);
        assertThat(p.get("status").asText()).isEqualTo("DOES_NOT_APPLY");
        assertThat(p.get("applies").asBoolean()).isFalse();
        assertThat(p.get("policyYear").asInt()).isEqualTo(2026);
        assertThat(call(get(POLICY), officer, null, 200).get("status").asText()).isEqualTo("DOES_NOT_APPLY");
        assertThat(status(post(POLICY), admin, Map.of("applies", false))).isEqualTo(409);
        assertThat(status(post(POLICY), admin, Map.of("applies", true))).isEqualTo(409);
        assertThat(OWNER_JDBC.queryForObject("SELECT applies FROM company_forfeiture_policy", Boolean.class)).isFalse();
        assertThat(auditCount("FORFEITURE_POLICY_DECLARED")).isEqualTo(1);
        JsonNode summary = auditSummary("FORFEITURE_POLICY_DECLARED");
        assertThat(summary.get("policyYear").asInt()).isEqualTo(2026);
        assertThat(summary.get("applies").asBoolean()).isFalse();
    }

    @Test
    void aDeclarationThatTheCompanyAppliesForfeitureIsRecordedAsAppliesAndAlsoImmutable() throws Exception {
        JsonNode p = call(post(POLICY), admin, Map.of("applies", true), 201);
        assertThat(p.get("status").asText()).isEqualTo("APPLIES");
        assertThat(status(post(POLICY), admin, Map.of("applies", false))).isEqualTo(409);
        assertThat(call(get(POLICY), admin, null, 200).get("applies").asBoolean()).isTrue();
    }

    @Test
    void aMissingOrInvalidPolicyBodyIsRefused() throws Exception {
        assertThat(status(post(POLICY), admin, Map.of())).isEqualTo(400);
        assertThat(status(post(POLICY), admin, Map.of("applies", "maybe"))).isEqualTo(400);
        assertThat(count("SELECT count(*) FROM company_forfeiture_policy")).isZero();
    }

    @Test
    void concurrentPolicyDeclarationsProduceExactlyOneRow() throws Exception {
        List<Integer> results = parallel(6, i -> () -> status(post(POLICY), admin, Map.of("applies", i % 2 == 0)));
        assertThat(results.stream().filter(s -> s == 201)).hasSize(1);
        assertThat(results.stream().filter(s -> s == 409)).hasSize(5);
        assertThat(count("SELECT count(*) FROM company_forfeiture_policy")).isEqualTo(1);
        assertThat(auditCount("FORFEITURE_POLICY_DECLARED")).isEqualTo(1);
    }

    @Test
    void anAuditFailureRollsThePolicyDeclarationBack() throws Exception {
        blockAudit("FORFEITURE_POLICY_DECLARED");
        assertThat(status(post(POLICY), admin, Map.of("applies", false))).isEqualTo(500);
        assertThat(count("SELECT count(*) FROM company_forfeiture_policy")).isZero();
        assertThat(call(get(POLICY), admin, null, 200).get("status").asText()).isEqualTo("NOT_DECLARED");
        OWNER_JDBC.execute("ALTER TABLE audit_event DROP CONSTRAINT ck_test_block");
        call(post(POLICY), admin, Map.of("applies", false), 201); // the failure left nothing behind
    }

    @Test
    void thePolicyTableIsAppendOnlyForEveryoneAndForTheRuntimeRole() throws Exception {
        call(post(POLICY), admin, Map.of("applies", false), 201);
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update("UPDATE company_forfeiture_policy "
                + "SET applies = true"));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update("DELETE FROM company_forfeiture_policy"));
        assertThrows(DataAccessException.class, () -> jdbc.execute("UPDATE company_forfeiture_policy SET applies = true"));
        assertThrows(DataAccessException.class, () -> jdbc.execute("DELETE FROM company_forfeiture_policy"));
        assertThrows(DataAccessException.class, () -> OWNER_JDBC.update("INSERT INTO company_forfeiture_policy "
                + "(policy_year, applies, declared_by, declared_at) VALUES (2027, false, gen_random_uuid(), now())"));
        assertThat(OWNER_JDBC.queryForObject("SELECT applies FROM company_forfeiture_policy", Boolean.class)).isFalse();
    }
}
