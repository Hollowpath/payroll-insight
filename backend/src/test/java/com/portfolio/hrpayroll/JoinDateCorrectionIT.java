package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import tools.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

/**
 * Employee A joined 2025-03-03 with one salary starting 2025-03-01 (4000.00). Moving the join date into an earlier month
 * needs a salary from that month; it is supplied with the correction and added atomically.
 */
class JoinDateCorrectionIT extends IntegrationTestBase {

    private String adminAuth(Accounts acc) throws Exception {
        return bearer(login(acc.adminEmail(), acc.adminPassword()));
    }

    private long version(UUID id) {
        return jdbc.queryForObject("SELECT version FROM employee WHERE id = ?", Long.class, id);
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private Map<String, Object> body(long version, String joinDate, String joinMonthSalary) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("fullName", "Test Employee A");
        m.put("identityNumber", EMPLOYEE_A_IDENTITY);
        m.put("dateOfBirth", "1992-04-20");
        m.put("loginEmail", "a@example.invalid");
        m.put("phone", "+60 13-222 3333");
        m.put("joinDate", joinDate);
        m.put("taxResidency", "RESIDENT");
        m.put("maritalStatus", "SINGLE");
        m.put("dependants", "NONE");
        m.put("version", version);
        if (joinMonthSalary != null) m.put("joinMonthSalary", joinMonthSalary);
        return m;
    }

    private org.springframework.test.web.servlet.ResultActions putEmployee(String auth, UUID id, Map<String, Object> body) throws Exception {
        return mvc.perform(put("/api/employees/" + id).header("Authorization", auth)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    // ---- the correction path ----------------------------------------------------------------------------

    @Test
    void movingJoinDateIntoAnEarlierMonthAddsTheSalaryAtomicallyAndKeepsHistory() throws Exception {
        Accounts acc = seedAccounts();
        String auth = adminAuth(acc);
        long v = version(acc.employeeAId());

        putEmployee(auth, acc.employeeAId(), body(v, "2025-01-15", "3600.00"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.joinDate").value("2025-01-15"))
                .andExpect(jsonPath("$.version").value(v + 1))
                .andExpect(jsonPath("$.salaryHistory.length()").value(2))
                .andExpect(jsonPath("$.salaryHistory[0].effectiveFrom").value("2025-03-01"))       // original preserved
                .andExpect(jsonPath("$.salaryHistory[0].monthlyBasicSalary").value(4000.00))
                .andExpect(jsonPath("$.salaryHistory[1].effectiveFrom").value("2025-01-01"))       // new, earlier
                .andExpect(jsonPath("$.salaryHistory[1].monthlyBasicSalary").value(3600.00))
                .andExpect(jsonPath("$.salaryHistory[1].reason").value("Join date corrected"));

        String audit = mvc.perform(get("/api/employees/" + acc.employeeAId() + "/audit").header("Authorization", auth))
                .andReturn().getResponse().getContentAsString();
        assertThat(audit).contains("EMPLOYEE_UPDATED").contains("SALARY_VERSION_ADDED").contains("salaryVersionAdded")
                .contains("2025-01-01").contains("3600.00").contains("joinDate");

        // Ordinary salary validation is unchanged: a salary before the (new) join month is still refused.
        mvc.perform(post("/api/employees/" + acc.employeeAId() + "/salary-versions").header("Authorization", auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"effectiveFrom\":\"2024-12-01\",\"monthlyBasicSalary\":\"3000.00\",\"reason\":\"too early\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errors.effectiveFrom").exists());
    }

    @Test
    void movingWithinTheSameMonthOrLaterNeedsNoSalaryAndKeepsHistory() throws Exception {
        Accounts acc = seedAccounts();
        String auth = adminAuth(acc);
        long v = version(acc.employeeAId());
        putEmployee(auth, acc.employeeAId(), body(v, "2025-03-01", null)).andExpect(status().isOk())
                .andExpect(jsonPath("$.salaryHistory.length()").value(1));
        putEmployee(auth, acc.employeeAId(), body(v + 1, "2025-05-12", null)).andExpect(status().isOk())
                .andExpect(jsonPath("$.joinDate").value("2025-05-12"))
                .andExpect(jsonPath("$.salaryHistory.length()").value(1))
                .andExpect(jsonPath("$.salaryHistory[0].effectiveFrom").value("2025-03-01"));
    }

    // ---- invalid corrections ----------------------------------------------------------------------------

    @Test
    void invalidCorrectionsAreRejectedAndChangeNothing() throws Exception {
        Accounts acc = seedAccounts();
        String auth = adminAuth(acc);
        long v = version(acc.employeeAId());
        long audits = count("SELECT count(*) FROM audit_event");

        // earlier month without the salary
        putEmployee(auth, acc.employeeAId(), body(v, "2025-01-15", null)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.joinDate").exists()).andExpect(jsonPath("$.errors.joinMonthSalary").exists());
        // salary not positive / too many decimals
        putEmployee(auth, acc.employeeAId(), body(v, "2025-01-15", "0.00")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.joinMonthSalary").exists());
        putEmployee(auth, acc.employeeAId(), body(v, "2025-01-15", "3600.123")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.joinMonthSalary").exists());
        // new join date before the 18th birthday (born 1992-04-20: 18 on 2010-04-20, so a 2009 join date is too early)
        Map<String, Object> young = body(v, "2009-01-15", "3600.00");
        putEmployee(auth, acc.employeeAId(), young).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.joinDate").exists());
        // a salary supplied when none is needed (later month)
        putEmployee(auth, acc.employeeAId(), body(v, "2025-06-01", "3600.00")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.joinMonthSalary").exists());
        // stale version
        putEmployee(auth, acc.employeeAId(), body(v + 7, "2025-01-15", "3600.00")).andExpect(status().isConflict());

        assertThat(count("SELECT count(*) FROM salary_version WHERE employee_id = ?", acc.employeeAId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT join_date::text FROM employee WHERE id = ?", String.class, acc.employeeAId()))
                .isEqualTo("2025-03-03");
        assertThat(version(acc.employeeAId())).isEqualTo(v);
        assertThat(count("SELECT count(*) FROM audit_event")).isEqualTo(audits);
    }

    // ---- rollback ----------------------------------------------------------------------------------------

    @Test
    void failureWhileWritingTheSecondAuditEntryRollsBackEmployeeAndSalary() throws Exception {
        Accounts acc = seedAccounts();
        String auth = adminAuth(acc);
        long v = version(acc.employeeAId());
        long audits = count("SELECT count(*) FROM audit_event");
        blockAudit("SALARY_VERSION_ADDED"); // EMPLOYEE_UPDATED is written first, then this one fails

        putEmployee(auth, acc.employeeAId(), body(v, "2025-01-15", "3600.00")).andExpect(status().isInternalServerError());

        assertThat(count("SELECT count(*) FROM salary_version WHERE employee_id = ?", acc.employeeAId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT join_date::text FROM employee WHERE id = ?", String.class, acc.employeeAId()))
                .isEqualTo("2025-03-03");
        assertThat(version(acc.employeeAId())).isEqualTo(v);
        assertThat(count("SELECT count(*) FROM audit_event")).isEqualTo(audits); // the first audit row rolled back too
    }

    @Test
    void failureWhileWritingTheEmployeeAuditEntryAlsoRollsBackTheSalary() throws Exception {
        Accounts acc = seedAccounts();
        String auth = adminAuth(acc);
        long v = version(acc.employeeAId());
        blockAudit("EMPLOYEE_UPDATED");
        putEmployee(auth, acc.employeeAId(), body(v, "2025-01-15", "3600.00")).andExpect(status().isInternalServerError());
        assertThat(count("SELECT count(*) FROM salary_version WHERE employee_id = ?", acc.employeeAId())).isEqualTo(1);
        assertThat(version(acc.employeeAId())).isEqualTo(v);
    }

    @Test
    void aSuccessfulRetryAfterARolledBackAttemptWorks() throws Exception {
        Accounts acc = seedAccounts();
        String auth = adminAuth(acc);
        long v = version(acc.employeeAId());
        blockAudit("SALARY_VERSION_ADDED");
        putEmployee(auth, acc.employeeAId(), body(v, "2025-01-15", "3600.00")).andExpect(status().isInternalServerError());
        unblockAudit();
        JsonNode ok = json.readTree(putEmployee(auth, acc.employeeAId(), body(v, "2025-01-15", "3600.00"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(ok.path("salaryHistory")).hasSize(2);
    }

    // ---- helpers ----------------------------------------------------------------------------------------

    private void blockAudit(String... actions) {
        String list = String.join("','", actions);
        OWNER_JDBC.execute("ALTER TABLE audit_event ADD CONSTRAINT ck_test_block CHECK (action NOT IN ('" + list + "')) NOT VALID");
    }

    @AfterEach
    void unblockAudit() {
        OWNER_JDBC.execute("ALTER TABLE audit_event DROP CONSTRAINT IF EXISTS ck_test_block");
    }
}
