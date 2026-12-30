package com.portfolio.hrpayroll.payroll.run;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.common.ApiExceptions.NotFoundException;
import com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException;
import com.portfolio.hrpayroll.leave.HolidayService;
import com.portfolio.hrpayroll.payroll.PayrollSettingsService;
import com.portfolio.hrpayroll.payroll.run.CanonicalJson.Amount;
import com.portfolio.hrpayroll.payroll.run.PayrollRunViews.ComparisonView;
import com.portfolio.hrpayroll.payroll.run.PayrollRunViews.EmployeeComparison;
import com.portfolio.hrpayroll.payroll.run.PayrollRunViews.FieldChange;
import com.portfolio.hrpayroll.payroll.run.PayrollRunViews.RevisionView;
import com.portfolio.hrpayroll.payroll.run.PayrollRunViews.RevisionsView;
import com.portfolio.hrpayroll.payroll.run.PayrollRunViews.RunActionView;
import com.portfolio.hrpayroll.payroll.run.PayrollRunViews.RunView;
import com.portfolio.hrpayroll.payroll.run.PayrollRunViews.Totals;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthCalculator;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.YearToDate;
import com.portfolio.hrpayroll.payroll.source.PayrollSourceReader;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryRuleCatalog;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryRules;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Draft payroll runs and their immutable calculation revisions (Step 9). It prepares a Draft run, calculates or
 * recalculates it into a new revision (the previous one is marked superseded, never edited), lists revisions and
 * compares two. There is no lifecycle here: submit, approve, send-back, reopen, payment, declarations, the month guard
 * and the 18:00 cutoff are Step 10.
 *
 * <p>Locks follow the canonical order (plan 5.1): the shared calendar advisory lock, the settings row {@code FOR SHARE},
 * the included employee rows {@code FOR UPDATE} in ascending id, then the run row {@code FOR UPDATE}. The payroll month
 * advisory lock is taken through the real month guard in Step 10; until then no source writer can be blocked by a
 * Draft, which is why a Draft is always recalculable.
 *
 * <p>A calculation reads the immutable approved revision of each earlier month's Paid run for PCB's Y, K and X; an
 * earlier month that is not Paid refuses the calculation, and an employee with no included result in a month they were
 * employed is BLOCKED, never given zeros.
 */
@Service
public class PayrollRunService {
    public static final int CALCULATION_VERSION = 1;
    public static final int CANONICAL_SCHEMA_VERSION = 1;
    private static final int YEAR = PayrollSettingsService.PAYROLL_YEAR;

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final Clock clock;
    private final PayrollSourceReader reader;
    private final PayrollEvidenceReader evidence;
    private final StatutoryRuleCatalog catalog;
    private final IdempotencyService idempotency;
    private final MissedWindowService missedWindow;

    public PayrollRunService(JdbcClient jdbc, AuditService audit, Clock clock, PayrollSourceReader reader,
                             PayrollEvidenceReader evidence, StatutoryRuleCatalog catalog, IdempotencyService idempotency,
                             MissedWindowService missedWindow) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.clock = clock;
        this.reader = reader;
        this.evidence = evidence;
        this.catalog = catalog;
        this.idempotency = idempotency;
        this.missedWindow = missedWindow;
    }

    // ---- prepare

    @Transactional
    public RunActionView prepare(String monthText, LocalDate intendedPaymentDate, UUID actorUserId, Actor actor, String idempotencyKey) {
        YearMonth month = month(monthText);
        String key = IdempotencyService.validKey(idempotencyKey);
        if (intendedPaymentDate == null) {
            throw new ValidationFailedException("intendedPaymentDate", "An intended payment date is required (D-56).");
        }
        if (!YearMonth.from(intendedPaymentDate).equals(month)) {
            throw new ValidationFailedException("intendedPaymentDate",
                    "The intended payment date must fall within the wage month " + month + " (D-56).");
        }
        missedWindow.check(List.of(month)); // its own committed transaction, before this one takes any lock
        lockCommon();
        PayrollLocks.lockMonths(jdbc, List.of(month));
        if (!PayrollCutoff.windowOpen(month, Instant.now(clock))) {
            throw new ConflictException(MissedWindowService.remediationMessage(month));
        }
        String scope = "PAYROLL_PREPARE:" + month;
        String requestHash = IdempotencyService.hash("PREPARE|" + month + "|" + intendedPaymentDate);
        if (key != null) {
            Optional<IdempotencyService.Stored> replay = idempotency.replay(actorUserId, scope, key, requestHash);
            if (replay.isPresent()) {
                return idempotency.read(replay.get(), RunActionView.class);
            }
        }
        if (jdbc.sql("select count(*) from payroll_run where wage_month = :m").param("m", month.atDay(1)).query(Long.class).single() > 0) {
            throw new ConflictException("A payroll run already exists for " + month + ".");
        }
        priorRevisions(month); // every earlier month must be Paid
        UUID id = UUID.randomUUID();
        try {
            jdbc.sql("insert into payroll_run (id, wage_month, status, intended_payment_date, created_by, created_at, version) "
                            + "values (:id, :m, 'DRAFT', :d, :u, :t, 0)")
                    .param("id", id).param("m", month.atDay(1)).param("d", intendedPaymentDate).param("u", actorUserId)
                    .param("t", Timestamp.from(Instant.now(clock))).update();
        } catch (DataIntegrityViolationException e) {
            throw new ConflictException("A payroll run already exists for " + month + ".");
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("wageMonth", month.toString());
        summary.put("intendedPaymentDate", intendedPaymentDate.toString());
        PayrollLocks.event(jdbc, Instant.now(clock), id, "PREPARED", null, "DRAFT", actorUserId, null, null);
        audit.record(actor, "PAYROLL_DRAFT_PREPARED", "PAYROLL_RUN", id, summary);
        RunActionView body = new RunActionView(runView(id), null, null);
        if (key != null) {
            idempotency.store(actorUserId, scope, key, requestHash, 201, body);
        }
        return body;
    }

    // ---- calculate / recalculate

    @Transactional
    public RunActionView calculate(String monthText, UUID actorUserId, Actor actor, String idempotencyKey) {
        YearMonth month = month(monthText);
        String key = IdempotencyService.validKey(idempotencyKey);
        missedWindow.check(List.of(month)); // its own committed transaction, before this one takes any lock
        lockCommon();
        List<UUID> employeeIds = lockEmployees(month);
        PayrollLocks.lockMonths(jdbc, List.of(month)); // canonical order: employees, then the month lock, then the run row
        Optional<RunRow> locked = jdbc.sql("select id, status, intended_payment_date, version from payroll_run "
                        + "where wage_month = :m for update").param("m", month.atDay(1))
                .query((rs, n) -> new RunRow(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, LocalDate.class), rs.getLong(4)))
                .optional();
        RunRow run = locked.orElseThrow(() -> new NotFoundException("There is no payroll run for " + month + "."));
        String scope = "PAYROLL_CALCULATE:" + month;
        String requestHash = IdempotencyService.hash("CALCULATE|" + month);
        if (key != null) {
            Optional<IdempotencyService.Stored> replay = idempotency.replay(actorUserId, scope, key, requestHash);
            if (replay.isPresent()) {
                return idempotency.read(replay.get(), RunActionView.class);
            }
        }
        if (!run.status().equals("DRAFT")) {
            throw new ConflictException("The " + month + " run is " + run.status() + ", not DRAFT; it cannot be recalculated."
                    + (run.status().equals("BLOCKED_UNSUPPORTED") ? " " + MissedWindowService.remediationMessage(month) : ""));
        }
        if (!PayrollCutoff.windowOpen(month, Instant.now(clock))) {
            throw new ConflictException(MissedWindowService.remediationMessage(month));
        }

        Gathered g = gather(month, run.intendedPaymentDate(), employeeIds);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("schemaVersion", CANONICAL_SCHEMA_VERSION);
        payload.put("calculationVersion", CALCULATION_VERSION);
        payload.put("sourceFingerprint", g.fingerprint());
        payload.put("source", g.source());
        List<Object> results = new ArrayList<>();
        for (EmployeeRun e : g.employees()) {
            results.add(e.result() instanceof EmployeeMonthCalculator.Supported s
                    ? PayrollPayloadBuilder.included(e.id(), e.inputs(), s)
                    : PayrollPayloadBuilder.blocked(e.id(), (EmployeeMonthCalculator.Unsupported) e.result()));
        }
        payload.put("results", results);
        String canonical = CanonicalJson.write(payload);
        String checksum = IdempotencyService.hash(canonical);

        int revisionNo = jdbc.sql("select coalesce(max(revision_no), 0) + 1 from payroll_revision where run_id = :r")
                .param("r", run.id()).query(Integer.class).single();
        UUID revisionId = UUID.randomUUID();
        Instant now = Instant.now(clock);
        jdbc.sql("update payroll_revision set superseded_at = :t where run_id = :r and superseded_at is null")
                .param("t", Timestamp.from(now)).param("r", run.id()).update();
        jdbc.sql("insert into payroll_revision (id, run_id, revision_no, created_by, created_at, source_fingerprint, "
                        + "calculation_version, canonical_schema_version, canonical_payload, payload_checksum) "
                        + "values (:id, :r, :n, :u, :t, :f, :cv, :sv, :p, :c)")
                .param("id", revisionId).param("r", run.id()).param("n", revisionNo).param("u", actorUserId)
                .param("t", Timestamp.from(now)).param("f", g.fingerprint()).param("cv", CALCULATION_VERSION)
                .param("sv", CANONICAL_SCHEMA_VERSION).param("p", canonical).param("c", checksum).update();
        int included = 0, blocked = 0;
        for (EmployeeRun e : g.employees()) {
            if (e.result() instanceof EmployeeMonthCalculator.Supported s) {
                insertIncluded(revisionId, e, s);
                included++;
            } else {
                insertBlocked(revisionId, e.id(), (EmployeeMonthCalculator.Unsupported) e.result());
                blocked++;
            }
        }
        int updated = jdbc.sql("update payroll_run set current_revision_id = :rev, version = version + 1 "
                        + "where id = :id and version = :v")
                .param("rev", revisionId).param("id", run.id()).param("v", run.version()).update();
        if (updated != 1) {
            throw new ConflictException("The run changed while it was being calculated. Refresh and try again.");
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("wageMonth", month.toString());
        summary.put("revisionNo", revisionNo);
        summary.put("includedEmployees", included);
        summary.put("blockedEmployees", blocked);
        summary.put("payloadChecksum", checksum);
        summary.put("sourceFingerprint", g.fingerprint());
        audit.record(actor, "PAYROLL_CALCULATED", "PAYROLL_RUN", run.id(), summary);
        RunActionView body = new RunActionView(runView(run.id()), revisionNo, checksum);
        if (key != null) {
            idempotency.store(actorUserId, scope, key, requestHash, 201, body);
        }
        return body;
    }

    /**
     * The freshness fingerprint of the run's inputs as they are now, without writing anything: what a later submit or
     * approve recomputes and compares with the revision's stored value.
     */
    @Transactional(readOnly = true)
    public String currentSourceFingerprint(String monthText) {
        YearMonth month = month(monthText);
        RunRow run = jdbc.sql("select id, status, intended_payment_date, version from payroll_run where wage_month = :m")
                .param("m", month.atDay(1))
                .query((rs, n) -> new RunRow(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, LocalDate.class), rs.getLong(4)))
                .optional().orElseThrow(() -> new NotFoundException("There is no payroll run for " + month + "."));
        List<UUID> ids = jdbc.sql(EMPLOYEES_SQL).param("f", month.atDay(1)).param("l", month.atEndOfMonth())
                .query((rs, n) -> rs.getObject(1, UUID.class)).list();
        return gather(month, run.intendedPaymentDate(), ids).fingerprint();
    }

    // ---- reads

    @Transactional(readOnly = true)
    public RevisionsView revisions(String monthText) {
        YearMonth month = month(monthText);
        UUID runId = runId(month);
        // current_revision_id is null after a reopen (and before the first calculation): .list() tolerates the null value.
        UUID current = jdbc.sql("select current_revision_id from payroll_run where id = :id").param("id", runId)
                .query((rs, n) -> rs.getObject(1, UUID.class)).list().get(0);
        return new RevisionsView(runView(runId), revisionViews(runId, current));
    }

    @Transactional(readOnly = true)
    public ComparisonView compare(String monthText, int a, int b) {
        YearMonth month = month(monthText);
        UUID runId = runId(month);
        // current_revision_id is null after a reopen (and before the first calculation): .list() tolerates the null value.
        UUID current = jdbc.sql("select current_revision_id from payroll_run where id = :id").param("id", runId)
                .query((rs, n) -> rs.getObject(1, UUID.class)).list().get(0);
        List<RevisionView> all = revisionViews(runId, current);
        RevisionView ra = all.stream().filter(r -> r.revisionNo() == a).findFirst()
                .orElseThrow(() -> new NotFoundException("Revision " + a + " does not exist for " + month + "."));
        RevisionView rb = all.stream().filter(r -> r.revisionNo() == b).findFirst()
                .orElseThrow(() -> new NotFoundException("Revision " + b + " does not exist for " + month + "."));
        Map<UUID, Map<String, String>> ma = resultFields(ra.id()), mb = resultFields(rb.id());
        java.util.TreeSet<UUID> ids = new java.util.TreeSet<>(ma.keySet());
        ids.addAll(mb.keySet());
        List<EmployeeComparison> out = new ArrayList<>();
        for (UUID id : ids) {
            Map<String, String> fa = ma.get(id), fb = mb.get(id);
            String no = (fa != null ? fa : fb).get("employeeNo");
            if (fa == null) {
                out.add(new EmployeeComparison(id, no, "ADDED", List.of()));
            } else if (fb == null) {
                out.add(new EmployeeComparison(id, no, "REMOVED", List.of()));
            } else {
                List<FieldChange> changes = new ArrayList<>();
                for (String field : fa.keySet()) {
                    if (!field.equals("employeeNo") && !java.util.Objects.equals(fa.get(field), fb.get(field))) {
                        changes.add(new FieldChange(field, fa.get(field), fb.get(field)));
                    }
                }
                out.add(new EmployeeComparison(id, no, changes.isEmpty() ? "SAME" : "CHANGED", changes));
            }
        }
        return new ComparisonView(ra, rb, ra.sourceFingerprint().equals(rb.sourceFingerprint()),
                ra.payloadChecksum().equals(rb.payloadChecksum()), out);
    }

    // ---- year-to-date for simulations

    /** {@code value} is null when it cannot be determined; {@code unavailable} then says why. */
    public record PaidYearToDate(YearToDate value, String unavailable) {}

    /**
     * One employee's Y, K and X before {@code month} from the Paid prior months, exactly as a calculation reads them, for
     * read-only simulation: a month that is not Paid is reported as unavailable instead of refusing.
     */
    @Transactional(readOnly = true)
    public PaidYearToDate paidYearToDate(UUID employeeId, YearMonth month) {
        List<Prior> priors;
        try {
            priors = priorRevisions(month);
        } catch (ConflictException e) { // caught inside this method, so the transaction is not marked rollback-only
            return new PaidYearToDate(null, "An earlier 2026 payroll month has not been paid yet");
        }
        LocalDate[] employment = jdbc.sql("select join_date, last_working_day from employee where id = :e")
                .param("e", employeeId)
                .query((rs, n) -> new LocalDate[] {rs.getObject(1, LocalDate.class), rs.getObject(2, LocalDate.class)})
                .single();
        Ytd ytd = yearToDate(employeeId, employment[0], employment[1], priors);
        return new PaidYearToDate(ytd.value(), ytd.unavailable());
    }

    // ---- internals

    record RunRow(UUID id, String status, LocalDate intendedPaymentDate, long version) {}

    private record Prior(YearMonth month, UUID runId, UUID revisionId, String payloadChecksum) {}

    private record EmployeeRun(UUID id, String employeeNo, EmployeeMonthInputs inputs, EmployeeMonthCalculator.Result result) {}

    private record Gathered(Map<String, Object> source, String fingerprint, List<EmployeeRun> employees) {}

    static final String EMPLOYEES_SQL = "select id from employee where join_date <= :l "
            + "and (last_working_day is null or last_working_day >= :f) order by id";

    static YearMonth month(String text) {
        try {
            YearMonth m = YearMonth.parse(text);
            if (m.getYear() != YEAR) {
                throw new ValidationFailedException("month", "Only payroll year " + YEAR + " is supported (D-23).");
            }
            return m;
        } catch (DateTimeParseException e) {
            throw new ValidationFailedException("month", "Use the form YYYY-MM.");
        }
    }

    private void lockCommon() {
        jdbc.sql("select count(*) from (select pg_advisory_xact_lock_shared(:k)) s")
                .param("k", HolidayService.CALENDAR_LOCK_KEY).query(Long.class).single();
        if (jdbc.sql("select employer_name from company_payroll_settings where id = 1 for share").query(String.class).optional().isEmpty()) {
            throw new ConflictException("The company payroll settings are not recorded (employer name and jurisdiction).");
        }
    }

    private List<UUID> lockEmployees(YearMonth month) {
        return jdbc.sql(EMPLOYEES_SQL + " for update").param("f", month.atDay(1)).param("l", month.atEndOfMonth())
                .query((rs, n) -> rs.getObject(1, UUID.class)).list();
    }

    /** The approved revision of every earlier month's Paid run; any earlier month that is not Paid refuses (D-81). */
    private List<Prior> priorRevisions(YearMonth month) {
        List<Prior> out = new ArrayList<>();
        for (int m = 1; m < month.getMonthValue(); m++) {
            YearMonth p = YearMonth.of(YEAR, m);
            Optional<Object[]> row = jdbc.sql("select r.id, r.status, r.approved_revision_id, v.payload_checksum from payroll_run r "
                            + "left join payroll_revision v on v.id = r.approved_revision_id where r.wage_month = :m")
                    .param("m", p.atDay(1))
                    .query((rs, n) -> new Object[] {rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class), rs.getString(4)})
                    .optional();
            if (row.isEmpty() || !"PAID".equals(row.get()[1]) || row.get()[2] == null) {
                throw new ConflictException("The " + p + " payroll run must be Paid before " + month + " can be processed.");
            }
            out.add(new Prior(p, (UUID) row.get()[0], (UUID) row.get()[2], (String) row.get()[3]));
        }
        return out;
    }

    private record Ytd(YearToDate value, String unavailable) {}

    private Ytd yearToDate(UUID employeeId, LocalDate join, LocalDate last, List<Prior> priors) {
        BigDecimal gross = new BigDecimal("0.00"), k = gross, x = gross;
        for (Prior p : priors) {
            boolean employed = !join.isAfter(p.month().atEndOfMonth()) && (last == null || !last.isBefore(p.month().atDay(1)));
            if (!employed) {
                continue;
            }
            Optional<BigDecimal[]> r = jdbc.sql("select r.status, r.gross, r.pcb_k1_used, (select l.amount from payroll_component_line l "
                            + "where l.result_id = r.id and l.code = 'PCB' and l.side = 'EMPLOYEE') from payroll_employee_result r "
                            + "where r.revision_id = :v and r.employee_id = :e")
                    .param("v", p.revisionId()).param("e", employeeId)
                    .query((rs, n) -> rs.getString(1).equals("INCLUDED")
                            ? new BigDecimal[] {rs.getBigDecimal(2), rs.getBigDecimal(3), rs.getBigDecimal(4)} : null)
                    .optional();
            if (r.isEmpty() || r.get() == null || r.get()[2] == null) {
                return new Ytd(null, "No included result for " + p.month() + " in its Paid revision: year-to-date PCB inputs are unavailable");
            }
            gross = gross.add(r.get()[0]);
            k = k.add(r.get()[1]);
            x = x.add(r.get()[2]);
        }
        return new Ytd(new YearToDate(gross, k, x), null);
    }

    private Gathered gather(YearMonth month, LocalDate intendedPaymentDate, List<UUID> employeeIds) {
        Map<String, Object> company = evidence.company();
        if (company == null) {
            throw new ConflictException("The company payroll settings are not recorded (employer name and jurisdiction).");
        }
        StatutoryRules rules = catalog.rules();
        List<Prior> priors = priorRevisions(month);
        List<Object> priorTree = new ArrayList<>();
        for (Prior p : priors) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("month", p.month());
            m.put("runId", p.runId());
            m.put("revisionId", p.revisionId());
            m.put("payloadChecksum", p.payloadChecksum());
            priorTree.add(m);
        }
        List<EmployeeRun> runs = new ArrayList<>();
        List<Object> employeeTrees = new ArrayList<>();
        for (UUID id : employeeIds) {
            Map<String, Object> facts = evidence.employee(id, month);
            Ytd ytd = yearToDate(id, (LocalDate) facts.get("joinDate"), (LocalDate) facts.get("lastWorkingDay"), priors);
            EmployeeMonthInputs in = reader.read(id, month, ytd.value() == null ? YearToDate.NONE : ytd.value());
            EmployeeMonthCalculator.Result result = ytd.value() == null
                    ? new EmployeeMonthCalculator.Unsupported(month, List.of(new EmployeeMonthCalculator.Reason(
                            EmployeeMonthCalculator.Component.PCB, ytd.unavailable())))
                    : EmployeeMonthCalculator.calculate(rules, in);
            runs.add(new EmployeeRun(id, (String) facts.get("employeeNo"), in, result));
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("employeeId", id);
            e.put("facts", facts);
            List<Object> salaries = new ArrayList<>();
            in.salaries().forEach(s -> {
                Map<String, Object> sm = new LinkedHashMap<>();
                sm.put("effectiveFrom", s.effectiveFrom());
                sm.put("monthlyBasic", Amount.of(s.monthlyBasic().setScale(2)));
                salaries.add(sm);
            });
            e.put("salaryVersions", salaries);
            if (ytd.value() == null) {
                e.put("yearToDate", null);
                e.put("yearToDateUnavailable", ytd.unavailable());
            } else {
                Map<String, Object> y = new LinkedHashMap<>();
                y.put("gross", Amount.of(ytd.value().gross().setScale(2)));
                y.put("epfK", Amount.of(ytd.value().epf().setScale(2)));
                y.put("pcb", Amount.of(ytd.value().pcb().setScale(2)));
                e.put("yearToDate", y);
            }
            employeeTrees.add(e);
        }
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("wageMonth", month);
        source.put("intendedPaymentDate", intendedPaymentDate);
        source.put("company", company);
        source.put("forfeiturePolicy", evidence.forfeiturePolicy(YEAR));
        source.put("calendar", evidence.calendar(YEAR));
        source.put("rules", PayrollPayloadBuilder.ruleEvidence(rules, month));
        source.put("priorPaidRevisions", priorTree);
        source.put("employees", employeeTrees);
        Map<String, Object> fingerprintInput = new LinkedHashMap<>();
        fingerprintInput.put("schemaVersion", CANONICAL_SCHEMA_VERSION);
        fingerprintInput.put("calculationVersion", CALCULATION_VERSION);
        fingerprintInput.put("source", source);
        return new Gathered(source, IdempotencyService.hash(CanonicalJson.write(fingerprintInput)), runs);
    }

    private void insertIncluded(UUID revisionId, EmployeeRun e, EmployeeMonthCalculator.Supported s) {
        UUID resultId = UUID.randomUUID();
        EmployeeMonthCalculator.Totals t = s.totals();
        int minutes = e.inputs().overtimeLines().stream().mapToInt(l -> l.minutes()).sum();
        jdbc.sql("insert into payroll_employee_result (id, revision_id, employee_id, status, contractual_monthly_rate, "
                        + "scheduled_working_days, paid_working_days, annual_leave_days, proration_eligible_days, "
                        + "proration_calendar_days, basic_payable, overtime_minutes, overtime_pay, gross, total_deductions, "
                        + "net_pay, employer_total, pcb_k1_used) values (:id, :rev, :emp, 'INCLUDED', :rate, :sched, :paid, :annual, "
                        + ":elig, :cal, :basic, :min, :ot, :gross, :ded, :net, :er, :k1)")
                .param("id", resultId).param("rev", revisionId).param("emp", e.id())
                .param("rate", s.basicPay().monthlyBasic()).param("sched", s.dayCounts().scheduledNormalWorkingDays())
                .param("paid", s.dayCounts().paidNormalWorkingDays()).param("annual", s.dayCounts().approvedAnnualLeaveDays())
                .param("elig", s.basicPay().eligibleCalendarDays()).param("cal", s.basicPay().calendarDaysInMonth())
                .param("basic", t.basicPayable()).param("min", minutes).param("ot", t.overtimePay()).param("gross", t.gross())
                .param("ded", t.totalDeductions()).param("net", t.netPay()).param("er", t.employerTotal())
                .param("k1", s.pcb().k1Used()).update();
        for (PayrollPayloadBuilder.Line line : PayrollPayloadBuilder.lines(e.inputs(), s)) {
            jdbc.sql("insert into payroll_component_line (id, result_id, code, side, amount, facts) "
                            + "values (:id, :r, :c, :s, :a, cast(:f as jsonb))")
                    .param("id", UUID.randomUUID()).param("r", resultId).param("c", line.code()).param("s", line.side())
                    .param("a", line.amount()).param("f", CanonicalJson.write(line.facts())).update();
        }
    }

    private void insertBlocked(UUID revisionId, UUID employeeId, EmployeeMonthCalculator.Unsupported u) {
        jdbc.sql("insert into payroll_employee_result (id, revision_id, employee_id, status, blocked_reason_code, blocked_reasons) "
                        + "values (:id, :rev, :emp, 'BLOCKED', :code, cast(:r as jsonb))")
                .param("id", UUID.randomUUID()).param("rev", revisionId).param("emp", employeeId)
                .param("code", u.reasons().get(0).component().name())
                .param("r", CanonicalJson.write(PayrollPayloadBuilder.reasons(u))).update();
    }

    private UUID runId(YearMonth month) {
        return jdbc.sql("select id from payroll_run where wage_month = :m").param("m", month.atDay(1))
                .query((rs, n) -> rs.getObject(1, UUID.class)).optional()
                .orElseThrow(() -> new NotFoundException("There is no payroll run for " + month + "."));
    }

    RunView runView(UUID runId) {
        return jdbc.sql("select r.id, r.wage_month, r.status, r.intended_payment_date, r.version, "
                        + "(select v.revision_no from payroll_revision v where v.id = r.current_revision_id) "
                        + "from payroll_run r where r.id = :id").param("id", runId)
                .query((rs, n) -> new RunView(rs.getObject(1, UUID.class),
                        YearMonth.from(rs.getObject(2, LocalDate.class)).toString(), rs.getString(3),
                        rs.getObject(4, LocalDate.class), rs.getObject(6, Integer.class), rs.getLong(5)))
                .single();
    }

    private List<RevisionView> revisionViews(UUID runId, UUID currentRevisionId) {
        return jdbc.sql("select v.id, v.revision_no, v.created_at, v.source_fingerprint, v.calculation_version, "
                        + "v.canonical_schema_version, v.payload_checksum, v.superseded_at, "
                        + "(select count(*) from payroll_employee_result x where x.revision_id = v.id and x.status = 'INCLUDED'), "
                        + "(select count(*) from payroll_employee_result x where x.revision_id = v.id and x.status = 'BLOCKED'), "
                        + "(select coalesce(sum(x.gross), 0) from payroll_employee_result x where x.revision_id = v.id), "
                        + "(select coalesce(sum(x.total_deductions), 0) from payroll_employee_result x where x.revision_id = v.id), "
                        + "(select coalesce(sum(x.net_pay), 0) from payroll_employee_result x where x.revision_id = v.id), "
                        + "(select coalesce(sum(x.employer_total), 0) from payroll_employee_result x where x.revision_id = v.id) "
                        + "from payroll_revision v where v.run_id = :r order by v.revision_no")
                .param("r", runId)
                .query((rs, n) -> new RevisionView(rs.getObject(1, UUID.class), rs.getInt(2),
                        rs.getObject(3, OffsetDateTime.class).toInstant(), rs.getString(4), rs.getInt(5), rs.getInt(6),
                        rs.getString(7), rs.getObject(8, OffsetDateTime.class) == null ? null : rs.getObject(8, OffsetDateTime.class).toInstant(),
                        rs.getObject(1, UUID.class).equals(currentRevisionId), rs.getInt(9), rs.getInt(10),
                        new Totals(rs.getBigDecimal(11), rs.getBigDecimal(12), rs.getBigDecimal(13), rs.getBigDecimal(14))))
                .list();
    }

    private Map<UUID, Map<String, String>> resultFields(UUID revisionId) {
        Map<UUID, Map<String, String>> out = new LinkedHashMap<>();
        jdbc.sql("select r.employee_id, e.employee_no, r.status, r.blocked_reasons::text, r.contractual_monthly_rate, "
                        + "r.scheduled_working_days, r.paid_working_days, r.annual_leave_days, r.basic_payable, r.overtime_minutes, "
                        + "r.overtime_pay, r.gross, r.total_deductions, r.net_pay, r.employer_total "
                        + "from payroll_employee_result r join employee e on e.id = r.employee_id where r.revision_id = :v")
                .param("v", revisionId)
                .query((rs, n) -> {
                    Map<String, String> m = new LinkedHashMap<>();
                    m.put("employeeNo", rs.getString(2));
                    String[] names = {"status", "blockedReasons", "contractualMonthlyRate", "scheduledWorkingDays", "paidWorkingDays",
                            "annualLeaveDays", "basicPayable", "overtimeMinutes", "overtimePay", "gross", "totalDeductions", "netPay",
                            "employerTotal"};
                    for (int i = 0; i < names.length; i++) {
                        String v = rs.getString(3 + i);
                        m.put(names[i], v);
                    }
                    out.put(rs.getObject(1, UUID.class), m);
                    return null;
                }).list();
        return out;
    }
}
