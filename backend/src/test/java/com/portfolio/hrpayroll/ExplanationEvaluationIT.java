package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Evaluates what an employee actually sees: the server-written insights, with no provider involved, are checked against the saved payslip (amount, wording, link). Regular payslip,
 * a payslip with approved overtime, and one with approved unpaid leave, on the synthetic January fixtures. Unsafe or invalid selections are
 * deliberately not repeated here: {@link ExplanationProviderIT#aProviderFailureOrAnyRejectedAnswerEndsAsTheSavedBreakdownWithTheFallbackLabel}
 * covers them. No AWS call.
 */
class ExplanationEvaluationIT extends ExplanationTestBase {
    static final List<String> TYPES = List.of("DAYS_SUMMARY", "BASIC_PAY_DERIVATION", "OVERTIME_SUMMARY", "CONTRIBUTION_BASIS", "PCB_CONTEXT", "DEDUCTION_GLOSSARY");

    /** Pays January and returns the insights the employee sees with no AI model involved (the non-AI path), after checking each cited figure against the saved payslip. */
    JsonNode insights() throws Exception {
        paidJanuary();
        UUID runId = onlyRun();
        JsonNode view = get(explanationPath(runId), employee, 200);
        assertThat(view.get("jobState").asText()).isIn("NOT_REQUESTED", "UNAVAILABLE");
        assertThat(view.get("sample").asText()).isEqualTo("Sample explanation — no AI model called.");
        JsonNode slip = get("/api/me/payslips/" + runId, employee, 200);
        JsonNode insights = view.get("insights");
        assertThat(insights).isNotEmpty();
        for (JsonNode s : insights) {
            assertThat(TYPES).contains(s.get("type").asText());                                          // the first month has no comparison
            for (JsonNode e : s.get("evidence")) {
                assertThat(e.get("link").asText()).isEqualTo("/payslips?payslip=" + runId);
                String id = e.get("id").asText();
                String unit = e.get("unit").asText();
                if (id.startsWith("days.")) assertThat(unit).isEqualTo("DAYS");
                else if (id.equals("ot.minutes")) assertThat(unit).isEqualTo("MINUTES");
                else if (id.equals("ot.entries")) assertThat(unit).isEqualTo("COUNT");
                else assertThat(unit).isEqualTo("MYR");
                if (id.startsWith("ded.")) assertThat(new BigDecimal(e.get("amount").asText())).as(id).isEqualByComparingTo(new BigDecimal(slip.at("/deductions/" + id.substring(4)).asText()));
                if (id.startsWith("earn.")) assertThat(new BigDecimal(e.get("amount").asText())).as(id).isEqualByComparingTo(new BigDecimal(slip.at("/earnings/" + id.substring(5)).asText()));
            }
            assertThat(s.get("text").asText().toLowerCase()).doesNotContain("because", "due to", "caused", "as a result");
        }
        return insights;
    }

    JsonNode of(JsonNode insights, String type) {
        for (JsonNode s : insights) if (s.get("type").asText().equals(type)) return s;
        return null;
    }

    @Test
    void aRegularPayslipExplainsWhatTheTotalsDoNotAndStatesNothingAboutOvertimeOrProration() throws Exception {
        JsonNode in = insights();
        assertThat(of(in, "BASIC_PAY_DERIVATION")).isNull();                                            // a full month: nothing to derive
        assertThat(of(in, "OVERTIME_SUMMARY")).isNull();                                                // no overtime: nothing to say
        assertThat(of(in, "CONTRIBUTION_BASIS").get("text").asText()).contains("EPF (RM 440.00) was calculated on an EPF wage of RM 4000.00");
        assertThat(of(in, "DAYS_SUMMARY")).isNull();                                                    // an ordinary month: nothing to explain about days
        assertThat(of(in, "DEDUCTION_GLOSSARY")).isNotNull();
    }

    @Test
    void aPayslipWithApprovedOvertimeStatesTheMinutesAndTheOvertimePayThatThoseMinutesCompute() throws Exception {
        OWNER_JDBC.update("INSERT INTO overtime_entry (id, employee_id, work_date, minutes, reason, status, month_start, submitted_by, submitted_at, decided_by, "
                + "decided_at, version) VALUES (gen_random_uuid(), ?, '2026-01-12', 120, 'r', 'APPROVED', '2026-01-01', ?, now(), ?, now(), 0)",
                acc.employeeAId(), adminId, adminId);
        JsonNode ot = of(insights(), "OVERTIME_SUMMARY");
        assertThat(ot).isNotNull();
        assertThat(ot.get("text").asText()).contains("120 minutes (2 hours)").contains("1 entry");
        BigDecimal pay = null;
        for (JsonNode e : ot.get("evidence")) {
            if (e.get("id").asText().equals("ot.minutes")) assertThat(e.get("amount").asText()).isEqualTo("120");
            if (e.get("id").asText().equals("earn.overtimePay")) pay = new BigDecimal(e.get("amount").asText());
        }
        assertThat(pay).isPositive();
        assertThat(ot.get("text").asText()).contains("RM " + pay.toPlainString());
        // 4000.00 x 1.5 x 2 hours / (26 x 8): the calculator's own definition, rounded up once to the sen.
        assertThat(pay).isEqualByComparingTo(new BigDecimal("400000").multiply(BigDecimal.valueOf(3)).multiply(BigDecimal.valueOf(120))
                .divide(BigDecimal.valueOf(24960), 0, java.math.RoundingMode.CEILING).movePointLeft(2));
    }

    @Test
    void aPayslipWithApprovedUnpaidLeaveShowsTheProrationArithmeticAndTheUnpaidDay() throws Exception {
        OWNER_JDBC.update("INSERT INTO leave_request (id, employee_id, leave_type, start_date, end_date, counted_days, reason, status, submitted_by, submitted_at, "
                + "decided_by, decided_at, version) VALUES (gen_random_uuid(), ?, 'UNPAID', '2026-01-13', '2026-01-13', 1, 'r', 'APPROVED', ?, now(), ?, now(), 0)",
                acc.employeeAId(), adminId, adminId);
        JsonNode in = insights();
        JsonNode basic = of(in, "BASIC_PAY_DERIVATION");
        assertThat(basic).isNotNull();
        assertThat(basic.get("text").asText()).contains("RM 4000.00 × 30 ÷ 31 = RM 3870.97").contains("RM 129.03 less").contains("1 approved unpaid working day");
        assertThat(of(in, "DAYS_SUMMARY").get("text").asText()).contains("1 was an approved unpaid working day");
    }
}
