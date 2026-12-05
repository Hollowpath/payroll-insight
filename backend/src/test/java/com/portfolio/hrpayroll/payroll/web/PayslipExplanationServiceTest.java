package com.portfolio.hrpayroll.payroll.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.portfolio.hrpayroll.common.ApiExceptions.NotFoundException;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.Choice;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.Input;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.ProviderException;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.Suggestion;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.OwnPayslipView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.PayslipExplanationView;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import tools.jackson.databind.json.JsonMapper;

/** The explanation seam with an in-process fake provider: accepted output, invalid references, unsupported claims, failure, and authorization first. */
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

    /** A controllable in-process provider that records every call. */
    static class Fake implements ExplanationProvider {
        final AtomicInteger calls = new AtomicInteger();
        Input lastInput;
        Suggestion answer;
        Exception failure;

        @Override
        public Suggestion suggest(Input input) throws ProviderException {
            calls.incrementAndGet();
            lastInput = input;
            if (failure instanceof ProviderException pe) throw pe;
            if (failure instanceof RuntimeException re) throw re;
            return answer;
        }
    }

    final Fake fake = new Fake();
    final PayrollManagementService management = mock(PayrollManagementService.class);

    PayslipExplanationService service(ExplanationProvider provider) {
        DefaultListableBeanFactory f = new DefaultListableBeanFactory();
        if (provider != null) f.registerSingleton("provider", provider);
        when(management.ownPayslip(any(), any())).thenReturn(slip());
        return new PayslipExplanationService(management, f.getBeanProvider(ExplanationProvider.class));
    }

    static Suggestion pick(Choice... c) { return new Suggestion(List.of(c)); }

    /** The same breakdown with a different label, to compare a fallback with the default answer apart from its label. */
    static PayslipExplanationView withLabel(PayslipExplanationView v, String label) {
        return new PayslipExplanationView(v.runId(), v.wageMonth(), v.status(), v.explanation(), v.earnings(), v.deductions(), v.gross(),
                v.totalDeductions(), v.netPay(), label);
    }

    static final String FALLBACK = "Saved breakdown — a provider was asked but its answer was not used.";

    @Test
    void withoutAProviderTheAnswerIsTheSavedBreakdownAndHasNoStatements() throws Exception {
        PayslipExplanationView v = service(null).explain(EMP, RUN);
        assertThat(v.statements()).isNull();
        assertThat(v.sample()).isEqualTo("Sample explanation — no AI model called.");
        assertThat(v.explanation()).isEqualTo("For 2026-01, your saved gross pay is RM 4000.00, made up of Basic pay payable RM 4000.00, Overtime pay RM 0.00. "
                + "Your saved deductions total RM 517.65: EPF RM 440.00, SOCSO RM 19.75, SKBBK RM 0.00, EIS RM 7.90, PCB (monthly tax deduction) RM 50.00. "
                + "Your saved net pay is RM 3482.35.");
        assertThat(new JsonMapper().writeValueAsString(v)).doesNotContain("statements");      // the default JSON shape is unchanged
    }

    @Test
    void acceptedChoicesAreRenderedByTheServerFromTheAuthorizedEvidence() {
        fake.answer = pick(new Choice("GROSS_PAY_COMPOSITION", List.of("total.gross", "earn.basicPayable", "earn.basicPayable")),
                new Choice("NET_PAY_SUMMARY", List.of("total.net")));
        PayslipExplanationView v = service(fake).explain(EMP, RUN);
        assertThat(fake.calls).hasValue(1);
        assertThat(v.statements()).hasSize(2);
        var gross = v.statements().get(0);
        assertThat(gross.type()).isEqualTo("GROSS_PAY_COMPOSITION");
        assertThat(gross.text()).isEqualTo("Gross pay for 2026-01: Basic pay payable RM 4000.00; Gross pay RM 4000.00.");   // canonical order, duplicate collapsed
        assertThat(gross.evidence()).extracting("id").containsExactly("earn.basicPayable", "total.gross");
        assertThat(v.statements().get(1).text()).isEqualTo("Net pay for 2026-01: Net pay RM 3482.35.");
        // Links and amounts are the server's, resolved from the authorized run and saved figures, not anything the provider supplied.
        assertThat(v.statements().stream().flatMap(s -> s.evidence().stream())).allMatch(e -> e.link().equals("/payslips?payslip=" + RUN));
        assertThat(v.explanation()).isEqualTo(gross.text() + " " + v.statements().get(1).text());
        assertThat(v.netPay()).isEqualTo("3482.35");
        assertThat(v.sample()).isEqualTo(fake.acceptedLabel()).doesNotContain("no AI model called");    // accepted output is not labelled a sample
    }

    @Test
    void theProviderSeesOnlyTheMonthApprovedTypesAndEvidence() throws Exception {
        fake.answer = pick(new Choice("NET_PAY_SUMMARY", List.of("total.net")));
        service(fake).explain(EMP, RUN);
        String seen = new JsonMapper().writeValueAsString(fake.lastInput);
        assertThat(seen).contains("2026-01").contains("4000.00").contains("3482.35").contains("earn.basicPayable").contains("ded.pcb").contains("NET_PAY_SUMMARY");
        for (String forbidden : List.of("Synthetic Person Name", "EMP-7777", "4321", RUN.toString(), EMP.toString(), "Employer Sdn Bhd", "employerContributions", "520.00",
                "scheduledNormalWorkingDays")) {
            assertThat(seen).as("provider input must not contain " + forbidden).doesNotContain(forbidden);
        }
        assertThat(fake.lastInput.evidence()).hasSize(10);                                       // 2 earnings + gross + 5 deductions + total deductions + net
    }

    @Test
    void invalidReferencesAndUnsupportedClaimsFallBackToTheSavedBreakdownWithNoPartialOutput() {
        PayslipExplanationView saved = service(null).explain(EMP, RUN);
        List<Suggestion> rejected = java.util.Arrays.asList(
                pick(new Choice("NET_PAY_SUMMARY", List.of("total.net", "total.bonus"))),                     // unknown evidence id (the valid part must not leak)
                pick(new Choice("GROSS_PAY_COMPOSITION", List.of("ded.epf"))),                                  // a real id, but not approved for this statement type
                pick(new Choice("NET_PAY_SUMMARY", List.of("total.net")), new Choice("WHY_IT_CHANGED", List.of("total.net"))),   // unsupported claim after a valid one
                pick(new Choice("PROMOTION_EXPLAINED", List.of("total.net"))),                                  // unsupported statement type
                pick(new Choice("net_pay_summary", List.of("total.net"))),                                      // types are exact, not case-folded
                pick(new Choice("NET_PAY_SUMMARY", List.of("total.net")), new Choice("NET_PAY_SUMMARY", List.of("total.gross"))),   // duplicate type
                // Every id is allowed for the type, but the type's headline figure is not cited.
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
        for (Suggestion bad : rejected) {
            Fake f = new Fake();
            f.answer = bad;
            PayslipExplanationView v = service(f).explain(EMP, RUN);
            assertThat(f.calls).hasValue(1);
            assertThat(withLabel(v, saved.sample())).isEqualTo(saved);                                          // exactly the saved breakdown...
            assertThat(v.sample()).isEqualTo(FALLBACK);                                                         // ...labelled as a fallback after an attempt
            assertThat(v.statements()).isNull();
        }
    }

    @Test
    void aProviderFailureOfAnyKindFallsBackToTheSavedBreakdown() {
        PayslipExplanationView saved = service(null).explain(EMP, RUN);
        for (Exception failure : List.<Exception>of(new ProviderException("down"), new IllegalStateException("boom"), new UnsupportedOperationException())) {
            Fake f = new Fake();
            f.failure = failure;
            f.answer = pick(new Choice("NET_PAY_SUMMARY", List.of("total.net")));       // would be valid, but the call failed: nothing from it is used
            PayslipExplanationView v = service(f).explain(EMP, RUN);
            assertThat(withLabel(v, saved.sample())).isEqualTo(saved);
            assertThat(v.sample()).isEqualTo(FALLBACK);
            assertThat(f.calls).hasValue(1);
        }
    }

    @Test
    void aHeadlineFigureWithSupplementaryCitationsIsAccepted() {
        fake.answer = pick(new Choice("GROSS_PAY_COMPOSITION", List.of("total.gross")), new Choice("DEDUCTIONS_COMPOSITION", List.of("ded.pcb", "total.deductions", "ded.epf")),
                new Choice("NET_PAY_SUMMARY", List.of("total.deductions", "total.net", "total.gross")));
        PayslipExplanationView v = service(fake).explain(EMP, RUN);
        assertThat(v.statements()).extracting("type").containsExactly("GROSS_PAY_COMPOSITION", "DEDUCTIONS_COMPOSITION", "NET_PAY_SUMMARY");
        assertThat(v.statements().get(1).evidence()).extracting("id").containsExactly("ded.epf", "ded.pcb", "total.deductions");
    }

    @Test
    void aFailedProviderLookupFallsBackToTheSavedBreakdownAndDefaultJsonIsUnchanged() throws Exception {
        PayslipExplanationView saved = service(null).explain(EMP, RUN);
        for (RuntimeException failure : List.of(new org.springframework.beans.factory.BeanCreationException("provider", "cannot be created"),
                new IllegalStateException("lookup broke"))) {
            @SuppressWarnings("unchecked")
            org.springframework.beans.factory.ObjectProvider<ExplanationProvider> broken = mock(org.springframework.beans.factory.ObjectProvider.class);
            when(broken.getIfAvailable()).thenThrow(failure);
            when(management.ownPayslip(any(), any())).thenReturn(slip());
            PayslipExplanationView v = new PayslipExplanationService(management, broken).explain(EMP, RUN);
            assertThat(v).isEqualTo(saved);
            assertThat(v.statements()).isNull();
            assertThat(new JsonMapper().writeValueAsString(v)).isEqualTo(new JsonMapper().writeValueAsString(saved)).doesNotContain("statements");
        }
    }

    @Test
    void theAuthorizedReadStaysOutsideTheFallbackSoItsNeutral404StillPropagatesEvenWhenLookupWouldFail() {
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<ExplanationProvider> broken = mock(org.springframework.beans.factory.ObjectProvider.class);
        when(broken.getIfAvailable()).thenThrow(new IllegalStateException("lookup broke"));
        when(management.ownPayslip(any(), any())).thenThrow(new NotFoundException("This payslip is not available."));
        org.junit.jupiter.api.Assertions.assertThrows(NotFoundException.class, () -> new PayslipExplanationService(management, broken).explain(EMP, RUN));
        org.mockito.Mockito.verify(broken, org.mockito.Mockito.never()).getIfAvailable();        // not even looked up for an unauthorized payslip
    }

    @Test
    void anUnauthorizedPayslipNeverInvokesTheProvider() {
        fake.answer = pick(new Choice("NET_PAY_SUMMARY", List.of("total.net")));
        PayslipExplanationService s = service(fake);
        when(management.ownPayslip(any(), any())).thenThrow(new NotFoundException("This payslip is not available."));   // missing, unpaid or another caller's
        org.junit.jupiter.api.Assertions.assertThrows(NotFoundException.class, () -> s.explain(EMP, RUN));
        assertThat(fake.calls).hasValue(0);
    }
}
