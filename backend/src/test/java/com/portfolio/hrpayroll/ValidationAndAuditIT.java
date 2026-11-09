package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import tools.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

class ValidationAndAuditIT extends IntegrationTestBase {

    private String adminAuth(Accounts acc) throws Exception {
        return bearer(login(acc.adminEmail(), acc.adminPassword()));
    }

    // ---- consistent validation ------------------------------------------------------------------------

    @Test
    void invalidInputIsRejectedWithOneConsistentShape() throws Exception {
        Accounts acc = seedAccounts();
        String auth = adminAuth(acc);

        Map<String, Map<String, Object>> cases = new LinkedHashMap<>();
        cases.put("fullName", override("fullName", " "));
        cases.put("identityNumber", override("identityNumber", "12345"));
        cases.put("loginEmail", override("loginEmail", "not-an-email"));
        cases.put("monthlyBasicSalary", override("monthlyBasicSalary", "-5.00"));
        cases.put("dateOfBirth", override("dateOfBirth", "2999-01-01")); // in the future
        cases.put("citizenship", override("citizenship", "FOREIGN"));
        cases.put("phone", override("phone", "abc"));
        cases.put("role", override("role", "ADMIN"));
        cases.put("joinDate", override("joinDate", "2030-01-01")); // aged under 18 on the join date for a 2020 DOB
        cases.get("joinDate").put("dateOfBirth", "2015-01-01");

        for (var entry : cases.entrySet()) {
            MvcResult r = mvc.perform(post("/api/employees").header("Authorization", auth)
                            .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(entry.getValue())))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.title").value("Validation failed"))
                    .andExpect(jsonPath("$.status").value(400))
                    .andReturn();
            JsonNode errors = json.readTree(r.getResponse().getContentAsString()).path("errors");
            assertThat(errors.has(entry.getKey())).as("field %s reported", entry.getKey()).isTrue();
        }
        // nothing was created by any rejected request
        assertThat(count("employee")).isEqualTo(3);
    }

    @Test
    void malformedJsonAndMissingBodyAreBadRequests() throws Exception {
        Accounts acc = seedAccounts();
        String auth = adminAuth(acc);
        mvc.perform(post("/api/employees").header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
                .content("{ not json")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.title").value("Malformed request"));
    }

    @Test
    void ageBoundariesFollowTheConfirmedCutoff() throws Exception {
        Accounts acc = seedAccounts();
        String auth = adminAuth(acc);
        // Turns 60 in June 2025: joining in May 2025 is allowed, joining in June 2025 (the 60th-birthday month) is not.
        Map<String, Object> ok = validCreateBody("Age Ok", "000000555551", "age.ok@example.invalid", "EMPLOYEE");
        ok.put("dateOfBirth", "1965-06-30");
        ok.put("joinDate", "2025-05-01");
        mvc.perform(post("/api/employees").header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(ok))).andExpect(status().isCreated());
        Map<String, Object> blocked = validCreateBody("Age Blocked", "000000555552", "age.blocked@example.invalid", "EMPLOYEE");
        blocked.put("dateOfBirth", "1965-06-30");
        blocked.put("joinDate", "2025-06-01");
        mvc.perform(post("/api/employees").header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(blocked)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errors.joinDate").exists());
    }

    @Test
    void duplicateIdentityNumberAndEmailAreConflictsWithoutLeakingValues() throws Exception {
        Accounts acc = seedAccounts();
        String auth = adminAuth(acc);
        String dupId = mvc.perform(post("/api/employees").header("Authorization", auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(validCreateBody("Dup Id", EMPLOYEE_A_IDENTITY, "dup.id@example.invalid", "EMPLOYEE"))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errors.identityNumber").exists())
                .andReturn().getResponse().getContentAsString();
        assertThat(dupId).doesNotContain(EMPLOYEE_A_IDENTITY);
        mvc.perform(post("/api/employees").header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(validCreateBody("Dup Mail", "000000666661", acc.employeeAEmail(), "EMPLOYEE"))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errors.loginEmail").exists());
        assertThat(count("employee")).isEqualTo(3);
        assertThat(count("user_identity")).isEqualTo(4);
    }

    @Test
    void joinDateCannotMoveBeforeTheSalaryHistory() throws Exception {
        Accounts acc = seedAccounts();
        String auth = adminAuth(acc);
        long version = jdbc.queryForObject("SELECT version FROM employee WHERE id = ?", Long.class, acc.employeeAId());
        Map<String, Object> update = updateBody(version);
        update.put("joinDate", "2024-01-01"); // earlier than the first salary (March 2025)
        mvc.perform(put("/api/employees/" + acc.employeeAId()).header("Authorization", auth)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(update)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errors.joinDate").exists());
    }

    // ---- audit and business change commit together -------------------------------------------------------

    @Test
    void failedAuditRollsBackEmployeeCreation() throws Exception {
        Accounts acc = seedAccounts();
        String auth = adminAuth(acc);
        long employees = count("employee"), identities = count("user_identity"), salaries = count("salary_version"),
                audits = count("audit_event");
        blockAudit("EMPLOYEE_CREATED", "EMPLOYEE_UPDATED", "SALARY_VERSION_ADDED");

        mvc.perform(post("/api/employees").header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(validCreateBody("Rolled Back", "000000777771", "rb@example.invalid", "EMPLOYEE"))))
                .andExpect(status().isInternalServerError());

        assertThat(count("employee")).isEqualTo(employees);
        assertThat(count("user_identity")).isEqualTo(identities);
        assertThat(count("salary_version")).isEqualTo(salaries);
        assertThat(count("audit_event")).isEqualTo(audits);
    }

    @Test
    void failedAuditRollsBackEmployeeUpdateAndSalaryChange() throws Exception {
        Accounts acc = seedAccounts();
        String auth = adminAuth(acc);
        long version = jdbc.queryForObject("SELECT version FROM employee WHERE id = ?", Long.class, acc.employeeAId());
        blockAudit("EMPLOYEE_CREATED", "EMPLOYEE_UPDATED", "SALARY_VERSION_ADDED");

        Map<String, Object> update = updateBody(version);
        update.put("fullName", "Should Not Persist");
        mvc.perform(put("/api/employees/" + acc.employeeAId()).header("Authorization", auth)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(update)))
                .andExpect(status().isInternalServerError());
        mvc.perform(post("/api/employees/" + acc.employeeAId() + "/salary-versions").header("Authorization", auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"effectiveFrom\":\"2026-02-01\",\"monthlyBasicSalary\":\"8000.00\",\"reason\":\"Should not persist\"}"))
                .andExpect(status().isInternalServerError());

        assertThat(jdbc.queryForObject("SELECT full_name FROM employee WHERE id = ?", String.class, acc.employeeAId()))
                .isEqualTo("Test Employee A");
        assertThat(jdbc.queryForObject("SELECT version FROM employee WHERE id = ?", Long.class, acc.employeeAId()))
                .isEqualTo(version);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM salary_version WHERE employee_id = ?", Long.class,
                acc.employeeAId())).isEqualTo(1L);
    }

    @Test
    void rejectedChangesLeaveNoAuditRows() throws Exception {
        Accounts acc = seedAccounts();
        String auth = adminAuth(acc);
        long audits = count("audit_event");
        mvc.perform(post("/api/employees").header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(override("identityNumber", "bad"))))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/employees").header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(validCreateBody("Dup", EMPLOYEE_A_IDENTITY, "dup@example.invalid", "EMPLOYEE"))))
                .andExpect(status().isConflict());
        assertThat(count("audit_event")).isEqualTo(audits);
    }

    @Test
    void auditRowsAreWrittenForSuccessfulChangesAndTheTriggerBlocksEvenTheOwner() throws Exception {
        Accounts acc = seedAccounts();
        assertThat(count("audit_event")).isGreaterThanOrEqualTo(4); // admin + officer + two employees
        org.junit.jupiter.api.Assertions.assertThrows(DataAccessException.class,
                () -> OWNER_JDBC.update("UPDATE audit_event SET action = 'TAMPERED'"));
        org.junit.jupiter.api.Assertions.assertThrows(DataAccessException.class,
                () -> OWNER_JDBC.update("DELETE FROM audit_event"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_event WHERE action = 'TAMPERED'", Long.class)).isZero();
    }

    // ---- helpers ----------------------------------------------------------------------------------------

    /** Makes the audit insert fail at the database, as a real outage of the audit write would. */
    private void blockAudit(String... actions) {
        String list = String.join("','", actions);
        OWNER_JDBC.execute("ALTER TABLE audit_event ADD CONSTRAINT ck_test_block CHECK (action NOT IN ('" + list + "')) NOT VALID");
    }

    @org.junit.jupiter.api.AfterEach
    void unblockAudit() {
        OWNER_JDBC.execute("ALTER TABLE audit_event DROP CONSTRAINT IF EXISTS ck_test_block");
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    private Map<String, Object> override(String key, Object value) {
        Map<String, Object> m = validCreateBody("Valid Name", "000000888881", "valid@example.invalid", "EMPLOYEE");
        m.put(key, value);
        return m;
    }

    private Map<String, Object> updateBody(long version) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("fullName", "Test Employee A");
        m.put("identityNumber", EMPLOYEE_A_IDENTITY);
        m.put("dateOfBirth", "1992-04-20");
        m.put("loginEmail", "a@example.invalid");
        m.put("phone", "+60 13-222 3333");
        m.put("joinDate", "2025-03-03");
        m.put("taxResidency", "RESIDENT");
        m.put("maritalStatus", "SINGLE");
        m.put("dependants", "NONE");
        m.put("version", version);
        return m;
    }
}


