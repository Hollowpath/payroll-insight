package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.employee.Declarations.Dependants;
import com.portfolio.hrpayroll.employee.Declarations.MaritalStatus;
import com.portfolio.hrpayroll.employee.Declarations.TaxResidency;
import com.portfolio.hrpayroll.employee.EmployeeRequests.CreateEmployeeRequest;
import com.portfolio.hrpayroll.identity.Role;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

/**
 * Payroll Step 11 against PostgreSQL: the management views, the per-employee breakdown with masking, the Approved/Paid CSV,
 * the Employee's own Paid-only API, authorization, and the transactional lifecycle notifications (including that a
 * notification failure rolls the transition back and that an Employee never receives one). January 2026 has three
 * supported employees (see {@link PayrollLifecycleTestBase}); each: gross 4,000.00, deductions 517.65, net 3,482.35,
 * employer 597.05.
 */
class PayrollManagementIT extends PayrollLifecycleTestBase {
    @AfterEach
    void unblockNotification() {
        OWNER_JDBC.execute("ALTER TABLE notification DROP CONSTRAINT IF EXISTS ck_test_block");
    }

    void blockNotification(String event) {
        OWNER_JDBC.execute("ALTER TABLE notification DROP CONSTRAINT IF EXISTS ck_test_block");
        OWNER_JDBC.execute("ALTER TABLE notification ADD CONSTRAINT ck_test_block CHECK (event_type <> '" + event + "')");
    }

    void unblockNotification2() {
        OWNER_JDBC.execute("ALTER TABLE notification DROP CONSTRAINT IF EXISTS ck_test_block");
    }

    JsonNode get(String path, String token, int expected) throws Exception {
        return call(MockMvcRequestBuilders.get(path), token, null, null, expected);
    }

    /** January calculated, declared, submitted, approved and paid on 30 January. */
    void paidJanuary() throws Exception {
        januaryReadyToSubmit();
        submit("2026-01", "p1", 200);
        clock.set(JAN_30_1830);
        approve("2026-01", 1, "p2", 200);
        pay("2026-01", "2026-01-30", "p3", 200);
    }

    static List<String> values(JsonNode array, String field) {
        List<String> out = new java.util.ArrayList<>();
        for (JsonNode n : array) out.add(n.get(field).isNull() ? null : n.get(field).asText());
        return out;
    }

    // ---- authorization and the run views

    @Test
    void managementViewsAreForAdminAndOfficerOnly() throws Exception {
        prepare("2026-01", "2026-01-30", 201);
        calculate("2026-01", 201);
        for (String p : List.of("/api/payroll/runs", "/api/payroll/runs/2026-01", "/api/payroll/runs/2026-01/employees/" + acc.employeeAId(),
                "/api/payroll/runs/2026-01/summary.csv")) {
            get(p, employee, 403);
            call(MockMvcRequestBuilders.get(p), null, null, null, 401);
        }
        get("/api/payroll/runs", admin, 200);
        get("/api/payroll/runs", officer, 200);
        get("/api/payroll/runs/2026-01", admin, 200);
        get("/api/payroll/runs/2026-01", officer, 200);
        get("/api/payroll/runs/2026-02", admin, 404);
        get("/api/payroll/runs/2027-01", admin, 400);
        get("/api/payroll/runs/2026-1", admin, 400);
        // The own-payslip API is not for the Admin, who has no employee record.
        get("/api/me/payslips", admin, 403);
        get("/api/me/payslips", employee, 200);
        get("/api/me/payslips", officer, 200);
    }

    @Test
    void theRunListAndDetailShowStatusCountsTotalsAndEachEmployee() throws Exception {
        prepare("2026-01", "2026-01-30", 201);
        calculate("2026-01", 201);
        JsonNode list = get("/api/payroll/runs", officer, 200);
        assertThat(list.get("runs")).hasSize(1);
        JsonNode r = list.get("runs").get(0);
        assertThat(r.get("wageMonth").asText()).isEqualTo("2026-01");
        assertThat(r.get("status").asText()).isEqualTo("DRAFT");
        assertThat(r.get("displayedRevisionNo").asInt()).isEqualTo(1);
        assertThat(r.get("includedEmployees").asInt()).isEqualTo(3);
        assertThat(r.get("blockedEmployees").asInt()).isZero();
        assertThat(r.at("/totals/gross").decimalValue()).isEqualByComparingTo("12000.00");
        assertThat(r.at("/totals/totalDeductions").decimalValue()).isEqualByComparingTo("1552.95");
        assertThat(r.at("/totals/netPay").decimalValue()).isEqualByComparingTo("10447.05");
        assertThat(r.at("/totals/employerTotal").decimalValue()).isEqualByComparingTo("1791.15");
        assertThat(r.get("csvAvailable").asBoolean()).isFalse();
        assertThat(r.get("hasActiveRegisterRecord").asBoolean()).isFalse();

        JsonNode detail = get("/api/payroll/runs/2026-01", admin, 200);
        assertThat(detail.get("employees")).hasSize(3);
        for (JsonNode e : detail.get("employees")) {
            assertThat(e.get("status").asText()).isEqualTo("INCLUDED");
            assertThat(e.get("gross").decimalValue()).isEqualByComparingTo("4000.00");
            assertThat(e.get("totalDeductions").decimalValue()).isEqualByComparingTo("517.65");
            assertThat(e.get("netPay").decimalValue()).isEqualByComparingTo("3482.35");
            assertThat(e.get("employerTotal").decimalValue()).isEqualByComparingTo("597.05");
            assertThat(e.toString()).doesNotContain("identity");
        }
        List<String> numbers = values(detail.get("employees"), "employeeNo");
        assertThat(numbers).isSorted();
    }

    @Test
    void aBlockedEmployeeHasAReasonCodeAndNoAmountAndIsNotInTheTotals() throws Exception {
        // Employee B has no tax declaration (the table is append-only, so rebuild it without B's row).
        OWNER_JDBC.execute("TRUNCATE employee_tax_declaration");
        for (UUID e : List.of(acc.officerId(), acc.employeeAId())) {
            OWNER_JDBC.update("INSERT INTO employee_tax_declaration (id, employee_id, effective_from, tax_residency, category_1, prior_employer_income, "
                    + "tp1_optional_claims, zakat, disability, dependants, benefits_in_kind, living_accommodation, additional_remuneration, special_tax_regime, "
                    + "reason, created_at) VALUES (gen_random_uuid(), ?, '2025-03-03', 'RESIDENT', 'YES', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'r', now())", e);
        }
        prepare("2026-01", "2026-01-30", 201);
        calculate("2026-01", 201);
        JsonNode r = get("/api/payroll/runs", admin, 200).get("runs").get(0);
        assertThat(r.get("includedEmployees").asInt()).isEqualTo(2);
        assertThat(r.get("blockedEmployees").asInt()).isEqualTo(1);
        assertThat(r.at("/totals/gross").decimalValue()).isEqualByComparingTo("8000.00");
        JsonNode blocked = null;
        for (JsonNode e : get("/api/payroll/runs/2026-01", officer, 200).get("employees")) {
            if (e.get("employeeId").asText().equals(acc.employeeBId().toString())) blocked = e;
        }
        assertThat(blocked.get("status").asText()).isEqualTo("BLOCKED");
        assertThat(blocked.get("blockedReasonCode").asText()).isEqualTo("PCB");
        assertThat(blocked.get("gross").isNull()).isTrue();
        assertThat(blocked.get("netPay").isNull()).isTrue();
    }

    // ---- the per-employee breakdown and masking

    @Test
    void theBreakdownCarriesTheStoredIntermediatesAndMasksTheIdentityForTheOfficer() throws Exception {
        prepare("2026-01", "2026-01-30", 201);
        calculate("2026-01", 201);
        String path = "/api/payroll/runs/2026-01/employees/" + acc.employeeAId();
        JsonNode asAdmin = get(path, admin, 200);
        JsonNode asOfficer = get(path, officer, 200);
        // The current-profile identity is a separate field: the Admin sees the full number, the Officer a masked one; the
        // snapshot identity (suffix) is what the revision printed.
        assertThat(asAdmin.get("currentIdentityNumber").asText()).isEqualTo(EMPLOYEE_A_IDENTITY);
        assertThat(asOfficer.get("currentIdentityNumber").asText()).isEqualTo("********2222");
        assertThat(asAdmin.get("identitySuffix").asText()).isEqualTo("2222");
        assertThat(asOfficer.get("identitySuffix").asText()).isEqualTo("2222");
        assertThat(asOfficer.toString()).doesNotContain(EMPLOYEE_A_IDENTITY);
        for (JsonNode b : List.of(asAdmin, asOfficer)) {
            assertThat(b.get("revisionNo").asInt()).isEqualTo(1);
            assertThat(b.get("fullName").asText()).isEqualTo("Test Employee A");
            assertThat(b.at("/result/status").asText()).isEqualTo("INCLUDED");
            assertThat(b.at("/result/totals/netPay").asText()).isEqualTo("3482.35");
            assertThat(b.at("/result/pcb/pcb").asText()).isEqualTo("50.00");
            assertThat(b.at("/result/pcb/k2").asText()).isEqualTo("323.63");
            assertThat(b.at("/result/pcb/annualTax").asText()).isEqualTo("600.0042");
            assertThat(b.at("/result/statutory/epf/ruleId").asText()).isEqualTo("EPF_THIRD_SCHEDULE_PART_A_2025_10");
            assertThat(b.get("components")).hasSize(10);
        }
        JsonNode epf = null;
        for (JsonNode c : asOfficer.get("components")) {
            if (c.get("code").asText().equals("EPF") && c.get("side").asText().equals("EMPLOYEE")) epf = c;
        }
        assertThat(epf.get("amount").decimalValue()).isEqualByComparingTo("440.00");
        assertThat(epf.at("/facts/row").asInt()).isPositive();
        get("/api/payroll/runs/2026-01/employees/" + UUID.randomUUID(), admin, 404);
    }

    // ---- the CSV

    @Test
    void theCsvIsAvailableOnceApprovedAndCarriesNoFullIdentityNumber() throws Exception {
        // The snapshot name (taken at calculation) is what the CSV prints, so the formula-like name is set first.
        OWNER_JDBC.update("UPDATE employee SET full_name = '=HYPERLINK(\"http://x\")' WHERE id = ?", acc.employeeBId());
        januaryReadyToSubmit();
        get("/api/payroll/runs/2026-01/summary.csv", admin, 409);            // Draft
        submit("2026-01", "c1", 200);
        get("/api/payroll/runs/2026-01/summary.csv", admin, 409);            // Submitted
        clock.set(JAN_30_1830);
        approve("2026-01", 1, "c2", 200);
        var response = mvc.perform(MockMvcRequestBuilders.get("/api/payroll/runs/2026-01/summary.csv").header("Authorization", officer)).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentType()).startsWith("text/csv");
        assertThat(response.getHeader("Content-Disposition")).contains("attachment").contains("payroll-2026-01.csv");
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
        String csv = response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        String[] lines = csv.split("\r\n");
        assertThat(lines).hasSize(5);                                                                                 // header, 3 employees, TOTAL
        assertThat(lines[0]).startsWith("wage_month,employee_no,full_name,identity_suffix,basic_payable,overtime_pay,gross,");
        assertThat(lines[4]).isEqualTo("2026-01,TOTAL,,,12000.00,0.00,12000.00,1320.00,59.25,0.00,23.70,150.00,1552.95,10447.05,1560.00,207.45,23.70,1791.15");
        assertThat(csv).doesNotContain(EMPLOYEE_A_IDENTITY).doesNotContain(OFFICER_IDENTITY).doesNotContain(EMPLOYEE_B_IDENTITY);
        assertThat(csv).contains(",2222,4000.00,0.00,4000.00,440.00,19.75,0.00,7.90,50.00,517.65,3482.35,520.00,69.15,7.90,597.05");
        assertThat(csv).contains("\"'=HYPERLINK(\"\"http://x\"\")\"");                                                // a formula cell is neutralized
        get("/api/payroll/runs/2026-01/summary.csv", employee, 403);
        pay("2026-01", "2026-01-30", "c3", 200);
        assertThat(status(MockMvcRequestBuilders.get("/api/payroll/runs/2026-01/summary.csv"), admin, null, null)).isEqualTo(200); // stays available once Paid
    }

    // ---- the Employee's own Paid-only API

    @Test
    void anEmployeeSeesOnlyTheirOwnPaidMonthsAndAnythingElseIsTheSameNeutral404() throws Exception {
        januaryReadyToSubmit();
        UUID runId = OWNER_JDBC.queryForObject("select id from payroll_run", UUID.class);
        // A Draft month is not available, and looks exactly like an unknown id.
        JsonNode unpaid = get("/api/me/payslips/" + runId, employee, 404);
        JsonNode unknown = get("/api/me/payslips/" + UUID.randomUUID(), employee, 404);
        assertThat(unpaid.get("detail").asText()).isEqualTo(unknown.get("detail").asText()).isEqualTo("This payslip is not available.");
        assertThat(get("/api/me/payslips", employee, 200).get("payslips")).isEmpty();
        submit("2026-01", "e1", 200);
        get("/api/me/payslips/" + runId, employee, 404);
        clock.set(JAN_30_1830);
        approve("2026-01", 1, "e2", 200);
        get("/api/me/payslips/" + runId, employee, 404);                           // Approved is still not Paid
        // An employee hired after the wage month is not in the run: the Paid run is not theirs to see.
        var c = employeeService.create(new CreateEmployeeRequest("Test Employee C", "000000444444", LocalDate.of(1992, 4, 20), "MALAYSIAN",
                "c@example.invalid", null, Role.EMPLOYEE, LocalDate.of(2026, 2, 2), new BigDecimal("3000.00"), TaxResidency.RESIDENT,
                MaritalStatus.SINGLE, Dependants.NONE), TEST_ACTOR);
        String empC = bearer(login("c@example.invalid", c.initialPassword()));
        pay("2026-01", "2026-01-30", "e3", 200);

        JsonNode list = get("/api/me/payslips", employee, 200);
        assertThat(list.get("payslips")).hasSize(1);
        assertThat(list.at("/payslips/0/wageMonth").asText()).isEqualTo("2026-01");
        assertThat(list.at("/payslips/0/actualPaymentDate").asText()).isEqualTo("2026-01-30");
        assertThat(list.at("/payslips/0/netPay").decimalValue()).isEqualByComparingTo("3482.35");
        JsonNode own = get("/api/me/payslips/" + runId, employee, 200);
        assertThat(own.get("employerName").asText()).isEqualTo("Example Sdn Bhd (synthetic)");
        assertThat(own.get("fullName").asText()).isEqualTo("Test Employee A");
        assertThat(own.get("identitySuffix").asText()).isEqualTo("2222");
        assertThat(own.at("/earnings/basicPayable").asText()).isEqualTo("4000.00");
        assertThat(own.at("/earnings/gross").asText()).isEqualTo("4000.00");
        assertThat(own.at("/deductions/epf").asText()).isEqualTo("440.00");
        assertThat(own.at("/deductions/pcb").asText()).isEqualTo("50.00");
        assertThat(own.get("totalDeductions").asText()).isEqualTo("517.65");
        assertThat(own.get("netPay").asText()).isEqualTo("3482.35");
        assertThat(own.at("/employerContributionsInformational/total").asText()).isEqualTo("597.05");
        assertThat(own.at("/dayCounts/prorationCalendarDaysInMonth").asInt()).isEqualTo(31);
        // Rule identifiers, intermediates and the full identity number stay in the internal snapshot (D-75).
        assertThat(own.toString()).doesNotContain("ruleId").doesNotContain("annualTax").doesNotContain(EMPLOYEE_A_IDENTITY).doesNotContain("k2");
        // Another employee: the same run is not theirs (not in it), so it is the same neutral 404 as an unknown one.
        assertThat(get("/api/me/payslips", empC, 200).get("payslips")).isEmpty();
        assertThat(get("/api/me/payslips/" + runId, empC, 404).get("detail").asText()).isEqualTo("This payslip is not available.");
        // The Officer reads their own month through the same API, never the Admin's view of others.
        assertThat(get("/api/me/payslips", officer, 200).get("payslips")).hasSize(1);
        get("/api/me/payslips/" + runId, admin, 403);
    }

    // ---- historical identity is the snapshot's, never the live profile's

    @Test
    void changingTheLiveEmployeeRecordAfterApprovalOrPaymentChangesNoHistoricalField() throws Exception {
        januaryReadyToSubmit();
        submit("2026-01", "h1", 200);
        clock.set(JAN_30_1830);
        approve("2026-01", 1, "h2", 200);
        pay("2026-01", "2026-01-30", "h3", 200);
        UUID runId = OWNER_JDBC.queryForObject("select id from payroll_run", UUID.class);
        String a = acc.employeeAId().toString();
        String detailBefore = get("/api/payroll/runs/2026-01", admin, 200).get("employees").toString();
        JsonNode breakdownBefore = get("/api/payroll/runs/2026-01/employees/" + a, admin, 200);
        String csvBefore = csvText(admin);
        String ownBefore = get("/api/me/payslips/" + runId, employee, 200).toString();
        String registerBefore = OWNER_JDBC.queryForObject("select register_payload from wage_register_record where superseded_at is null", String.class);

        // The live record changes: name, employee number, identity number, phone.
        OWNER_JDBC.update("UPDATE employee SET full_name = 'Renamed After Payment', employee_no = 'E-CHANGED', identity_number = '999999999999', phone = '+60 99-999 9999' "
                + "WHERE id = ?", acc.employeeAId());

        assertThat(get("/api/payroll/runs/2026-01", admin, 200).get("employees").toString()).isEqualTo(detailBefore);
        JsonNode adminAfter = get("/api/payroll/runs/2026-01/employees/" + a, admin, 200);
        JsonNode officerAfter = get("/api/payroll/runs/2026-01/employees/" + a, officer, 200);
        for (JsonNode after : List.of(adminAfter, officerAfter)) {
            // Every snapshot field is unchanged...
            assertThat(after.get("employeeNo").asText()).isEqualTo(breakdownBefore.get("employeeNo").asText()).isNotEqualTo("E-CHANGED");
            assertThat(after.get("fullName").asText()).isEqualTo("Test Employee A");
            assertThat(after.get("identitySuffix").asText()).isEqualTo("2222");
            assertThat(after.get("result").toString()).isEqualTo(breakdownBefore.get("result").toString());
            assertThat(after.get("components").toString()).isEqualTo(breakdownBefore.get("components").toString());
        }
        // ...while the explicitly current-profile field follows the live record.
        assertThat(adminAfter.get("currentIdentityNumber").asText()).isEqualTo("999999999999");
        assertThat(officerAfter.get("currentIdentityNumber").asText()).isEqualTo("********9999");
        assertThat(csvText(officer)).isEqualTo(csvBefore).doesNotContain("Renamed").doesNotContain("E-CHANGED").doesNotContain("9999");
        assertThat(get("/api/me/payslips/" + runId, employee, 200).toString()).isEqualTo(ownBefore);
        assertThat(OWNER_JDBC.queryForObject("select register_payload from wage_register_record where superseded_at is null", String.class)).isEqualTo(registerBefore);
    }

    @org.springframework.beans.factory.annotation.Autowired org.springframework.context.ApplicationContext appContext;

    @Test
    void noExplanationProviderOrBedrockClientExistsByDefault() {
        assertThat(appContext.getBeansOfType(com.portfolio.hrpayroll.payroll.web.ExplanationProvider.class)).isEmpty();
        assertThat(appContext.getBeansOfType(com.portfolio.hrpayroll.payroll.web.BedrockExplanationClient.class)).isEmpty();
        assertThat(appContext.getEnvironment().getProperty("hrpayroll.explanation.bedrock.enabled")).isEqualTo("false");
    }

    // ---- "Explain my pay": one guided, fixed-wording answer for one Paid payslip (no AI model)

    @Test
    void explainMyPayIsUnavailableTheSameWayForUnpaidUnknownAndNotTheCallersRun() throws Exception {
        januaryReadyToSubmit();
        UUID runId = OWNER_JDBC.queryForObject("select id from payroll_run", UUID.class);
        JsonNode unpaid = get("/api/me/payslips/" + runId + "/explanation", employee, 404);
        JsonNode unknown = get("/api/me/payslips/" + UUID.randomUUID() + "/explanation", employee, 404);
        submit("2026-01", "x1", 200);
        clock.set(JAN_30_1830);
        approve("2026-01", 1, "x2", 200);
        JsonNode approved = get("/api/me/payslips/" + runId + "/explanation", employee, 404);      // Approved is not Paid
        var c = employeeService.create(new CreateEmployeeRequest("Test Employee C", "000000444444", LocalDate.of(1992, 4, 20), "MALAYSIAN",
                "c@example.invalid", null, Role.EMPLOYEE, LocalDate.of(2026, 2, 2), new BigDecimal("3000.00"), TaxResidency.RESIDENT,
                MaritalStatus.SINGLE, Dependants.NONE), TEST_ACTOR);
        String empC = bearer(login("c@example.invalid", c.initialPassword()));
        pay("2026-01", "2026-01-30", "x3", 200);
        JsonNode noResult = get("/api/me/payslips/" + runId + "/explanation", empC, 404);          // Paid, but no result for this caller
        for (JsonNode other : List.of(unknown, approved, noResult)) {
            // The same response, not just the same status: everything but the echoed request path is identical.
            for (String field : List.of("status", "title", "detail")) assertThat(other.get(field)).isEqualTo(unpaid.get(field));
            assertThat(other.propertyNames()).isEqualTo(unpaid.propertyNames());
        }
        assertThat(unpaid.get("detail").asText()).isEqualTo("This payslip is not available.");
        get("/api/me/payslips/" + runId + "/explanation", admin, 403);                              // the Admin has no payslip
        // The caller comes from the token: another employee's identity in the request changes nothing.
        mvc.perform(MockMvcRequestBuilders.get("/api/me/payslips/" + runId + "/explanation?employeeId=" + acc.employeeAId()).header("Authorization", empC))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound());
    }

    @Test
    void explainMyPayShowsTheSavedAmountsExactlyAndFollowsNoLaterEditToTheEmployeeRecord() throws Exception {
        paidJanuary();
        UUID runId = OWNER_JDBC.queryForObject("select id from payroll_run", UUID.class);
        long auditBefore = count("select count(*) from audit_event");
        JsonNode slip = get("/api/me/payslips/" + runId, employee, 200);
        JsonNode list = get("/api/me/payslips", employee, 200).at("/payslips/0");
        JsonNode x = get("/api/me/payslips/" + runId + "/explanation", employee, 200);
        // Parity with the saved payslip and the list: same exact strings, no rounding, no recomputation.
        assertThat(x.get("wageMonth").asText()).isEqualTo("2026-01");
        assertThat(x.get("status").asText()).isEqualTo("Paid");
        assertThat(x.get("gross").asText()).isEqualTo("4000.00").isEqualTo(slip.at("/earnings/gross").asText());
        assertThat(x.get("totalDeductions").asText()).isEqualTo("517.65").isEqualTo(slip.get("totalDeductions").asText());
        assertThat(x.get("netPay").asText()).isEqualTo("3482.35").isEqualTo(slip.get("netPay").asText());
        assertThat(new BigDecimal(x.get("netPay").asText())).isEqualByComparingTo(list.get("netPay").decimalValue());
        assertThat(new BigDecimal(x.get("gross").asText())).isEqualByComparingTo(list.get("gross").decimalValue());
        assertThat(new BigDecimal(x.get("totalDeductions").asText())).isEqualByComparingTo(list.get("totalDeductions").decimalValue());
        assertThat(x.at("/earnings/0/code").asText()).isEqualTo("basicPayable");
        assertThat(x.at("/earnings/0/amount").asText()).isEqualTo(slip.at("/earnings/basicPayable").asText());
        for (JsonNode d : x.get("deductions")) {
            assertThat(d.get("amount").asText()).isEqualTo(slip.at("/deductions/" + d.get("code").asText()).asText());
        }
        assertThat(x.get("deductions")).hasSize(5);
        assertThat(x.get("explanation").asText()).contains("2026-01").contains("RM 4000.00").contains("RM 517.65").contains("RM 3482.35")
                .contains("EPF RM 440.00").contains("PCB (monthly tax deduction) RM 50.00");
        assertThat(x.get("sample").asText()).isEqualTo("Sample explanation — no AI model called.");
        assertThat(x.has("statements")).isFalse();                  // default mode (no provider): the response shape is unchanged
        // Projection only: no identity, employer, day counts, rule identifiers or intermediates.
        assertThat(x.toString()).doesNotContain("Test Employee A").doesNotContain("2222").doesNotContain(EMPLOYEE_A_IDENTITY)
                .doesNotContain("Example Sdn Bhd").doesNotContain("dayCounts").doesNotContain("employerContributions")
                .doesNotContain("ruleId").doesNotContain("annualTax").doesNotContain("597.05");

        // Editing the live employee record afterwards (name, number, identity, phone, current salary) changes nothing saved.
        String before = x.toString();
        OWNER_JDBC.update("UPDATE employee SET full_name = 'Renamed After Payment', employee_no = 'E-CHANGED', identity_number = '999999999999', "
                + "phone = '+60 99-999 9999' WHERE id = ?", acc.employeeAId());
        OWNER_JDBC.update("UPDATE salary_version SET monthly_basic_salary = 9999.99 WHERE employee_id = ?", acc.employeeAId());
        assertThat(get("/api/me/payslips/" + runId + "/explanation", employee, 200).toString()).isEqualTo(before);
        // Read-only: asking, twice, wrote no audit event and changed no payroll row.
        get("/api/me/payslips/" + runId + "/explanation", employee, 200);
        assertThat(count("select count(*) from audit_event")).isEqualTo(auditBefore);
    }

    @Test
    void explainMyPayGivesTheEmployeeAndTheOfficerEachTheirOwnAmountsForTheSameRun() throws Exception {
        // The shared fixture pays every employee the same, so give the Officer a higher saved salary before the month is calculated.
        OWNER_JDBC.update("UPDATE salary_version SET monthly_basic_salary = 5000.00 WHERE employee_id = ?", acc.officerId());
        paidJanuary();
        UUID runId = OWNER_JDBC.queryForObject("select id from payroll_run", UUID.class);
        String path = "/api/me/payslips/" + runId;
        JsonNode empSlip = get(path, employee, 200);
        JsonNode offSlip = get(path, officer, 200);
        JsonNode empX = get(path + "/explanation", employee, 200);
        JsonNode offX = get(path + "/explanation", officer, 200);
        // The fixture really gives the two callers distinct amounts (otherwise this test proves nothing).
        assertThat(empSlip.at("/earnings/gross").asText()).isEqualTo("4000.00");
        assertThat(offSlip.at("/earnings/gross").asText()).isEqualTo("5000.00");
        assertThat(offSlip.get("netPay").asText()).isNotEqualTo(empSlip.get("netPay").asText());
        assertThat(offSlip.get("totalDeductions").asText()).isNotEqualTo(empSlip.get("totalDeductions").asText());
        // Each explanation is exactly that caller's own payslip: same run, different amounts, no cross-over.
        for (var pair : List.of(java.util.Map.entry(empSlip, empX), java.util.Map.entry(offSlip, offX))) {
            JsonNode slip = pair.getKey(), x = pair.getValue();
            assertThat(x.get("gross").asText()).isEqualTo(slip.at("/earnings/gross").asText());
            assertThat(x.get("totalDeductions").asText()).isEqualTo(slip.get("totalDeductions").asText());
            assertThat(x.get("netPay").asText()).isEqualTo(slip.get("netPay").asText());
            assertThat(x.at("/earnings/0/amount").asText()).isEqualTo(slip.at("/earnings/basicPayable").asText());
            for (JsonNode d : x.get("deductions")) {
                assertThat(d.get("amount").asText()).isEqualTo(slip.at("/deductions/" + d.get("code").asText()).asText());
            }
        }
        assertThat(offX.toString()).isNotEqualTo(empX.toString());
        assertThat(empX.get("explanation").asText()).contains("RM " + empSlip.get("netPay").asText()).doesNotContain(offSlip.get("netPay").asText());
        assertThat(offX.get("explanation").asText()).contains("RM " + offSlip.get("netPay").asText()).doesNotContain(empSlip.get("netPay").asText());
    }

    // ---- "Why did my net pay change?": two of the caller's own Paid months

    @Test
    void whyDidMyNetPayChangeComparesTwoPaidMonthsAndRefusesEverythingElseWithTheSameNeutral404() throws Exception {
        paidJanuary();
        UUID jan = OWNER_JDBC.queryForObject("select id from payroll_run where wage_month = '2026-01-01'", UUID.class);
        // February: the Employee's saved salary rises from 1 February (the Officer and the other employee stay at 4,000.00).
        OWNER_JDBC.update("INSERT INTO salary_version (id, employee_id, effective_from, monthly_basic_salary, reason, created_at) "
                + "VALUES (gen_random_uuid(), ?, '2026-02-01', 4100.00, 'synthetic test rise', now())", acc.employeeAId());
        clock.set(java.time.Instant.parse("2026-02-10T04:00:00Z"));
        prepare("2026-02", "2026-02-27", 201);
        calculate("2026-02", 201);
        declareBoth("2026-02");
        UUID feb = OWNER_JDBC.queryForObject("select id from payroll_run where wage_month = '2026-02-01'", UUID.class);
        // Unpaid February (Draft, then Approved) is refused exactly like an unknown month, in either position, with no figures.
        JsonNode unknown = get("/api/me/payslips/" + jan + "/compare/" + UUID.randomUUID(), employee, 404);
        for (String path : List.of("/api/me/payslips/" + jan + "/compare/" + feb, "/api/me/payslips/" + feb + "/compare/" + jan)) {
            JsonNode unpaid = get(path, employee, 404);
            assertThat(unpaid.get("detail").asText()).isEqualTo("This payslip is not available.");
            assertThat(unpaid.toString()).doesNotContain("3482.35").doesNotContain("netPay").doesNotContain("runId");
        }
        clock.set(java.time.Instant.parse("2026-02-27T10:00:00Z"));
        submit("2026-02", "w1", 200);
        clock.set(java.time.Instant.parse("2026-02-27T10:30:00Z"));
        approve("2026-02", 1, "w2", 200);
        get("/api/me/payslips/" + jan + "/compare/" + feb, employee, 404);                          // Approved is not Paid
        pay("2026-02", "2026-02-27", "w3", 200);

        // Two distinct paid months: selected February minus comparison January, each figure equal to that month's own saved payslip.
        JsonNode janSlip = get("/api/me/payslips/" + jan, employee, 200);
        JsonNode febSlip = get("/api/me/payslips/" + feb, employee, 200);
        assertThat(febSlip.get("netPay").asText()).isNotEqualTo(janSlip.get("netPay").asText());
        JsonNode v = get("/api/me/payslips/" + feb + "/compare/" + jan, employee, 200);
        assertThat(v.at("/selected/wageMonth").asText()).isEqualTo("2026-02");
        assertThat(v.at("/comparison/wageMonth").asText()).isEqualTo("2026-01");
        assertThat(v.at("/selected/runId").asText()).isEqualTo(feb.toString());
        assertThat(v.at("/comparison/runId").asText()).isEqualTo(jan.toString());
        assertThat(v.at("/net/previous").asText()).isEqualTo(janSlip.get("netPay").asText());
        assertThat(v.at("/net/selected").asText()).isEqualTo(febSlip.get("netPay").asText());
        BigDecimal netDiff = new BigDecimal(febSlip.get("netPay").asText()).subtract(new BigDecimal(janSlip.get("netPay").asText()));
        assertThat(new BigDecimal(v.at("/net/change").asText())).isEqualByComparingTo(netDiff);
        assertThat(v.at("/net/change").asText()).startsWith(netDiff.signum() > 0 ? "+" : "-");
        for (JsonNode c : v.get("components")) {
            String code = c.get("code").asText();
            String group = c.get("kind").asText().equals("EARNING") ? "/earnings/" : "/deductions/";
            assertThat(c.get("previous").asText()).isEqualTo(janSlip.at(group + code).asText());
            assertThat(c.get("selected").asText()).isEqualTo(febSlip.at(group + code).asText());
            BigDecimal d = new BigDecimal(c.get("selected").asText()).subtract(new BigDecimal(c.get("previous").asText()));
            assertThat(new BigDecimal(c.get("change").asText())).isEqualByComparingTo(d);
            assertThat(c.get("changed").asBoolean()).isEqualTo(d.signum() != 0);
        }
        assertThat(v.get("components").get(0).get("code").asText()).isEqualTo("basicPayable");
        assertThat(v.at("/components/0/change").asText()).isEqualTo("+100.00");                     // 4,100.00 - 4,000.00, exact
        assertThat(v.get("sample").asText()).isEqualTo("Sample explanation — no AI model called.");
        assertThat(v.get("direction").asText()).contains("selected payslip minus the comparison payslip");
        assertThat(v.toString()).doesNotContain("Test Employee A").doesNotContain(EMPLOYEE_A_IDENTITY).doesNotContain("ruleId");
        // Reversed selection reverses the sign of the net change.
        JsonNode r = get("/api/me/payslips/" + jan + "/compare/" + feb, employee, 200);
        assertThat(new BigDecimal(r.at("/net/change").asText())).isEqualByComparingTo(netDiff.negate());

        // Boundary: unknown, the same run twice, and a caller with no result in the run all give the one neutral 404 with no figures.
        var c = employeeService.create(new CreateEmployeeRequest("Test Employee C", "000000444444", LocalDate.of(1992, 4, 20), "MALAYSIAN",
                "c@example.invalid", null, Role.EMPLOYEE, LocalDate.of(2026, 2, 2), new BigDecimal("3000.00"), TaxResidency.RESIDENT,
                MaritalStatus.SINGLE, Dependants.NONE), TEST_ACTOR);
        String empC = bearer(login("c@example.invalid", c.initialPassword()));
        List<JsonNode> refusals = List.of(unknown, get("/api/me/payslips/" + feb + "/compare/" + feb, employee, 404),
                get("/api/me/payslips/" + feb + "/compare/" + jan, empC, 404), get("/api/me/payslips/" + jan + "/compare/" + feb, empC, 404),
                get("/api/me/payslips/" + UUID.randomUUID() + "/compare/" + jan, employee, 404));
        for (JsonNode x : refusals) {
            for (String field : List.of("status", "title", "detail")) assertThat(x.get(field)).isEqualTo(unknown.get(field));
            assertThat(x.propertyNames()).isEqualTo(unknown.propertyNames());
            assertThat(x.toString()).doesNotContain("net").doesNotContain("runId").doesNotContain("3482");
        }
        get("/api/me/payslips/" + feb + "/compare/" + jan, admin, 403);
        // The Officer compares their own months only (distinct callers, same runs: the Officer's amounts are not the Employee's).
        JsonNode off = get("/api/me/payslips/" + feb + "/compare/" + jan, officer, 200);
        assertThat(off.at("/components/0/change").asText()).isEqualTo("0.00");
        JsonNode offJan = get("/api/me/payslips/" + jan, officer, 200);
        JsonNode offFeb = get("/api/me/payslips/" + feb, officer, 200);
        assertThat(off.at("/net/previous").asText()).isEqualTo(offJan.get("netPay").asText());
        assertThat(off.at("/net/selected").asText()).isEqualTo(offFeb.get("netPay").asText());
        assertThat(off.at("/components/0/selected").asText()).isEqualTo("4000.00").isNotEqualTo(v.at("/components/0/selected").asText());
        // Read-only: no audit event was written by any comparison.
        long audit = count("select count(*) from audit_event");
        get("/api/me/payslips/" + feb + "/compare/" + jan, employee, 200);
        assertThat(count("select count(*) from audit_event")).isEqualTo(audit);
    }

    // ---- "What changed in this month's company payroll?" (Admin and Payroll Officer)

    @Test
    void companyChangeIsForAdminAndOfficerOnlyAndMatchesTheRunPagesFiguresExactly() throws Exception {
        paidJanuary();
        OWNER_JDBC.update("INSERT INTO salary_version (id, employee_id, effective_from, monthly_basic_salary, reason, created_at) "
                + "VALUES (gen_random_uuid(), ?, '2026-02-01', 4100.00, 'synthetic test rise', now())", acc.employeeAId());
        clock.set(java.time.Instant.parse("2026-02-10T04:00:00Z"));
        prepare("2026-02", "2026-02-27", 201);
        String path = "/api/payroll/runs/2026-02/change-from/2026-01";

        // A run with no saved revision: explained, nothing estimated, in either position.
        for (String p : List.of(path, "/api/payroll/runs/2026-01/change-from/2026-02")) {
            JsonNode m = get(p, admin, 200);
            assertThat(m.get("comparable").asBoolean()).isFalse();
            assertThat(m.get("missing")).hasSize(1);
            assertThat(m.at("/missing/0").asText()).contains("2026-02").contains("no saved revision").contains("Nothing is estimated");
            assertThat(m.get("gross").isNull()).isTrue();
            assertThat(m.get("netPay").isNull()).isTrue();
            assertThat(m.get("employees")).isEmpty();
            assertThat(m.get("warnings").toString()).contains("2026-02 is DRAFT, not Paid");
        }
        calculate("2026-02", 201);

        // Access: Admin and Officer read it; the Employee is refused; nobody anonymous.
        JsonNode viaAdmin = get(path, admin, 200);
        JsonNode viaOfficer = get(path, officer, 200);
        assertThat(viaOfficer.toString()).isEqualTo(viaAdmin.toString());
        get(path, employee, 403);
        mvc.perform(MockMvcRequestBuilders.get(path)).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized());

        // Draft labelling and revisions as the run page displays them.
        JsonNode janDetail = get("/api/payroll/runs/2026-01", admin, 200);
        JsonNode febDetail = get("/api/payroll/runs/2026-02", admin, 200);
        JsonNode v = viaAdmin;
        assertThat(v.get("comparable").asBoolean()).isTrue();
        assertThat(v.at("/selected/wageMonth").asText()).isEqualTo("2026-02");
        assertThat(v.at("/selected/status").asText()).isEqualTo("DRAFT");
        assertThat(v.at("/selected/revisionNo").asInt()).isEqualTo(febDetail.at("/run/displayedRevisionNo").asInt());
        assertThat(v.at("/comparison/status").asText()).isEqualTo("PAID");
        assertThat(v.at("/comparison/revisionNo").asInt()).isEqualTo(janDetail.at("/run/displayedRevisionNo").asInt());
        assertThat(v.get("warnings")).hasSize(1);
        assertThat(v.at("/warnings/0").asText()).isEqualTo("2026-02 is DRAFT, not Paid: its figures may change.");
        assertThat(v.get("sample").asText()).isEqualTo("Sample explanation — no AI model called.");

        // Amount parity with the run page's own figures, and the server's exact differences.
        for (String f : List.of("gross", "totalDeductions", "netPay")) {
            BigDecimal sel = febDetail.at("/run/totals/" + f).decimalValue(), prev = janDetail.at("/run/totals/" + f).decimalValue();
            assertThat(new BigDecimal(v.at("/" + f + "/selected").asText())).isEqualByComparingTo(sel);
            assertThat(new BigDecimal(v.at("/" + f + "/previous").asText())).isEqualByComparingTo(prev);
            assertThat(new BigDecimal(v.at("/" + f + "/change").asText())).isEqualByComparingTo(sel.subtract(prev));
        }
        assertThat(v.at("/gross/change").asText()).startsWith("+");
        Map<String, JsonNode> janRows = new java.util.HashMap<>(), febRows = new java.util.HashMap<>();
        for (JsonNode e : janDetail.get("employees")) janRows.put(e.get("employeeId").asText(), e);
        for (JsonNode e : febDetail.get("employees")) febRows.put(e.get("employeeId").asText(), e);
        assertThat(v.get("employees")).hasSize(3);
        int changed = 0;
        for (JsonNode e : v.get("employees")) {
            String id = e.get("employeeId").asText();
            assertThat(e.get("presence").asText()).isEqualTo("BOTH");
            assertThat(e.get("outcome").asText()).isEqualTo("COMPARED");
            BigDecimal sel = febRows.get(id).get("netPay").decimalValue(), prev = janRows.get(id).get("netPay").decimalValue();
            assertThat(new BigDecimal(e.at("/netPay/selected").asText())).isEqualByComparingTo(sel);
            assertThat(new BigDecimal(e.at("/netPay/previous").asText())).isEqualByComparingTo(prev);
            assertThat(new BigDecimal(e.at("/netPay/change").asText())).isEqualByComparingTo(sel.subtract(prev));
            assertThat(e.get("changed").asBoolean()).isEqualTo(sel.compareTo(prev) != 0 || new BigDecimal(e.at("/gross/change").asText()).signum() != 0
                    || new BigDecimal(e.at("/totalDeductions/change").asText()).signum() != 0);
            if (e.get("changed").asBoolean()) changed++;
        }
        assertThat(changed).isGreaterThanOrEqualTo(1);
        assertThat(v.at("/employees").toString()).contains(acc.employeeAId().toString());
        // No identity detail, rule identifiers or calculation intermediates.
        assertThat(v.toString()).doesNotContain(EMPLOYEE_A_IDENTITY).doesNotContain("identitySuffix").doesNotContain("ruleId").doesNotContain("annualTax");
        assertThat(v.get("explanation").asText()).contains("do not record why an amount changed, so no cause is given");

        // Boundaries: a month with no run, the same month twice, a malformed month (existing messages), and nothing is written.
        get("/api/payroll/runs/2026-02/change-from/2026-03", admin, 404);
        get("/api/payroll/runs/2026-03/change-from/2026-02", officer, 404);
        get("/api/payroll/runs/2026-02/change-from/2026-02", admin, 400);
        get("/api/payroll/runs/2026-02/change-from/not-a-month", admin, 400);
        long audit = count("select count(*) from audit_event");
        get(path, admin, 200);
        assertThat(count("select count(*) from audit_event")).isEqualTo(audit);
    }

    String csvText(String token) throws Exception {
        var res = mvc.perform(MockMvcRequestBuilders.get("/api/payroll/runs/2026-01/summary.csv").header("Authorization", token)).andReturn().getResponse();
        assertThat(res.getStatus()).isEqualTo(200);
        return res.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    }

    // ---- lifecycle notifications

    long notifications(String event, String audience) {
        return count("select count(*) from notification where event_type = ? and audience_role = ?", event, audience);
    }

    @Test
    void lifecycleNotificationsGoToTheAdminOrOfficerOnlyAndNeverToAnEmployee() throws Exception {
        januaryReadyToSubmit();
        submit("2026-01", "n1", 200);                                   // Officer submits -> the Admin is told
        assertThat(notifications("PAYROLL_SUBMITTED", "ADMIN")).isEqualTo(1);
        assertThat(notifications("PAYROLL_SUBMITTED", "PAYROLL_OFFICER")).isZero();
        sendBack("2026-01", "private reason text", "n2", 200);            // Admin sends back -> the Officer is told
        assertThat(notifications("PAYROLL_SENT_BACK", "PAYROLL_OFFICER")).isEqualTo(1);
        submit("2026-01", "n3", 200);
        clock.set(JAN_30_1830);
        approve("2026-01", 1, "n4", 200);
        assertThat(notifications("PAYROLL_APPROVED", "PAYROLL_OFFICER")).isEqualTo(1);
        reopen("2026-01", "another private reason", "n5", 200);
        assertThat(notifications("PAYROLL_REOPENED", "PAYROLL_OFFICER")).isEqualTo(1);
        calculate("2026-01", 201);
        declareBoth("2026-01");
        submit("2026-01", "n6", 200);
        approve("2026-01", 2, "n7", 200);
        pay("2026-01", "2026-01-30", "n8", 200);
        assertThat(notifications("PAYROLL_SUBMITTED", "ADMIN")).isEqualTo(3);
        assertThat(notifications("PAYROLL_APPROVED", "PAYROLL_OFFICER")).isEqualTo(2);
        assertThat(notifications("PAYROLL_PAID", "PAYROLL_OFFICER")).isEqualTo(1);
        // An Employee never holds a payroll lifecycle notification, and none is addressed to the actor.
        assertThat(count("select count(*) from notification where audience_role = 'EMPLOYEE' and event_type like 'PAYROLL%'")).isZero();
        assertThat(count("select count(*) from notification where event_type like 'PAYROLL%'")).isEqualTo(3 + 1 + 2 + 1 + 1);
        // Parameters are only the wage month and the acting role: no amount, name or reason text.
        String params = OWNER_JDBC.queryForObject("select string_agg(params::text, ' ') from notification where event_type like 'PAYROLL%'", String.class);
        assertThat(params).contains("2026-01").contains("wageMonth").doesNotContain("private").doesNotContain("4000").doesNotContain("reason");
        assertThat(OWNER_JDBC.queryForObject("select distinct link_path from notification where event_type like 'PAYROLL%'", String.class)).isEqualTo("/payroll");
        // Read through the API: the Admin sees theirs, an Employee sees none of them.
        JsonNode adminList = get("/api/notifications", admin, 200);
        assertThat(values(adminList.get("notifications"), "eventType")).contains("PAYROLL_SUBMITTED").doesNotContain("PAYROLL_APPROVED");
        assertThat(get("/api/notifications", employee, 200).toString()).doesNotContain("PAYROLL");
        // The database refuses an Employee recipient even for a direct insert.
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.dao.DataAccessException.class, () -> OWNER_JDBC.update(
                "INSERT INTO notification (id, recipient_user_id, audience_role, event_type, subject_type, subject_id, link_path, params, dedupe_key, created_at) "
                        + "SELECT gen_random_uuid(), id, 'EMPLOYEE', 'PAYROLL_PAID', 'PAYROLL_RUN', gen_random_uuid(), '/payroll', '{}'::jsonb, 'x', now() "
                        + "FROM user_identity WHERE email = 'a@example.invalid'"));
    }

    @Test
    void aSubmissionWithNoActiveAdminToReviewItIsRefused() throws Exception {
        januaryReadyToSubmit();
        OWNER_JDBC.update("UPDATE user_identity SET active = false WHERE id = ?", adminId);
        submit("2026-01", "x1", 409);
        assertThat(runStatus("2026-01")).isEqualTo("DRAFT");
        assertThat(events("2026-01", "SUBMITTED")).isZero();
        assertThat(count("select count(*) from notification where event_type like 'PAYROLL%'")).isZero();
        OWNER_JDBC.update("UPDATE user_identity SET active = true WHERE id = ?", adminId);
        submit("2026-01", "x2", 200);
    }

    @Test
    void aNotificationFailureRollsBackEachTransitionWithItsEventAuditAndIdempotencyRecord() throws Exception {
        januaryReadyToSubmit();
        // submit
        blockNotification("PAYROLL_SUBMITTED");
        assertThat(status(MockMvcRequestBuilders.post(path("2026-01", "/submit")), officer, null, "f1")).isGreaterThanOrEqualTo(400);
        assertThat(runStatus("2026-01")).isEqualTo("DRAFT");
        assertThat(events("2026-01", "SUBMITTED")).isZero();
        assertThat(auditCount("PAYROLL_SUBMITTED")).isZero();
        assertThat(count("select count(*) from idempotency_record where idempotency_key = 'f1'")).isZero();
        unblockNotification2();
        submit("2026-01", "f2", 200);

        // send back
        blockNotification("PAYROLL_SENT_BACK");
        assertThat(status(MockMvcRequestBuilders.post(path("2026-01", "/send-back")), admin, Map.of("reason", "r"), "f3")).isGreaterThanOrEqualTo(400);
        assertThat(runStatus("2026-01")).isEqualTo("SUBMITTED");
        assertThat(events("2026-01", "SENT_BACK")).isZero();
        assertThat(auditCount("PAYROLL_SENT_BACK")).isZero();
        unblockNotification2();

        // approve
        clock.set(JAN_30_1830);
        blockNotification("PAYROLL_APPROVED");
        assertThat(status(MockMvcRequestBuilders.post(path("2026-01", "/approve")), admin, Map.of("reviewedRevisionNo", 1), "f4")).isGreaterThanOrEqualTo(400);
        assertThat(runStatus("2026-01")).isEqualTo("SUBMITTED");
        assertThat(count("select count(*) from wage_register_record")).isZero();
        assertThat(auditCount("PAYROLL_APPROVED")).isZero();
        unblockNotification2();
        approve("2026-01", 1, "f5", 200);

        // reopen: the register record and the approved revision stay exactly as they were
        blockNotification("PAYROLL_REOPENED");
        assertThat(status(MockMvcRequestBuilders.post(path("2026-01", "/reopen")), admin, Map.of("reason", "r"), "f6")).isGreaterThanOrEqualTo(400);
        assertThat(runStatus("2026-01")).isEqualTo("APPROVED");
        assertThat(count("select count(*) from wage_register_record where superseded_at is null")).isEqualTo(1);
        assertThat(count("select count(*) from payroll_revision where superseded_at is not null")).isZero();
        assertThat(OWNER_JDBC.queryForObject("select current_revision_id is not null and approved_revision_id is not null from payroll_run", Boolean.class)).isTrue();
        assertThat(auditCount("PAYROLL_REOPENED")).isZero();
        unblockNotification2();

        // pay
        blockNotification("PAYROLL_PAID");
        assertThat(status(MockMvcRequestBuilders.post(path("2026-01", "/record-payment")), admin, Map.of("actualPaymentDate", "2026-01-30"), "f7")).isGreaterThanOrEqualTo(400);
        assertThat(runStatus("2026-01")).isEqualTo("APPROVED");
        assertThat(count("select count(*) from payment_record")).isZero();
        assertThat(auditCount("PAYROLL_PAID")).isZero();
        unblockNotification2();
        pay("2026-01", "2026-01-30", "f8", 200);
        assertThat(runStatus("2026-01")).isEqualTo("PAID");
    }
}
