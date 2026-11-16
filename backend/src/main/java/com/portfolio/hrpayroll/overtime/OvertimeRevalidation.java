package com.portfolio.hrpayroll.overtime;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.employee.OccupationalClassification;
import com.portfolio.hrpayroll.overtime.OvertimeSupportRule.Dated;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Refuses salary and classification changes that would make a pending or approved overtime entry unsupported
 * (D-42, D-45). It only reads: overtime entries are never rewritten, rejected or otherwise touched here.
 *
 * <p>A change applies only from its effective date until the next dated value, so only entries inside that interval can
 * be affected. The check compares each live entry's support before and after the proposed change and refuses when a
 * supported entry would become unsupported. An entry that was already unsupported is not blamed on this change.
 *
 * <p>Callers MUST already hold the employee row lock in the same transaction (MANDATORY propagation proves a
 * transaction exists; the lock is the caller's responsibility), so no overtime entry for the employee can be created or
 * decided between this check and the change that follows it.
 */
@Service
public class OvertimeRevalidation {
    public sealed interface Change permits SalaryChange, ClassificationChange {
        LocalDate effectiveFrom();
    }

    public record SalaryChange(LocalDate effectiveFrom, BigDecimal monthlyBasicSalary) implements Change {}

    public record ClassificationChange(LocalDate effectiveFrom, OccupationalClassification classification)
            implements Change {}

    private record Live(LocalDate workDate, String status) {}

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final PlatformTransactionManager txManager;

    public OvertimeRevalidation(JdbcClient jdbc, AuditService audit, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.txManager = txManager;
    }

    /**
     * A changed join date or last working day must not leave a pending or approved overtime entry outside inclusive
     * employment (D-45). Refused with 409, nothing is changed, and the refusal is audited in its own transaction. Only a
     * date that actually changed is checked, and a cleared last working day can never strand an entry.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void assertOvertimeStaysWithinEmployment(UUID employeeId, String employeeNo, LocalDate oldJoin,
                                                    LocalDate newJoin, LocalDate oldLast, LocalDate newLast, Actor actor) {
        List<Live> before = oldJoin.equals(newJoin) ? List.of() : liveWhere(employeeId, "work_date < :d", newJoin);
        List<Live> after = newLast == null || newLast.equals(oldLast) ? List.of()
                : liveWhere(employeeId, "work_date > :d", newLast);
        if (before.isEmpty() && after.isEmpty()) {
            return;
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("employeeNo", employeeNo);
        summary.put("trigger", "EMPLOYMENT_DATES");
        summary.put("joinDate", newJoin.toString());
        summary.put("lastWorkingDay", newLast == null ? null : newLast.toString());
        summary.put("entriesBeforeJoinDate", before.size());
        summary.put("entriesAfterLastWorkingDay", after.size());
        summary.put("pendingEntries", before.stream().filter(e -> e.status().equals("PENDING")).count()
                + after.stream().filter(e -> e.status().equals("PENDING")).count());
        summary.put("approvedEntries", before.stream().filter(e -> e.status().equals("APPROVED")).count()
                + after.stream().filter(e -> e.status().equals("APPROVED")).count());
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.executeWithoutResult(s -> audit.record(actor, "OVERTIME_REVALIDATION_REFUSED", "EMPLOYEE", employeeId, summary));

        Map<String, String> fields = new LinkedHashMap<>();
        if (!before.isEmpty()) {
            fields.put("joinDate", "Pending or approved overtime is dated before this join date ("
                    + before.get(0).workDate() + (before.size() > 1 ? " and " + (before.size() - 1) + " more" : "")
                    + "). Overtime is never changed automatically.");
        }
        if (!after.isEmpty()) {
            fields.put("lastWorkingDay", "Pending or approved overtime is dated after this last working day ("
                    + after.get(after.size() - 1).workDate() + (after.size() > 1 ? " and " + (after.size() - 1) + " more" : "")
                    + "). Overtime is never changed automatically.");
        }
        throw new ConflictException("The employment dates conflict with existing overtime. No change was made. Correcting "
                + "approved overtime needs manual remediation, which is outside what this application supports.", fields);
    }

    private List<Live> liveWhere(UUID employeeId, String condition, LocalDate date) {
        return jdbc.sql("select work_date, status from overtime_entry where employee_id = :e "
                        + "and status in ('PENDING', 'APPROVED') and " + condition + " order by work_date")
                .param("e", employeeId).param("d", date)
                .query((rs, n) -> new Live(rs.getObject(1, LocalDate.class), rs.getString(2))).list();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void assertNoLiveEntryBecomesUnsupported(UUID employeeId, String employeeNo, Change change, Actor actor) {
        LocalDate from = change.effectiveFrom();
        List<Live> live = jdbc.sql("select work_date, status from overtime_entry where employee_id = :e "
                        + "and status in ('PENDING', 'APPROVED') and work_date >= :from order by work_date")
                .param("e", employeeId).param("from", from)
                .query((rs, n) -> new Live(rs.getObject(1, LocalDate.class), rs.getString(2))).list();
        if (live.isEmpty()) {
            return;
        }
        List<Dated<BigDecimal>> salaries = jdbc.sql("select effective_from, monthly_basic_salary from salary_version "
                        + "where employee_id = :e").param("e", employeeId)
                .query((rs, n) -> new Dated<>(rs.getObject(1, LocalDate.class), rs.getBigDecimal(2))).list();
        List<Dated<OccupationalClassification>> classes = jdbc.sql("select effective_from, classification "
                        + "from employee_classification where employee_id = :e").param("e", employeeId)
                .query((rs, n) -> new Dated<>(rs.getObject(1, LocalDate.class),
                        OccupationalClassification.valueOf(rs.getString(2)))).list();

        List<Dated<BigDecimal>> salariesAfter = new ArrayList<>(salaries);
        List<Dated<OccupationalClassification>> classesAfter = new ArrayList<>(classes);
        // A date that already holds a value keeps it: the duplicate is refused separately by the unique constraint.
        if (change instanceof SalaryChange s && salaries.stream().noneMatch(d -> d.effectiveFrom().equals(from))) {
            salariesAfter.add(new Dated<>(from, s.monthlyBasicSalary()));
        } else if (change instanceof ClassificationChange c
                && classes.stream().noneMatch(d -> d.effectiveFrom().equals(from))) {
            classesAfter.add(new Dated<>(from, c.classification()));
        }

        List<Live> offenders = live.stream().filter(e ->
                OvertimeSupportRule.supported(OvertimeSupportRule.effective(classes, e.workDate()),
                        OvertimeSupportRule.effective(salaries, e.workDate()))
                        && !OvertimeSupportRule.supported(OvertimeSupportRule.effective(classesAfter, e.workDate()),
                        OvertimeSupportRule.effective(salariesAfter, e.workDate()))).toList();
        if (offenders.isEmpty()) {
            return;
        }

        long pending = offenders.stream().filter(e -> e.status().equals("PENDING")).count();
        long approved = offenders.size() - pending;
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("employeeNo", employeeNo);
        summary.put("trigger", change instanceof SalaryChange ? "SALARY_VERSION" : "CLASSIFICATION_DECLARATION");
        summary.put("effectiveFrom", from.toString());
        summary.put("pendingEntries", pending);
        summary.put("approvedEntries", approved);
        summary.put("firstWorkDate", offenders.get(0).workDate().toString());
        summary.put("lastWorkDate", offenders.get(offenders.size() - 1).workDate().toString());
        // The refusal is audited in its own transaction so the record survives the rollback of the refused change.
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.executeWithoutResult(s -> audit.record(actor, "OVERTIME_REVALIDATION_REFUSED", "EMPLOYEE", employeeId, summary));

        String detail = offenders.size() + " pending or approved overtime entr" + (offenders.size() == 1 ? "y" : "ies")
                + " (" + pending + " pending, " + approved + " approved, " + offenders.get(0).workDate() + " to "
                + offenders.get(offenders.size() - 1).workDate() + ") would become unsupported";
        throw new ConflictException("This change cannot be made: " + detail + ". Overtime is never changed or rejected "
                + "automatically, so nothing was changed. Correcting approved overtime needs manual remediation, which "
                + "is outside what this application supports.",
                Map.of("effectiveFrom", detail + " from this date."));
    }
}
