package com.portfolio.hrpayroll.payroll.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.EvidenceRef;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.ExplanationStatement;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.OwnPayslipView;
import com.portfolio.hrpayroll.payroll.web.PayslipInsights.Detail;
import com.portfolio.hrpayroll.payroll.web.PayslipInsights.OtLine;
import com.portfolio.hrpayroll.payroll.web.PayslipInsights.Pcb;
import com.portfolio.hrpayroll.payroll.web.PayslipInsights.PreviousMonth;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The deterministic insights, with fixed figures worked out by hand. March: an employee who joined on 4 March (28 of 31 calendar days), has
 * one approved unpaid working day (27 eligible days), 210 approved overtime minutes and one company holiday. Basic pay is 4000.00 x 27 / 31 =
 * 3483.870967... = 3483.87; overtime is 400000 x 3 x 210 / 24960 = 10096.15... sen, rounded UP once to 10097 sen = 100.97; gross 3584.84.
 */
class PayslipInsightsTest {
    static final UUID RUN = UUID.fromString("11111111-2222-4333-8444-555555555555");
    static final UUID PREV_RUN = UUID.fromString("99999999-8888-4777-8666-555555555555");
    static final String LINK = "/payslips?payslip=" + RUN;

    static OwnPayslipView slip(String month, String basic, String ot, String gross, String epf, String socso, String skbbk, String eis, String pcb,
                               String totalDed, String net) {
        Map<String, Object> earnings = new LinkedHashMap<>();
        earnings.put("basicPayable", basic);
        earnings.put("overtimePay", ot);
        earnings.put("gross", gross);
        Map<String, Object> ded = new LinkedHashMap<>();
        ded.put("epf", epf);
        ded.put("socso", socso);
        ded.put("skbbk", skbbk);
        ded.put("eis", eis);
        ded.put("eisExempt", false);
        ded.put("pcb", pcb);
        return new OwnPayslipView(RUN, month, LocalDate.parse(month + "-28"), "Employer Sdn Bhd (synthetic)", "EMP-7777", "Synthetic Person Name", "4321",
                Map.of(), earnings, ded, totalDed, net, Map.of("epf", "520.00"));
    }

    static OwnPayslipView slip() {
        return slip("2026-03", "3483.87", "100.97", "3584.84", "395.00", "17.75", "4.40", "7.20", "120.00", "544.35", "3040.49");
    }

    static OwnPayslipView februarySlip() {
        OwnPayslipView v = februaryValues();
        return new OwnPayslipView(PREV_RUN, v.wageMonth(), v.actualPaymentDate(), v.employerName(), v.employeeNo(), v.fullName(), v.identitySuffix(), v.dayCounts(),
                v.earnings(), v.deductions(), v.totalDeductions(), v.netPay(), v.employerContributionsInformational());
    }

    private static OwnPayslipView februaryValues() {
        return slip("2026-02", "4000.00", "0.00", "4000.00", "440.00", "19.75", "0.00", "7.90", "150.00", "617.65", "3382.35");
    }

    static Detail detail() {
        return new Detail(31, 28, 19, 18, 2, 1, 1, 0, new BigDecimal("4000.00"), 27, new BigDecimal("3483.87"), new BigDecimal("516.13"),
                210, new BigDecimal("100.97"), List.of(new OtLine(120, new BigDecimal("4000.00")), new OtLine(90, new BigDecimal("4000.00"))),
                new BigDecimal("3584.84"), new BigDecimal("3584.84"), new BigDecimal("6000.00"), false,
                new Pcb(new BigDecimal("120.00"), new BigDecimal("8000.00"), new BigDecimal("880.00"), new BigDecimal("300.00"), new BigDecimal("3584.84"), false));
    }

    static Detail februaryDetail() {
        return new Detail(28, 28, 18, 18, 0, 0, 2, 0, new BigDecimal("4000.00"), 28, new BigDecimal("4000.00"), new BigDecimal("0.00"),
                0, new BigDecimal("0.00"), List.of(), new BigDecimal("4000.00"), new BigDecimal("4000.00"), new BigDecimal("6000.00"), false, null);
    }

    static PreviousMonth previous() {
        return new PreviousMonth(februarySlip(), februaryDetail());
    }

    @Test
    void saysWhyTakeHomePayChangedLeadingWithTheOvertimeAndWhatLeftBasicPayAlone() {
        OwnPayslipView january = slip("2026-01", "3500.00", "0.00", "3500.00", "385.00", "17.25", "0.00", "6.90", "0.00", "409.15", "3090.85");
        OwnPayslipView february = slip("2026-02", "3500.00", "50.49", "3550.49", "385.00", "17.75", "0.00", "7.10", "0.00", "409.85", "3140.64");
        Detail was = new Detail(31, 31, 20, 20, 0, 0, 0, 0, new BigDecimal("3500.00"), 31, new BigDecimal("3500.00"), new BigDecimal("0.00"),
                0, new BigDecimal("0.00"), List.of(), new BigDecimal("3500.00"), new BigDecimal("3500.00"), new BigDecimal("6000.00"), false, null);
        Detail now = new Detail(28, 28, 18, 18, 1, 0, 0, 0, new BigDecimal("3500.00"), 28, new BigDecimal("3500.00"), new BigDecimal("0.00"),
                120, new BigDecimal("50.49"), List.of(new OtLine(120, new BigDecimal("3500.00"), "2026-02-10")),
                new BigDecimal("3500.00"), new BigDecimal("3550.49"), new BigDecimal("6000.00"), false, null);

        assertThat(PayslipInsights.changes(february, now, new PreviousMonth(january, was))).containsExactly(
                "You took home RM 49.79 more than in January 2026, mainly because you were paid for 2 hours of approved overtime on 10 February, which added RM 50.49.",
                "RM 0.70 more went to deductions: SOCSO RM 0.50 more and EIS RM 0.20 more.",
                "Your basic pay stayed at RM 3,500.00. Your 1 day of approved annual leave was paid, so it did not reduce it.");
        // No earlier month, or saved parts that do not add up to the change: nothing is claimed.
        assertThat(PayslipInsights.changes(february, now, null)).isEmpty();
        OwnPayslipView wrong = slip("2026-02", "3500.00", "50.49", "3550.49", "385.00", "17.75", "0.00", "7.10", "0.00", "409.85", "3200.00");
        assertThat(PayslipInsights.changes(wrong, now, new PreviousMonth(january, was))).isEmpty();
    }

    static Map<String, ExplanationStatement> byType(List<ExplanationStatement> list) {
        Map<String, ExplanationStatement> m = new LinkedHashMap<>();
        for (ExplanationStatement s : list) m.put(s.type(), s);
        return m;
    }

    static Map<String, ExplanationStatement> all() {
        return byType(PayslipInsights.build(slip(), detail(), previous(), LINK));
    }

    @Test
    void everyStatementIsPresentInTheDefaultOrderWithTheExactWordingAndArithmetic() {
        Map<String, ExplanationStatement> s = all();
        assertThat(s.keySet()).containsExactlyElementsOf(PayslipInsights.ORDER);
        assertThat(s.get("DAYS_SUMMARY").text()).isEqualTo("In 2026-03 you had 19 scheduled working days (1 company holiday on working days not counted). "
                + "18 of them were paid working days and 1 was an approved unpaid working day. 2 days of approved annual leave are included in the paid working days.");
        assertThat(s.get("BASIC_PAY_DERIVATION").text()).isEqualTo("Your contractual monthly basic is RM 4000.00. Basic pay is paid for 27 of the 31 calendar days in 2026-03: "
                + "RM 4000.00 × 27 ÷ 31 = RM 3483.87, which is RM 516.13 less than the full monthly basic. "
                + "The 4 days not paid are 3 days outside your saved employment dates and 1 approved unpaid working day.");
        assertThat(s.get("OVERTIME_SUMMARY").text()).isEqualTo("Overtime pay of RM 100.97 is for 210 minutes (3 hours 30 minutes) of approved overtime across 2 entries in 2026-03. "
                + "Each approved entry is worth your monthly basic ÷ 26 ÷ 8 × 1.5 for every hour worked, the entries are added together, and the total is rounded up once to the next sen.");
        assertThat(s.get("CONTRIBUTION_BASIS").text()).isEqualTo("EPF (RM 395.00) was calculated on an EPF wage of RM 3584.84, which equals your gross pay. "
                + "SOCSO (RM 17.75), SKBBK (RM 4.40) and EIS (RM 7.20) were calculated on a wage of RM 3584.84, which equals your gross pay.");
        assertThat(s.get("PCB_CONTEXT").text()).isEqualTo("PCB for 2026-03 is RM 120.00. The saved calculation used the gross pay and EPF from earlier months of the year "
                + "(RM 8000.00 gross and RM 880.00 EPF), the PCB already deducted earlier in the year (RM 300.00), and this month's gross pay of RM 3584.84. "
                + "This describes the saved inputs; it is not a tax ruling.");
        assertThat(s.get("MONTH_COMPARISON").text()).isEqualTo("Net pay is RM 3040.49 in 2026-03 and RM 3382.35 in 2026-02, RM 341.86 lower in 2026-03. "
                + "Saved amounts that differ (2026-03 minus 2026-02): Basic pay payable -516.13; Overtime pay +100.97; EPF -45.00; SOCSO -2.00; SKBBK +4.40; EIS -0.70; PCB -30.00. "
                + "Saved counts that differ (2026-02 → 2026-03): Scheduled working days 18 → 19; Approved annual leave days 0 → 2; Approved unpaid working days 0 → 1; "
                + "Days basic pay is paid for 28 → 27; Overtime 0 minutes → 210 minutes. " + PayslipInsights.NO_CAUSE);
        assertThat(s.get("DEDUCTION_GLOSSARY").text()).startsWith("What the deductions on your payslip are. EPF is your contribution to the Employees Provident Fund");
    }

    @Test
    void theComparisonDifferencesAddUpExactly() {
        // gross change + (-deduction change) = net change, using the same saved strings the statement quotes.
        BigDecimal gross = new BigDecimal("3584.84").subtract(new BigDecimal("4000.00"));
        BigDecimal deductions = new BigDecimal("544.35").subtract(new BigDecimal("617.65"));
        assertThat(gross.subtract(deductions)).isEqualByComparingTo(new BigDecimal("-341.86"));
        assertThat(all().get("MONTH_COMPARISON").evidence()).extracting(EvidenceRef::amount).containsExactly("3040.49", "3382.35", "-341.86");
    }

    @Test
    void moneyDaysMinutesAndCountsAreNeverMixedUp() {
        for (ExplanationStatement s : all().values()) {
            for (EvidenceRef e : s.evidence()) {
                String id = e.id();
                String expected = id.startsWith("days.") ? PayslipInsights.DAYS : id.equals("ot.minutes") ? PayslipInsights.MINUTES
                        : id.equals("ot.entries") ? PayslipInsights.COUNT : PayslipInsights.MYR;
                assertThat(e.unit()).as(id).isEqualTo(expected);
                // The earlier month's figure links to the earlier month's own payslip; everything else to this one.
                assertThat(e.link()).isEqualTo(id.equals("prev.net") ? "/payslips?payslip=" + PREV_RUN : LINK);
                assertThat(PayslipInsights.EVIDENCE.get(s.type())).as("%s may cite %s", s.type(), id).contains(id);
                assertThat(e.amount()).matches(expected.equals(PayslipInsights.MYR) ? "-?\\d+\\.\\d\\d|\\+\\d+\\.\\d\\d" : "\\d+");     // a day count is a whole number, money has two places
            }
            assertThat(s.evidence()).extracting(EvidenceRef::id).contains(PayslipInsights.EVIDENCE.get(s.type()).get(0));         // its headline is always cited
        }
    }

    @Test
    void everyRmFigureInATextIsASavedFigureNotAnInventedOne() {
        Set<String> saved = new java.util.TreeSet<>();
        for (OwnPayslipView v : List.of(slip(), februarySlip())) {
            v.earnings().values().forEach(x -> saved.add(String.valueOf(x)));
            v.deductions().values().forEach(x -> saved.add(String.valueOf(x)));
            saved.add(v.totalDeductions());
            saved.add(v.netPay());
        }
        for (Detail d : List.of(detail(), februaryDetail())) {
            for (BigDecimal b : List.of(d.monthlyBasic(), d.basicPayable(), d.reduction(), d.otPay(), d.epfWage(), d.socsoEisWage(), d.socialCeiling())) saved.add(b.toPlainString());
            if (d.pcb() != null) for (BigDecimal b : List.of(d.pcb().amount(), d.pcb().ytdGross(), d.pcb().ytdEpf(), d.pcb().ytdPcb(), d.pcb().currentGross())) saved.add(b.toPlainString());
        }
        saved.add("341.86");                                                    // the exact difference of two saved nets, the one derived figure
        Pattern rm = Pattern.compile("RM (\\d+\\.\\d\\d)");
        for (ExplanationStatement s : all().values()) {
            Matcher m = rm.matcher(s.text());
            while (m.find()) assertThat(saved).as("%s quotes RM %s", s.type(), m.group(1)).contains(m.group(1));
        }
    }

    @Test
    void noStatementGivesACauseTheSavedResultsDoNotRecord() {
        for (ExplanationStatement s : all().values()) {
            assertThat(s.text().toLowerCase()).as(s.type()).doesNotContain("because", "due to", "as a result", "caused", "reason for", "thanks to", "owing to");
        }
        assertThat(all().get("MONTH_COMPARISON").text()).endsWith(PayslipInsights.NO_CAUSE);
    }

    @Test
    void arithmeticThatDoesNotReconcileIsLeftOutNotShown() {
        Detail d = detail();
        // Basic pay that is not monthly x eligible / calendar days.
        Detail badBasic = new Detail(d.calendarDays(), d.employmentDays(), d.scheduled(), d.paid(), d.annualLeave(), d.unpaid(), d.holidays(), d.substitutes(), d.monthlyBasic(),
                d.eligibleDays(), new BigDecimal("3483.88"), new BigDecimal("516.12"), d.otMinutes(), d.otPay(), d.otLines(), d.epfWage(), d.socsoEisWage(),
                d.socialCeiling(), false, d.pcb());
        assertThat(byType(PayslipInsights.build(slip(), badBasic, null, LINK))).doesNotContainKey("BASIC_PAY_DERIVATION").containsKey("OVERTIME_SUMMARY");
        // Overtime pay that is not the once-rounded-up exact sum.
        Detail badOt = new Detail(d.calendarDays(), d.employmentDays(), d.scheduled(), d.paid(), d.annualLeave(), d.unpaid(), d.holidays(), d.substitutes(), d.monthlyBasic(),
                d.eligibleDays(), d.basicPayable(), d.reduction(), d.otMinutes(), new BigDecimal("100.96"), d.otLines(), d.epfWage(), d.socsoEisWage(), d.socialCeiling(), false, d.pcb());
        assertThat(byType(PayslipInsights.build(slip(), badOt, null, LINK))).doesNotContainKey("OVERTIME_SUMMARY");
        // Overtime minutes that do not match the entries.
        Detail badMinutes = new Detail(d.calendarDays(), d.employmentDays(), d.scheduled(), d.paid(), d.annualLeave(), d.unpaid(), d.holidays(), d.substitutes(), d.monthlyBasic(),
                d.eligibleDays(), d.basicPayable(), d.reduction(), 211, d.otPay(), d.otLines(), d.epfWage(), d.socsoEisWage(), d.socialCeiling(), false, d.pcb());
        assertThat(byType(PayslipInsights.build(slip(), badMinutes, null, LINK))).doesNotContainKey("OVERTIME_SUMMARY");
        // Paid days that are not scheduled minus unpaid.
        Detail badDays = new Detail(d.calendarDays(), d.employmentDays(), d.scheduled(), 19, d.annualLeave(), d.unpaid(), d.holidays(), d.substitutes(), d.monthlyBasic(),
                d.eligibleDays(), d.basicPayable(), d.reduction(), d.otMinutes(), d.otPay(), d.otLines(), d.epfWage(), d.socsoEisWage(), d.socialCeiling(), false, d.pcb());
        assertThat(byType(PayslipInsights.build(slip(), badDays, null, LINK))).doesNotContainKey("DAYS_SUMMARY");
        // Eligible days that are not employment days minus unpaid days.
        Detail badEligible = new Detail(d.calendarDays(), d.employmentDays(), d.scheduled(), d.paid(), d.annualLeave(), d.unpaid(), d.holidays(), d.substitutes(), d.monthlyBasic(),
                26, d.basicPayable(), d.reduction(), d.otMinutes(), d.otPay(), d.otLines(), d.epfWage(), d.socsoEisWage(), d.socialCeiling(), false, d.pcb());
        assertThat(byType(PayslipInsights.build(slip(), badEligible, null, LINK))).doesNotContainKey("BASIC_PAY_DERIVATION");
        // A PCB that differs from the payslip's PCB.
        Detail badPcb = new Detail(d.calendarDays(), d.employmentDays(), d.scheduled(), d.paid(), d.annualLeave(), d.unpaid(), d.holidays(), d.substitutes(), d.monthlyBasic(),
                d.eligibleDays(), d.basicPayable(), d.reduction(), d.otMinutes(), d.otPay(), d.otLines(), d.epfWage(), d.socsoEisWage(), d.socialCeiling(), false,
                new Pcb(new BigDecimal("121.00"), d.pcb().ytdGross(), d.pcb().ytdEpf(), d.pcb().ytdPcb(), d.pcb().currentGross(), false));
        assertThat(byType(PayslipInsights.build(slip(), badPcb, null, LINK))).doesNotContainKey("PCB_CONTEXT");
    }

    @Test
    void anOrdinaryFullMonthHasNothingToExplainAboutDaysProrationOrOvertime() {
        OwnPayslipView p = februarySlip();
        Detail d = new Detail(28, 28, 20, 20, 0, 0, 0, 0, new BigDecimal("4000.00"), 28, new BigDecimal("4000.00"), new BigDecimal("0.00"),
                0, new BigDecimal("0.00"), List.of(), new BigDecimal("4000.00"), new BigDecimal("4000.00"), new BigDecimal("6000.00"), false,
                new Pcb(new BigDecimal("150.00"), new BigDecimal("0.00"), new BigDecimal("0.00"), new BigDecimal("0.00"), new BigDecimal("4000.00"), false));
        Map<String, ExplanationStatement> s = byType(PayslipInsights.build(p, d, null, LINK));
        assertThat(s.keySet()).containsExactly("CONTRIBUTION_BASIS", "PCB_CONTEXT", "DEDUCTION_GLOSSARY");
    }

    @Test
    void theComparisonNeedsAnEarlierPaidMonthAndStatesNoDifferenceWhenThereIsNone() {
        assertThat(byType(PayslipInsights.build(slip(), detail(), null, LINK))).doesNotContainKey("MONTH_COMPARISON");
        assertThat(byType(PayslipInsights.build(februarySlip(), februaryDetail(), new PreviousMonth(februarySlip(), februaryDetail()), LINK))).doesNotContainKey("MONTH_COMPARISON");   // the same month is not "previous"
        ExplanationStatement same = byType(PayslipInsights.build(februarySlip(), februaryDetail(), new PreviousMonth(slip("2026-01", "4000.00", "0.00", "4000.00", "440.00", "19.75", "0.00", "7.90",
                "150.00", "617.65", "3382.35"), februaryDetail()), LINK)).get("MONTH_COMPARISON");
        assertThat(same.text()).contains("the same in both months").contains("No saved earnings or deduction amount differs")
                .contains("The saved working-day counts and overtime minutes are the same in both months.");
    }

    @Test
    void aCeilingAndAnExemptEisAreStatedAsSavedFacts() {
        OwnPayslipView p = slip("2026-03", "7000.00", "0.00", "7000.00", "770.00", "29.75", "0.00", "0.00", "300.00", "1099.75", "5900.25");
        p.deductions().put("eisExempt", true);
        Detail d = new Detail(31, 31, 22, 22, 0, 0, 0, 0, new BigDecimal("7000.00"), 31, new BigDecimal("7000.00"), new BigDecimal("0.00"), 0, new BigDecimal("0.00"), List.of(),
                new BigDecimal("7000.00"), new BigDecimal("7000.00"), new BigDecimal("6000.00"), true, null);
        ExplanationStatement s = byType(PayslipInsights.build(p, d, null, LINK)).get("CONTRIBUTION_BASIS");
        assertThat(s.text()).contains("SOCSO (RM 29.75) was calculated on a wage of RM 7000.00").contains("EIS does not apply in this month's saved result")
                .contains("That wage is above the SOCSO and EIS ceiling of RM 6000.00.");
        assertThat(s.evidence()).extracting(EvidenceRef::id).contains("ceiling.socsoEis").doesNotContain("ded.eis", "ded.skbbk");
        assertThat(byType(PayslipInsights.build(p, d, null, LINK)).get("DEDUCTION_GLOSSARY").text()).doesNotContain("Employment Insurance");
    }

    @Test
    void minutesAreAlsoShownAsHoursButNeverAsMoney() {
        assertThat(PayslipInsights.minutesText(45)).isEqualTo("45 minutes");
        assertThat(PayslipInsights.minutesText(60)).isEqualTo("60 minutes (1 hour)");
        assertThat(PayslipInsights.minutesText(90)).isEqualTo("90 minutes (1 hour 30 minutes)");
        assertThat(PayslipInsights.minutesText(1)).isEqualTo("1 minute");
    }

    @Test
    void theSavedResultIsReadIntoDetailAndAnythingMissingMeansNoInsights() {
        Map<String, Object> result = new LinkedHashMap<>();
        Map<String, Object> day = new LinkedHashMap<>();
        day.put("calendarDaysInMonth", 31);
        day.put("employmentCalendarDays", 28);
        day.put("scheduledNormalWorkingDays", 19);
        day.put("paidNormalWorkingDays", 18);
        day.put("approvedAnnualLeaveDays", 2);
        day.put("approvedUnpaidWorkingDays", 1);
        day.put("holidayDatesExcluded", List.of("2026-03-20"));
        day.put("substituteDatesExcluded", List.of());
        result.put("dayCounts", day);
        Map<String, Object> basic = new LinkedHashMap<>();
        basic.put("monthlyBasic", "4000.00");
        basic.put("eligibleCalendarDays", 27);
        basic.put("basicPayable", "3483.87");
        basic.put("derivedReduction", "516.13");
        result.put("basicPay", basic);
        Map<String, Object> l1 = Map.of("minutes", 120, "monthlyBasic", "4000.00"), l2 = Map.of("minutes", 90, "monthlyBasic", "4000.00");
        result.put("overtime", Map.of("lines", List.of(l1, l2), "totalMinutes", 210, "pay", "100.97"));
        result.put("statutory", Map.of("wageBases", Map.of("epfWage", "3584.84", "socsoEisWage", "3584.84"), "socso", Map.of("ceiling", "6000.00", "ceilingApplied", false)));
        result.put("pcb", Map.of("pcb", "120.00", "belowThreshold", false,
                "inputs", Map.of("accumulatedGross", "8000.00", "accumulatedEpf", "880.00", "accumulatedPcb", "300.00", "currentGross", "3584.84")));
        Detail d = Detail.of(result);
        assertThat(d).isNotNull();
        assertThat(d.holidays()).isEqualTo(1);
        assertThat(d.otLines()).hasSize(2);
        assertThat(d.pcb().ytdGross()).isEqualByComparingTo("8000.00");
        assertThat(d.eligibleDays()).isEqualTo(27);
        result.remove("overtime");
        assertThat(Detail.of(result)).isNull();
        assertThat(PayslipInsights.build(slip(), null, previous(), LINK)).isEmpty();
        List<ExplanationStatement> none = new ArrayList<>(PayslipInsights.build(slip(), null, null, LINK));
        assertThat(none).isEmpty();
    }
}
