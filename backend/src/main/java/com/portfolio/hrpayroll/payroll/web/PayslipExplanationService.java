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
import com.portfolio.hrpayroll.common.OperationalClock;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * "Explain my pay" for the caller's own Paid payslip, as an asynchronous, PostgreSQL-backed job. The saved breakdown is always the immediate
 * answer. {@link #request} (the POST) authorizes the caller through {@link PayrollManagementService#ownPayslip} (an unknown, unpaid or
 * not-the-caller's run throws the one neutral 404 before anything is written) and then queues one durable record keyed by run, employee and
 * approved revision; a repeat or concurrent POST finds that record and queues nothing more. {@link #status} (the GET) only reads: it never
 * calls a provider. {@link PayslipExplanationWorker} is the only code that asks a provider.
 *
 * <p>Nothing is queued unless the worker and a provider are both enabled, so the application never accepts a job it cannot process; the state
 * is then {@code UNAVAILABLE} and the answer is the default sample breakdown. A finished record is shown whatever the settings are now.
 *
 * <p>Only validated choices are stored. The wording, amounts and links of an accepted answer are rendered here, from the approved payslip, every
 * time it is read; a provider never writes any of it. The label is truthful in each case: the sample label when no provider was asked, the
 * provider's accepted label for accepted output, and its fallback label for the saved breakdown after an attempt.
 */
@Service
public class PayslipExplanationService {
    private static final Logger log = LoggerFactory.getLogger(PayslipExplanationService.class);

    public static final String UNAVAILABLE = "UNAVAILABLE";
    public static final String NOT_REQUESTED = "NOT_REQUESTED";
    public static final String QUEUED = "QUEUED";
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String FALLBACK = "FALLBACK";

    static final String GROSS = "GROSS_PAY_COMPOSITION";
    static final String DEDUCTIONS = "DEDUCTIONS_COMPOSITION";
    static final String NET = "NET_PAY_SUMMARY";
    /** The approved statement types, each with the evidence ids it may cite. */
    static final Map<String, List<String>> APPROVED = new LinkedHashMap<>();
    /** The headline figure every statement of a type must cite; other approved ids may only supplement it. */
    static final Map<String, String> HEADLINE = Map.of(GROSS, "total.gross", DEDUCTIONS, "total.deductions", NET, "total.net");
    /** The most choices an answer may hold: one per insight type (the three legacy types are never mixed with them). */
    static final int MAX_STATEMENTS = 7;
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
    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final OperationalClock operational;
    private final Clock businessClock;
    private final boolean workerEnabled;

    public PayslipExplanationService(PayrollManagementService management, ObjectProvider<ExplanationProvider> provider, JdbcClient jdbc,
                                     ObjectMapper mapper, OperationalClock operational, Clock businessClock,
                                     @Value("${hrpayroll.explanation.worker.enabled:false}") boolean workerEnabled) {
        this.management = management;
        this.provider = provider;
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.operational = operational;
        this.businessClock = businessClock;
        this.workerEnabled = workerEnabled;
    }

    /** True only when a job could actually be processed: the worker is enabled and a provider bean exists. */
    public boolean available() {
        if (!workerEnabled) return false;
        try {
            return provider.getIfAvailable() != null;
        } catch (Exception | LinkageError e) {
            log.warn("Explanation provider could not be obtained ({}); the feature is unavailable.", e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Everything an answer is built from, all of it read for the caller's OWN Paid payslip after it was authorized: the payslip view, the
     * money facts of the three legacy statements, and the deterministic insights the server wrote from the saved result.
     */
    public record Basis(OwnPayslipView payslip, Map<String, Fact> facts, List<ExplanationStatement> insights, List<String> changes) {
        public Basis(OwnPayslipView payslip, Map<String, Fact> facts, List<ExplanationStatement> insights) {
            this(payslip, facts, insights, List.of());
        }
    }

    /** Authorizes (the neutral 404 stops here) and gathers the basis: the caller's payslip, its saved result and the previous Paid month. */
    public Basis basis(UUID employeeId, UUID runId) {
        PayrollManagementService.OwnPayslipEvidence ev = management.ownPayslipEvidence(employeeId, runId);
        OwnPayslipView p = ev.view();
        PayslipInsights.PreviousMonth previous = null;
        try {
            String prevRun = management.ownPayslips(employeeId).payslips().stream()
                    .filter(s -> s.wageMonth().compareTo(p.wageMonth()) < 0)
                    .max(java.util.Comparator.comparing(s -> s.wageMonth()))
                    .map(s -> s.runId().toString()).orElse(null);
            if (prevRun != null) {
                PayrollManagementService.OwnPayslipEvidence pe = management.ownPayslipEvidence(employeeId, UUID.fromString(prevRun));
                previous = new PayslipInsights.PreviousMonth(pe.view(), PayslipInsights.Detail.of(pe.result()));
            }
        } catch (RuntimeException e) {
            log.warn("The previous Paid month could not be read for the comparison ({}); it is left out.", e.getClass().getSimpleName());
        }
        PayslipInsights.Detail detail = PayslipInsights.Detail.of(ev.result());
        List<ExplanationStatement> insights = PayslipInsights.build(p, detail, previous, "/payslips?payslip=" + runId);
        return new Basis(p, facts(p), insights, PayslipInsights.changes(p, detail, previous));
    }

    /** GET: the saved breakdown plus the job's state and, once finished, its persisted result. Reads only; never calls a provider. */
    public PayslipExplanationView status(UUID employeeId, UUID runId) {
        Basis b = basis(employeeId, runId);
        return view(b, runId, employeeId).withChanges(b.changes());
    }

    /**
     * POST: authorize, then queue at most one record for this run, employee and approved revision. Idempotent and safe under concurrent
     * duplicates (the unique key and {@code on conflict do nothing}). Independent of the payslip PDF: it works while the document is pending.
     */
    public PayslipExplanationView request(UUID employeeId, UUID runId) {
        Basis b = basis(employeeId, runId);                                   // authorizes before anything is written
        OwnPayslipView p = b.payslip();
        if (!available()) return savedBreakdown(p).withInsights(b.insights()).withJobState(UNAVAILABLE).withChanges(b.changes());
        jdbc.sql("insert into payslip_explanation (id, run_id, employee_id, approved_revision_id, status, attempts, next_attempt_at, created_at) "
                        + "select gen_random_uuid(), r.id, :e, r.approved_revision_id, 'QUEUED', 0, :due, :t from payroll_run r "
                        + "where r.id = :r and r.status = 'PAID' on conflict (run_id, employee_id, approved_revision_id) do nothing")
                .param("e", employeeId).param("r", runId).param("due", Timestamp.from(Instant.now(operational.clock())))
                .param("t", Timestamp.from(Instant.now(businessClock))).update();
        return view(b, runId, employeeId).withChanges(b.changes());
    }

    private record Row(String status, String choices, String label) {}

    private PayslipExplanationView view(Basis b, UUID runId, UUID employeeId) {
        OwnPayslipView p = b.payslip();
        PayslipExplanationView saved = savedBreakdown(p).withInsights(b.insights());
        Optional<Row> row = jdbc.sql("select e.status, e.result_choices::text, e.result_label from payslip_explanation e "
                        + "join payroll_run r on r.id = e.run_id and r.approved_revision_id = e.approved_revision_id "
                        + "where e.run_id = :r and e.employee_id = :e")
                .param("r", runId).param("e", employeeId)
                .query((rs, n) -> new Row(rs.getString(1), rs.getString(2), rs.getString(3))).optional();
        if (row.isEmpty()) return saved.withJobState(available() ? NOT_REQUESTED : UNAVAILABLE);
        Row r = row.get();
        if (QUEUED.equals(r.status())) return saved.withJobState(available() ? QUEUED : UNAVAILABLE);   // a queued job nobody can process is not "in progress"
        if (SUCCEEDED.equals(r.status())) {
            List<Choice> choices = readChoices(r.choices());
            if (choices != null && isLegacy(choices)) {
                // A result stored before the insights existed renders exactly as it did then; the insights are shown beside it, never merged in.
                List<ExplanationStatement> statements = storedStatements(r.choices(), p, runId);
                if (statements != null) {
                    String text = String.join(" ", statements.stream().map(ExplanationStatement::text).toList());
                    return new PayslipExplanationView(saved.runId(), saved.wageMonth(), saved.status(), text, saved.earnings(), saved.deductions(),
                            saved.gross(), saved.totalDeductions(), saved.netPay(), r.label(), statements, SUCCEEDED, saved.insights());
                }
            } else if (choices != null) {
                List<Choice> valid = validate(new Suggestion(choices), b);
                if (valid != null) {
                    return new PayslipExplanationView(saved.runId(), saved.wageMonth(), saved.status(), saved.explanation(), saved.earnings(),
                            saved.deductions(), saved.gross(), saved.totalDeductions(), saved.netPay(), r.label(), null, SUCCEEDED, ordered(valid, b.insights()));
                }
            }
            log.warn("A stored explanation no longer validates; showing the saved breakdown.");
        }
        return relabel(saved, r.label()).withInsights(b.insights()).withJobState(FALLBACK);
    }

    private List<Choice> readChoices(String json) {
        try {
            return mapper.readValue(json, new TypeReference<List<Choice>>() {});
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** True for a result made of the three statement types that existed before the insights (the two sets are disjoint, and never mixed). */
    static boolean isLegacy(List<Choice> choices) {
        return !choices.isEmpty() && choices.stream().allMatch(c -> c != null && c.type() != null && APPROVED.containsKey(c.type()));
    }

    /** The statements the model prioritised come first, in its order; every other available statement follows in the default order. */
    static List<ExplanationStatement> ordered(List<Choice> chosen, List<ExplanationStatement> available) {
        List<ExplanationStatement> out = new ArrayList<>();
        for (Choice c : chosen) available.stream().filter(s -> s.type().equals(c.type())).findFirst().ifPresent(out::add);
        for (ExplanationStatement s : available) if (!out.contains(s)) out.add(s);
        return out;
    }

    /** Null when the stored choices are unreadable or no longer valid: the caller then shows the saved breakdown, never a partial answer. */
    private List<ExplanationStatement> storedStatements(String json, OwnPayslipView p, UUID runId) {
        try {
            List<Choice> choices = mapper.readValue(json, new TypeReference<List<Choice>>() {});
            Map<String, Fact> facts = facts(p);
            List<Choice> valid = validate(new Suggestion(choices), facts);
            return valid == null ? null : render(valid, facts, p, runId);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The validated choices as the JSON the record stores: approved types and approved evidence ids only. */
    String toJson(List<Choice> choices) {
        return mapper.writeValueAsString(choices);
    }

    /** "category=X" plus, for a service response, only the validated status, allowlisted error code and request id. Never a message. */
    static String describe(Throwable e) {
        return e instanceof ExplanationProvider.ProviderException pe
                ? "category=" + pe.category() + (pe.detail() == null ? "" : pe.detail().describe())
                : "category=" + ExplanationProvider.FailureCategory.UNCLASSIFIED;
    }

    static PayslipExplanationView relabel(PayslipExplanationView v, String label) {
        return new PayslipExplanationView(v.runId(), v.wageMonth(), v.status(), v.explanation(), v.earnings(), v.deductions(), v.gross(),
                v.totalDeductions(), v.netPay(), label).withInsights(v.insights());
    }

    // ---- the saved breakdown (the default answer)

    PayslipExplanationView savedBreakdown(OwnPayslipView p) {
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

    static Map<String, Fact> facts(OwnPayslipView p) {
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

    /**
     * What a provider is shown: the pay month, the statement types that apply to THIS payslip, and the fixed evidence ids each may cite, with
     * NO amounts, day counts or minutes at all. A provider only prioritises which of the server-written statements comes first, so it has no
     * need of any figure; the saved results never leave this server for it. No name, employee or run id, contact detail or identity either.
     */
    static Input input(Basis b) {
        Map<String, Evidence> ids = new LinkedHashMap<>();
        Set<String> types = new TreeSet<>();
        for (ExplanationStatement s : b.insights()) {
            types.add(s.type());
            for (EvidenceRef e : s.evidence()) ids.putIfAbsent(e.id(), new Evidence(e.id(), s.type(), null));
        }
        return new Input(b.payslip().wageMonth(), Set.copyOf(types), List.copyOf(ids.values()));
    }

    /**
     * Validates a provider's choice of insight statements as a whole. Null means "not accepted": an unknown type, a type that does not apply to
     * this payslip, a duplicate, an empty or oversize choice, an evidence id not approved for its type or a missing headline rejects everything.
     * Otherwise the choices in canonical form (evidence ids in approved order): the only thing stored.
     */
    List<Choice> validate(Suggestion s, Basis b) {
        if (s == null || s.choices() == null || s.choices().isEmpty() || s.choices().size() > MAX_STATEMENTS) return null;
        // What each applicable type may cite is what its statement ACTUALLY cites for this payslip (a type's catalogue lists ids that a given
        // payslip does not have, such as the SKBBK or the unpaid-days figure), in the statement's own order.
        Map<String, List<String>> applicable = new LinkedHashMap<>();
        for (ExplanationStatement st : b.insights()) applicable.put(st.type(), st.evidence().stream().map(EvidenceRef::id).toList());
        Set<String> seen = new TreeSet<>();
        List<Choice> out = new ArrayList<>();
        for (Choice c : s.choices()) {
            if (c == null || c.type() == null || !applicable.containsKey(c.type()) || !seen.add(c.type())) return null;
            List<String> approved = applicable.get(c.type());
            if ( c.evidenceIds() == null || c.evidenceIds().isEmpty() || c.evidenceIds().size() > MAX_EVIDENCE_PER_STATEMENT) return null;
            for (String id : c.evidenceIds()) if (id == null || !approved.contains(id)) return null;
            if (!c.evidenceIds().contains(PayslipInsights.EVIDENCE.get(c.type()).get(0))) return null;           // the headline is required
            out.add(new Choice(c.type(), approved.stream().filter(c.evidenceIds()::contains).toList()));
        }
        return out;
    }

    // ---- validate the structured choice as a whole, then render from the authorized evidence

    /**
     * Null means "not accepted": any unknown type, id not approved for that type, missing headline figure, duplicate, empty or oversize choice
     * rejects everything. Otherwise the choices in canonical form (evidence ids in approved order, duplicates collapsed): the only thing stored.
     */
    List<Choice> validate(Suggestion s, Map<String, Fact> facts) {
        if (s == null || s.choices() == null || s.choices().isEmpty() || s.choices().size() > MAX_STATEMENTS) return null;
        Set<String> seen = new TreeSet<>();
        List<Choice> out = new ArrayList<>();
        for (Choice c : s.choices()) {
            if (c == null || c.type() == null || !APPROVED.containsKey(c.type()) || !seen.add(c.type())) return null;
            if (c.evidenceIds() == null || c.evidenceIds().isEmpty() || c.evidenceIds().size() > MAX_EVIDENCE_PER_STATEMENT) return null;
            for (String id : c.evidenceIds()) {
                if (id == null || !APPROVED.get(c.type()).contains(id) || !facts.containsKey(id)) return null;   // unknown or not approved for this type
            }
            if (!c.evidenceIds().contains(HEADLINE.get(c.type()))) return null;                                 // the headline figure is required
            out.add(new Choice(c.type(), APPROVED.get(c.type()).stream().filter(c.evidenceIds()::contains).toList()));
        }
        return out;
    }

    /** Renders already validated choices from the authorized evidence: the wording, amounts and links are the server's. */
    List<ExplanationStatement> render(List<Choice> choices, Map<String, Fact> facts, OwnPayslipView p, UUID runId) {
        String link = "/payslips?payslip=" + runId;                       // resolved from the authorized run, never from provider output
        List<ExplanationStatement> out = new ArrayList<>();
        for (Choice c : choices) {
            List<EvidenceRef> refs = new ArrayList<>();
            for (String id : c.evidenceIds()) {
                Fact f = facts.get(id);
                refs.add(new EvidenceRef(id, f.label(), f.amount(), link));
            }
            List<String> parts = refs.stream().map(r -> r.label() + " RM " + r.amount()).toList();
            out.add(new ExplanationStatement(c.type(), LEAD.get(c.type()) + p.wageMonth() + ": " + String.join("; ", parts) + ".", refs));
        }
        return out;
    }
}
