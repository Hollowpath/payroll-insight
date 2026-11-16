package com.portfolio.hrpayroll.payroll.run;

import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Builds the Regulation 5(c) wage-register record from an approved revision's canonical payload (D-70, D-71, D-77, D-78).
 * Pure: it reads the parsed payload and the approval context and returns the register tree plus the list of required
 * fields that are missing. Approval is refused unless that list is empty, so a record is never created incomplete.
 *
 * <p>Fields per included employee: identity as printed (employee number, name, masked NRIC suffix), the wage period,
 * contractual monthly rate, scheduled and paid normal working days with annual and unpaid days, the calendar-day
 * proration fraction, basic payable, overtime minutes and pay, gross, every employee deduction, total deductions, net pay,
 * the informational employer contributions and total, and the D-71 out-of-scope wage items printed as zero (the Admin's
 * declaration that none applies), never silently omitted. The actual payment date is recorded at payment (D-56), not here.
 */
public final class WageRegisterBuilder {
    private WageRegisterBuilder() {}

    public record Declaration(String kind, String role, UUID declaredBy, Instant declaredAt) {}

    public record Context(YearMonth month, LocalDate intendedPaymentDate, String employerName, UUID revisionId, int revisionNo,
                          String revisionChecksum, String sourceFingerprint, List<Declaration> declarations, UUID approvedBy,
                          Instant approvedAt, LocalDate deadline) {}

    public record Result(Map<String, Object> register, List<String> missing) {}

    @SuppressWarnings("unchecked")
    public static Result build(Map<String, Object> payload, Context c) {
        List<String> missing = new ArrayList<>();
        Map<String, Object> reg = new LinkedHashMap<>();
        reg.put("schemaVersion", 1);
        reg.put("kind", "WAGE_REGISTER_REGULATION_5C");
        reg.put("wageMonth", c.month());
        reg.put("wagePeriodStart", c.month().atDay(1));
        reg.put("wagePeriodEnd", c.month().atEndOfMonth());
        reg.put("intendedPaymentDate", c.intendedPaymentDate());
        reg.put("employerName", c.employerName());
        reg.put("revisionId", c.revisionId());
        reg.put("revisionNo", c.revisionNo());
        reg.put("revisionChecksum", c.revisionChecksum());
        reg.put("sourceFingerprint", c.sourceFingerprint());
        reg.put("registerDeadline", c.deadline());
        reg.put("approvedBy", c.approvedBy());
        reg.put("approvedAt", c.approvedAt());
        List<Object> decls = new ArrayList<>();
        for (Declaration d : c.declarations()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", d.kind());
            m.put("role", d.role());
            m.put("declaredBy", d.declaredBy());
            m.put("declaredAt", d.declaredAt());
            decls.add(m);
        }
        reg.put("declarations", decls);
        require(missing, "employerName", c.employerName());
        require(missing, "approvedBy", c.approvedBy());
        require(missing, "intendedPaymentDate", c.intendedPaymentDate());
        for (String kind : List.of("MONTH_END_INPUTS", "UNSUPPORTED_WAGE_ITEMS")) {
            if (c.declarations().stream().noneMatch(d -> d.kind().equals(kind))) {
                missing.add("declaration " + kind);
            }
        }

        Map<UUID, Map<String, Object>> identity = new LinkedHashMap<>();
        for (Object o : (List<Object>) ((Map<String, Object>) payload.get("source")).get("employees")) {
            Map<String, Object> e = (Map<String, Object>) o;
            identity.put(UUID.fromString((String) e.get("employeeId")), (Map<String, Object>) e.get("facts"));
        }
        List<Object> employees = new ArrayList<>();
        for (Object o : (List<Object>) payload.get("results")) {
            Map<String, Object> r = (Map<String, Object>) o;
            UUID id = UUID.fromString((String) r.get("employeeId"));
            String where = "employee " + id + " ";
            if (!"INCLUDED".equals(r.get("status"))) {
                missing.add(where + "has no calculated result (BLOCKED)");
                continue;
            }
            Map<String, Object> facts = identity.get(id);
            Map<String, Object> day = (Map<String, Object>) r.get("dayCounts");
            Map<String, Object> basic = (Map<String, Object>) r.get("basicPay");
            Map<String, Object> ot = (Map<String, Object>) r.get("overtime");
            Map<String, Object> t = (Map<String, Object>) r.get("totals");
            Map<String, Object> ded = t == null ? null : (Map<String, Object>) t.get("employeeDeductions");
            Map<String, Object> er = t == null ? null : (Map<String, Object>) t.get("employerContributions");
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("employeeId", id);
            e.put("employeeNo", get(missing, where, facts, "employeeNo"));
            e.put("fullName", get(missing, where, facts, "fullName"));
            e.put("identitySuffix", get(missing, where, facts, "identitySuffix"));
            e.put("contractualMonthlyRate", get(missing, where, basic, "monthlyBasic"));
            e.put("scheduledNormalWorkingDays", get(missing, where, day, "scheduledNormalWorkingDays"));
            e.put("paidNormalWorkingDays", get(missing, where, day, "paidNormalWorkingDays"));
            e.put("annualLeaveDays", get(missing, where, day, "approvedAnnualLeaveDays"));
            e.put("unpaidWorkingDays", get(missing, where, day, "approvedUnpaidWorkingDays"));
            e.put("prorationEligibleCalendarDays", get(missing, where, basic, "eligibleCalendarDays"));
            e.put("prorationCalendarDaysInMonth", get(missing, where, basic, "calendarDaysInMonth"));
            e.put("basicPayable", get(missing, where, basic, "basicPayable"));
            e.put("overtimeMinutes", get(missing, where, ot, "totalMinutes"));
            e.put("overtimePay", get(missing, where, ot, "pay"));
            e.put("gross", get(missing, where, t, "gross"));
            Map<String, Object> d = new LinkedHashMap<>();
            for (String k : List.of("epf", "socso", "skbbk", "eis", "pcb")) {
                d.put(k, get(missing, where + "deduction ", ded, k));
            }
            e.put("deductions", d);
            e.put("totalDeductions", get(missing, where, t, "totalDeductions"));
            e.put("netPay", get(missing, where, t, "netPay"));
            Map<String, Object> c2 = new LinkedHashMap<>();
            for (String k : List.of("epf", "socso", "eis")) {
                c2.put(k, get(missing, where + "employer contribution ", er, k));
            }
            e.put("employerContributions", c2);
            e.put("employerTotal", get(missing, where, t, "employerTotal"));
            // D-71: the Admin's declaration that no supported employee has any of these, printed as zero, never omitted.
            Map<String, Object> other = new LinkedHashMap<>();
            for (String k : List.of("sickLeavePay", "restDayWork", "publicHolidayWork", "annualLeaveCashPayment", "allowances", "advances")) {
                other.put(k, "0.00");
            }
            other.put("basis", "D-71 declaration");
            e.put("outOfScopeWageItems", other);
            employees.add(e);
        }
        if (employees.isEmpty()) {
            missing.add("no employee result is included");
        }
        reg.put("employees", employees);
        return new Result(reg, missing);
    }

    private static Object get(List<String> missing, String where, Map<String, Object> from, String key) {
        Object v = from == null ? null : from.get(key);
        if (v == null || (v instanceof String s && s.isBlank())) {
            missing.add(where + key);
        }
        return v;
    }

    private static void require(List<String> missing, String name, Object v) {
        if (Objects.isNull(v) || (v instanceof String s && s.isBlank())) {
            missing.add(name);
        }
    }
}
