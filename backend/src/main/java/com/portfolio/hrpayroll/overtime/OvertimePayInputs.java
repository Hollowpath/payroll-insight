package com.portfolio.hrpayroll.overtime;

import com.portfolio.hrpayroll.overtime.OvertimePayCalculator.ApprovedLine;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read-only seam for the future payroll phase: an employee's APPROVED overtime lines for one calendar month, each paired
 * with the contractual monthly basic effective on its work date, and the exact pay for that month. Pending and rejected
 * entries are never read. Nothing here writes, persists a pay amount or is reachable through an endpoint.
 */
@Service
public class OvertimePayInputs {
    private final JdbcClient jdbc;

    public OvertimePayInputs(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Approved lines for the month in work-date order. A line whose date has no effective salary is a data error and is
     * refused, never silently dropped or defaulted (approval itself requires an effective salary).
     */
    @Transactional(readOnly = true)
    public List<ApprovedLine> approvedLines(UUID employeeId, YearMonth month) {
        return jdbc.sql("select o.work_date, o.minutes, "
                        + "(select s.monthly_basic_salary from salary_version s where s.employee_id = o.employee_id "
                        + "and s.effective_from <= o.work_date order by s.effective_from desc limit 1) "
                        + "from overtime_entry o where o.employee_id = :e and o.month_start = :m and o.status = 'APPROVED' "
                        + "order by o.work_date, o.id")
                .param("e", employeeId).param("m", month.atDay(1))
                .query((rs, n) -> {
                    BigDecimal salary = rs.getBigDecimal(3);
                    LocalDate date = rs.getObject(1, LocalDate.class);
                    if (salary == null) {
                        throw new IllegalStateException("No monthly basic salary is in effect on " + date
                                + " for an approved overtime entry.");
                    }
                    return new ApprovedLine(date, rs.getInt(2), salary);
                }).list();
    }

    /** The exact overtime pay for the employee and month: summed over approved lines, rounded up once to the sen. */
    @Transactional(readOnly = true)
    public BigDecimal monthlyPay(UUID employeeId, YearMonth month) {
        return OvertimePayCalculator.monthlyPay(month, approvedLines(employeeId, month));
    }
}
