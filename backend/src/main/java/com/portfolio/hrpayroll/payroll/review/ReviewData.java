package com.portfolio.hrpayroll.payroll.review;

import com.portfolio.hrpayroll.payroll.run.CanonicalJson;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read-only access to runs and immutable revisions. Names, numbers and every input come from the saved canonical payload;
 * the whole-run totals come from the saved result rows (the figures the run page shows), so the two can be checked against
 * each other. The one current-data read is which employee record holds the Payroll Officer role.
 */
@Component
class ReviewData {
    private final JdbcClient jdbc;

    ReviewData(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    record Run(UUID id, YearMonth month, String status, UUID approvedRevision, UUID currentRevision) {
        /** The revision the run page displays: the approved one when there is one, else the current one. */
        UUID displayedRevision() {
            return approvedRevision != null ? approvedRevision : currentRevision;
        }
    }

    record Revision(UUID id, int revisionNo) {}

    record Employee(UUID id, String employeeNo, String fullName, boolean included, List<String> blockedReasons,
                    Map<String, Object> result) {}

    record Side(YearMonth month, int revisionNo, String status, Map<UUID, Employee> employees, BigDecimal gross,
                BigDecimal deductions, BigDecimal net) {}

    @Transactional(readOnly = true)
    public List<Run> runs() {
        return jdbc.sql("select id, wage_month, status, approved_revision_id, current_revision_id from payroll_run order by wage_month")
                .query((rs, n) -> new Run(rs.getObject(1, UUID.class), YearMonth.from(rs.getObject(2, LocalDate.class)), rs.getString(3),
                        rs.getObject(4, UUID.class), rs.getObject(5, UUID.class)))
                .list();
    }

    @Transactional(readOnly = true)
    public List<Revision> revisions(UUID runId) {
        return jdbc.sql("select id, revision_no from payroll_revision where run_id = :r order by revision_no").param("r", runId)
                .query((rs, n) -> new Revision(rs.getObject(1, UUID.class), rs.getInt(2))).list();
    }

    @Transactional(readOnly = true)
    public Optional<UUID> officerEmployeeId() {
        return jdbc.sql("select employee_id from user_identity where role = 'PAYROLL_OFFICER' and active and employee_id is not null")
                .query((rs, n) -> rs.getObject(1, UUID.class)).optional();
    }

    @Transactional(readOnly = true)
    @SuppressWarnings("unchecked")
    public Side load(Run run, Revision revision) {
        String text = jdbc.sql("select canonical_payload from payroll_revision where id = :v").param("v", revision.id())
                .query(String.class).single();
        Map<String, Object> payload = (Map<String, Object>) CanonicalJson.parse(text);
        Map<UUID, Map<String, Object>> facts = new LinkedHashMap<>();
        for (Object o : (List<Object>) ((Map<String, Object>) payload.get("source")).get("employees")) {
            Map<String, Object> e = (Map<String, Object>) o;
            facts.put(UUID.fromString((String) e.get("employeeId")), (Map<String, Object>) e.get("facts"));
        }
        Map<UUID, Employee> employees = new LinkedHashMap<>();
        for (Object o : (List<Object>) payload.get("results")) {
            Map<String, Object> r = (Map<String, Object>) o;
            UUID id = UUID.fromString((String) r.get("employeeId"));
            List<String> reasons = new ArrayList<>();
            if (r.get("reasons") instanceof List<?> list) {
                for (Object x : list) reasons.add((String) ((Map<String, Object>) x).get("message"));
            }
            Map<String, Object> f = facts.get(id);
            employees.put(id, new Employee(id, (String) f.get("employeeNo"), (String) f.get("fullName"),
                    "INCLUDED".equals(r.get("status")), reasons, r));
        }
        return jdbc.sql("select coalesce(sum(gross), 0.00), coalesce(sum(total_deductions), 0.00), coalesce(sum(net_pay), 0.00) "
                        + "from payroll_employee_result where revision_id = :v").param("v", revision.id())
                .query((rs, n) -> new Side(run.month(), revision.revisionNo(), run.status(), employees,
                        rs.getBigDecimal(1).setScale(2), rs.getBigDecimal(2).setScale(2), rs.getBigDecimal(3).setScale(2)))
                .single();
    }
}
