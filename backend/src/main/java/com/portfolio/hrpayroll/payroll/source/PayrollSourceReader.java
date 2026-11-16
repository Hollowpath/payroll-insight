package com.portfolio.hrpayroll.payroll.source;

import com.portfolio.hrpayroll.overtime.OvertimePayInputs;
import com.portfolio.hrpayroll.payroll.calc.ContributionHistory;
import com.portfolio.hrpayroll.payroll.calc.PcbCalculator;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.LeaveFact;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.LeaveKind;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.SalaryFact;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.YearToDate;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read-only source reader for one employee and one wage month: it maps what the application already stores to
 * {@link EmployeeMonthInputs}. It never writes, takes no lock and decides nothing; the canonical lock order, the month
 * guard and the immutable revisions belong to the later lifecycle step. Only APPROVED leave, APPROVED overtime and
 * SCHEDULED substitute days are read; pending, rejected, cancelled and merely entitled rows are not. The most recent
 * declaration effective on or before the end of the wage month is used, and a missing declaration stays missing
 * (an unknown contribution history, an undeclared tax profile), never defaulting to a supported value.
 */
@Service
public class PayrollSourceReader {
    private final JdbcClient jdbc;
    private final OvertimePayInputs overtime;

    public PayrollSourceReader(JdbcClient jdbc, OvertimePayInputs overtime) {
        this.jdbc = jdbc;
        this.overtime = overtime;
    }

    /** @param yearToDate Y, K and X before this month from the Paid prior months (supplied by the caller; no run exists yet). */
    @Transactional(readOnly = true)
    public EmployeeMonthInputs read(UUID employeeId, YearMonth month, YearToDate yearToDate) {
        LocalDate first = month.atDay(1), last = month.atEndOfMonth();

        var employee = jdbc.sql("select date_of_birth, join_date, last_working_day from employee where id = :e")
                .param("e", employeeId)
                .query((rs, n) -> new LocalDate[] {rs.getObject(1, LocalDate.class), rs.getObject(2, LocalDate.class),
                        rs.getObject(3, LocalDate.class)})
                .optional().orElseThrow(() -> new NoSuchElementException("No employee " + employeeId));

        List<SalaryFact> salaries = jdbc.sql("select effective_from, monthly_basic_salary from salary_version "
                        + "where employee_id = :e and effective_from <= :last order by effective_from")
                .param("e", employeeId).param("last", last)
                .query((rs, n) -> new SalaryFact(rs.getObject(1, LocalDate.class), rs.getBigDecimal(2))).list();

        TreeSet<LocalDate> holidays = new TreeSet<>(), unclassified = new TreeSet<>();
        jdbc.sql("select holiday_date, holiday_type from holiday where holiday_date between :f and :l")
                .param("f", first).param("l", last)
                .query((rs, n) -> {
                    (rs.getString(2).equals("UNCLASSIFIED") ? unclassified : holidays).add(rs.getObject(1, LocalDate.class));
                    return null;
                }).list();

        List<LocalDate> substitutes = jdbc.sql("select scheduled_date from employee_substitute_holiday "
                        + "where employee_id = :e and status = 'SCHEDULED' and scheduled_date between :f and :l")
                .param("e", employeeId).param("f", first).param("l", last)
                .query((rs, n) -> rs.getObject(1, LocalDate.class)).list();

        List<LeaveFact> leave = jdbc.sql("select leave_type, start_date, end_date from leave_request "
                        + "where employee_id = :e and status = 'APPROVED' and start_date <= :l and end_date >= :f "
                        + "order by start_date, id")
                .param("e", employeeId).param("f", first).param("l", last)
                .query((rs, n) -> new LeaveFact(LeaveKind.valueOf(rs.getString(1)), rs.getObject(2, LocalDate.class),
                        rs.getObject(3, LocalDate.class))).list();

        return new EmployeeMonthInputs(month, employee[0], employee[1], employee[2], salaries, holidays, unclassified,
                new TreeSet<>(substitutes), leave, overtime.approvedLines(employeeId, month),
                history(employeeId, "ACT_4", last), history(employeeId, "ACT_800", last), taxProfile(employeeId, last), yearToDate);
    }

    private ContributionHistory history(UUID employeeId, String act, LocalDate asOf) {
        return jdbc.sql("select first_contribution_date, no_prior_contribution from employee_contribution_history "
                        + "where employee_id = :e and act = :a and effective_from <= :d order by effective_from desc limit 1")
                .param("e", employeeId).param("a", act).param("d", asOf)
                .query((rs, n) -> rs.getBoolean(2)
                        ? ContributionHistory.noPrior()
                        : ContributionHistory.firstOn(rs.getObject(1, LocalDate.class)))
                .optional().orElse(ContributionHistory.unknown());
    }

    private PcbCalculator.Profile taxProfile(UUID employeeId, LocalDate asOf) {
        return jdbc.sql("select tax_residency, category_1, dependants, prior_employer_income, tp1_optional_claims, zakat, "
                        + "disability, benefits_in_kind, living_accommodation, additional_remuneration, special_tax_regime "
                        + "from employee_tax_declaration where employee_id = :e and effective_from <= :d "
                        + "order by effective_from desc limit 1")
                .param("e", employeeId).param("d", asOf)
                .query((rs, n) -> {
                    List<String> exclusions = new ArrayList<>();
                    for (int i = 4; i <= 11; i++) {
                        exclusions.add(rs.getString(i));
                    }
                    return new PcbCalculator.Profile(
                            PcbCalculator.Residency.valueOf(rs.getString(1)),
                            switch (rs.getString(2)) {
                                case "YES" -> PcbCalculator.Marital.SINGLE;
                                case "NO" -> PcbCalculator.Marital.NOT_SINGLE;
                                default -> PcbCalculator.Marital.NOT_DECLARED;
                            },
                            switch (rs.getString(3)) {
                                case "NO" -> PcbCalculator.Dependants.NONE;
                                case "YES" -> PcbCalculator.Dependants.ONE_OR_MORE;
                                default -> PcbCalculator.Dependants.NOT_DECLARED;
                            },
                            exclusions.stream().allMatch("NO"::equals));
                })
                .optional()
                .orElse(new PcbCalculator.Profile(PcbCalculator.Residency.NOT_DECLARED, PcbCalculator.Marital.NOT_DECLARED,
                        PcbCalculator.Dependants.NOT_DECLARED, false));
    }
}
