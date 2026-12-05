package com.portfolio.hrpayroll.payroll.web;

import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.common.ApiExceptions.NotFoundException;
import com.portfolio.hrpayroll.identity.Role;
import com.portfolio.hrpayroll.payroll.PayrollSettingsService;
import com.portfolio.hrpayroll.payroll.run.CanonicalJson;
import com.portfolio.hrpayroll.payroll.run.PayrollRunViews.Totals;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.AmountLine;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.CompanyChangeView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.ComponentView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.EmployeeBreakdownView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.EmployeeLine;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.NetPayChangeView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.OwnPayslipList;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.OwnPayslipSummary;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.OwnPayslipView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.PayslipExplanationView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.RunDetailView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.RunListView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.RunSummary;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * Read-only payroll views (plan sections 5.2 and 7). Admin and Payroll Officer see runs, per-employee breakdowns and the
 * Approved/Paid CSV; an Employee, and the Officer as an employee, sees only their own Paid months. The views read the
 * immutable revisions and normalized rows and never recalculate anything.
 *
 * <p>Masking (D-20, D-75): the Admin sees an employee's full identity number only in the per-employee breakdown, the Officer
 * a masked one, and no list, CSV or Employee view carries the number (the CSV and the Employee view have only the last
 * four digits). An Employee reads only their own result and only once the run is Paid: an unpaid month, another
 * employee's run and an unknown id all return the same neutral "not available" response (AC-VIS-1), and the Employee view
 * omits rule identifiers and calculation intermediates (D-75).
 */
@Service
public class PayrollManagementService {
    static final String NOT_AVAILABLE = "This payslip is not available.";
    /** basic payable .. employer total: the numeric CSV columns after the three identity columns. */
    private static final int NUMERIC_COLUMNS = 14;

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;

    public PayrollManagementService(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    private record RunRow(UUID id, YearMonth month, String status, LocalDate intended, OffsetDateTime submittedAt,
                          OffsetDateTime approvedAt, OffsetDateTime paidAt, OffsetDateTime overdueAt, String blockedReason,
                          UUID displayedRevision, long activeRegister, LocalDate paidOn) {}

    private static final String RUN_SELECT = "select r.id, r.wage_month, r.status, r.intended_payment_date, r.submitted_at, r.approved_at, "
            + "r.paid_at, r.register_overdue_at, r.blocked_reason, coalesce(r.approved_revision_id, r.current_revision_id), "
            + "(select count(*) from wage_register_record w where w.run_id = r.id and w.superseded_at is null), "
            + "(select p.actual_payment_date from payment_record p where p.run_id = r.id) from payroll_run r ";

    private static RunRow runRow(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new RunRow(rs.getObject(1, UUID.class), YearMonth.from(rs.getObject(2, LocalDate.class)), rs.getString(3),
                rs.getObject(4, LocalDate.class), rs.getObject(5, OffsetDateTime.class), rs.getObject(6, OffsetDateTime.class),
                rs.getObject(7, OffsetDateTime.class), rs.getObject(8, OffsetDateTime.class), rs.getString(9),
                rs.getObject(10, UUID.class), rs.getLong(11), rs.getObject(12, LocalDate.class));
    }

    // ---- management views

    @Transactional(readOnly = true)
    public RunListView list() {
        List<RunSummary> out = new ArrayList<>();
        for (RunRow r : jdbc.sql(RUN_SELECT + "order by r.wage_month").query(PayrollManagementService::runRow).list()) {
            out.add(summary(r));
        }
        return new RunListView(out);
    }

    @Transactional(readOnly = true)
    @SuppressWarnings("unchecked")
    public RunDetailView detail(String monthText) {
        RunRow run = run(monthText);
        List<EmployeeLine> lines = new ArrayList<>();
        if (run.displayedRevision() != null) {
            // Employee number and name come from the immutable displayed revision, never from the live employee row.
            Map<UUID, Map<String, Object>> facts = snapshotFacts(run.displayedRevision());
            for (Object[] r : jdbc.sql("select employee_id, status, blocked_reason_code, gross, total_deductions, net_pay, employer_total "
                            + "from payroll_employee_result where revision_id = :v")
                    .param("v", run.displayedRevision())
                    .query((rs, n) -> new Object[] {rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getBigDecimal(4),
                            rs.getBigDecimal(5), rs.getBigDecimal(6), rs.getBigDecimal(7)}).list()) {
                Map<String, Object> f = facts.get((UUID) r[0]);
                lines.add(new EmployeeLine((UUID) r[0], (String) f.get("employeeNo"), (String) f.get("fullName"), (String) r[1], (String) r[2],
                        (BigDecimal) r[3], (BigDecimal) r[4], (BigDecimal) r[5], (BigDecimal) r[6]));
            }
            lines.sort(java.util.Comparator.comparing(EmployeeLine::employeeNo));
        }
        return new RunDetailView(summary(run), lines);
    }

    /**
     * "What changed in this month's company payroll?": both runs exactly as {@link #detail} displays them (approved revision when there is
     * one, else the current one), selected minus comparison. A run with no saved revision makes the result non-comparable, with no figures.
     * A month with no run at all is the existing 404 and a malformed month the existing 400. Read-only.
     */
    @Transactional(readOnly = true)
    public CompanyChangeView companyChange(String selectedMonth, String comparisonMonth) {
        if (selectedMonth.equals(comparisonMonth)) {
            throw new com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException("comparisonMonth", "Choose a different month to compare with.");
        }
        return RunChangeComparison.compare(detail(selectedMonth), detail(comparisonMonth), SAMPLE_LABEL);
    }

    /** The source-facts block of every employee of a revision, from its canonical payload. */
    @SuppressWarnings("unchecked")
    private Map<UUID, Map<String, Object>> snapshotFacts(UUID revisionId) {
        String text = jdbc.sql("select canonical_payload from payroll_revision where id = :v").param("v", revisionId).query(String.class).single();
        Map<String, Object> payload = (Map<String, Object>) CanonicalJson.parse(text);
        Map<UUID, Map<String, Object>> out = new LinkedHashMap<>();
        for (Object o : (List<Object>) ((Map<String, Object>) payload.get("source")).get("employees")) {
            Map<String, Object> e = (Map<String, Object>) o;
            out.put(UUID.fromString((String) e.get("employeeId")), (Map<String, Object>) e.get("facts"));
        }
        return out;
    }

    @Transactional(readOnly = true)
    @SuppressWarnings("unchecked")
    public EmployeeBreakdownView breakdown(String monthText, UUID employeeId, Role viewerRole) {
        RunRow run = run(monthText);
        if (run.displayedRevision() == null) {
            throw new NotFoundException("The run has no calculated revision.");
        }
        Object[] rev = jdbc.sql("select revision_no, canonical_payload from payroll_revision where id = :v").param("v", run.displayedRevision())
                .query((rs, n) -> new Object[] {rs.getInt(1), rs.getString(2)}).single();
        Map<String, Object> payload = (Map<String, Object>) CanonicalJson.parse((String) rev[1]);
        Map<String, Object> result = null;
        for (Object o : (List<Object>) payload.get("results")) {
            Map<String, Object> m = (Map<String, Object>) o;
            if (employeeId.toString().equals(m.get("employeeId"))) result = m;
        }
        if (result == null) {
            throw new NotFoundException("That employee is not in this run.");
        }
        Map<String, Object> facts = snapshotFacts(run.displayedRevision()).get(employeeId);
        // The current-profile identity number is a separate, explicitly current field (D-20): the Admin sees it in full, the
        // Officer masked. It is read from the live employee record and says nothing about what the snapshot printed.
        String liveNumber = jdbc.sql("select identity_number from employee where id = :e").param("e", employeeId).query(String.class)
                .optional().orElse(null);
        String currentIdentity = liveNumber == null ? null : viewerRole == Role.ADMIN ? liveNumber : mask(liveNumber);
        List<ComponentView> components = jdbc.sql("select l.code, l.side, l.amount, l.facts::text from payroll_component_line l "
                        + "join payroll_employee_result r on r.id = l.result_id where r.revision_id = :v and r.employee_id = :e "
                        + "order by l.side, l.code")
                .param("v", run.displayedRevision()).param("e", employeeId)
                .query((rs, n) -> new ComponentView(rs.getString(1), rs.getString(2), rs.getBigDecimal(3), mapper.readTree(rs.getString(4))))
                .list();
        return new EmployeeBreakdownView(run.id(), run.month().toString(), run.status(), (Integer) rev[0], employeeId,
                (String) facts.get("employeeNo"), (String) facts.get("fullName"), (String) facts.get("identitySuffix"), currentIdentity, result,
                components);
    }

    /**
     * The Approved or Paid run's summary as CSV, derived from the approved snapshot: the active wage-register record created at
     * approval (so names, numbers and identity suffixes are the snapshot's, never the live employee row's). One row per
     * employee, then a TOTAL row.
     */
    @Transactional(readOnly = true)
    @SuppressWarnings("unchecked")
    public String csv(String monthText) {
        RunRow run = run(monthText);
        if (!run.status().equals("APPROVED") && !run.status().equals("PAID")) {
            throw new ConflictException("The summary is available once the run is Approved or Paid; this run is " + run.status() + ".");
        }
        String registerText = jdbc.sql("select register_payload from wage_register_record where run_id = :r and superseded_at is null")
                .param("r", run.id()).query(String.class).optional()
                .orElseThrow(() -> new ConflictException("The run has no active wage-register record."));
        Map<String, Object> register = (Map<String, Object>) CanonicalJson.parse(registerText);
        List<Map<String, Object>> employees = new ArrayList<>();
        for (Object o : (List<Object>) register.get("employees")) employees.add((Map<String, Object>) o);
        employees.sort(java.util.Comparator.comparing(e -> (String) e.get("employeeNo")));
        StringBuilder sb = new StringBuilder();
        sb.append("wage_month,employee_no,full_name,identity_suffix,basic_payable,overtime_pay,gross,epf_employee,socso_employee,skbbk_employee,"
                + "eis_employee,pcb,total_deductions,net_pay,epf_employer,socso_employer,eis_employer,employer_total\r\n");
        BigDecimal[] total = new BigDecimal[NUMERIC_COLUMNS];
        java.util.Arrays.fill(total, zero());
        for (Map<String, Object> e : employees) {
            Map<String, Object> d = (Map<String, Object>) e.get("deductions");
            Map<String, Object> c = (Map<String, Object>) e.get("employerContributions");
            String[] v = {(String) e.get("basicPayable"), (String) e.get("overtimePay"), (String) e.get("gross"), (String) d.get("epf"), (String) d.get("socso"),
                    (String) d.get("skbbk"), (String) d.get("eis"), (String) d.get("pcb"), (String) e.get("totalDeductions"), (String) e.get("netPay"),
                    (String) c.get("epf"), (String) c.get("socso"), (String) c.get("eis"), (String) e.get("employerTotal")};
            sb.append(run.month()).append(',').append(text((String) e.get("employeeNo"))).append(',').append(text((String) e.get("fullName")))
                    .append(',').append(e.get("identitySuffix"));
            for (int i = 0; i < NUMERIC_COLUMNS; i++) {
                sb.append(',').append(v[i]);
                total[i] = total[i].add(new BigDecimal(v[i]));
            }
            sb.append("\r\n");
        }
        sb.append(run.month()).append(",TOTAL,,");
        for (int i = 0; i < NUMERIC_COLUMNS; i++) sb.append(',').append(total[i].toPlainString());
        sb.append("\r\n");
        return sb.toString();
    }

    // ---- the Employee's own Paid-only API

    @Transactional(readOnly = true)
    public OwnPayslipList ownPayslips(UUID employeeId) {
        List<OwnPayslipSummary> out = jdbc.sql("select r.id, r.wage_month, p.actual_payment_date, x.gross, x.total_deductions, x.net_pay, d.status "
                        + "from payroll_run r join payment_record p on p.run_id = r.id "
                        + "left join payslip_document d on d.run_id = r.id and d.employee_id = :e "
                        + "join payroll_employee_result x on x.revision_id = r.approved_revision_id and x.employee_id = :e and x.status = 'INCLUDED' "
                        + "where r.status = 'PAID' order by r.wage_month desc")
                .param("e", employeeId)
                .query((rs, n) -> new OwnPayslipSummary(rs.getObject(1, UUID.class), YearMonth.from(rs.getObject(2, LocalDate.class)).toString(),
                        rs.getObject(3, LocalDate.class), rs.getBigDecimal(4), rs.getBigDecimal(5), rs.getBigDecimal(6), rs.getString(7)))
                .list();
        return new OwnPayslipList(out);
    }

    @Transactional(readOnly = true)
    @SuppressWarnings("unchecked")
    public OwnPayslipView ownPayslip(UUID employeeId, UUID runId) {
        Object[] run = jdbc.sql("select r.wage_month, r.approved_revision_id, p.actual_payment_date from payroll_run r "
                        + "join payment_record p on p.run_id = r.id where r.id = :id and r.status = 'PAID'")
                .param("id", runId)
                .query((rs, n) -> new Object[] {YearMonth.from(rs.getObject(1, LocalDate.class)), rs.getObject(2, UUID.class), rs.getObject(3, LocalDate.class)})
                .optional().orElseThrow(() -> new NotFoundException(NOT_AVAILABLE));
        String payloadText = jdbc.sql("select canonical_payload from payroll_revision where id = :v").param("v", run[1]).query(String.class).single();
        Map<String, Object> payload = (Map<String, Object>) CanonicalJson.parse(payloadText);
        Map<String, Object> result = null;
        for (Object o : (List<Object>) payload.get("results")) {
            Map<String, Object> m = (Map<String, Object>) o;
            if (employeeId.toString().equals(m.get("employeeId")) && "INCLUDED".equals(m.get("status"))) result = m;
        }
        if (result == null) {
            throw new NotFoundException(NOT_AVAILABLE); // another employee's run looks exactly like an unknown one
        }
        Map<String, Object> source = (Map<String, Object>) payload.get("source");
        Map<String, Object> facts = null;
        for (Object o : (List<Object>) source.get("employees")) {
            Map<String, Object> m = (Map<String, Object>) o;
            if (employeeId.toString().equals(m.get("employeeId"))) facts = (Map<String, Object>) m.get("facts");
        }
        Map<String, Object> day = (Map<String, Object>) result.get("dayCounts");
        Map<String, Object> basic = (Map<String, Object>) result.get("basicPay");
        Map<String, Object> ot = (Map<String, Object>) result.get("overtime");
        Map<String, Object> totals = (Map<String, Object>) result.get("totals");
        Map<String, Object> days = new LinkedHashMap<>();
        days.put("scheduledNormalWorkingDays", day.get("scheduledNormalWorkingDays"));
        days.put("paidNormalWorkingDays", day.get("paidNormalWorkingDays"));
        days.put("annualLeaveDays", day.get("approvedAnnualLeaveDays"));
        days.put("unpaidWorkingDays", day.get("approvedUnpaidWorkingDays"));
        days.put("prorationEligibleCalendarDays", basic.get("eligibleCalendarDays"));
        days.put("prorationCalendarDaysInMonth", basic.get("calendarDaysInMonth"));
        Map<String, Object> earnings = new LinkedHashMap<>();
        earnings.put("contractualMonthlyRate", basic.get("monthlyBasic"));
        earnings.put("basicPayable", basic.get("basicPayable"));
        earnings.put("overtimeMinutes", ot.get("totalMinutes"));
        earnings.put("overtimePay", ot.get("pay"));
        earnings.put("gross", totals.get("gross"));
        Map<String, Object> employer = new LinkedHashMap<>((Map<String, Object>) totals.get("employerContributions"));
        employer.put("total", totals.get("employerTotal"));
        String employerName = (String) ((Map<String, Object>) source.get("company")).get("employerName");
        return new OwnPayslipView(runId, ((YearMonth) run[0]).toString(), (LocalDate) run[2], employerName, (String) facts.get("employeeNo"),
                (String) facts.get("fullName"), (String) facts.get("identitySuffix"), days, earnings,
                new LinkedHashMap<>((Map<String, Object>) totals.get("employeeDeductions")), (String) totals.get("totalDeductions"),
                (String) totals.get("netPay"), employer);
    }

    static final String SAMPLE_LABEL = "Sample explanation — no AI model called.";
    private static final Map<String, String> EARNING_LABELS = Map.of("basicPayable", "Basic pay payable", "overtimePay", "Overtime pay");
    private static final Map<String, String> DEDUCTION_LABELS = Map.of("epf", "EPF", "socso", "SOCSO", "skbbk", "SKBBK", "eis", "EIS",
            "pcb", "PCB (monthly tax deduction)");

    /**
     * The one guided "Explain my pay" answer for the caller's own Paid month. It reads through {@link #ownPayslip} (same Paid-only rule,
     * same saved approved revision, same neutral 404 for an unpaid, unknown or not-the-caller's run) and keeps only what the explanation
     * needs. Amounts are the saved strings, never recomputed or reformatted; the text is fixed wording, not model output. Read-only.
     */
    @Transactional(readOnly = true)
    public PayslipExplanationView ownPayslipExplanation(UUID employeeId, UUID runId) {
        OwnPayslipView p = ownPayslip(employeeId, runId);
        List<AmountLine> earnings = lines(List.of("basicPayable", "overtimePay"), p.earnings(), EARNING_LABELS);
        List<AmountLine> deductions = lines(List.of("epf", "socso", "skbbk", "eis", "pcb"), p.deductions(), DEDUCTION_LABELS);
        String gross = String.valueOf(p.earnings().get("gross"));
        StringBuilder text = new StringBuilder("For ").append(p.wageMonth()).append(", your saved gross pay is RM ").append(gross)
                .append(", made up of ").append(join(earnings)).append(". Your saved deductions total RM ").append(p.totalDeductions())
                .append(": ").append(join(deductions)).append(". Your saved net pay is RM ").append(p.netPay()).append(".");
        return new PayslipExplanationView(runId, p.wageMonth(), "Paid", text.toString(), earnings, deductions, gross, p.totalDeductions(),
                p.netPay(), SAMPLE_LABEL);
    }

    /**
     * "Why did my net pay change?": the selected Paid month minus a comparison Paid month, both read through {@link #ownPayslip} for the
     * same caller. If either is unknown, unpaid or not the caller's, or the two are the same run, the single neutral 404 is thrown before
     * any figure is built, so nothing partial can leave. Read-only.
     */
    @Transactional(readOnly = true)
    public NetPayChangeView ownNetPayChange(UUID employeeId, UUID selectedRunId, UUID comparisonRunId) {
        if (selectedRunId.equals(comparisonRunId)) throw new NotFoundException(NOT_AVAILABLE);
        OwnPayslipView selected = ownPayslip(employeeId, selectedRunId);
        OwnPayslipView comparison = ownPayslip(employeeId, comparisonRunId);
        return PayslipChangeComparison.compare(selected, comparison, SAMPLE_LABEL);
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

    // ---- internals

    private RunRow run(String monthText) {
        YearMonth month;
        try {
            month = YearMonth.parse(monthText);
        } catch (DateTimeParseException e) {
            throw new com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException("month", "Use the form YYYY-MM.");
        }
        if (month.getYear() != PayrollSettingsService.PAYROLL_YEAR) {
            throw new com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException("month",
                    "Only payroll year " + PayrollSettingsService.PAYROLL_YEAR + " is supported.");
        }
        return jdbc.sql(RUN_SELECT + "where r.wage_month = :m").param("m", month.atDay(1)).query(PayrollManagementService::runRow).optional()
                .orElseThrow(() -> new NotFoundException("There is no payroll run for " + month + "."));
    }

    private RunSummary summary(RunRow r) {
        long included = 0, blocked = 0;
        Totals totals = new Totals(zero(), zero(), zero(), zero());
        Integer revisionNo = null;
        if (r.displayedRevision() != null) {
            revisionNo = jdbc.sql("select revision_no from payroll_revision where id = :v").param("v", r.displayedRevision()).query(Integer.class).single();
            Object[] agg = jdbc.sql("select count(*) filter (where status = 'INCLUDED'), count(*) filter (where status = 'BLOCKED'), "
                            + "coalesce(sum(gross), 0), coalesce(sum(total_deductions), 0), coalesce(sum(net_pay), 0), coalesce(sum(employer_total), 0) "
                            + "from payroll_employee_result where revision_id = :v").param("v", r.displayedRevision())
                    .query((rs, n) -> new Object[] {rs.getLong(1), rs.getLong(2), rs.getBigDecimal(3), rs.getBigDecimal(4), rs.getBigDecimal(5), rs.getBigDecimal(6)})
                    .single();
            included = (Long) agg[0];
            blocked = (Long) agg[1];
            totals = new Totals((BigDecimal) agg[2], (BigDecimal) agg[3], (BigDecimal) agg[4], (BigDecimal) agg[5]);
        }
        return new RunSummary(r.id(), r.month().toString(), r.status(), r.intended(), revisionNo, included, blocked, totals,
                r.submittedAt() == null ? null : r.submittedAt().toInstant(), r.approvedAt() == null ? null : r.approvedAt().toInstant(),
                r.paidAt() == null ? null : r.paidAt().toInstant(), r.paidOn(), r.overdueAt() != null, r.activeRegister() > 0,
                r.blockedReason(), r.status().equals("APPROVED") || r.status().equals("PAID"));
    }

    private static BigDecimal zero() {
        return new BigDecimal("0.00");
    }

    static String mask(String twelveDigits) {
        return twelveDigits == null || twelveDigits.length() < 4 ? "********" : "********" + twelveDigits.substring(twelveDigits.length() - 4);
    }

    /** A CSV text field: quoted, and a leading formula character is neutralized so a spreadsheet cannot execute it. */
    static String text(String s) {
        String v = s == null ? "" : s;
        if (!v.isEmpty() && "=+-@\t\r".indexOf(v.charAt(0)) >= 0) {
            v = "'" + v;
        }
        return "\"" + v.replace("\"", "\"\"") + "\"";
    }

    static byte[] bytes(String csv) {
        return csv.getBytes(StandardCharsets.UTF_8);
    }
}
