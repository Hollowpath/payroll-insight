package com.portfolio.hrpayroll.payroll.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.ChangeLine;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.NetPayChangeView;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.OwnPayslipView;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The pure comparison on synthetic saved payslip views: exact signed decimals, offsetting changes, flat months and wording. */
class PayslipChangeComparisonTest {
    static OwnPayslipView slip(String month, String basic, String ot, String gross, String epf, String pcb, String totalDed, String net) {
        Map<String, Object> earnings = new LinkedHashMap<>();
        earnings.put("basicPayable", basic);
        earnings.put("overtimePay", ot);
        earnings.put("gross", gross);
        Map<String, Object> ded = new LinkedHashMap<>();
        ded.put("epf", epf);
        ded.put("socso", "19.75");
        ded.put("skbbk", "0.00");
        ded.put("eis", "7.90");
        ded.put("pcb", pcb);
        return new OwnPayslipView(UUID.randomUUID(), month, LocalDate.parse(month + "-28"), "Synthetic Sdn Bhd", "EMP-1", "Synthetic Person", "1234",
                Map.of(), earnings, ded, totalDed, net, Map.of());
    }

    static ChangeLine line(NetPayChangeView v, String code) {
        return v.components().stream().filter(l -> l.code().equals(code)).findFirst().orElseThrow();
    }

    static final String SAMPLE = "Sample explanation — no AI model called.";

    @Test
    void aRiseAndAFallAreSignedExactDecimalsSelectedMinusComparison() {
        OwnPayslipView jan = slip("2026-01", "4000.00", "0.00", "4000.00", "440.00", "50.00", "517.65", "3482.35");
        OwnPayslipView feb = slip("2026-02", "4000.10", "0.20", "4000.30", "440.01", "49.90", "517.56", "3482.74");
        NetPayChangeView v = PayslipChangeComparison.compare(feb, jan, SAMPLE);
        assertThat(v.selected().wageMonth()).isEqualTo("2026-02");
        assertThat(v.comparison().wageMonth()).isEqualTo("2026-01");
        assertThat(line(v, "basicPayable").change()).isEqualTo("+0.10");     // 4000.10 - 4000.00, no floating-point drift
        assertThat(line(v, "overtimePay").change()).isEqualTo("+0.20");
        assertThat(line(v, "epf").change()).isEqualTo("+0.01");
        assertThat(line(v, "pcb").change()).isEqualTo("-0.10");
        assertThat(line(v, "socso").changed()).isFalse();
        assertThat(line(v, "socso").change()).isEqualTo("0.00");
        assertThat(line(v, "basicPayable").previous()).isEqualTo("4000.00");
        assertThat(line(v, "basicPayable").selected()).isEqualTo("4000.10");
        assertThat(v.net().change()).isEqualTo("+0.39");
        assertThat(v.net().previous()).isEqualTo("3482.35");
        assertThat(v.net().selected()).isEqualTo("3482.74");
        assertThat(v.totals().get(0).change()).isEqualTo("+0.30");
        // Reversing the selection reverses every sign.
        NetPayChangeView r = PayslipChangeComparison.compare(jan, feb, SAMPLE);
        assertThat(r.net().change()).isEqualTo("-0.39");
        assertThat(line(r, "pcb").change()).isEqualTo("+0.10");
        assertThat(v.direction()).isEqualTo("Changes are the selected payslip minus the comparison payslip.");
        assertThat(v.sample()).isEqualTo(SAMPLE);
        assertThat(v.explanation()).contains("RM 3482.74").contains("RM 3482.35").contains("+0.39").contains("Basic pay payable +0.10").contains("PCB (monthly tax deduction) -0.10");
    }

    @Test
    void offsettingChangesAreShownEvenWhenNetPayStaysFlat() {
        // Basic pay up 100.00 and PCB up 100.00 cancel exactly: net is unchanged but two components changed.
        OwnPayslipView jan = slip("2026-01", "4000.00", "0.00", "4000.00", "440.00", "50.00", "517.65", "3482.35");
        OwnPayslipView feb = slip("2026-02", "4100.00", "0.00", "4100.00", "440.00", "150.00", "617.65", "3482.35");
        NetPayChangeView v = PayslipChangeComparison.compare(feb, jan, SAMPLE);
        assertThat(v.net().change()).isEqualTo("0.00");
        assertThat(v.net().changed()).isFalse();
        assertThat(line(v, "basicPayable").change()).isEqualTo("+100.00");
        assertThat(line(v, "basicPayable").changed()).isTrue();
        assertThat(line(v, "pcb").change()).isEqualTo("+100.00");
        assertThat(line(v, "pcb").changed()).isTrue();
        assertThat(v.components().stream().filter(ChangeLine::changed).map(ChangeLine::code).toList()).containsExactly("basicPayable", "pcb");
        assertThat(v.explanation()).contains("same in 2026-02 and 2026-01").contains("Basic pay payable +100.00").contains("PCB (monthly tax deduction) +100.00")
                .contains("offset each other, so net pay did not change");
    }

    @Test
    void identicalMonthsReportNoChangeAndTheWordingClaimsNoCause() {
        OwnPayslipView jan = slip("2026-01", "4000.00", "0.00", "4000.00", "440.00", "50.00", "517.65", "3482.35");
        OwnPayslipView feb = slip("2026-02", "4000.00", "0.00", "4000.00", "440.00", "50.00", "517.65", "3482.35");
        NetPayChangeView v = PayslipChangeComparison.compare(feb, jan, SAMPLE);
        assertThat(v.components()).allMatch(l -> !l.changed());
        assertThat(v.explanation()).contains("No saved earnings or deduction amount differs");
        for (NetPayChangeView x : List.of(v, PayslipChangeComparison.compare(jan, slip("2026-03", "4500.00", "0.00", "4500.00", "495.00", "70.00", "592.65", "3907.35"), SAMPLE))) {
            assertThat(x.explanation()).contains("do not record why an amount changed, so no cause is given")
                    .doesNotContainIgnoringCase("because").doesNotContainIgnoringCase("due to").doesNotContainIgnoringCase("promotion").doesNotContainIgnoringCase("raise");
        }
        assertThat(v.source()).contains("saved payroll results");
    }
}
