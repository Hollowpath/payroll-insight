package com.portfolio.hrpayroll.payroll.run;

import com.portfolio.hrpayroll.common.CompanyTime;
import com.portfolio.hrpayroll.payroll.PayrollSettingsService;
import com.portfolio.hrpayroll.payroll.run.PayrollLifecycleViews.Check;
import com.portfolio.hrpayroll.payroll.run.PayrollLifecycleViews.ReadinessView;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Readiness evaluation for one wage month (plan section 4 step 1, D-24, D-26, D-52, D-53, D-55, D-59, D-66-D-68, D-71, D-81,
 * D-85, D-86). Read-only: it reports every check with its outcome and the employees a failure concerns, and submission
 * requires all of them. It is evaluated inside the submit transaction after the locks, so the answer cannot change
 * between the check and the transition.
 *
 * <p>Checks: company settings; the 2026 forfeiture-policy declaration (and that it says the company does not apply the
 * forfeiture); a D-60-complete calendar for the company jurisdiction with no unclassified holiday; every earlier month
 * Paid; a run with a current revision; per employee a declared work jurisdiction matching the company's, a declared
 * classification and an INCLUDED result (an unsupported employee blocks the month, identified, never zeroed); no pending
 * leave or overtime request; every D-62 entitlement of the month scheduled; both declarations for the current revision; a
 * fresh source fingerprint; and the D-85/D-86 time rule.
 */
@Service
public class PayrollReadinessService {
    private final JdbcClient jdbc;
    private final CompanyTime time;
    private final PayrollRunService runs;

    public PayrollReadinessService(JdbcClient jdbc, CompanyTime time, PayrollRunService runs) {
        this.jdbc = jdbc;
        this.time = time;
        this.runs = runs;
    }

    private record RunRow(UUID id, String status, UUID currentRevisionId, String fingerprint) {}

    @Transactional(readOnly = true)
    public ReadinessView evaluate(YearMonth month) {
        Instant now = time.now();
        List<Check> checks = new ArrayList<>();
        String company = jdbc.sql("select work_jurisdiction from company_payroll_settings where id = 1").query(String.class)
                .optional().orElse(null);
        checks.add(new Check("SETTINGS", company != null, company != null ? "Company settings are recorded."
                : "The company payroll settings (employer name and jurisdiction) are not recorded.", List.of()));
        checks.add(forfeiture());
        checks.add(calendar(company));
        checks.add(priorMonths(month));

        Optional<RunRow> run = jdbc.sql("select r.id, r.status, r.current_revision_id, v.source_fingerprint from payroll_run r "
                        + "left join payroll_revision v on v.id = r.current_revision_id where r.wage_month = :m")
                .param("m", month.atDay(1))
                .query((rs, n) -> new RunRow(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class), rs.getString(4)))
                .optional();
        boolean hasRevision = run.isPresent() && run.get().currentRevisionId() != null;
        checks.add(new Check("RUN", run.isPresent() && hasRevision && !run.get().status().equals("BLOCKED_UNSUPPORTED"),
                run.isEmpty() ? "There is no run for " + month + "."
                        : !hasRevision ? "The run has no calculated revision."
                        : run.get().status().equals("BLOCKED_UNSUPPORTED") ? MissedWindowService.remediationMessage(month)
                        : "The run is " + run.get().status() + " with a current revision.", List.of()));

        List<UUID> employees = jdbc.sql(PayrollRunService.EMPLOYEES_SQL).param("f", month.atDay(1)).param("l", month.atEndOfMonth())
                .query((rs, n) -> rs.getObject(1, UUID.class)).list();
        LocalDate asOf = month.atEndOfMonth();
        List<UUID> noJurisdiction = new ArrayList<>(), wrongJurisdiction = new ArrayList<>(), noClassification = new ArrayList<>();
        for (UUID e : employees) {
            Optional<String> j = jdbc.sql("select jurisdiction from employee_work_jurisdiction where employee_id = :e and effective_from <= :d "
                    + "order by effective_from desc limit 1").param("e", e).param("d", asOf).query(String.class).optional();
            if (j.isEmpty()) noJurisdiction.add(e);
            else if (company == null || !j.get().equals(company)) wrongJurisdiction.add(e);
            if (jdbc.sql("select count(*) from employee_classification where employee_id = :e and effective_from <= :d")
                    .param("e", e).param("d", asOf).query(Long.class).single() == 0) {
                noClassification.add(e);
            }
        }
        checks.add(new Check("EMPLOYEE_JURISDICTION", noJurisdiction.isEmpty() && wrongJurisdiction.isEmpty(),
                noJurisdiction.isEmpty() && wrongJurisdiction.isEmpty() ? "Every employee's work jurisdiction matches the company's."
                        : "Employees without a declared work jurisdiction (" + noJurisdiction.size() + ") or with one that differs from the company's ("
                        + wrongJurisdiction.size() + ") block readiness (D-67).",
                merge(noJurisdiction, wrongJurisdiction)));
        checks.add(new Check("EMPLOYEE_CLASSIFICATION", noClassification.isEmpty(),
                noClassification.isEmpty() ? "Every employee has a declared classification."
                        : "Employees without a declared occupational classification block readiness.", noClassification));

        List<UUID> notIncluded = new ArrayList<>();
        if (hasRevision) {
            notIncluded.addAll(jdbc.sql("select employee_id from payroll_employee_result where revision_id = :v and status <> 'INCLUDED' "
                    + "order by employee_id").param("v", run.get().currentRevisionId()).query((rs, n) -> rs.getObject(1, UUID.class)).list());
            Set<UUID> have = new HashSet<>(jdbc.sql("select employee_id from payroll_employee_result where revision_id = :v")
                    .param("v", run.get().currentRevisionId()).query((rs, n) -> rs.getObject(1, UUID.class)).list());
            for (UUID e : employees) {
                if (!have.contains(e)) notIncluded.add(e); // employed now but absent from the calculated revision: stale
            }
        }
        checks.add(new Check("EMPLOYEE_CALCULATED", hasRevision && notIncluded.isEmpty(),
                !hasRevision ? "There is no calculated revision." : notIncluded.isEmpty() ? "Every employee has an included result."
                        : notIncluded.size() + " employee(s) are blocked or missing from the current revision (D-52); their reasons are in the revision.",
                notIncluded));

        long pendingLeave = jdbc.sql("select count(*) from leave_request where status = 'PENDING' and start_date <= :l and end_date >= :f")
                .param("f", month.atDay(1)).param("l", month.atEndOfMonth()).query(Long.class).single();
        long pendingOvertime = jdbc.sql("select count(*) from overtime_entry where status = 'PENDING' and month_start = :f")
                .param("f", month.atDay(1)).query(Long.class).single();
        checks.add(new Check("PENDING_REQUESTS", pendingLeave + pendingOvertime == 0,
                pendingLeave + pendingOvertime == 0 ? "No leave or overtime request is pending for the month."
                        : pendingLeave + " pending leave and " + pendingOvertime + " pending overtime request(s) must be decided first.", List.of()));
        long entitled = jdbc.sql("select count(*) from employee_substitute_holiday where status = 'ENTITLED' and origin_month_start = :f")
                .param("f", month.atDay(1)).query(Long.class).single();
        checks.add(new Check("SUBSTITUTES_SCHEDULED", entitled == 0,
                entitled == 0 ? "Every substitute-day entitlement of the month is scheduled."
                        : entitled + " substitute-day entitlement(s) of the month are not yet scheduled (D-66).", List.of()));

        boolean monthEnd = false, wageItems = false;
        if (hasRevision) {
            monthEnd = declared(run.get().id(), run.get().currentRevisionId(), "MONTH_END_INPUTS");
            wageItems = declared(run.get().id(), run.get().currentRevisionId(), "UNSUPPORTED_WAGE_ITEMS");
        }
        checks.add(new Check("DECLARATION_MONTH_END_INPUTS", monthEnd, monthEnd
                ? "The Payroll Officer declared the month-end inputs for the current revision."
                : "The Payroll Officer has not declared the month-end inputs for the current revision (D-85).", List.of()));
        checks.add(new Check("DECLARATION_UNSUPPORTED_WAGE_ITEMS", wageItems, wageItems
                ? "The Admin declared that no unsupported wage item applies for the current revision."
                : "The Admin has not declared the unsupported wage items for the current revision (D-71).", List.of()));

        boolean fresh = false;
        String freshMessage = "There is no revision to compare.";
        if (hasRevision && run.get().fingerprint() != null) {
            try {
                String now2 = runs.currentSourceFingerprint(month.toString());
                fresh = now2.equals(run.get().fingerprint());
                freshMessage = fresh ? "The inputs are unchanged since the current revision was calculated."
                        : "An input changed since the current revision was calculated: recalculate (stale revision).";
            } catch (com.portfolio.hrpayroll.common.ApiExceptions.ConflictException e) {
                freshMessage = "The inputs cannot be fingerprinted: " + e.getMessage();
            }
        }
        checks.add(new Check("FRESH_FINGERPRINT", fresh, freshMessage, List.of()));

        Set<LocalDate> holidays = new TreeSet<>(jdbc.sql("select holiday_date from holiday where holiday_date between :f and :l")
                .param("f", month.atDay(1)).param("l", month.atEndOfMonth()).query((rs, n) -> rs.getObject(1, LocalDate.class)).list());
        Optional<Instant> opens = PayrollCutoff.submissionOpensAt(month, holidays);
        Instant closes = PayrollCutoff.windowClosesAt(month);
        boolean timeOk = PayrollCutoff.submissionAllowed(month, holidays, now);
        checks.add(new Check("SUBMISSION_TIME", timeOk, timeOk ? "Submission is open (at or after 18:00 on the final scheduled working day, inside the wage month)."
                : opens.isEmpty() ? "The month has no scheduled working day."
                : !PayrollCutoff.windowOpen(month, now) ? "The payment window for " + month + " has closed (D-84)."
                : "Submission opens at 18:00 Asia/Kuala_Lumpur on " + PayrollCutoff.finalScheduledWorkingDay(month, holidays).orElseThrow()
                        + " (D-85, D-86).", List.of()));

        boolean ready = checks.stream().allMatch(Check::ok);
        return new ReadinessView(month.toString(), ready, run.map(RunRow::status).orElse("NO_RUN"), opens.orElse(null), closes,
                PayrollCutoff.registerDeadline(month), checks);
    }

    private Check forfeiture() {
        Optional<Boolean> applies = jdbc.sql("select applies from company_forfeiture_policy where policy_year = :y")
                .param("y", PayrollSettingsService.PAYROLL_YEAR).query(Boolean.class).optional();
        if (applies.isEmpty()) {
            return new Check("FORFEITURE_POLICY", false, "The 2026 holiday-pay forfeiture declaration (D-68) is not recorded.", List.of());
        }
        return new Check("FORFEITURE_POLICY", !applies.get(), applies.get()
                ? "The company applies the section 60D(2) forfeiture: unsupported (D-68)."
                : "The company declared that it does not apply the section 60D(2) forfeiture.", List.of());
    }

    private Check calendar(String company) {
        Optional<Object[]> year = jdbc.sql("select status, completion_rules_version, jurisdiction from holiday_calendar_year where calendar_year = :y")
                .param("y", PayrollSettingsService.PAYROLL_YEAR)
                .query((rs, n) -> new Object[] {rs.getString(1), rs.getObject(2, Integer.class), rs.getString(3)}).optional();
        long unclassified = jdbc.sql("select count(*) from holiday where holiday_type = 'UNCLASSIFIED' and holiday_date between :f and :l")
                .param("f", LocalDate.of(PayrollSettingsService.PAYROLL_YEAR, 1, 1)).param("l", LocalDate.of(PayrollSettingsService.PAYROLL_YEAR, 12, 31))
                .query(Long.class).single();
        boolean complete = year.isPresent() && "COMPLETE".equals(year.get()[0]) && year.get()[1] != null
                && company != null && company.equals(year.get()[2]);
        boolean ok = complete && unclassified == 0;
        return new Check("CALENDAR", ok, ok ? "The 2026 calendar is complete under the D-60 rules for the company jurisdiction."
                : !complete ? "The 2026 holiday calendar is not complete under the D-60 rules for the company jurisdiction."
                : unclassified + " holiday(s) are unclassified (D-60).", List.of());
    }

    private Check priorMonths(YearMonth month) {
        List<String> problems = new ArrayList<>();
        for (int m = 1; m < month.getMonthValue(); m++) {
            YearMonth p = YearMonth.of(month.getYear(), m);
            String status = jdbc.sql("select status from payroll_run where wage_month = :m").param("m", p.atDay(1))
                    .query(String.class).optional().orElse("NO_RUN");
            if (!status.equals("PAID")) {
                problems.add(p + " is " + status);
            }
        }
        return new Check("PRIOR_MONTHS_PAID", problems.isEmpty(), problems.isEmpty() ? "Every earlier month is Paid."
                : "Every earlier month must be Paid first (D-81): " + String.join(", ", problems) + ".", List.of());
    }

    private boolean declared(UUID runId, UUID revisionId, String kind) {
        return jdbc.sql("select count(*) from payroll_month_declaration where run_id = :r and revision_id = :v and kind = :k")
                .param("r", runId).param("v", revisionId).param("k", kind).query(Long.class).single() > 0;
    }

    private static List<UUID> merge(List<UUID> a, List<UUID> b) {
        List<UUID> out = new ArrayList<>(a);
        out.addAll(b);
        return out;
    }
}
