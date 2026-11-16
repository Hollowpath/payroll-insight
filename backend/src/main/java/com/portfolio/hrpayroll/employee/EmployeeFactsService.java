package com.portfolio.hrpayroll.employee;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.common.CompanyTime;
import com.portfolio.hrpayroll.common.ApiExceptions.NotFoundException;
import com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException;
import com.portfolio.hrpayroll.employee.Declarations.TaxResidency;
import com.portfolio.hrpayroll.employee.EmployeeFactsRequests.DeclareContributionHistoryRequest;
import com.portfolio.hrpayroll.employee.EmployeeFactsRequests.DeclareJurisdictionRequest;
import com.portfolio.hrpayroll.employee.EmployeeFactsRequests.DeclareTaxProfileRequest;
import com.portfolio.hrpayroll.employee.EmployeeFactsViews.ContributionActView;
import com.portfolio.hrpayroll.employee.EmployeeFactsViews.ContributionEntry;
import com.portfolio.hrpayroll.employee.EmployeeFactsViews.ContributionHistoryView;
import com.portfolio.hrpayroll.employee.EmployeeFactsViews.JurisdictionEntry;
import com.portfolio.hrpayroll.employee.EmployeeFactsViews.JurisdictionView;
import com.portfolio.hrpayroll.employee.EmployeeFactsViews.TaxProfileEntry;
import com.portfolio.hrpayroll.employee.EmployeeFactsViews.TaxProfileView;
import com.portfolio.hrpayroll.leave.HolidayService;
import com.portfolio.hrpayroll.leave.PayrollMonthGuard;
import com.portfolio.hrpayroll.payroll.run.PayrollMonths;
import com.portfolio.hrpayroll.payroll.CompanyJurisdiction;
import com.portfolio.hrpayroll.payroll.ContributionAct;
import com.portfolio.hrpayroll.payroll.TriState;
import java.sql.Date;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Effective-dated work-jurisdiction, tax-profile and Act 4 / Act 800 contribution-history declarations (D-24, D-53,
 * D-55, D-67). Declarations are append-only: a new one applies from its effective date until the next one replaces it.
 * "No declaration in force" is reported as NOT_DECLARED and is never inferred or defaulted. Authorization is enforced
 * by the controller.
 *
 * <p>Locking, in the planned order: the shared calendar advisory lock (jurisdiction only, because it is the
 * calendar-relevant fact), then the employee row {@code FOR UPDATE}, which serializes declarations with salary,
 * classification, leave, overtime and employment-date changes for the same person. Every rule is checked before
 * anything is written and the audit row shares the transaction, so an audit failure rolls the declaration back.
 * Refusing a declaration that would change a frozen payroll month is deferred to the lifecycle step (no payroll run
 * exists yet).
 */
@Service
public class EmployeeFactsService {
    private static final String TARGET = "EMPLOYEE";

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final Clock clock;
    private final CompanyTime companyTime;
    private final PayrollMonthGuard monthGuard;

    public EmployeeFactsService(JdbcClient jdbc, AuditService audit, Clock clock, CompanyTime companyTime,
                                PayrollMonthGuard monthGuard) {
        this.monthGuard = monthGuard;
        this.companyTime = companyTime;
        this.jdbc = jdbc;
        this.audit = audit;
        this.clock = clock;
    }

    private record EmployeeRow(LocalDate joinDate, LocalDate dateOfBirth, String employeeNo) {}

    // ---- reads ---------------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public JurisdictionView jurisdiction(UUID employeeId) {
        requireEmployee(employeeId);
        List<JurisdictionEntry> history = jurisdictionHistory(employeeId);
        JurisdictionEntry current = current(history, JurisdictionEntry::effectiveFrom);
        return new JurisdictionView(employeeId, current == null ? "NOT_DECLARED" : "DECLARED", current, history);
    }

    @Transactional(readOnly = true)
    public TaxProfileView taxProfile(UUID employeeId) {
        requireEmployee(employeeId);
        List<TaxProfileEntry> history = taxHistory(employeeId);
        TaxProfileEntry current = current(history, TaxProfileEntry::effectiveFrom);
        return new TaxProfileView(employeeId, current == null ? "NOT_DECLARED" : "DECLARED", current, history);
    }

    @Transactional(readOnly = true)
    public ContributionHistoryView contributionHistory(UUID employeeId) {
        requireEmployee(employeeId);
        return buildContributions(employeeId);
    }

    // ---- writes --------------------------------------------------------------------------------------------

    @Transactional
    public JurisdictionView declareJurisdiction(UUID employeeId, DeclareJurisdictionRequest r, Actor actor) {
        // 1. shared calendar lock, 2. the employee row (the planned canonical order).
        jdbc.sql("select count(*) from (select pg_advisory_xact_lock_shared(:k)) s")
                .param("k", HolidayService.CALENDAR_LOCK_KEY).query(Long.class).single();
        EmployeeRow e = lockEmployee(employeeId);
        Map<String, String> errors = new LinkedHashMap<>();
        checkEffectiveFrom(r.effectiveFrom(), e, errors);
        String reason = reason(r.reason(), errors);
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }
        requireNoDuplicate("employee_work_jurisdiction", employeeId, r.effectiveFrom(), null);
        // 3. the payroll month guard, after the calendar and employee locks: a locked month refuses the change (D-67).
        monthGuard.assertMonthsOpen(PayrollMonths.from(r.effectiveFrom()), PayrollMonthGuard.Change.JURISDICTION_CHANGE);
        JurisdictionEntry previous = inForceOn(jurisdictionHistory(employeeId), JurisdictionEntry::effectiveFrom,
                r.effectiveFrom());
        insertOrConflict(() -> jdbc.sql("insert into employee_work_jurisdiction (id, employee_id, effective_from, "
                        + "jurisdiction, reason, created_at, created_by) values (:id, :e, :d, :j, :r, :t, :u)")
                .param("id", UUID.randomUUID()).param("e", employeeId).param("d", Date.valueOf(r.effectiveFrom()))
                .param("j", r.jurisdiction().name()).param("r", reason)
                .param("t", Timestamp.from(Instant.now(clock))).param("u", actor.userId(), Types.OTHER).update(),
                r.effectiveFrom());
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("employeeNo", e.employeeNo());
        summary.put("jurisdiction", r.jurisdiction().name());
        summary.put("effectiveFrom", r.effectiveFrom().toString());
        summary.put("reason", reason);
        summary.put("previous", previous == null ? "NOT_DECLARED" : previous.jurisdiction().name());
        audit.record(actor, "EMPLOYEE_JURISDICTION_DECLARED", TARGET, employeeId, summary);
        return jurisdiction(employeeId);
    }

    @Transactional
    public TaxProfileView declareTaxProfile(UUID employeeId, DeclareTaxProfileRequest r, Actor actor) {
        EmployeeRow e = lockEmployee(employeeId);
        Map<String, String> errors = new LinkedHashMap<>();
        checkEffectiveFrom(r.effectiveFrom(), e, errors);
        String reason = reason(r.reason(), errors);
        // Category 1 (single, individual deduction only) contradicts declared dependants and a non-resident status.
        if (r.category1() == TriState.YES && r.dependants() == TriState.YES) {
            errors.put("category1", "Category 1 cannot be combined with declared dependants.");
        }
        if (r.category1() == TriState.YES && r.taxResidency() == TaxResidency.NOT_RESIDENT) {
            errors.put("taxResidency", "Category 1 cannot be combined with a non-resident status.");
        }
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }
        requireNoDuplicate("employee_tax_declaration", employeeId, r.effectiveFrom(), null);
        monthGuard.assertMonthsOpen(PayrollMonths.from(r.effectiveFrom()), PayrollMonthGuard.Change.TAX_DECLARATION_CHANGE);
        TaxProfileEntry previous = inForceOn(taxHistory(employeeId), TaxProfileEntry::effectiveFrom, r.effectiveFrom());
        insertOrConflict(() -> jdbc.sql("insert into employee_tax_declaration (id, employee_id, effective_from, "
                        + "tax_residency, category_1, prior_employer_income, tp1_optional_claims, zakat, disability, "
                        + "dependants, benefits_in_kind, living_accommodation, additional_remuneration, "
                        + "special_tax_regime, reason, created_at, created_by) values (:id, :e, :d, :tr, :c1, :pe, "
                        + ":tp, :z, :di, :dp, :bk, :la, :ar, :st, :r, :t, :u)")
                .param("id", UUID.randomUUID()).param("e", employeeId).param("d", Date.valueOf(r.effectiveFrom()))
                .param("tr", r.taxResidency().name()).param("c1", r.category1().name())
                .param("pe", r.priorEmployerIncome().name()).param("tp", r.tp1OptionalClaims().name())
                .param("z", r.zakat().name()).param("di", r.disability().name()).param("dp", r.dependants().name())
                .param("bk", r.benefitsInKind().name()).param("la", r.livingAccommodation().name())
                .param("ar", r.additionalRemuneration().name()).param("st", r.specialTaxRegime().name())
                .param("r", reason).param("t", Timestamp.from(Instant.now(clock)))
                .param("u", actor.userId(), Types.OTHER).update(), r.effectiveFrom());
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("employeeNo", e.employeeNo());
        summary.put("effectiveFrom", r.effectiveFrom().toString());
        summary.put("taxResidency", r.taxResidency().name());
        summary.put("category1", r.category1().name());
        summary.put("priorEmployerIncome", r.priorEmployerIncome().name());
        summary.put("tp1OptionalClaims", r.tp1OptionalClaims().name());
        summary.put("zakat", r.zakat().name());
        summary.put("disability", r.disability().name());
        summary.put("dependants", r.dependants().name());
        summary.put("benefitsInKind", r.benefitsInKind().name());
        summary.put("livingAccommodation", r.livingAccommodation().name());
        summary.put("additionalRemuneration", r.additionalRemuneration().name());
        summary.put("specialTaxRegime", r.specialTaxRegime().name());
        summary.put("reason", reason);
        summary.put("previouslyDeclared", previous != null);
        audit.record(actor, "EMPLOYEE_TAX_DECLARATION_RECORDED", TARGET, employeeId, summary);
        return taxProfile(employeeId);
    }

    @Transactional
    public ContributionHistoryView declareContributionHistory(UUID employeeId, DeclareContributionHistoryRequest r,
                                                              Actor actor) {
        EmployeeRow e = lockEmployee(employeeId);
        Map<String, String> errors = new LinkedHashMap<>();
        checkEffectiveFrom(r.effectiveFrom(), e, errors);
        String reason = reason(r.reason(), errors);
        boolean noPrior = Boolean.TRUE.equals(r.noPriorContribution());
        LocalDate first = r.firstContributionDate();
        if (noPrior && first != null) {
            errors.put("firstContributionDate", "Leave empty when no prior contribution is declared.");
        } else if (!noPrior && first == null) {
            errors.put("firstContributionDate", "Enter the first contribution date, or declare no prior contribution.");
        } else if (first != null && first.isBefore(e.dateOfBirth())) {
            errors.put("firstContributionDate", "Cannot be before the date of birth.");
        } else if (first != null && first.getYear() > 2100) {
            errors.put("firstContributionDate", "Enter a date no later than 2100.");
        } else if (first != null && first.isAfter(r.effectiveFrom())) {
            errors.put("firstContributionDate", "Cannot be after the effective date (" + r.effectiveFrom() + ").");
        }
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }
        requireNoDuplicate("employee_contribution_history", employeeId, r.effectiveFrom(), r.act());
        monthGuard.assertMonthsOpen(PayrollMonths.from(r.effectiveFrom()), PayrollMonthGuard.Change.CONTRIBUTION_HISTORY_CHANGE);
        insertOrConflict(() -> jdbc.sql("insert into employee_contribution_history (id, employee_id, act, "
                        + "effective_from, first_contribution_date, no_prior_contribution, reason, created_at, "
                        + "created_by) values (:id, :e, :a, :d, :f, :n, :r, :t, :u)")
                .param("id", UUID.randomUUID()).param("e", employeeId).param("a", r.act().name())
                .param("d", Date.valueOf(r.effectiveFrom()))
                .param("f", first == null ? null : Date.valueOf(first), Types.DATE).param("n", noPrior)
                .param("r", reason).param("t", Timestamp.from(Instant.now(clock)))
                .param("u", actor.userId(), Types.OTHER).update(), r.effectiveFrom());
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("employeeNo", e.employeeNo());
        summary.put("act", r.act().name());
        summary.put("effectiveFrom", r.effectiveFrom().toString());
        summary.put("noPriorContribution", noPrior);
        if (first != null) {
            summary.put("firstContributionDate", first.toString());
        }
        summary.put("reason", reason);
        audit.record(actor, "EMPLOYEE_CONTRIBUTION_HISTORY_DECLARED", TARGET, employeeId, summary);
        return buildContributions(employeeId);
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private void requireEmployee(UUID employeeId) {
        Boolean exists = employeeId == null ? Boolean.FALSE : jdbc.sql("select exists (select 1 from employee where id = :id)")
                .param("id", employeeId).query(Boolean.class).single();
        if (!Boolean.TRUE.equals(exists)) {
            throw new NotFoundException("Employee not found.");
        }
    }

    private EmployeeRow lockEmployee(UUID employeeId) {
        if (employeeId == null) {
            throw new NotFoundException("Employee not found.");
        }
        return jdbc.sql("select join_date, date_of_birth, employee_no from employee where id = :id for update")
                .param("id", employeeId)
                .query((rs, n) -> new EmployeeRow(rs.getObject(1, LocalDate.class), rs.getObject(2, LocalDate.class),
                        rs.getString(3)))
                .optional().orElseThrow(() -> new NotFoundException("Employee not found."));
    }

    private static void checkEffectiveFrom(LocalDate date, EmployeeRow e, Map<String, String> errors) {
        if (date.isBefore(e.joinDate())) {
            errors.put("effectiveFrom", "Cannot be before the join date (" + e.joinDate() + ").");
        } else if (date.getYear() > 2100) {
            errors.put("effectiveFrom", "Enter a date no later than 2100.");
        }
    }

    private static String reason(String raw, Map<String, String> errors) {
        String reason = raw == null ? "" : raw.trim();
        if (reason.isEmpty()) {
            errors.put("reason", "A reason is required.");
        } else if (reason.length() > 200) {
            errors.put("reason", "Use at most 200 characters.");
        }
        return reason;
    }

    private void requireNoDuplicate(String table, UUID employeeId, LocalDate date, ContributionAct act) {
        String sql = "select count(*) from " + table + " where employee_id = :e and effective_from = :d"
                + (act == null ? "" : " and act = :a");
        var spec = jdbc.sql(sql).param("e", employeeId).param("d", Date.valueOf(date));
        if (act != null) {
            spec = spec.param("a", act.name());
        }
        if (spec.query(Long.class).single() > 0) {
            throw duplicate(date);
        }
    }

    private static ConflictException duplicate(LocalDate date) {
        return new ConflictException("A declaration already exists effective from " + date
                + ". Declarations are never edited; choose a later effective date.",
                Map.of("effectiveFrom", "Already declared for this date."));
    }

    private void insertOrConflict(Runnable insert, LocalDate date) {
        try {
            insert.run();
        } catch (DataIntegrityViolationException ex) {
            throw duplicate(date);
        }
    }

    /** The entry in force today: the newest one whose effective date is on or before the company's local date. */
    private <T> T current(List<T> newestFirst, Function<T, LocalDate> effectiveFrom) {
        LocalDate today = companyTime.today();
        return newestFirst.stream().filter(x -> !effectiveFrom.apply(x).isAfter(today)).findFirst().orElse(null);
    }

    /** The entry that was in force on the new declaration's effective date, if any (the audit's "previous"). */
    private <T> T inForceOn(List<T> newestFirst, Function<T, LocalDate> effectiveFrom, LocalDate date) {
        return newestFirst.stream().filter(x -> !effectiveFrom.apply(x).isAfter(date)).findFirst().orElse(null);
    }

    private List<JurisdictionEntry> jurisdictionHistory(UUID employeeId) {
        return jdbc.sql("select id, effective_from, jurisdiction, reason, created_at from employee_work_jurisdiction "
                        + "where employee_id = :e order by effective_from desc")
                .param("e", employeeId)
                .query((rs, n) -> new JurisdictionEntry(rs.getObject(1, UUID.class), rs.getObject(2, LocalDate.class),
                        CompanyJurisdiction.valueOf(rs.getString(3)), rs.getString(4), rs.getTimestamp(5).toInstant()))
                .list();
    }

    private List<TaxProfileEntry> taxHistory(UUID employeeId) {
        return jdbc.sql("select id, effective_from, tax_residency, category_1, prior_employer_income, "
                        + "tp1_optional_claims, zakat, disability, dependants, benefits_in_kind, living_accommodation, "
                        + "additional_remuneration, special_tax_regime, reason, created_at "
                        + "from employee_tax_declaration where employee_id = :e order by effective_from desc")
                .param("e", employeeId)
                .query((rs, n) -> new TaxProfileEntry(rs.getObject(1, UUID.class), rs.getObject(2, LocalDate.class),
                        TaxResidency.valueOf(rs.getString(3)), TriState.valueOf(rs.getString(4)),
                        TriState.valueOf(rs.getString(5)), TriState.valueOf(rs.getString(6)),
                        TriState.valueOf(rs.getString(7)), TriState.valueOf(rs.getString(8)),
                        TriState.valueOf(rs.getString(9)), TriState.valueOf(rs.getString(10)),
                        TriState.valueOf(rs.getString(11)), TriState.valueOf(rs.getString(12)),
                        TriState.valueOf(rs.getString(13)), rs.getString(14), rs.getTimestamp(15).toInstant()))
                .list();
    }

    private ContributionHistoryView buildContributions(UUID employeeId) {
        List<ContributionActView> acts = new java.util.ArrayList<>();
        for (ContributionAct act : ContributionAct.values()) {
            List<ContributionEntry> history = jdbc.sql("select id, effective_from, first_contribution_date, "
                            + "no_prior_contribution, reason, created_at from employee_contribution_history "
                            + "where employee_id = :e and act = :a order by effective_from desc")
                    .param("e", employeeId).param("a", act.name())
                    .query((rs, n) -> new ContributionEntry(rs.getObject(1, UUID.class),
                            rs.getObject(2, LocalDate.class), rs.getObject(3, LocalDate.class), rs.getBoolean(4),
                            rs.getString(5), rs.getTimestamp(6).toInstant()))
                    .list();
            ContributionEntry current = current(history, ContributionEntry::effectiveFrom);
            acts.add(new ContributionActView(act, current == null ? "NOT_DECLARED" : "DECLARED", current, history));
        }
        return new ContributionHistoryView(employeeId, acts);
    }
}
