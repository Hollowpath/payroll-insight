package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import tools.jackson.databind.JsonNode;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

class AccessControlIT extends IntegrationTestBase {

    // ---- unauthenticated -----------------------------------------------------------------------------

    @Test
    void unauthenticatedRequestsAreDenied() throws Exception {
        Accounts acc = seedAccounts();
        mvc.perform(get("/api/employees")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/employees/" + acc.employeeAId())).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/me")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/me/profile")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/employees").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/employees").header("Authorization", "Bearer not-a-real-token"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void theAuthModeIsPublicAndReportsLocal() throws Exception {
        mvc.perform(get("/api/auth/mode")).andExpect(status().isOk()).andExpect(jsonPath("$.mode").value("local"));
    }

    @Test
    void loginFailureIsGenericForWrongPasswordAndUnknownEmail() throws Exception {
        Accounts acc = seedAccounts();
        String wrongPassword = json.writeValueAsString(Map.of("email", acc.adminEmail(), "password", "wrong-password-1"));
        String unknownEmail = json.writeValueAsString(Map.of("email", "nobody@example.invalid", "password", "wrong-password-1"));
        String a = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(wrongPassword))
                .andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString();
        String b = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(unknownEmail))
                .andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(a).path("detail").asText()).isEqualTo(json.readTree(b).path("detail").asText());
    }

    @Test
    void deactivatedIdentityLosesAccessImmediately() throws Exception {
        Accounts acc = seedAccounts();
        String token = login(acc.employeeAEmail(), acc.employeeAPassword());
        mvc.perform(get("/api/me").header("Authorization", bearer(token))).andExpect(status().isOk());
        jdbc.update("UPDATE user_identity SET active = false WHERE email = ?", acc.employeeAEmail());
        mvc.perform(get("/api/me").header("Authorization", bearer(token))).andExpect(status().isUnauthorized());
    }

    // ---- Employee --------------------------------------------------------------------------------------

    @Test
    void employeeCannotReadOtherProfilesOrEditEmployeeData() throws Exception {
        Accounts acc = seedAccounts();
        String token = login(acc.employeeAEmail(), acc.employeeAPassword());
        String auth = bearer(token);
        mvc.perform(get("/api/employees").header("Authorization", auth)).andExpect(status().isForbidden());
        mvc.perform(get("/api/employees/" + acc.employeeBId()).header("Authorization", auth))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/employees/" + acc.employeeAId()).header("Authorization", auth))
                .andExpect(status().isForbidden()); // own record is read through /api/me/profile only
        mvc.perform(get("/api/employees/" + acc.employeeBId() + "/audit").header("Authorization", auth))
                .andExpect(status().isForbidden());
        mvc.perform(put("/api/employees/" + acc.employeeAId()).header("Authorization", auth)
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
        mvc.perform(post("/api/employees").header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(validCreateBody("Nope", "000000999999", "nope@example.invalid", "EMPLOYEE"))))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/employees/" + acc.employeeAId() + "/salary-versions").header("Authorization", auth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"effectiveFrom\":\"2026-01-01\",\"monthlyBasicSalary\":\"9000.00\",\"reason\":\"x\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void employeeSeesOnlyOwnMaskedProfile() throws Exception {
        Accounts acc = seedAccounts();
        String token = login(acc.employeeAEmail(), acc.employeeAPassword());
        MvcResult result = mvc.perform(get("/api/me/profile").header("Authorization", bearer(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.projection").value("SELF"))
                .andExpect(jsonPath("$.fullName").value("Test Employee A"))
                .andExpect(jsonPath("$.maskedIdentityNumber").value("********2222"))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(body).doesNotContain(EMPLOYEE_A_IDENTITY).doesNotContain("monthlyBasicSalary")
                .doesNotContain("salaryHistory").doesNotContain("Test Employee B").doesNotContain(EMPLOYEE_B_IDENTITY);
        JsonNode node = json.readTree(body);
        assertThat(node.has("identityNumber")).isFalse();
    }

    // ---- Payroll Officer -------------------------------------------------------------------------------

    @Test
    void officerGetsMaskedPayrollNecessaryProjectionOnly() throws Exception {
        Accounts acc = seedAccounts();
        String auth = bearer(login(acc.officerEmail(), acc.officerPassword()));

        String view = mvc.perform(get("/api/employees/" + acc.employeeAId()).header("Authorization", auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.projection").value("OFFICER"))
                .andExpect(jsonPath("$.maskedIdentityNumber").value("********2222"))
                .andExpect(jsonPath("$.salaryHistory[0].monthlyBasicSalary").value(4000.00))
                .andReturn().getResponse().getContentAsString();
        assertNoSensitive(view, EMPLOYEE_A_IDENTITY, "a@example.invalid", "+60 13-222 3333");

        String list = mvc.perform(get("/api/employees").header("Authorization", auth))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertNoSensitive(list, EMPLOYEE_A_IDENTITY, "a@example.invalid", "+60 13-222 3333", OFFICER_IDENTITY,
                EMPLOYEE_B_IDENTITY, "officer@example.invalid");
        assertThat(list).doesNotContain("loginEmail");
    }

    @Test
    void officerSearchCannotMatchOnIdentityNumberEmailOrPhone() throws Exception {
        Accounts acc = seedAccounts();
        String auth = bearer(login(acc.officerEmail(), acc.officerPassword()));
        for (String probe : new String[] {EMPLOYEE_A_IDENTITY, "a@example", "222 3333"}) {
            mvc.perform(get("/api/employees").param("q", probe).header("Authorization", auth))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.totalElements").value(0));
        }
        mvc.perform(get("/api/employees").param("q", "Employee A").header("Authorization", auth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1));
    }

    @Test
    void officerCannotEditOrCreateOrReadAudit() throws Exception {
        Accounts acc = seedAccounts();
        String auth = bearer(login(acc.officerEmail(), acc.officerPassword()));
        mvc.perform(put("/api/employees/" + acc.employeeAId()).header("Authorization", auth)
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
        mvc.perform(post("/api/employees").header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(validCreateBody("Nope", "000000999999", "nope@example.invalid", "EMPLOYEE"))))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/employees/" + acc.employeeAId() + "/salary-versions").header("Authorization", auth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"effectiveFrom\":\"2026-01-01\",\"monthlyBasicSalary\":\"9000.00\",\"reason\":\"x\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/employees/" + acc.employeeAId() + "/audit").header("Authorization", auth))
                .andExpect(status().isForbidden());
    }

    @Test
    void officerOwnProfileIsTheSelfProjection() throws Exception {
        Accounts acc = seedAccounts();
        String auth = bearer(login(acc.officerEmail(), acc.officerPassword()));
        mvc.perform(get("/api/me/profile").header("Authorization", auth)).andExpect(status().isOk())
                .andExpect(jsonPath("$.projection").value("SELF")).andExpect(jsonPath("$.role").value("PAYROLL_OFFICER"));
        // The Admin has no employee profile.
        String adminAuth = bearer(login(acc.adminEmail(), acc.adminPassword()));
        mvc.perform(get("/api/me/profile").header("Authorization", adminAuth)).andExpect(status().isForbidden());
    }

    // ---- Admin -----------------------------------------------------------------------------------------

    @Test
    void adminCanManageRecords() throws Exception {
        Accounts acc = seedAccounts();
        String auth = bearer(login(acc.adminEmail(), acc.adminPassword()));

        // create
        String created = mvc.perform(post("/api/employees").header("Authorization", auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(validCreateBody("New Hire", "000000444444", "new.hire@example.invalid", "EMPLOYEE"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.initialPassword").isNotEmpty())
                .andExpect(jsonPath("$.employee.employeeNo").value("EMP-0004"))
                .andReturn().getResponse().getContentAsString();
        JsonNode node = json.readTree(created);
        String id = node.path("employee").path("id").asText();
        String password = node.path("initialPassword").asText();

        // the new account can sign in; the one-time password is never returned again
        assertThat(login("new.hire@example.invalid", password)).isNotBlank();
        String again = mvc.perform(get("/api/employees/" + id).header("Authorization", auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.projection").value("ADMIN"))
                .andExpect(jsonPath("$.identityNumber").value("000000444444"))
                .andExpect(jsonPath("$.loginEmail").value("new.hire@example.invalid"))
                .andReturn().getResponse().getContentAsString();
        assertThat(again).doesNotContain(password).doesNotContain("passwordHash");

        // list with search
        mvc.perform(get("/api/employees").param("q", "new hire").header("Authorization", auth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].loginEmail").value("new.hire@example.invalid"));

        // edit with the loaded version
        long version = json.readTree(again).path("version").asLong();
        Map<String, Object> update = new java.util.LinkedHashMap<>();
        update.put("fullName", "New Hire Renamed");
        update.put("identityNumber", "000000444444");
        update.put("dateOfBirth", "1994-06-15");
        update.put("loginEmail", "new.hire@example.invalid");
        update.put("phone", "+60 11-999 8888");
        update.put("joinDate", "2025-04-01");
        update.put("taxResidency", "RESIDENT");
        update.put("maritalStatus", "SINGLE");
        update.put("dependants", "NONE");
        update.put("version", version);
        mvc.perform(put("/api/employees/" + id).header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(update)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.fullName").value("New Hire Renamed"))
                .andExpect(jsonPath("$.version").value(version + 1));

        // a stale version is rejected
        mvc.perform(put("/api/employees/" + id).header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(update)))
                .andExpect(status().isConflict());

        // effective-dated salary history is append-only
        mvc.perform(post("/api/employees/" + id + "/salary-versions").header("Authorization", auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"effectiveFrom\":\"2026-01-01\",\"monthlyBasicSalary\":\"4200.00\",\"reason\":\"Annual review\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.salaryHistory.length()").value(2))
                .andExpect(jsonPath("$.salaryHistory[0].effectiveFrom").value("2026-01-01"));
        mvc.perform(post("/api/employees/" + id + "/salary-versions").header("Authorization", auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"effectiveFrom\":\"2026-01-01\",\"monthlyBasicSalary\":\"4300.00\",\"reason\":\"Duplicate month\"}"))
                .andExpect(status().isConflict());

        // audit
        String audit = mvc.perform(get("/api/employees/" + id + "/audit").header("Authorization", auth))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(audit).contains("EMPLOYEE_CREATED").contains("EMPLOYEE_UPDATED").contains("SALARY_VERSION_ADDED");
        assertThat(audit).doesNotContain("000000444444").doesNotContain("new.hire@example.invalid")
                .doesNotContain("+60 11-999 8888").doesNotContain(password);
    }

    @Test
    void adminViewIsTheOnlyProjectionWithFullIdentifiersAndContacts() throws Exception {
        Accounts acc = seedAccounts();
        String auth = bearer(login(acc.adminEmail(), acc.adminPassword()));
        mvc.perform(get("/api/employees/" + acc.employeeAId()).header("Authorization", auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.identityNumber").value(EMPLOYEE_A_IDENTITY))
                .andExpect(jsonPath("$.phone").value("+60 13-222 3333"))
                .andExpect(jsonPath("$.dateOfBirth").value("1992-04-20"));
    }

    private static void assertNoSensitive(String body, String... forbidden) {
        for (String value : forbidden) {
            assertThat(body).as("response must not contain " + value).doesNotContain(value);
        }
        assertThat(body).doesNotContain("dateOfBirth").doesNotContain("phone").doesNotContain("\"identityNumber\"")
                .doesNotContain("passwordHash");
    }
}
