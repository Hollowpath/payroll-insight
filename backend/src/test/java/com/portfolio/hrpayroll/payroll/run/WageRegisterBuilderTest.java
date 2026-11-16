package com.portfolio.hrpayroll.payroll.run;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.payroll.run.WageRegisterBuilder.Context;
import com.portfolio.hrpayroll.payroll.run.WageRegisterBuilder.Declaration;
import com.portfolio.hrpayroll.payroll.run.WageRegisterBuilder.Result;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The Regulation 5(c) register construction (D-70, D-71, D-77, D-78): complete payloads pass, any gap is listed. */
class WageRegisterBuilderTest {
    static final UUID EMP = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
    static final UUID ADMIN = UUID.fromString("00000000-0000-0000-0000-0000000000ad");

    static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    /** A payload shaped like a parsed canonical revision: amounts are strings, counts are BigInteger. */
    static Map<String, Object> payload(Map<String, Object> result) {
        Map<String, Object> facts = map("employeeNo", "E0001", "fullName", "Test Employee A", "identitySuffix", "2222");
        Map<String, Object> source = map("employees", List.of(map("employeeId", EMP.toString(), "facts", facts)));
        return map("source", source, "results", List.of(result));
    }

    static Map<String, Object> included() {
        BigInteger i = BigInteger.valueOf(22);
        return map("employeeId", EMP.toString(), "status", "INCLUDED",
                "dayCounts", map("scheduledNormalWorkingDays", i, "paidNormalWorkingDays", i, "approvedAnnualLeaveDays", BigInteger.ZERO,
                        "approvedUnpaidWorkingDays", BigInteger.ZERO),
                "basicPay", map("monthlyBasic", "4000.00", "eligibleCalendarDays", BigInteger.valueOf(31), "calendarDaysInMonth",
                        BigInteger.valueOf(31), "basicPayable", "4000.00"),
                "overtime", map("totalMinutes", BigInteger.ZERO, "pay", "0.00"),
                "totals", map("gross", "4000.00",
                        "employeeDeductions", map("epf", "440.00", "socso", "19.75", "skbbk", "0.00", "eis", "7.90", "pcb", "50.00"),
                        "totalDeductions", "517.65", "netPay", "3482.35",
                        "employerContributions", map("epf", "520.00", "socso", "69.15", "eis", "7.90"), "employerTotal", "597.05"));
    }

    static Context ctx(String employer, List<Declaration> decls) {
        return new Context(YearMonth.of(2026, 1), LocalDate.of(2026, 1, 30), employer, UUID.randomUUID(), 1, "c".repeat(64), "f".repeat(64),
                decls, ADMIN, Instant.parse("2026-01-30T11:00:00Z"), LocalDate.of(2026, 2, 3));
    }

    static List<Declaration> both() {
        return List.of(new Declaration("MONTH_END_INPUTS", "PAYROLL_OFFICER", ADMIN, Instant.parse("2026-01-30T10:30:00Z")),
                new Declaration("UNSUPPORTED_WAGE_ITEMS", "ADMIN", ADMIN, Instant.parse("2026-01-30T10:40:00Z")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aCompletePayloadBuildsAFullRegisterWithTheD71ItemsPrintedAsZero() {
        Result r = WageRegisterBuilder.build(payload(included()), ctx("Example Sdn Bhd (synthetic)", both()));
        assertThat(r.missing()).isEmpty();
        Map<String, Object> reg = r.register();
        assertThat(reg.get("kind")).isEqualTo("WAGE_REGISTER_REGULATION_5C");
        assertThat(reg.get("wagePeriodStart")).isEqualTo(LocalDate.of(2026, 1, 1));
        assertThat(reg.get("wagePeriodEnd")).isEqualTo(LocalDate.of(2026, 1, 31));
        assertThat(reg.get("employerName")).isEqualTo("Example Sdn Bhd (synthetic)");
        Map<String, Object> e = (Map<String, Object>) ((List<Object>) reg.get("employees")).get(0);
        assertThat(e.get("employeeNo")).isEqualTo("E0001");
        assertThat(e.get("identitySuffix")).isEqualTo("2222");
        assertThat(e.get("contractualMonthlyRate")).isEqualTo("4000.00");
        assertThat(e.get("netPay")).isEqualTo("3482.35");
        assertThat(((Map<String, Object>) e.get("deductions")).get("pcb")).isEqualTo("50.00");
        assertThat(((Map<String, Object>) e.get("employerContributions")).get("epf")).isEqualTo("520.00");
        Map<String, Object> other = (Map<String, Object>) e.get("outOfScopeWageItems");
        for (String k : List.of("sickLeavePay", "restDayWork", "publicHolidayWork", "annualLeaveCashPayment", "allowances", "advances")) {
            assertThat(other.get(k)).as(k).isEqualTo("0.00");
        }
        // It serializes canonically, and the result re-parses to the same text.
        String text = CanonicalJson.write(reg);
        assertThat(CanonicalJson.write(CanonicalJson.parse(text))).isEqualTo(text);
    }

    @Test
    @SuppressWarnings("unchecked")
    void anyMissingFieldIsListedAndNothingIsDefaulted() {
        Map<String, Object> bad = included();
        ((Map<String, Object>) bad.get("totals")).put("netPay", null);
        ((Map<String, Object>) ((Map<String, Object>) bad.get("totals")).get("employeeDeductions")).remove("pcb");
        ((Map<String, Object>) bad.get("basicPay")).put("monthlyBasic", " ");
        Result r = WageRegisterBuilder.build(payload(bad), ctx("Example", both()));
        assertThat(r.missing()).anyMatch(m -> m.endsWith("netPay"))
                .anyMatch(m -> m.contains("deduction") && m.endsWith("pcb"))
                .anyMatch(m -> m.endsWith("monthlyBasic"));
    }

    @Test
    void missingDeclarationsBlankEmployerBlockedEmployeesAndAnEmptyRunAreAllIncomplete() {
        assertThat(WageRegisterBuilder.build(payload(included()), ctx("Example", List.of())).missing())
                .contains("declaration MONTH_END_INPUTS", "declaration UNSUPPORTED_WAGE_ITEMS");
        assertThat(WageRegisterBuilder.build(payload(included()), ctx(" ", both())).missing()).contains("employerName");
        assertThat(WageRegisterBuilder.build(payload(included()), ctx(null, both())).missing()).contains("employerName");
        Map<String, Object> blocked = map("employeeId", EMP.toString(), "status", "BLOCKED", "reasons", List.of());
        assertThat(WageRegisterBuilder.build(payload(blocked), ctx("Example", both())).missing())
                .anyMatch(m -> m.contains("BLOCKED")).contains("no employee result is included");
        Map<String, Object> noResults = map("source", map("employees", new ArrayList<>()), "results", new ArrayList<>());
        assertThat(WageRegisterBuilder.build(noResults, ctx("Example", both())).missing()).contains("no employee result is included");
    }
}
