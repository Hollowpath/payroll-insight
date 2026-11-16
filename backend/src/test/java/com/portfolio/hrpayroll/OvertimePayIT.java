package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.portfolio.hrpayroll.OvertimeTestConfigs.TestClockConfig;
import com.portfolio.hrpayroll.overtime.OvertimePayCalculator.ApprovedLine;
import com.portfolio.hrpayroll.overtime.OvertimePayInputs;
import com.portfolio.hrpayroll.overtime.OvertimeViews;
import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;

/**
 * Overtime step 6: no overtime API exposes pay, salary or rate; the approved-lines seam reads only approved entries; and
 * the approvals status filter accepts only PENDING and ALL.
 */
@Import(TestClockConfig.class)
class OvertimePayIT extends OvertimeTestBase {
    /** Field names that would reveal a calculated amount, a salary or a rate. */
    static final Pattern PAY_LIKE = Pattern.compile("(?i)(pay|salary|rate|amount|wage|cost|price|money|ringgit|earn)");

    @Autowired OvertimePayInputs payInputs;
    @Autowired @org.springframework.beans.factory.annotation.Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping mappings;

    // ---- response shape ------------------------------------------------------------------------------------

    private static void collectNames(JsonNode node, Set<String> out) {
        if (node.isObject()) {
            node.propertyNames().forEach(name -> {
                out.add(name);
                collectNames(node.get(name), out);
            });
        } else if (node.isArray()) {
            node.forEach(child -> collectNames(child, out));
        }
    }

    private void assertNoPayLikeFields(String what, JsonNode body) {
        Set<String> names = new TreeSet<>();
        collectNames(body, names);
        assertThat(names).as(what).isNotEmpty();
        names.forEach(n -> assertThat(PAY_LIKE.matcher(n).find()).as("%s has the field '%s'", what, n).isFalse());
        // A figure the calculator would produce for these entries (RM37.50 for 2 hours on RM2,600) is not in any body either.
        assertThat(body.toString()).as(what).doesNotContain("37.5").doesNotContain("2600");
    }

    @Test
    void noOvertimeResponseExposesAPayAmountASalaryOrARate() throws Exception {
        OWNER_JDBC.update("DELETE FROM salary_version WHERE employee_id = ?", acc.employeeAId());
        salary(acc.employeeAId(), LocalDateOf.JOIN_MONTH, "2600.00");

        JsonNode submitted = submit(empA, MON, 120, 201);
        assertNoPayLikeFields("submission response", submitted);
        submit(empA, TUE, 120, 201);
        assertNoPayLikeFields("own list", call(get("/api/overtime/my/requests"), empA, null, 200));
        assertNoPayLikeFields("approver list (pending)", call(get("/api/overtime/approvals"), officer, null, 200));
        assertNoPayLikeFields("approver list (all)", call(get("/api/overtime/approvals?status=ALL"), officer, null, 200));

        String approve = "/api/overtime/approvals/" + submitted.get("id").asText() + "/approve";
        assertNoPayLikeFields("approval response", call(post(approve), officer, Map.of("reason", "ok"), 200));
        String second = call(get("/api/overtime/approvals"), officer, null, 200).get("items").get(0).get("id").asText();
        assertNoPayLikeFields("rejection response",
                call(post("/api/overtime/approvals/" + second + "/reject"), officer, Map.of("reason", "no"), 200));
        assertNoPayLikeFields("own list after decisions", call(get("/api/overtime/my/requests"), empA, null, 200));

        // The Officer's own entries, decided by the Admin, are covered too.
        UUID officerEntry = UUID.fromString(submit(officer, WED, 60, 201).get("id").asText());
        assertNoPayLikeFields("admin list", call(get("/api/overtime/approvals"), admin, null, 200));
        assertNoPayLikeFields("admin decision",
                call(post("/api/overtime/approvals/" + officerEntry + "/approve"), admin, null, 200));
    }

    /** Local constants kept out of the test base. */
    static final class LocalDateOf {
        static final java.time.LocalDate JOIN_MONTH = java.time.LocalDate.of(2025, 3, 1);
    }

    @Test
    void theViewRecordsHaveNoPayLikeComponents() {
        for (Class<?> c : OvertimeViews.class.getDeclaredClasses()) {
            for (RecordComponent component : c.getRecordComponents()) {
                assertThat(PAY_LIKE.matcher(component.getName()).find())
                        .as("%s.%s", c.getSimpleName(), component.getName()).isFalse();
            }
        }
        assertThat(OvertimeViews.class.getDeclaredClasses()).isNotEmpty();
    }

    @Test
    void theOvertimeApiIsExactlyTheFiveKnownEndpointsAndNothingPayRelatedIsMapped() {
        Set<String> overtime = new TreeSet<>();
        Set<String> payRelated = new TreeSet<>();
        for (RequestMappingInfo info : mappings.getHandlerMethods().keySet()) {
            Set<String> patterns = info.getPathPatternsCondition() != null
                    ? info.getPathPatternsCondition().getPatternValues() : Set.of();
            for (String pattern : patterns) {
                for (var method : info.getMethodsCondition().getMethods()) {
                    if (pattern.contains("/overtime")) overtime.add(method + " " + pattern);
                }
                if (pattern.toLowerCase().matches(".*(pay|salary|rate|amount|wage).*") && pattern.contains("overtime")) {
                    payRelated.add(pattern);
                }
            }
        }
        assertThat(overtime).containsExactlyInAnyOrder(
                "POST /api/overtime/requests",
                "GET /api/overtime/my/requests",
                "GET /api/overtime/approvals",
                "POST /api/overtime/approvals/{id}/approve",
                "POST /api/overtime/approvals/{id}/reject");
        assertThat(payRelated).isEmpty();
    }

    // ---- approvals status filter ---------------------------------------------------------------------------

    @Test
    void theApprovalsStatusFilterAcceptsOnlyPendingAndAllInAnyCase() throws Exception {
        UUID e = UUID.fromString(submit(empA, MON, 60, 201).get("id").asText());
        submit(empB, TUE, 60, 201);
        call(post("/api/overtime/approvals/" + e + "/approve"), officer, null, 200);

        for (String pending : new String[]{"PENDING", "pending", "Pending", "pEnDiNg"}) {
            assertThat(call(get("/api/overtime/approvals?status=" + pending), officer, null, 200).get("items")).as(pending).hasSize(1);
        }
        for (String all : new String[]{"ALL", "all", "All", "aLl"}) {
            assertThat(call(get("/api/overtime/approvals?status=" + all), officer, null, 200).get("items")).as(all).hasSize(2);
        }
        assertThat(call(get("/api/overtime/approvals"), officer, null, 200).get("items")).hasSize(1);   // default is PENDING
        for (String bad : new String[]{"DONE", "APPROVED", "REJECTED", "ALL,PENDING", "", "%20", "PENDING%20", "null", "0", "ALLL"}) {
            JsonNode refused = call(get("/api/overtime/approvals?status=" + bad), officer, null, 400);
            assertThat(refused.get("errors").has("status")).as(bad).isTrue();
            assertThat(refused.get("errors").get("status").asText()).contains("PENDING").contains("ALL");
        }
        // Authorization still comes first: an Employee is refused whatever the filter.
        call(get("/api/overtime/approvals?status=DONE"), empA, null, 403);
    }

    // ---- the approved-lines seam ---------------------------------------------------------------------------

    @Test
    void onlyApprovedEntriesAreReadAndEachMonthIsPricedFromItsOwnEffectiveSalary() throws Exception {
        UUID a = acc.employeeAId();
        salary(a, java.time.LocalDate.of(2026, 8, 1), "2600.00");        // August on RM2,600; July stays on RM4,000
        seed(a, MON, 120, "APPROVED");
        seed(a, MON.plusDays(3), 60, "APPROVED");                          // Thursday
        seed(a, TUE, 120, "PENDING");                                       // never priced
        seed(a, WED, 120, "REJECTED");                                      // never priced
        seed(a, java.time.LocalDate.of(2026, 7, 31), 120, "APPROVED");     // July, on the earlier RM4,000.00
        seed(acc.employeeBId(), MON, 240, "APPROVED");                      // another employee: never mixed in
        long entries = entries();
        long audits = count("SELECT count(*) FROM audit_event");

        List<ApprovedLine> august = payInputs.approvedLines(a, YearMonth.of(2026, 8));
        assertThat(august).hasSize(2);
        august.forEach(l -> assertThat(l.monthlyBasic()).isEqualByComparingTo("2600.00"));
        assertThat(august.get(0).minutes()).isEqualTo(120);
        assertThat(payInputs.monthlyPay(a, YearMonth.of(2026, 8))).isEqualTo(new BigDecimal("56.25"));   // 180 minutes, exact

        List<ApprovedLine> july = payInputs.approvedLines(a, YearMonth.of(2026, 7));
        assertThat(july).singleElement().satisfies(l -> assertThat(l.monthlyBasic()).isEqualByComparingTo("4000.00"));
        assertThat(payInputs.monthlyPay(a, YearMonth.of(2026, 7))).isEqualTo(new BigDecimal("57.70"));   // OT-2b

        assertThat(payInputs.approvedLines(a, YearMonth.of(2026, 9))).isEmpty();
        assertThat(payInputs.monthlyPay(a, YearMonth.of(2026, 9))).isEqualTo(new BigDecimal("0.00"));
        assertThat(payInputs.monthlyPay(UUID.randomUUID(), YearMonth.of(2026, 8))).isEqualTo(new BigDecimal("0.00"));

        // Reading prices nothing into storage and changes nothing.
        assertThat(entries()).isEqualTo(entries);
        assertThat(count("SELECT count(*) FROM audit_event")).isEqualTo(audits);
        assertThat(count("SELECT count(*) FROM overtime_entry WHERE status = 'APPROVED'")).isEqualTo(4);
    }

    @Test
    void anApprovedLineWithNoEffectiveSalaryIsADataErrorNotASilentZero() {
        UUID b = acc.employeeBId();
        seed(b, MON, 60, "APPROVED");
        OWNER_JDBC.update("DELETE FROM salary_version WHERE employee_id = ?", b);
        assertThatThrownBy(() -> payInputs.monthlyPay(b, YearMonth.of(2026, 8)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("No monthly basic salary");
        // A pending entry in the same state is simply not read.
        OWNER_JDBC.update("UPDATE overtime_entry SET status = 'REJECTED', decided_by = ?, decided_at = now(), "
                + "decision_reason = 'x', version = version + 1 WHERE employee_id = ?", UUID.randomUUID(), b);
        assertThat(payInputs.monthlyPay(b, YearMonth.of(2026, 8))).isEqualTo(new BigDecimal("0.00"));
        assertThat(new ArrayList<>(payInputs.approvedLines(b, YearMonth.of(2026, 8)))).isEmpty();
    }
}
