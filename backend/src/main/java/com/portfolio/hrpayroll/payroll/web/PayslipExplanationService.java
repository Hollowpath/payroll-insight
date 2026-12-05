package com.portfolio.hrpayroll.payroll.web;

import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.Choice;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.Evidence;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.Input;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.Suggestion;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.AmountLine;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.EvidenceRef;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.ExplanationStatement;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.OwnPayslipView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.PayslipExplanationView;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * "Explain my pay" for the caller's own Paid payslip. Deliberately not transactional: the saved payslip is read (and the caller authorized)
 * first, in {@link PayrollManagementService#ownPayslip}'s own read-only transaction, and only then is a provider, if one is configured,
 * asked anything, so a provider call never runs inside a database transaction. An unknown, unpaid or not-the-caller's run throws the one
 * neutral 404 before this class can reach the provider.
 *
 * <p>Without a provider the answer is the saved breakdown. With one, its structured choices are validated as a whole; the answer is either
 * the saved breakdown or the saved breakdown plus statements the server rendered from the authorized evidence, never a mix and never
 * provider text. The label is truthful in each case: the sample label when no provider was asked, the provider's accepted label for accepted output, and its fallback label
 * for the saved breakdown after an attempt.
 */
@Service
public class PayslipExplanationService {
    private static final Logger log = LoggerFactory.getLogger(PayslipExplanationService.class);

    static final String GROSS = "GROSS_PAY_COMPOSITION";
    static final String DEDUCTIONS = "DEDUCTIONS_COMPOSITION";
    static final String NET = "NET_PAY_SUMMARY";
    /** The approved statement types, each with the evidence ids it may cite. */
    static final Map<String, List<String>> APPROVED = new LinkedHashMap<>();
    /** The headline figure every statement of a type must cite; other approved ids may only supplement it. */
    static final Map<String, String> HEADLINE = Map.of(GROSS, "total.gross", DEDUCTIONS, "total.deductions", NET, "total.net");
    static final int MAX_STATEMENTS = 3;
    static final int MAX_EVIDENCE_PER_STATEMENT = 8;

    private static final List<String> EARNING_CODES = List.of("basicPayable", "overtimePay");
    private static final Map<String, String> EARNING_LABELS = Map.of("basicPayable", "Basic pay payable", "overtimePay", "Overtime pay");
    private static final List<String> DEDUCTION_CODES = List.of("epf", "socso", "skbbk", "eis", "pcb");
    private static final Map<String, String> DEDUCTION_LABELS = Map.of("epf", "EPF", "socso", "SOCSO", "skbbk", "SKBBK", "eis", "EIS",
            "pcb", "PCB (monthly tax deduction)");
    private static final Map<String, String> LEAD = Map.of(GROSS, "Gross pay for ", DEDUCTIONS, "Deductions for ", NET, "Net pay for ");

    static {
        APPROVED.put(GROSS, List.of("earn.basicPayable", "earn.overtimePay", "total.gross"));
        APPROVED.put(DEDUCTIONS, List.of("ded.epf", "ded.socso", "ded.skbbk", "ded.eis", "ded.pcb", "total.deductions"));
        APPROVED.put(NET, List.of("total.gross", "total.deductions", "total.net"));
    }

    private final PayrollManagementService management;
    private final ObjectProvider<ExplanationProvider> provider;

    public PayslipExplanationService(PayrollManagementService management, ObjectProvider<ExplanationProvider> provider) {
        this.management = management;
        this.provider = provider;
    }

    public PayslipExplanationView explain(UUID employeeId, UUID runId) {
        OwnPayslipView p = management.ownPayslip(employeeId, runId);          // authorizes: the neutral 404 stops here, before any provider
        PayslipExplanationView saved = savedBreakdown(p);
        // The lookup is inside the fallback too (a failure to obtain the provider means no model was asked, so the sample label stays true).
        // The authorized read above is not inside it, so its neutral 404 still propagates.
        ExplanationProvider configured;
        try {
            configured = provider.getIfAvailable();
        } catch (Exception | LinkageError e) {
            log.warn("Explanation provider could not be obtained ({}); using the saved breakdown.", e.getClass().getSimpleName());
            return saved;
        }
        if (configured == null) return saved;
        // From here a provider was asked. Whatever happens, the label says so truthfully: accepted output, or the saved breakdown after an attempt.
        Map<String, Fact> facts = facts(p);
        Suggestion suggestion;
        try {
            suggestion = configured.suggest(input(p, facts));
        } catch (Exception | LinkageError e) {
            log.warn("Explanation provider failed ({}); using the saved breakdown.", describe(e));   // a fixed category only: never a message or any body
            return relabel(saved, configured.fallbackLabel());
        }
        List<ExplanationStatement> statements = render(suggestion, facts, p, runId);
        if (statements == null) {
            log.warn("Explanation provider failed ({}); using the saved breakdown.", "category=" + ExplanationProvider.FailureCategory.REJECTED_EVIDENCE);
            return relabel(saved, configured.fallbackLabel());
        }
        String text = String.join(" ", statements.stream().map(ExplanationStatement::text).toList());
        return new PayslipExplanationView(saved.runId(), saved.wageMonth(), saved.status(), text, saved.earnings(), saved.deductions(), saved.gross(),
                saved.totalDeductions(), saved.netPay(), configured.acceptedLabel(), statements);
    }

    /** "category=X" plus, for a service response, only the validated status, allowlisted error code and request id. Never a message. */
    private static String describe(Throwable e) {
        return e instanceof ExplanationProvider.ProviderException pe
                ? "category=" + pe.category() + (pe.detail() == null ? "" : pe.detail().describe())
                : "category=" + ExplanationProvider.FailureCategory.UNCLASSIFIED;
    }

    private static PayslipExplanationView relabel(PayslipExplanationView v, String label) {
        return new PayslipExplanationView(v.runId(), v.wageMonth(), v.status(), v.explanation(), v.earnings(), v.deductions(), v.gross(),
                v.totalDeductions(), v.netPay(), label);
    }

    // ---- the saved breakdown (the default answer)

    private PayslipExplanationView savedBreakdown(OwnPayslipView p) {
        List<AmountLine> earnings = lines(EARNING_CODES, p.earnings(), EARNING_LABELS);
        List<AmountLine> deductions = lines(DEDUCTION_CODES, p.deductions(), DEDUCTION_LABELS);
        String gross = String.valueOf(p.earnings().get("gross"));
        StringBuilder text = new StringBuilder("For ").append(p.wageMonth()).append(", your saved gross pay is RM ").append(gross)
                .append(", made up of ").append(join(earnings)).append(". Your saved deductions total RM ").append(p.totalDeductions())
                .append(": ").append(join(deductions)).append(". Your saved net pay is RM ").append(p.netPay()).append(".");
        return new PayslipExplanationView(p.runId(), p.wageMonth(), "Paid", text.toString(), earnings, deductions, gross, p.totalDeductions(),
                p.netPay(), PayrollManagementService.SAMPLE_LABEL);
    }

    private static List<AmountLine> lines(List<String> order, Map<String, Object> saved, Map<String, String> labels) {
        List<AmountLine> out = new ArrayList<>();
        for (String code : order) {
            if (saved.get(code) != null) out.add(new AmountLine(code, labels.get(code), String.valueOf(saved.get(code))));
        }
        return out;
    }

    private static String join(List<AmountLine> lines) {
        List<String> parts = new ArrayList<>();
        for (AmountLine l : lines) parts.add(l.label() + " RM " + l.amount());
        return String.join(", ", parts);
    }

    // ---- the minimal projection and the authorized evidence

    /** An authorized saved figure: what the provider sees (id, code, amount) plus the label the server renders. */
    record Fact(String id, String code, String label, String amount) {}

    private static Map<String, Fact> facts(OwnPayslipView p) {
        Map<String, Fact> out = new LinkedHashMap<>();
        for (String c : EARNING_CODES) put(out, "earn." + c, c, EARNING_LABELS.get(c), p.earnings().get(c));
        put(out, "total.gross", "gross", "Gross pay", p.earnings().get("gross"));
        for (String c : DEDUCTION_CODES) put(out, "ded." + c, c, DEDUCTION_LABELS.get(c), p.deductions().get(c));
        put(out, "total.deductions", "totalDeductions", "Total deductions", p.totalDeductions());
        put(out, "total.net", "netPay", "Net pay", p.netPay());
        return out;
    }

    private static void put(Map<String, Fact> out, String id, String code, String label, Object amount) {
        if (amount != null) out.put(id, new Fact(id, code, label, String.valueOf(amount)));
    }

    /** Pay month, approved types and the evidence only: no name, employee or run id, contact detail, identity or raw snapshot. */
    private static Input input(OwnPayslipView p, Map<String, Fact> facts) {
        List<Evidence> evidence = facts.values().stream().map(f -> new Evidence(f.id(), f.code(), f.amount())).toList();
        return new Input(p.wageMonth(), Set.copyOf(APPROVED.keySet()), evidence);
    }

    // ---- validate the structured choice as a whole, then render from the authorized evidence

    /** Null means "not accepted": any unknown type, id not approved for that type, missing headline figure, duplicate, empty or oversize choice rejects everything. */
    private List<ExplanationStatement> render(Suggestion s, Map<String, Fact> facts, OwnPayslipView p, UUID runId) {
        if (s == null || s.choices() == null || s.choices().isEmpty() || s.choices().size() > MAX_STATEMENTS) return null;
        Set<String> seen = new TreeSet<>();
        for (Choice c : s.choices()) {
            if (c == null || c.type() == null || !APPROVED.containsKey(c.type()) || !seen.add(c.type())) return null;
            if (c.evidenceIds() == null || c.evidenceIds().isEmpty() || c.evidenceIds().size() > MAX_EVIDENCE_PER_STATEMENT) return null;
            for (String id : c.evidenceIds()) {
                if (id == null || !APPROVED.get(c.type()).contains(id) || !facts.containsKey(id)) return null;   // unknown or not approved for this type
            }
            if (!c.evidenceIds().contains(HEADLINE.get(c.type()))) return null;                                 // the headline figure is required
        }
        String link = "/payslips?payslip=" + runId;                       // resolved from the authorized run, never from provider output
        List<ExplanationStatement> out = new ArrayList<>();
        for (Choice c : s.choices()) {
            List<EvidenceRef> refs = new ArrayList<>();
            for (String id : APPROVED.get(c.type())) {                    // canonical order; duplicates in the choice collapse
                if (c.evidenceIds().contains(id)) {
                    Fact f = facts.get(id);
                    refs.add(new EvidenceRef(id, f.label(), f.amount(), link));
                }
            }
            List<String> parts = refs.stream().map(r -> r.label() + " RM " + r.amount()).toList();
            out.add(new ExplanationStatement(c.type(), LEAD.get(c.type()) + p.wageMonth() + ": " + String.join("; ", parts) + ".", refs));
        }
        return out;
    }
}
