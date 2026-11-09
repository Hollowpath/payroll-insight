package com.portfolio.hrpayroll.leave;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.common.ApiExceptions.NotFoundException;
import com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException;
import com.portfolio.hrpayroll.identity.Role;
import com.portfolio.hrpayroll.leave.LeaveViews.AllocationHistoryEntry;
import com.portfolio.hrpayroll.leave.LeaveViews.AllocationRow;
import com.portfolio.hrpayroll.leave.LeaveViews.Balance;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Yearly annual-leave entitlement (Admin only) and balances. Balances are always derived from the request rows
 * (approved = used, pending = reserved), so reservations cannot drift from the requests they belong to.
 */
@Service
public class AllocationService {
    private final JdbcClient jdbc;
    private final AuditService audit;
    private final Clock clock;

    public AllocationService(JdbcClient jdbc, AuditService audit, Clock clock) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.clock = clock;
    }

    /** Current balance for one employee and calendar year. Callers decide who may see it. */
    @Transactional(readOnly = true)
    public Balance balance(UUID employeeId, int year) {
        return computeBalance(employeeId, year);
    }

    Balance computeBalance(UUID employeeId, int year) {
        Optional<long[]> alloc = jdbc.sql("select entitlement_days, version from annual_leave_allocation "
                        + "where employee_id = :e and leave_year = :y")
                .param("e", employeeId).param("y", year)
                .query((rs, n) -> new long[]{rs.getInt(1), rs.getLong(2)}).optional();
        int[] sums = jdbc.sql("select coalesce(sum(case when status = 'APPROVED' then counted_days end), 0), "
                        + "coalesce(sum(case when status = 'PENDING' then counted_days end), 0) "
                        + "from leave_request where employee_id = :e and leave_type = 'ANNUAL' "
                        + "and extract(year from start_date) = :y")
                .param("e", employeeId).param("y", year)
                .query((rs, n) -> new int[]{rs.getInt(1), rs.getInt(2)}).single();
        int entitlement = alloc.map(a -> (int) a[0]).orElse(0);
        int available = Math.max(0, entitlement - sums[0] - sums[1]);
        return new Balance(year, alloc.isPresent(), entitlement, sums[0], sums[1], available,
                alloc.map(a -> a[1]).orElse(null));
    }

    @Transactional(readOnly = true)
    public List<AllocationRow> listForYear(int year) {
        record Emp(UUID id, String no, String name, Role role, LocalDate join, LocalDate last) {}
        List<Emp> emps = jdbc.sql("select e.id, e.employee_no, e.full_name, u.role, e.join_date, e.last_working_day "
                        + "from employee e join user_identity u on u.employee_id = e.id order by e.employee_no")
                .query((rs, n) -> new Emp(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        Role.valueOf(rs.getString(4)), rs.getObject(5, LocalDate.class), rs.getObject(6, LocalDate.class)))
                .list();
        return emps.stream().map(e -> new AllocationRow(e.id(), e.no(), e.name(), e.role(), e.join(), e.last(),
                computeBalance(e.id(), year))).toList();
    }

    @Transactional(readOnly = true)
    public List<AllocationHistoryEntry> history(UUID employeeId, int year) {
        return jdbc.sql("select h.id, h.leave_year, h.previous_days, h.new_days, h.reason, "
                        + "coalesce(ce.full_name, cu.display_name), h.changed_at "
                        + "from annual_leave_allocation_history h "
                        + "left join user_identity cu on cu.id = h.changed_by left join employee ce on ce.id = cu.employee_id "
                        + "where h.employee_id = :e and h.leave_year = :y order by h.changed_at desc, h.id")
                .param("e", employeeId).param("y", year)
                .query((rs, n) -> new AllocationHistoryEntry(rs.getObject(1, UUID.class), rs.getInt(2),
                        (Integer) rs.getObject(3), rs.getInt(4), rs.getString(5), rs.getString(6),
                        rs.getObject(7, OffsetDateTime.class).toInstant())).list();
    }

    /**
     * Assigns or changes a yearly entitlement. A reason is always required. The new amount can never fall below the
     * approved/used plus pending/reserved days. The employee row lock serializes this with leave submissions, so a
     * reservation cannot slip in between the check and the write. History and audit commit with the change.
     */
    @Transactional
    public Balance set(UUID employeeId, int year, int days, String reason, Long expectedVersion, Actor actor) {
        Map<String, String> errors = new LinkedHashMap<>();
        if (year < 2000 || year > 2100) errors.put("year", "Leave year must be between 2000 and 2100.");
        if (days < 0 || days > 366) errors.put("entitlementDays", "Entitlement must be a whole number of days from 0 to 366.");
        if (reason == null || reason.isBlank()) errors.put("reason", "A reason is required.");
        if (!errors.isEmpty()) throw new ValidationFailedException(errors);

        // Employee row first (same order as leave submission), serializing against concurrent reservations.
        LocalDate[] employment = jdbc.sql("select join_date, last_working_day from employee where id = :id for update")
                .param("id", employeeId)
                .query((rs, n) -> new LocalDate[]{rs.getObject(1, LocalDate.class), rs.getObject(2, LocalDate.class)})
                .optional().orElseThrow(() -> new NotFoundException("Employee not found."));
        if (year < employment[0].getYear() || (employment[1] != null && year > employment[1].getYear())) {
            throw new ValidationFailedException("year", "The year is outside this employee's employment dates.");
        }

        Optional<Object[]> existing = jdbc.sql("select id, entitlement_days, version from annual_leave_allocation "
                        + "where employee_id = :e and leave_year = :y for update")
                .param("e", employeeId).param("y", year)
                .query((rs, n) -> new Object[]{rs.getObject(1, UUID.class), rs.getInt(2), rs.getLong(3)}).optional();
        Integer previous = existing.map(x -> (Integer) x[1]).orElse(null);
        // null means "I expect no allocation yet"; an update must carry the current version.
        boolean stale = existing.isPresent()
                ? expectedVersion == null || expectedVersion != (long) (Long) existing.get()[2]
                : expectedVersion != null;
        if (stale) {
            throw new ConflictException("The entitlement was changed by someone else. Reload and try again.");
        }
        if (previous != null && previous == days) {
            throw new ValidationFailedException("entitlementDays", "The entitlement is already " + days + " days.");
        }
        Balance current = computeBalance(employeeId, year);
        int committed = current.used() + current.reserved();
        if (days < committed) {
            throw new ConflictException("The entitlement cannot be below " + committed + " days: "
                    + current.used() + " approved/used plus " + current.reserved() + " pending/reserved.",
                    Map.of("entitlementDays", "Minimum " + committed + " days."));
        }

        OffsetDateTime ts = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        UUID allocationId;
        if (existing.isPresent()) {
            allocationId = (UUID) existing.get()[0];
            jdbc.sql("update annual_leave_allocation set entitlement_days = :d, version = version + 1, updated_at = :t "
                            + "where id = :id")
                    .param("d", days).param("t", ts).param("id", allocationId).update();
        } else {
            allocationId = UUID.randomUUID();
            jdbc.sql("insert into annual_leave_allocation (id, employee_id, leave_year, entitlement_days, version, "
                            + "created_at, updated_at) values (:id, :e, :y, :d, 0, :t, :t)")
                    .param("id", allocationId).param("e", employeeId).param("y", year).param("d", days)
                    .param("t", ts).update();
        }
        jdbc.sql("insert into annual_leave_allocation_history (id, allocation_id, employee_id, leave_year, "
                        + "previous_days, new_days, reason, changed_by, changed_at) "
                        + "values (:id, :a, :e, :y, :p, :n, :r, :by, :t)")
                .param("id", UUID.randomUUID()).param("a", allocationId).param("e", employeeId).param("y", year)
                .param("p", previous, java.sql.Types.INTEGER).param("n", days).param("r", reason.trim())
                .param("by", actor.userId()).param("t", ts).update();
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("employeeId", employeeId.toString());
        summary.put("year", year);
        summary.put("previousDays", previous);
        summary.put("newDays", days);
        summary.put("reason", reason.trim());
        audit.record(actor, previous == null ? "LEAVE_ALLOCATION_ASSIGNED" : "LEAVE_ALLOCATION_CHANGED",
                "ANNUAL_LEAVE_ALLOCATION", allocationId, summary);
        return computeBalance(employeeId, year);
    }
}
