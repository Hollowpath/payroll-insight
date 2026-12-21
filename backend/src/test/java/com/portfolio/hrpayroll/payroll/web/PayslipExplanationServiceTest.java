package com.portfolio.hrpayroll.payroll.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.Choice;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.Input;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.Suggestion;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.OwnPayslipView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.ExplanationStatement;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.PayslipExplanationView;
import com.portfolio.hrpayroll.payroll.web.PayslipExplanationService.Fact;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** The pure parts of the explanation seam: the saved breakdown, the minimal provider projection, whole-choice validation and server-side rendering. No database, no provider call. */
class PayslipExplanationServiceTest {
    static final UUID RUN = UUID.fromString("11111111-2222-4333-8444-555555555555");
    static final UUID EMP = UUID.fromString("99999999-8888-4777-8666-555555555555");

    /** A synthetic saved payslip carrying identifying values that must never reach a provider. */
    static OwnPayslipView slip() {
        Map<String, Object> earnings = new LinkedHashMap<>();
        earnings.put("basicPayable", "4000.00");
        earnings.put("overtimePay", "0.00");
        earnings.put("gross", "4000.00");
        Map<String, Object> ded = new LinkedHashMap<>();
        ded.put("epf", "440.00");
        ded.put("socso", "19.75");
        ded.put("skbbk", "0.00");
        ded.put("eis", "7.90");
        ded.put("pcb", "50.00");
        return new OwnPayslipView(RUN, "2026-01", LocalDate.parse("2026-01-30"), "Employer Sdn Bhd (synthetic)", "EMP-7777", "Synthetic Person Name", "4321",
                Map.of("scheduledNormalWorkingDays", 22), earnings, ded, "517.65", "3482.35", Map.of("epf", "520.00"));
    }

    final PayrollManagementService management = mock(PayrollManagementService.class);
    final PayslipExplanationService service = new PayslipExplanationService(management, null, null, new tools.jackson.databind.ObjectMapper(), null, null, false);

    static Suggestion pick(Choice... c) { return new Suggestion(List.of(c)); }

    /** The same breakdown with a different label, to compare a fallback with the default answer apart from its label. */
    static PayslipExplanationView withLabel(PayslipExplanationView v, String label) {
        return new PayslipExplanationView(v.runId(), v.wageMonth(), v.status(), v.explanation(), v.earnings(), v.deductions(), v.gross(),
                v.totalDeductions(), v.netPay(), label);
    }

    @Test
    void theDefaultAnswerIsTheSavedBreakdownWithTheSampleLabelAndNoStatements() throws Exception {
        PayslipExplanationView v = service.savedBreakdown(slip());
        assertThat(v.statements()).isNull();
        assertThat(v.jobState()).isNull();
        assertThat(v.sample()).isEqualTo("Sample explanation — no AI model called.");
        assertThat(v.explanation()).isEqualTo("For 2026-01, your saved gross pay is RM 4000.00, made up of Basic pay payable RM 4000.00, Overtime pay RM 0.00. "
                + "Your saved deductions total RM 517.65: EPF RM 440.00, SOCSO RM 19.75, SKBBK RM 0.00, EIS RM 7.90, PCB (monthly tax deduction) RM 50.00. "
                + "Your saved net pay is RM 3482.35.");
        assertThat(new JsonMapper().writeValueAsString(v)).doesNotContain("statements").doesNotContain("jobState");
    }

    @Test
    void acceptedChoicesAreStoredCanonicallyAndRenderedByTheServerFromTheAuthorizedEvidence() {
        Map<String, Fact> facts = PayslipExplanationService.facts(slip());
        List<Choice> valid = service.validate(pick(new Choice("GROSS_PAY_COMPOSITION", List.of("total.gross", "earn.basicPayable", "earn.basicPayable")),
                new Choice("NET_PAY_SUMMARY", List.of("total.net"))), facts);
        assertThat(valid).containsExactly(new Choice("GROSS_PAY_COMPOSITION", List.of("earn.basicPayable", "total.gross")),   // canonical order, duplicate collapsed
                new Choice("NET_PAY_SUMMARY", List.of("total.net")));
        assertThat(service.toJson(valid)).isEqualTo("[{\"type\":\"GROSS_PAY_COMPOSITION\",\"evidenceIds\":[\"earn.basicPayable\",\"total.gross\"]},"
                + "{\"type\":\"NET_PAY_SUMMARY\",\"evidenceIds\":[\"total.net\"]}]");                                    // only types and ids are persisted
        List<ExplanationStatement> out = service.render(valid, facts, slip(), RUN);
        assertThat(out.get(0).text()).isEqualTo("Gross pay for 2026-01: Basic pay payable RM 4000.00; Gross pay RM 4000.00.");
        assertThat(out.get(0).evidence()).extracting("id").containsExactly("earn.basicPayable", "total.gross");
        assertThat(out.get(1).text()).isEqualTo("Net pay for 2026-01: Net pay RM 3482.35.");
        assertThat(out.stream().flatMap(s -> s.evidence().stream())).allMatch(e -> e.link().equals("/payslips?payslip=" + RUN));
    }

    @Test
    void theProviderInputIsOnlyTheMonthApplicableTypesAndEvidenceIdsWithNoFigures() throws Exception {
        OwnPayslipView p = PayslipInsightsTest.slip();
        PayslipExplanationService.Basis basis = new PayslipExplanationService.Basis(p, PayslipExplanationService.facts(p),
                PayslipInsights.build(p, PayslipInsightsTest.detail(), PayslipInsightsTest.previous(), "/payslips?payslip=" + RUN));
        Input input = PayslipExplanationService.input(basis);
        String seen = new JsonMapper().writeValueAsString(input);
        assertThat(seen).contains("2026-03").contains("BASIC_PAY_DERIVATION").contains("earn.basicPayable").contains("MONTH_COMPARISON");
        for (String forbidden : List.of("Synthetic Person Name", "EMP-7777", "4321", RUN.toString(), EMP.toString(), "Employer Sdn Bhd", "employerContributions", "520.00",
                "4000.00", "3584.84", "3483.87", "395.00", "120.00", "544.35", "3040.49", "100.97", "516.13", "210", "8000.00")) {
            assertThat(seen).as("provider input must not contain " + forbidden).doesNotContain(forbidden);
        }
        assertThat(input.evidence()).allMatch(e -> e.amount() == null);                // not one amount, day count or minute is sent
        assertThat(input.statementTypes()).isSubsetOf(PayslipInsights.ORDER).doesNotContain("NET_PAY_SUMMARY");
    }

    @Test
    void insightChoicesAreValidatedAsAWholeAgainstTheTypesThatApplyAndStoredCanonically() {
        OwnPayslipView p = PayslipInsightsTest.slip();
        PayslipExplanationService.Basis basis = new PayslipExplanationService.Basis(p, PayslipExplanationService.facts(p),
                PayslipInsights.build(p, PayslipInsightsTest.detail(), PayslipInsightsTest.previous(), "/x"));
        List<Choice> ok = service.validate(pick(new Choice("MONTH_COMPARISON", List.of("cmp.netChange", "total.net")),
                new Choice("BASIC_PAY_DERIVATION", List.of("earn.basicPayable"))), basis);
        assertThat(ok).containsExactly(new Choice("MONTH_COMPARISON", List.of("total.net", "cmp.netChange")), new Choice("BASIC_PAY_DERIVATION", List.of("earn.basicPayable")));
        List<Suggestion> rejected = java.util.Arrays.asList(
                pick(new Choice("NOT_A_TYPE", List.of("ot.minutes"))),                                           // an unknown type
                pick(new Choice("BASIC_PAY_DERIVATION", List.of("earn.basicPayable", "total.net"))),             // an id that belongs to another type
                pick(new Choice("BASIC_PAY_DERIVATION", List.of("basic.reduction"))),                            // headline missing
                pick(new Choice("NET_PAY_SUMMARY", List.of("total.net"))),                                       // legacy types are not offered any more
                pick(new Choice("MONTH_COMPARISON", List.of("total.net")), new Choice("MONTH_COMPARISON", List.of("total.net"))),
                pick(new Choice("MONTH_COMPARISON", List.of("total.net")), new Choice("MADE_UP", List.of("x"))),
                pick(new Choice("MONTH_COMPARISON", List.of())), new Suggestion(List.of()), null);
        for (Suggestion bad : rejected) assertThat(service.validate(bad, basis)).isNull();
    }

    @Test
    void anIdThatIsInTheTypesCatalogueButNotInThisPayslipsStatementIsRejected() {
        // EIS exempt and no SKBBK: the contribution statement for THIS payslip does not cite ded.eis or ded.skbbk, though the type's catalogue lists both.
        OwnPayslipView p = PayslipInsightsTest.slip("2026-03", "7000.00", "0.00", "7000.00", "770.00", "29.75", "0.00", "0.00", "300.00", "1099.75", "5900.25");
        p.deductions().put("eisExempt", true);
        PayslipInsights.Detail d = new PayslipInsights.Detail(31, 31, 22, 22, 0, 0, 0, 0, new java.math.BigDecimal("7000.00"), 31, new java.math.BigDecimal("7000.00"),
                new java.math.BigDecimal("0.00"), 0, new java.math.BigDecimal("0.00"), List.of(), new java.math.BigDecimal("7000.00"), new java.math.BigDecimal("7000.00"),
                new java.math.BigDecimal("6000.00"), true, null);
        PayslipExplanationService.Basis basis = new PayslipExplanationService.Basis(p, PayslipExplanationService.facts(p), PayslipInsights.build(p, d, null, "/x"));
        List<String> cited = basis.insights().stream().filter(x -> x.type().equals("CONTRIBUTION_BASIS")).findFirst().orElseThrow().evidence().stream()
                .map(PayrollManagementViews.EvidenceRef::id).toList();
        assertThat(cited).doesNotContain("ded.eis", "ded.skbbk");
        assertThat(PayslipInsights.EVIDENCE.get("CONTRIBUTION_BASIS")).contains("ded.eis", "ded.skbbk");
        assertThat(service.validate(pick(new Choice("CONTRIBUTION_BASIS", List.of("wage.epf", "ded.eis"))), basis)).isNull();
        assertThat(service.validate(pick(new Choice("CONTRIBUTION_BASIS", List.of("wage.epf", "ded.skbbk"))), basis)).isNull();
        assertThat(service.validate(pick(new Choice("CONTRIBUTION_BASIS", List.of("wage.epf", "ded.epf"))), basis)).containsExactly(new Choice("CONTRIBUTION_BASIS", List.of("wage.epf", "ded.epf")));
        // A type that does not apply to this payslip (no overtime, no proration) is refused outright.
        assertThat(service.validate(pick(new Choice("OVERTIME_SUMMARY", List.of("ot.minutes"))), basis)).isNull();
        // And the provider is offered exactly the ids the statements cite, nothing the payslip lacks.
        assertThat(PayslipExplanationService.input(basis).evidence()).extracting(ExplanationProvider.Evidence::id).doesNotContain("ded.eis", "ded.skbbk", "ot.minutes");
    }

    @Test
    void theModelsOrderComesFirstAndEveryOtherStatementStillFollows() {
        OwnPayslipView p = PayslipInsightsTest.slip();
        List<ExplanationStatement> all = PayslipInsights.build(p, PayslipInsightsTest.detail(), PayslipInsightsTest.previous(), "/x");
        List<ExplanationStatement> out = PayslipExplanationService.ordered(List.of(new Choice("MONTH_COMPARISON", List.of("total.net"))), all);
        assertThat(out).extracting(ExplanationStatement::type).startsWith("MONTH_COMPARISON").containsExactlyInAnyOrderElementsOf(
                all.stream().map(ExplanationStatement::type).toList());
        assertThat(PayslipExplanationService.isLegacy(List.of(new Choice("NET_PAY_SUMMARY", List.of("total.net"))))).isTrue();
        assertThat(PayslipExplanationService.isLegacy(List.of(new Choice("MONTH_COMPARISON", List.of("total.net"))))).isFalse();
    }

    @Test
    void invalidReferencesAndUnsupportedClaimsAreRejectedAsAWhole() {
        Map<String, Fact> facts = PayslipExplanationService.facts(slip());
        List<Suggestion> rejected = java.util.Arrays.asList(
                pick(new Choice("NET_PAY_SUMMARY", List.of("total.net", "total.bonus"))),                     // unknown evidence id (the valid part must not leak)
                pick(new Choice("GROSS_PAY_COMPOSITION", List.of("ded.epf"))),                                  // a real id, but not approved for this statement type
                pick(new Choice("NET_PAY_SUMMARY", List.of("total.net")), new Choice("WHY_IT_CHANGED", List.of("total.net"))),   // unsupported claim after a valid one
                pick(new Choice("PROMOTION_EXPLAINED", List.of("total.net"))),                                  // unsupported statement type
                pick(new Choice("net_pay_summary", List.of("total.net"))),                                      // types are exact, not case-folded
                pick(new Choice("NET_PAY_SUMMARY", List.of("total.net")), new Choice("NET_PAY_SUMMARY", List.of("total.gross"))),   // duplicate type
                pick(new Choice("GROSS_PAY_COMPOSITION", List.of("earn.basicPayable", "earn.overtimePay"))),                       // no total.gross
                pick(new Choice("DEDUCTIONS_COMPOSITION", List.of("ded.epf", "ded.socso", "ded.skbbk", "ded.eis", "ded.pcb"))),    // no total.deductions
                pick(new Choice("NET_PAY_SUMMARY", List.of("total.gross", "total.deductions"))),                                  // no total.net
                pick(new Choice("DEDUCTIONS_COMPOSITION", List.of("total.deductions", "ded.epf")), new Choice("NET_PAY_SUMMARY", List.of("total.gross"))),
                pick(new Choice("NET_PAY_SUMMARY", List.of("total.net")), new Choice("GROSS_PAY_COMPOSITION", List.of("earn.basicPayable"))),   // one bad statement discards the valid one too
                pick(new Choice("NET_PAY_SUMMARY", List.of())),                                                 // no evidence
                pick(new Choice("NET_PAY_SUMMARY", null)),
                pick(new Choice(null, List.of("total.net"))),
                pick(new Choice("NET_PAY_SUMMARY", java.util.Arrays.asList("total.net", null))),
                pick(new Choice("NET_PAY_SUMMARY", List.of("total.net")), new Choice("GROSS_PAY_COMPOSITION", List.of("total.gross")),
                        new Choice("DEDUCTIONS_COMPOSITION", List.of("total.deductions")), new Choice("NET_PAY_SUMMARY", List.of("total.net"))),   // too many
                new Suggestion(List.of()),
                new Suggestion(null),
                null);
        for (Suggestion bad : rejected) assertThat(service.validate(bad, facts)).isNull();
    }

    @Test
    void aHeadlineFigureWithSupplementaryCitationsIsAccepted() {
        Map<String, Fact> facts = PayslipExplanationService.facts(slip());
        List<Choice> valid = service.validate(pick(new Choice("GROSS_PAY_COMPOSITION", List.of("total.gross")),
                new Choice("DEDUCTIONS_COMPOSITION", List.of("ded.pcb", "total.deductions", "ded.epf")),
                new Choice("NET_PAY_SUMMARY", List.of("total.deductions", "total.net", "total.gross"))), facts);
        assertThat(valid).extracting(Choice::type).containsExactly("GROSS_PAY_COMPOSITION", "DEDUCTIONS_COMPOSITION", "NET_PAY_SUMMARY");
        assertThat(valid.get(1).evidenceIds()).containsExactly("ded.epf", "ded.pcb", "total.deductions");
    }
}
