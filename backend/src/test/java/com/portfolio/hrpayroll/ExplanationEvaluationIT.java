package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.Choice;
import com.portfolio.hrpayroll.payroll.web.PayslipExplanationWorker;
import com.portfolio.hrpayroll.payroll.web.PayslipExplanationWorker.Outcome;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * Evaluates what an employee actually sees: a fake provider picks every approved statement type with every saved figure the payslip has, the real
 * worker and endpoints store and render it, and each statement is checked against the saved payslip (amount, wording, link). Regular payslip,
 * a payslip with approved overtime, and one with approved unpaid leave, on the synthetic January fixtures. Unsafe or invalid selections are
 * deliberately not repeated here: {@link ExplanationProviderIT#aProviderFailureOrAnyRejectedAnswerEndsAsTheSavedBreakdownWithTheFallbackLabel}
 * covers them. No AWS call.
 */
@TestPropertySource(properties = {"hrpayroll.explanation.worker.enabled=true", "hrpayroll.explanation.worker.initial-delay-ms=3600000",
        "hrpayroll.explanation.worker.interval-ms=3600000"})
class ExplanationEvaluationIT extends ExplanationTestBase {
    @TestConfiguration
    static class EvaluationConfig {
        @Bean
        Fake fakeExplanationProvider() {
            return new Fake();
        }
    }

    @Autowired Fake fake;
    @Autowired PayslipExplanationWorker worker;

    @BeforeEach
    void freshFake() {
        fake.reset();
    }

    /** The saved figure behind an evidence id, read from the payslip the employee's own endpoint returns; null when the payslip has none. */
    static JsonNode saved(JsonNode slip, String id) {
        JsonNode n = switch (id) {
            case "total.gross" -> slip.at("/earnings/gross");
            case "total.deductions" -> slip.get("totalDeductions");
            case "total.net" -> slip.get("netPay");
            default -> slip.at((id.startsWith("earn.") ? "/earnings/" : "/deductions/") + id.substring(id.indexOf('.') + 1));
        };
        return n == null || n.isMissingNode() || n.isNull() ? null : n;
    }

    static final List<Choice> ALL = List.of(
            new Choice("GROSS_PAY_COMPOSITION", List.of("earn.basicPayable", "earn.overtimePay", "total.gross")),
            new Choice("DEDUCTIONS_COMPOSITION", List.of("ded.epf", "ded.socso", "ded.skbbk", "ded.eis", "ded.pcb", "total.deductions")),
            new Choice("NET_PAY_SUMMARY", List.of("total.gross", "total.deductions", "total.net")));

    /** Pays January, has the provider pick everything the payslip supports, and checks every statement against the saved payslip. Returns the statements. */
    JsonNode evaluate() throws Exception {
        paidJanuary();
        UUID runId = onlyRun();
        JsonNode slip = get("/api/me/payslips/" + runId, employee, 200);
        List<Choice> picks = new ArrayList<>();
        for (Choice c : ALL) picks.add(new Choice(c.type(), c.evidenceIds().stream().filter(id -> saved(slip, id) != null).toList()));
        fake.answer = new com.portfolio.hrpayroll.payroll.web.ExplanationProvider.Suggestion(picks);
        post(explanationPath(runId), employee, 202);
        assertThat(worker.processDue(Instant.now(), 10)).containsEntry(Outcome.SUCCEEDED, 1).hasSize(1);

        JsonNode view = get(explanationPath(runId), employee, 200);
        assertThat(view.get("jobState").asText()).isEqualTo("SUCCEEDED");
        JsonNode statements = view.get("statements");
        assertThat(statements).hasSize(3);
        for (int i = 0; i < 3; i++) {
            JsonNode s = statements.get(i);
            assertThat(s.get("type").asText()).isEqualTo(ALL.get(i).type());
            assertThat(s.get("evidence")).hasSize(picks.get(i).evidenceIds().size());
            for (int j = 0; j < s.get("evidence").size(); j++) {
                JsonNode e = s.get("evidence").get(j);
                String id = picks.get(i).evidenceIds().get(j);
                assertThat(e.get("id").asText()).isEqualTo(id);
                assertThat(new BigDecimal(e.get("amount").asText())).as(id).isEqualByComparingTo(new BigDecimal(saved(slip, id).asText()));
                assertThat(e.get("link").asText()).as("evidence of " + id + " links to this payslip").isEqualTo("/payslips?payslip=" + runId);
                assertThat(s.get("text").asText()).contains(e.get("label").asText() + " RM " + e.get("amount").asText());
            }
        }
        assertThat(statements.at("/2/evidence").toString()).contains(slip.get("netPay").asText());
        return statements;
    }

    String amountOf(JsonNode statements, String id) {
        for (JsonNode s : statements) for (JsonNode e : s.get("evidence")) if (e.get("id").asText().equals(id)) return e.get("amount").asText();
        return null;
    }

    @Test
    void aRegularPayslipSurfacesBasicPayTotalsAndEveryDeductionAndZeroOvertime() throws Exception {
        JsonNode st = evaluate();
        assertThat(amountOf(st, "earn.basicPayable")).isEqualTo("4000.00");
        assertThat(amountOf(st, "total.gross")).isEqualTo("4000.00");
        assertThat(amountOf(st, "total.deductions")).isEqualTo("517.65");
        assertThat(amountOf(st, "total.net")).isEqualTo("3482.35");
        assertThat(amountOf(st, "ded.epf")).isEqualTo("440.00");
        assertThat(amountOf(st, "earn.overtimePay")).isEqualTo("0.00");                                 // saved as zero, and shown as zero
        assertThat(st.at("/0/text").asText()).isEqualTo("Gross pay for 2026-01: Basic pay payable RM 4000.00; Overtime pay RM 0.00; Gross pay RM 4000.00.");
    }

    @Test
    void aPayslipWithApprovedOvertimeSurfacesTheOvertimePayInTheGrossStatement() throws Exception {
        OWNER_JDBC.update("INSERT INTO overtime_entry (id, employee_id, work_date, minutes, reason, status, month_start, submitted_by, submitted_at, decided_by, "
                + "decided_at, version) VALUES (gen_random_uuid(), ?, '2026-01-12', 120, 'r', 'APPROVED', '2026-01-01', ?, now(), ?, now(), 0)",
                acc.employeeAId(), adminId, adminId);
        JsonNode st = evaluate();
        BigDecimal overtime = new BigDecimal(amountOf(st, "earn.overtimePay"));
        assertThat(overtime).isPositive();
        assertThat(st.at("/0/text").asText()).contains("Overtime pay RM " + overtime.toPlainString());
        assertThat(new BigDecimal(amountOf(st, "earn.basicPayable")).add(overtime)).isEqualByComparingTo(new BigDecimal(amountOf(st, "total.gross")));
        assertThat(new BigDecimal(amountOf(st, "total.gross"))).isGreaterThan(new BigDecimal("4000.00"));
    }

    @Test
    void aPayslipWithApprovedUnpaidLeaveSurfacesTheReducedBasicPayAndTheTotalsThatFollow() throws Exception {
        OWNER_JDBC.update("INSERT INTO leave_request (id, employee_id, leave_type, start_date, end_date, counted_days, reason, status, submitted_by, submitted_at, "
                + "decided_by, decided_at, version) VALUES (gen_random_uuid(), ?, 'UNPAID', '2026-01-13', '2026-01-13', 1, 'r', 'APPROVED', ?, now(), ?, now(), 0)",
                acc.employeeAId(), adminId, adminId);
        JsonNode st = evaluate();
        BigDecimal basic = new BigDecimal(amountOf(st, "earn.basicPayable"));
        assertThat(basic).isLessThan(new BigDecimal("4000.00"));
        assertThat(st.at("/0/text").asText()).contains("Basic pay payable RM " + basic.toPlainString());
        assertThat(new BigDecimal(amountOf(st, "total.gross"))).isEqualByComparingTo(basic);
        assertThat(amountOf(st, "earn.overtimePay")).isEqualTo("0.00");
    }
}
