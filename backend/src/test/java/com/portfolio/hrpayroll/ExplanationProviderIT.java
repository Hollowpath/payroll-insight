package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.employee.Declarations.Dependants;
import com.portfolio.hrpayroll.employee.Declarations.MaritalStatus;
import com.portfolio.hrpayroll.employee.Declarations.TaxResidency;
import com.portfolio.hrpayroll.employee.EmployeeRequests.CreateEmployeeRequest;
import com.portfolio.hrpayroll.identity.Role;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

/**
 * "Explain my pay" with a provider behind it, against PostgreSQL and the real endpoint, with an in-process fake. This context has a provider
 * bean; every other test class has none, which is the default mode that the existing explanation tests cover unchanged. The provider is
 * reached only after the caller's own Paid payslip is authorized, and only ever chooses; the server renders amounts and links.
 */
class ExplanationProviderIT extends PayrollLifecycleTestBase {
    static class Fake implements ExplanationProvider {
        final AtomicInteger calls = new AtomicInteger();
        volatile Input lastInput;
        volatile Suggestion answer;
        volatile boolean fail;

        void reset() {
            calls.set(0);
            lastInput = null;
            answer = null;
            fail = false;
        }

        @Override
        public Suggestion suggest(Input input) throws ProviderException {
            calls.incrementAndGet();
            lastInput = input;
            if (fail) throw new ProviderException("synthetic provider outage");
            return answer;
        }
    }

    @TestConfiguration
    static class ProviderConfig {
        @Bean
        Fake fakeExplanationProvider() {
            return new Fake();
        }
    }

    @Autowired Fake fake;

    @BeforeEach
    void freshFake() {
        fake.reset();
    }

    JsonNode get(String path, String token, int expected) throws Exception {
        return call(MockMvcRequestBuilders.get(path), token, null, null, expected);
    }

    static ExplanationProvider.Suggestion pick(ExplanationProvider.Choice... c) {
        return new ExplanationProvider.Suggestion(List.of(c));
    }

    void paidJanuary() throws Exception {
        januaryReadyToSubmit();
        submit("2026-01", "q1", 200);
        clock.set(JAN_30_1830);
        approve("2026-01", 1, "q2", 200);
        pay("2026-01", "2026-01-30", "q3", 200);
    }

    @Test
    void theProviderIsNeverInvokedForAMissingUnpaidOrAnotherCallersPayslip() throws Exception {
        januaryReadyToSubmit();
        UUID runId = OWNER_JDBC.queryForObject("select id from payroll_run", UUID.class);
        fake.answer = pick(new ExplanationProvider.Choice("NET_PAY_SUMMARY", List.of("total.net")));
        get("/api/me/payslips/" + runId + "/explanation", employee, 404);                    // Draft
        get("/api/me/payslips/" + UUID.randomUUID() + "/explanation", employee, 404);        // unknown
        submit("2026-01", "r1", 200);
        clock.set(JAN_30_1830);
        approve("2026-01", 1, "r2", 200);
        get("/api/me/payslips/" + runId + "/explanation", employee, 404);                    // Approved, not Paid
        var c = employeeService.create(new CreateEmployeeRequest("Test Employee C", "000000444444", LocalDate.of(1992, 4, 20), "MALAYSIAN",
                "c@example.invalid", null, Role.EMPLOYEE, LocalDate.of(2026, 2, 2), new BigDecimal("3000.00"), TaxResidency.RESIDENT,
                MaritalStatus.SINGLE, Dependants.NONE), TEST_ACTOR);
        String empC = bearer(login("c@example.invalid", c.initialPassword()));
        pay("2026-01", "2026-01-30", "r3", 200);
        get("/api/me/payslips/" + runId + "/explanation", empC, 404);                        // Paid, but not in this caller's results
        get("/api/me/payslips/" + runId + "/explanation", admin, 403);                       // the Admin has no payslip
        assertThat(fake.calls).hasValue(0);
        get("/api/me/payslips/" + runId + "/explanation", employee, 200);                    // the caller's own Paid payslip: now, and only now
        assertThat(fake.calls).hasValue(1);
    }

    @Test
    void anAcceptedChoiceIsRenderedFromTheSavedPayslipAndTheProviderSawOnlyAMinimalProjection() throws Exception {
        paidJanuary();
        UUID runId = OWNER_JDBC.queryForObject("select id from payroll_run", UUID.class);
        JsonNode slip = get("/api/me/payslips/" + runId, employee, 200);
        fake.answer = pick(new ExplanationProvider.Choice("DEDUCTIONS_COMPOSITION", List.of("ded.epf", "ded.pcb", "total.deductions")),
                new ExplanationProvider.Choice("NET_PAY_SUMMARY", List.of("total.net")));
        JsonNode x = get("/api/me/payslips/" + runId + "/explanation", employee, 200);
        assertThat(x.get("statements")).hasSize(2);
        assertThat(x.at("/statements/0/type").asText()).isEqualTo("DEDUCTIONS_COMPOSITION");
        assertThat(x.at("/statements/0/text").asText()).isEqualTo("Deductions for 2026-01: EPF RM 440.00; PCB (monthly tax deduction) RM 50.00; Total deductions RM 517.65.");
        assertThat(x.at("/statements/1/text").asText()).isEqualTo("Net pay for 2026-01: Net pay RM 3482.35.");
        for (JsonNode s : x.get("statements")) {
            for (JsonNode e : s.get("evidence")) assertThat(e.get("link").asText()).isEqualTo("/payslips?payslip=" + runId);
        }
        assertThat(x.at("/statements/0/evidence/0/amount").asText()).isEqualTo(slip.at("/deductions/epf").asText());
        assertThat(x.at("/statements/0/evidence/2/amount").asText()).isEqualTo(slip.get("totalDeductions").asText());
        assertThat(x.at("/statements/1/evidence/0/amount").asText()).isEqualTo(slip.get("netPay").asText());
        assertThat(x.get("netPay").asText()).isEqualTo(slip.get("netPay").asText());
        assertThat(x.get("sample").asText()).isEqualTo(fake.acceptedLabel());
        assertThat(x.get("status").asText()).isEqualTo("Paid");

        // What the provider was given: the month, approved types and saved figures with fixed ids. No name, identifier, contact or snapshot.
        String seen = json.writeValueAsString(fake.lastInput);
        assertThat(seen).contains("2026-01").contains("3482.35").contains("earn.basicPayable");
        for (String forbidden : List.of(runId.toString(), acc.employeeAId().toString(), "Test Employee A", "2222", EMPLOYEE_A_IDENTITY, "@example.invalid",
                "Example Sdn Bhd", "employeeNo", "canonical", "snapshot")) {
            assertThat(seen).as("provider input must not contain " + forbidden).doesNotContain(forbidden);
        }
    }

    @Test
    void invalidReferencesUnsupportedClaimsAndProviderFailureAllGiveTheSameSavedBreakdownWithNoPartialOutput() throws Exception {
        paidJanuary();
        UUID runId = OWNER_JDBC.queryForObject("select id from payroll_run", UUID.class);
        String path = "/api/me/payslips/" + runId + "/explanation";
        fake.fail = true;
        JsonNode saved = get(path, employee, 200);                                           // provider down: the saved breakdown
        assertThat(saved.has("statements")).isFalse();
        assertThat(saved.get("sample").asText()).isEqualTo(fake.fallbackLabel());                 // a provider was asked: not the "no AI model called" sample label
        assertThat(saved.get("explanation").asText()).contains("RM 4000.00").contains("RM 517.65").contains("RM 3482.35");
        assertThat(saved.get("netPay").asText()).isEqualTo("3482.35");
        fake.fail = false;
        List<ExplanationProvider.Suggestion> rejected = List.of(
                pick(new ExplanationProvider.Choice("NET_PAY_SUMMARY", List.of("total.net", "total.bonus"))),                     // unknown evidence id
                pick(new ExplanationProvider.Choice("NET_PAY_SUMMARY", List.of("total.net")), new ExplanationProvider.Choice("WHY_IT_CHANGED", List.of("total.net"))),
                pick(new ExplanationProvider.Choice("GROSS_PAY_COMPOSITION", List.of("ded.epf"))),                               // id not approved for the type
                pick(new ExplanationProvider.Choice("NET_PAY_SUMMARY", List.of("total.gross", "total.deductions"))),            // all allowed, but no total.net
                pick(new ExplanationProvider.Choice("NET_PAY_SUMMARY", List.of("total.net")),
                        new ExplanationProvider.Choice("DEDUCTIONS_COMPOSITION", List.of("ded.epf", "ded.pcb"))));               // a valid statement and one missing total.deductions
        for (ExplanationProvider.Suggestion bad : rejected) {
            fake.answer = bad;
            int before = fake.calls.get();
            JsonNode v = get(path, employee, 200);
            assertThat(fake.calls.get()).isEqualTo(before + 1);                                  // it was asked, and refused as a whole
            assertThat(v).isEqualTo(saved);                                                       // byte-for-byte the saved breakdown: no statements, no partial text
        }
        // And the fake being absent from the answer when it is valid again proves the fallback is per request, not sticky.
        fake.answer = pick(new ExplanationProvider.Choice("NET_PAY_SUMMARY", List.of("total.net")));
        assertThat(get(path, employee, 200).get("statements")).hasSize(1);
    }
}
