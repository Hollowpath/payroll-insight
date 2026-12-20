package com.portfolio.hrpayroll.payroll.web;

import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.Choice;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.Suggestion;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.ExplanationStatement;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.OwnPayslipView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.PayslipExplanationView;
import com.portfolio.hrpayroll.payroll.web.PayslipExplanationService.Fact;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Test-only: asks the provider once, in-process, and evaluates the answer with the LEGACY statement types (the three composition statements,
 * which still validate and render for results stored before the insights existed), returning the view a finished record would show. It exists
 * to test the provider TRANSPORT (timeouts, reply shape and size, failure classification); what the worker now offers a provider (the insight
 * types, with no amounts) is covered by {@code PayslipExplanationServiceTest}, {@code PayslipInsightsTest} and the explanation integration tests. Production never does this on a request;
 * it exists so the provider-seam tests (Bedrock, Mantle) can keep asserting provider behaviour end to end without a database. The persisted,
 * leased flow is covered by the integration tests.
 */
final class SyncExplainer {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(SyncExplainer.class);
    private final PayrollManagementService management;
    private final ObjectProvider<ExplanationProvider> provider;
    private final PayslipExplanationService service;

    SyncExplainer(PayrollManagementService management, ObjectProvider<ExplanationProvider> provider) {
        this.management = management;
        this.provider = provider;
        this.service = new PayslipExplanationService(management, provider, null, new tools.jackson.databind.ObjectMapper(), null, null, true);
    }

    PayslipExplanationView explain(UUID employeeId, UUID runId) {
        OwnPayslipView p = management.ownPayslip(employeeId, runId);
        PayslipExplanationView saved = service.savedBreakdown(p);
        ExplanationProvider configured;
        try {
            configured = provider.getIfAvailable();
        } catch (Exception | LinkageError e) {
            return saved;
        }
        if (configured == null) return saved;
        Map<String, Fact> facts = PayslipExplanationService.facts(p);
        Suggestion suggestion;
        try {
            suggestion = configured.suggest(legacyInput(p, facts));
        } catch (Exception | LinkageError e) {
            log.warn("Explanation provider failed ({}); using the saved breakdown.", PayslipExplanationService.describe(e));   // same message the worker logs
            return PayslipExplanationService.relabel(saved, configured.fallbackLabel());
        }
        List<Choice> valid = service.validate(suggestion, facts);
        if (valid == null) {
            log.warn("Explanation provider failed ({}); using the saved breakdown.", "category=" + ExplanationProvider.FailureCategory.REJECTED_EVIDENCE);
            return PayslipExplanationService.relabel(saved, configured.fallbackLabel());
        }
        List<ExplanationStatement> statements = service.render(valid, facts, p, runId);
        String text = String.join(" ", statements.stream().map(ExplanationStatement::text).toList());
        return new PayslipExplanationView(saved.runId(), saved.wageMonth(), saved.status(), text, saved.earnings(), saved.deductions(), saved.gross(),
                saved.totalDeductions(), saved.netPay(), configured.acceptedLabel(), statements, null);
    }

    /** The provider input as it was before the insights: the three composition types and the nine saved totals. */
    static ExplanationProvider.Input legacyInput(OwnPayslipView p, Map<String, Fact> facts) {
        return new ExplanationProvider.Input(p.wageMonth(), java.util.Set.copyOf(PayslipExplanationService.APPROVED.keySet()),
                facts.values().stream().map(f -> new ExplanationProvider.Evidence(f.id(), f.code(), f.amount())).toList());
    }
}
