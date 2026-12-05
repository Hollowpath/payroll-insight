package com.portfolio.hrpayroll.payroll.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.payroll.run.PayrollRunViews.Totals;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.CompanyChangeView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.EmployeeChange;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.EmployeeLine;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.RunDetailView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.RunSummary;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The pure company comparison on synthetic runs: exact decimals, offsets, added / removed / blocked rows, draft labels and missing revisions. */
class RunChangeComparisonTest {
    static final String SAMPLE = "Sample explanation — no AI model called.";
    static final UUID A = UUID.fromString("00000000-0000-4000-8000-00000000000a");
    static final UUID B = UUID.fromString("00000000-0000-4000-8000-00000000000b");
    static final UUID C = UUID.fromString("00000000-0000-4000-8000-00000000000c");

    static BigDecimal d(String v) { return new BigDecimal(v); }

    static EmployeeLine inc(UUID id, String no, String gross, String ded, String net) {
        return new EmployeeLine(id, no, "Synthetic " + no, "INCLUDED", null, d(gross), d(ded), d(net), d("0.00"));
    }

    static EmployeeLine blocked(UUID id, String no) {
        return new EmployeeLine(id, no, "Synthetic " + no, "BLOCKED", "NO_JURISDICTION", null, null, null, null);
    }

    static RunDetailView run(String month, String status, Integer rev, String gross, String ded, String net, EmployeeLine... lines) {
        RunSummary s = new RunSummary(UUID.randomUUID(), month, status, LocalDate.parse(month + "-27"), rev, lines.length, 0,
                new Totals(d(gross), d(ded), d(net), d("0.00")), null, null, null, null, false, false, null, false);
        return new RunDetailView(s, rev == null ? List.of() : List.of(lines));
    }

    static EmployeeChange row(CompanyChangeView v, UUID id) {
        return v.employees().stream().filter(e -> e.employeeId().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void companyAndEmployeeChangesAreExactSignedDecimalsMatchedByEmployeeId() {
        RunDetailView jan = run("2026-01", "PAID", 1, "8000.10", "1035.30", "6964.80", inc(A, "E1", "4000.00", "517.65", "3482.35"), inc(B, "E2", "4000.10", "517.65", "3482.45"));
        RunDetailView feb = run("2026-02", "PAID", 2, "8100.30", "1035.31", "7064.99", inc(A, "E1", "4100.20", "517.66", "3582.54"), inc(B, "E2", "4000.10", "517.65", "3482.45"));
        CompanyChangeView v = RunChangeComparison.compare(feb, jan, SAMPLE);
        assertThat(v.comparable()).isTrue();
        assertThat(v.warnings()).isEmpty();
        assertThat(v.selected().revisionNo()).isEqualTo(2);
        assertThat(v.comparison().revisionNo()).isEqualTo(1);
        assertThat(v.gross().change()).isEqualTo("+100.20");        // 8100.30 - 8000.10
        assertThat(v.totalDeductions().change()).isEqualTo("+0.01");
        assertThat(v.netPay().change()).isEqualTo("+100.19");
        assertThat(v.netPay().previous()).isEqualTo("6964.80");
        assertThat(v.netPay().selected()).isEqualTo("7064.99");
        assertThat(row(v, A).outcome()).isEqualTo("COMPARED");
        assertThat(row(v, A).gross().change()).isEqualTo("+100.20");
        assertThat(row(v, A).changed()).isTrue();
        assertThat(row(v, B).changed()).isFalse();
        assertThat(row(v, B).netPay().change()).isEqualTo("0.00");
        assertThat(v.direction()).contains("selected month minus the comparison month");
        assertThat(v.sample()).isEqualTo(SAMPLE);
        assertThat(RunChangeComparison.compare(jan, feb, SAMPLE).netPay().change()).isEqualTo("-100.19");   // reversing flips every sign
        assertThat(v.explanation()).contains("RM 7064.99").contains("RM 6964.80").contains("+100.19").contains("do not record why an amount changed, so no cause is given")
                .doesNotContainIgnoringCase("because").doesNotContainIgnoringCase("due to");
    }

    @Test
    void offsettingEmployeeChangesAreShownWhenCompanyNetPayIsFlat() {
        RunDetailView jan = run("2026-01", "PAID", 1, "8000.00", "1000.00", "7000.00", inc(A, "E1", "4000.00", "500.00", "3500.00"), inc(B, "E2", "4000.00", "500.00", "3500.00"));
        RunDetailView feb = run("2026-02", "PAID", 1, "8000.00", "1000.00", "7000.00", inc(A, "E1", "4100.00", "500.00", "3600.00"), inc(B, "E2", "3900.00", "500.00", "3400.00"));
        CompanyChangeView v = RunChangeComparison.compare(feb, jan, SAMPLE);
        assertThat(v.netPay().change()).isEqualTo("0.00");
        assertThat(row(v, A).netPay().change()).isEqualTo("+100.00");
        assertThat(row(v, B).netPay().change()).isEqualTo("-100.00");
        assertThat(row(v, A).changed()).isTrue();
        assertThat(row(v, B).changed()).isTrue();
    }

    @Test
    void addedRemovedAndBlockedEmployeesStayDistinctAndTheirAmountsStayUnavailable() {
        RunDetailView jan = run("2026-01", "PAID", 1, "8000.00", "1000.00", "7000.00", inc(A, "E1", "4000.00", "500.00", "3500.00"), inc(B, "E2", "4000.00", "500.00", "3500.00"));
        RunDetailView feb = run("2026-02", "PAID", 1, "8000.00", "1000.00", "7000.00", blocked(A, "E1"), inc(C, "E3", "4000.00", "500.00", "3500.00"), inc(B, "E2", "4000.00", "500.00", "3500.00"));
        CompanyChangeView v = RunChangeComparison.compare(feb, jan, SAMPLE);
        EmployeeChange blockedNow = row(v, A);
        assertThat(blockedNow.outcome()).isEqualTo("BLOCKED");
        assertThat(blockedNow.selectedStatus()).isEqualTo("BLOCKED");
        assertThat(blockedNow.selectedBlockedReason()).isEqualTo("NO_JURISDICTION");
        assertThat(blockedNow.netPay().selected()).isNull();                  // unavailable, not zero
        assertThat(blockedNow.netPay().previous()).isEqualTo("3500.00");
        assertThat(blockedNow.netPay().change()).isNull();                    // never "-3500.00"
        assertThat(blockedNow.changed()).isTrue();
        EmployeeChange added = row(v, C);
        assertThat(added.presence()).isEqualTo("ADDED");
        assertThat(added.outcome()).isEqualTo("ADDED");
        assertThat(added.comparisonStatus()).isNull();
        assertThat(added.netPay().previous()).isNull();
        assertThat(added.netPay().selected()).isEqualTo("3500.00");
        assertThat(added.netPay().change()).isNull();                         // not "+3500.00": no earlier amount exists
        // Reversed: the same employee is now removed, and a blocked comparison side is equally unavailable.
        CompanyChangeView r = RunChangeComparison.compare(jan, feb, SAMPLE);
        assertThat(row(r, C).outcome()).isEqualTo("REMOVED");
        assertThat(row(r, C).netPay().change()).isNull();
        assertThat(row(r, A).outcome()).isEqualTo("BLOCKED");
        assertThat(row(r, A).comparisonBlockedReason()).isEqualTo("NO_JURISDICTION");
        assertThat(row(r, A).netPay().change()).isNull();
        assertThat(row(v, B).outcome()).isEqualTo("COMPARED");
        assertThat(v.explanation()).contains("1 appear only in 2026-02").contains("0 only in 2026-01").contains("1 has a blocked result");
    }

    @Test
    void nonPaidRunsAreLabelledAndARunWithoutASavedRevisionShowsNoEstimatedComparison() {
        RunDetailView jan = run("2026-01", "PAID", 1, "8000.00", "1000.00", "7000.00", inc(A, "E1", "4000.00", "500.00", "3500.00"));
        RunDetailView draft = run("2026-02", "DRAFT", 2, "8100.00", "1000.00", "7100.00", inc(A, "E1", "4100.00", "500.00", "3600.00"));
        CompanyChangeView v = RunChangeComparison.compare(draft, jan, SAMPLE);
        assertThat(v.comparable()).isTrue();
        assertThat(v.warnings()).containsExactly("2026-02 is DRAFT, not Paid: its figures may change.");
        assertThat(v.selected().paid()).isFalse();
        assertThat(v.comparison().paid()).isTrue();
        assertThat(RunChangeComparison.compare(jan, draft, SAMPLE).warnings()).containsExactly("2026-02 is DRAFT, not Paid: its figures may change.");

        RunDetailView empty = run("2026-02", "DRAFT", null, "0.00", "0.00", "0.00");
        for (CompanyChangeView m : List.of(RunChangeComparison.compare(empty, jan, SAMPLE), RunChangeComparison.compare(jan, empty, SAMPLE))) {
            assertThat(m.comparable()).isFalse();
            assertThat(m.missing()).singleElement().asString().contains("2026-02").contains("no saved revision").contains("Nothing is estimated");
            assertThat(m.gross()).isNull();
            assertThat(m.totalDeductions()).isNull();
            assertThat(m.netPay()).isNull();
            assertThat(m.employees()).isEmpty();
            assertThat(m.warnings()).containsExactly("2026-02 is DRAFT, not Paid: its figures may change.");
            assertThat(m.explanation()).doesNotContain("RM ");
        }
        assertThat(RunChangeComparison.compare(empty, empty, SAMPLE).missing()).hasSize(2);
    }
}
