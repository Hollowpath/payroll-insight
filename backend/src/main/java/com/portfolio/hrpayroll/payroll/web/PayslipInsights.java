package com.portfolio.hrpayroll.payroll.web;

import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.EvidenceRef;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.ExplanationStatement;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.OwnPayslipView;
import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.TextStyle;
import java.util.Locale;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The deterministic, explanatory half of "Explain my pay": statements the SERVER writes from the caller's own saved payroll result, with no
 * model involved. Each one says what the saved payslip shows beyond its totals (how basic pay was reached, what overtime was paid for, the
 * wages the contributions were calculated on, what the saved PCB inputs were, how the month differs from the previous Paid month).
 *
 * <p>Rules that keep it honest:
 * <ul>
 *   <li>Only saved figures, and only relations the payroll calculators themselves define. A statement never gives a reason for a change: the
 *       saved results do not record one.</li>
 *   <li>Arithmetic is re-checked before it is stated. A statement whose figures do not reconcile with the saved result is left out (and
 *       logged), never shown with a number that does not add up.</li>
 *   <li>Money, day counts and minutes are different units and are never mixed: every evidence reference carries its unit.</li>
 *   <li>A statement is present only when it adds something (no "0 minutes of overtime" line, no proration explanation for a full month).</li>
 * </ul>
 * Pure: no database and no provider. The caller supplies the saved figures it already authorized.
 */
final class PayslipInsights {
    private static final Logger log = LoggerFactory.getLogger(PayslipInsights.class);

    static final String DAYS_SUMMARY = "DAYS_SUMMARY";
    static final String BASIC_PAY_DERIVATION = "BASIC_PAY_DERIVATION";
    static final String OVERTIME_SUMMARY = "OVERTIME_SUMMARY";
    static final String CONTRIBUTION_BASIS = "CONTRIBUTION_BASIS";
    static final String PCB_CONTEXT = "PCB_CONTEXT";
    static final String MONTH_COMPARISON = "MONTH_COMPARISON";
    static final String DEDUCTION_GLOSSARY = "DEDUCTION_GLOSSARY";

    /** The default order, which is also the order of the saved (non-AI) answer. */
    static final List<String> ORDER = List.of(DAYS_SUMMARY, BASIC_PAY_DERIVATION, OVERTIME_SUMMARY, CONTRIBUTION_BASIS, PCB_CONTEXT,
            MONTH_COMPARISON, DEDUCTION_GLOSSARY);

    /** The evidence ids each type may cite. The FIRST id of each list is its headline, which every choice of that type must include. */
    static final Map<String, List<String>> EVIDENCE = new LinkedHashMap<>();
    static {
        EVIDENCE.put(DAYS_SUMMARY, List.of("days.scheduled", "days.paid", "days.annualLeave", "days.unpaid", "days.holidays", "days.substitutes"));
        EVIDENCE.put(BASIC_PAY_DERIVATION, List.of("earn.basicPayable", "basic.contractual", "days.calendar", "days.eligible",
                "days.outsideEmployment", "days.unpaid", "basic.reduction"));
        EVIDENCE.put(OVERTIME_SUMMARY, List.of("ot.minutes", "ot.entries", "earn.overtimePay"));
        EVIDENCE.put(CONTRIBUTION_BASIS, List.of("wage.epf", "ded.epf", "wage.socsoEis", "ded.socso", "ded.skbbk", "ded.eis", "ceiling.socsoEis"));
        EVIDENCE.put(PCB_CONTEXT, List.of("ded.pcb", "pcb.ytdGross", "pcb.ytdEpf", "pcb.ytdPcb", "pcb.currentGross"));
        EVIDENCE.put(MONTH_COMPARISON, List.of("total.net", "prev.net", "cmp.netChange"));
        EVIDENCE.put(DEDUCTION_GLOSSARY, List.of("total.deductions", "ded.epf", "ded.socso", "ded.skbbk", "ded.eis", "ded.pcb"));
    }

    static final String NO_CAUSE = "The saved results do not record why an amount changed, so no cause is given.";

    static final String MYR = "MYR";
    static final String DAYS = "DAYS";
    static final String MINUTES = "MINUTES";
    static final String COUNT = "COUNT";

    private PayslipInsights() {}

    // ---- the saved figures beyond the payslip view

    record OtLine(int minutes, BigDecimal monthlyBasic, String workDate) {
        OtLine(int minutes, BigDecimal monthlyBasic) { this(minutes, monthlyBasic, null); }
    }

    record Pcb(BigDecimal amount, BigDecimal ytdGross, BigDecimal ytdEpf, BigDecimal ytdPcb, BigDecimal currentGross, boolean belowThreshold) {}

    /** What the saved result holds that the payslip view does not carry. Any missing or unreadable part makes {@link #of} return null. */
    record Detail(int calendarDays, int employmentDays, int scheduled, int paid, int annualLeave, int unpaid, int holidays, int substitutes,
                  BigDecimal monthlyBasic, int eligibleDays, BigDecimal basicPayable, BigDecimal reduction,
                  int otMinutes, BigDecimal otPay, List<OtLine> otLines,
                  BigDecimal epfWage, BigDecimal socsoEisWage, BigDecimal socialCeiling, boolean socialCeilingApplied, Pcb pcb) {

        @SuppressWarnings("unchecked")
        static Detail of(Map<String, Object> result) {
            try {
                Map<String, Object> day = (Map<String, Object>) result.get("dayCounts");
                Map<String, Object> basic = (Map<String, Object>) result.get("basicPay");
                Map<String, Object> ot = (Map<String, Object>) result.get("overtime");
                Map<String, Object> st = (Map<String, Object>) result.get("statutory");
                Map<String, Object> wages = (Map<String, Object>) st.get("wageBases");
                Map<String, Object> socso = (Map<String, Object>) st.get("socso");
                List<OtLine> lines = new ArrayList<>();
                for (Object o : (List<Object>) ot.get("lines")) {
                    Map<String, Object> l = (Map<String, Object>) o;
                    lines.add(new OtLine(integer(l.get("minutes")), money(l.get("monthlyBasic")), l.get("workDate") == null ? null : String.valueOf(l.get("workDate"))));
                }
                Pcb pcb = null;
                Object rawPcb = result.get("pcb");
                if (rawPcb instanceof Map<?, ?> pm) {
                    Map<String, Object> m = (Map<String, Object>) pm;
                    Map<String, Object> in = (Map<String, Object>) m.get("inputs");
                    pcb = new Pcb(money(m.get("pcb")), money(in.get("accumulatedGross")), money(in.get("accumulatedEpf")), money(in.get("accumulatedPcb")),
                            money(in.get("currentGross")), Boolean.TRUE.equals(m.get("belowThreshold")));
                }
                return new Detail(integer(day.get("calendarDaysInMonth")), integer(day.get("employmentCalendarDays")),
                        integer(day.get("scheduledNormalWorkingDays")), integer(day.get("paidNormalWorkingDays")),
                        integer(day.get("approvedAnnualLeaveDays")), integer(day.get("approvedUnpaidWorkingDays")),
                        ((List<Object>) day.get("holidayDatesExcluded")).size(), ((List<Object>) day.get("substituteDatesExcluded")).size(),
                        money(basic.get("monthlyBasic")), integer(basic.get("eligibleCalendarDays")), money(basic.get("basicPayable")),
                        money(basic.get("derivedReduction")), integer(ot.get("totalMinutes")), money(ot.get("pay")), List.copyOf(lines),
                        money(wages.get("epfWage")), money(wages.get("socsoEisWage")), money(socso.get("ceiling")),
                        Boolean.TRUE.equals(socso.get("ceilingApplied")), pcb);
            } catch (RuntimeException e) {
                log.warn("A saved payroll result could not be read for the insights ({}); they are left out.", e.getClass().getSimpleName());
                return null;
            }
        }

        private static int integer(Object o) {
            if (o instanceof Number n) return n.intValue();
            return Integer.parseInt(String.valueOf(o));
        }

        private static BigDecimal money(Object o) {
            return new BigDecimal(String.valueOf(o));
        }
    }

    /** The previous Paid month of the same employee, already authorized by the caller. */
    record PreviousMonth(OwnPayslipView view, Detail detail) {}

    // ---- building

    /**
     * Every statement that applies, in the default order. {@code previous} is the caller's previous Paid month or null. {@code link} is the
     * server-resolved route to this payslip that every evidence reference carries.
     */
    static List<ExplanationStatement> build(OwnPayslipView p, Detail d, PreviousMonth previous, String link) {
        List<ExplanationStatement> out = new ArrayList<>();
        if (d == null) return out;
        for (String type : ORDER) {
            Optional<ExplanationStatement> s = switch (type) {
                case DAYS_SUMMARY -> days(p, d, link);
                case BASIC_PAY_DERIVATION -> basic(p, d, link);
                case OVERTIME_SUMMARY -> overtime(p, d, link);
                case CONTRIBUTION_BASIS -> contributions(p, d, link);
                case PCB_CONTEXT -> pcb(p, d, link);
                case MONTH_COMPARISON -> comparison(p, d, previous, link);
                default -> glossary(p, link);
            };
            s.ifPresent(out::add);
        }
        return out;
    }

    private static Optional<ExplanationStatement> days(OwnPayslipView p, Detail d, String link) {
        if (d.paid() != d.scheduled() - d.unpaid() || d.annualLeave() < 0 || d.annualLeave() > d.paid()) return skipped(DAYS_SUMMARY);
        if (d.annualLeave() == 0 && d.unpaid() == 0 && d.holidays() == 0 && d.substitutes() == 0) return Optional.empty();   // an ordinary month: nothing to explain
        StringBuilder t = new StringBuilder("In ").append(p.wageMonth()).append(" you had ").append(count(d.scheduled(), "scheduled working day"));
        List<String> left = new ArrayList<>();
        if (d.holidays() > 0) left.add(count(d.holidays(), "company holiday"));
        if (d.substitutes() > 0) left.add(count(d.substitutes(), "substitute day"));
        if (!left.isEmpty()) t.append(" (").append(String.join(" and ", left)).append(" on working days not counted)");
        t.append(". ").append(d.paid()).append(" of them ").append(d.paid() == 1 ? "was a" : "were").append(d.paid() == 1 ? " paid working day" : " paid working days");
        if (d.unpaid() > 0) t.append(" and ").append(d.unpaid()).append(d.unpaid() == 1 ? " was an approved unpaid working day" : " were approved unpaid working days");
        t.append('.');
        if (d.annualLeave() > 0) t.append(' ').append(count(d.annualLeave(), "day")).append(" of approved annual leave ")
                .append(d.annualLeave() == 1 ? "is" : "are").append(" included in the paid working days.");
        List<EvidenceRef> refs = new ArrayList<>();
        refs.add(ref("days.scheduled", "Scheduled working days", String.valueOf(d.scheduled()), DAYS, link));
        refs.add(ref("days.paid", "Paid working days", String.valueOf(d.paid()), DAYS, link));
        if (d.annualLeave() > 0) refs.add(ref("days.annualLeave", "Approved annual leave days", String.valueOf(d.annualLeave()), DAYS, link));
        if (d.unpaid() > 0) refs.add(ref("days.unpaid", "Approved unpaid working days", String.valueOf(d.unpaid()), DAYS, link));
        if (d.holidays() > 0) refs.add(ref("days.holidays", "Company holidays not counted", String.valueOf(d.holidays()), DAYS, link));
        if (d.substitutes() > 0) refs.add(ref("days.substitutes", "Substitute days not counted", String.valueOf(d.substitutes()), DAYS, link));
        return Optional.of(new ExplanationStatement(DAYS_SUMMARY, t.toString(), refs));
    }

    /** Basic pay is monthly basic x eligible calendar days / calendar days, rounded half-up to the sen once (BasicPayCalculator). */
    private static Optional<ExplanationStatement> basic(OwnPayslipView p, Detail d, String link) {
        if (d.reduction().signum() == 0) return Optional.empty();                           // a full month: basic pay is simply the monthly rate
        boolean ok = d.calendarDays() > 0 && d.eligibleDays() >= 0 && d.eligibleDays() <= d.calendarDays()
                && d.monthlyBasic().multiply(BigDecimal.valueOf(d.eligibleDays())).divide(BigDecimal.valueOf(d.calendarDays()), 2, RoundingMode.HALF_UP).compareTo(d.basicPayable()) == 0
                && d.monthlyBasic().subtract(d.basicPayable()).compareTo(d.reduction()) == 0
                && d.employmentDays() - d.unpaid() == d.eligibleDays();
        if (!ok) return skipped(BASIC_PAY_DERIVATION);
        int notPaid = d.calendarDays() - d.eligibleDays();
        int outside = d.calendarDays() - d.employmentDays();
        StringBuilder t = new StringBuilder("Your contractual monthly basic is RM ").append(plain(d.monthlyBasic())).append(". Basic pay is paid for ")
                .append(d.eligibleDays()).append(" of the ").append(count(d.calendarDays(), "calendar day")).append(" in ").append(p.wageMonth())
                .append(": RM ").append(plain(d.monthlyBasic())).append(" × ").append(d.eligibleDays()).append(" ÷ ").append(d.calendarDays())
                .append(" = RM ").append(plain(d.basicPayable())).append(", which is RM ").append(plain(d.reduction())).append(" less than the full monthly basic.");
        List<String> parts = new ArrayList<>();
        if (outside > 0) parts.add(count(outside, "day") + " outside your saved employment dates");
        if (d.unpaid() > 0) parts.add(count(d.unpaid(), "approved unpaid working day"));
        t.append(" The ").append(count(notPaid, "day")).append(" not paid ").append(notPaid == 1 ? "is " : "are ").append(String.join(" and ", parts)).append('.');
        List<EvidenceRef> refs = new ArrayList<>();
        refs.add(ref("earn.basicPayable", "Basic pay payable", plain(d.basicPayable()), MYR, link));
        refs.add(ref("basic.contractual", "Contractual monthly rate", plain(d.monthlyBasic()), MYR, link));
        refs.add(ref("days.calendar", "Calendar days in the month", String.valueOf(d.calendarDays()), DAYS, link));
        refs.add(ref("days.eligible", "Days basic pay is paid for", String.valueOf(d.eligibleDays()), DAYS, link));
        if (outside > 0) refs.add(ref("days.outsideEmployment", "Days outside employment", String.valueOf(outside), DAYS, link));
        if (d.unpaid() > 0) refs.add(ref("days.unpaid", "Approved unpaid working days", String.valueOf(d.unpaid()), DAYS, link));
        refs.add(ref("basic.reduction", "Reduction from the monthly rate", plain(d.reduction()), MYR, link));
        return Optional.of(new ExplanationStatement(BASIC_PAY_DERIVATION, t.toString(), refs));
    }

    /** One approved line is worth basic x 3 x minutes / 24,960 sen; the month's lines are summed exactly and rounded UP once (OvertimePayCalculator). */
    private static Optional<ExplanationStatement> overtime(OwnPayslipView p, Detail d, String link) {
        if (d.otMinutes() == 0 && d.otPay().signum() == 0) return Optional.empty();
        BigInteger numerator = BigInteger.ZERO;
        int minutes = 0;
        for (OtLine l : d.otLines()) {
            numerator = numerator.add(l.monthlyBasic().movePointRight(2).toBigIntegerExact().multiply(BigInteger.valueOf(3)).multiply(BigInteger.valueOf(l.minutes())));
            minutes += l.minutes();
        }
        BigInteger[] qr = numerator.divideAndRemainder(BigInteger.valueOf(24_960));
        BigInteger sen = qr[1].signum() == 0 ? qr[0] : qr[0].add(BigInteger.ONE);
        if (minutes != d.otMinutes() || new BigDecimal(sen, 2).compareTo(d.otPay()) != 0) return skipped(OVERTIME_SUMMARY);
        String text = "Overtime pay of RM " + plain(d.otPay()) + " is for " + minutesText(d.otMinutes()) + " of approved overtime across "
                + (d.otLines().size() == 1 ? "1 entry" : d.otLines().size() + " entries") + " in " + p.wageMonth()
                + ". Each approved entry is worth your monthly basic ÷ 26 ÷ 8 × 1.5 for every hour worked, the entries are added together, and the total is rounded up once to the next sen.";
        List<EvidenceRef> refs = List.of(
                ref("ot.minutes", "Approved overtime", String.valueOf(d.otMinutes()), MINUTES, link),
                ref("ot.entries", "Approved overtime entries", String.valueOf(d.otLines().size()), COUNT, link),
                ref("earn.overtimePay", "Overtime pay", plain(d.otPay()), MYR, link));
        return Optional.of(new ExplanationStatement(OVERTIME_SUMMARY, text, refs));
    }

    private static Optional<ExplanationStatement> contributions(OwnPayslipView p, Detail d, String link) {
        BigDecimal epf = amount(p.deductions().get("epf")), socso = amount(p.deductions().get("socso")), skbbk = amount(p.deductions().get("skbbk")),
                eis = amount(p.deductions().get("eis"));
        if (epf == null || socso == null || eis == null) return Optional.empty();
        boolean eisExempt = Boolean.TRUE.equals(p.deductions().get("eisExempt"));
        BigDecimal gross = amount(p.earnings().get("gross"));
        StringBuilder t = new StringBuilder("EPF (RM ").append(plain(epf)).append(") was calculated on an EPF wage of RM ").append(plain(d.epfWage()));
        t.append(equal(d.epfWage(), gross) ? ", which equals your gross pay. " : ". ");
        List<String> social = new ArrayList<>();
        social.add("SOCSO (RM " + plain(socso) + ")");
        if (skbbk != null && skbbk.signum() > 0) social.add("SKBBK (RM " + plain(skbbk) + ")");
        if (!eisExempt) social.add("EIS (RM " + plain(eis) + ")");
        t.append(joinList(social)).append(social.size() == 1 ? " was" : " were").append(" calculated on a wage of RM ").append(plain(d.socsoEisWage()));
        t.append(equal(d.socsoEisWage(), gross) ? ", which equals your gross pay" : "").append('.');
        if (eisExempt) t.append(" EIS does not apply in this month's saved result.");
        if (d.socialCeilingApplied()) t.append(" That wage is above the SOCSO and EIS ceiling of RM ").append(plain(d.socialCeiling())).append('.');
        List<EvidenceRef> refs = new ArrayList<>();
        refs.add(ref("wage.epf", "EPF wage", plain(d.epfWage()), MYR, link));
        refs.add(ref("ded.epf", "EPF", plain(epf), MYR, link));
        refs.add(ref("wage.socsoEis", "SOCSO and EIS wage", plain(d.socsoEisWage()), MYR, link));
        refs.add(ref("ded.socso", "SOCSO", plain(socso), MYR, link));
        if (skbbk != null && skbbk.signum() > 0) refs.add(ref("ded.skbbk", "SKBBK", plain(skbbk), MYR, link));
        if (!eisExempt) refs.add(ref("ded.eis", "EIS", plain(eis), MYR, link));
        if (d.socialCeilingApplied()) refs.add(ref("ceiling.socsoEis", "SOCSO and EIS ceiling", plain(d.socialCeiling()), MYR, link));
        return Optional.of(new ExplanationStatement(CONTRIBUTION_BASIS, t.toString(), refs));
    }

    private static Optional<ExplanationStatement> pcb(OwnPayslipView p, Detail d, String link) {
        Pcb x = d.pcb();
        BigDecimal saved = amount(p.deductions().get("pcb"));
        if (x == null || saved == null) return Optional.empty();
        if (x.amount().compareTo(saved) != 0) return skipped(PCB_CONTEXT);
        BigDecimal gross = amount(p.earnings().get("gross"));
        StringBuilder t = new StringBuilder("PCB for ").append(p.wageMonth()).append(" is RM ").append(plain(saved))
                .append(". The saved calculation used the gross pay and EPF from earlier months of the year (RM ").append(plain(x.ytdGross()))
                .append(" gross and RM ").append(plain(x.ytdEpf())).append(" EPF), the PCB already deducted earlier in the year (RM ").append(plain(x.ytdPcb())).append(")");
        boolean currentIsGross = equal(x.currentGross(), gross);
        if (currentIsGross) t.append(", and this month's gross pay of RM ").append(plain(x.currentGross()));
        t.append('.');
        if (x.belowThreshold()) t.append(" The monthly amount worked out below the PCB threshold, so the PCB for this month is RM0.00.");
        t.append(" This describes the saved inputs; it is not a tax ruling.");
        List<EvidenceRef> refs = new ArrayList<>();
        refs.add(ref("ded.pcb", "PCB (monthly tax deduction)", plain(saved), MYR, link));
        refs.add(ref("pcb.ytdGross", "Gross pay from earlier months", plain(x.ytdGross()), MYR, link));
        refs.add(ref("pcb.ytdEpf", "EPF from earlier months", plain(x.ytdEpf()), MYR, link));
        refs.add(ref("pcb.ytdPcb", "PCB already deducted earlier", plain(x.ytdPcb()), MYR, link));
        if (currentIsGross) refs.add(ref("pcb.currentGross", "Gross pay this month", plain(x.currentGross()), MYR, link));
        return Optional.of(new ExplanationStatement(PCB_CONTEXT, t.toString(), refs));
    }

    private static final List<String> COMPONENTS = List.of("basicPayable", "overtimePay", "epf", "socso", "skbbk", "eis", "pcb");
    private static final Map<String, String> COMPONENT_LABELS = Map.of("basicPayable", "Basic pay payable", "overtimePay", "Overtime pay",
            "epf", "EPF", "socso", "SOCSO", "skbbk", "SKBBK", "eis", "EIS", "pcb", "PCB");

    private static Optional<ExplanationStatement> comparison(OwnPayslipView p, Detail d, PreviousMonth prev, String link) {
        if (prev == null || prev.view().wageMonth().equals(p.wageMonth())) return Optional.empty();
        BigDecimal net = amount(p.netPay()), before = amount(prev.view().netPay());
        if (net == null || before == null) return Optional.empty();
        BigDecimal change = net.subtract(before).setScale(2, RoundingMode.UNNECESSARY);
        StringBuilder t = new StringBuilder("Net pay is RM ").append(plain(net)).append(" in ").append(p.wageMonth()).append(" and RM ").append(plain(before))
                .append(" in ").append(prev.view().wageMonth());
        t.append(change.signum() == 0 ? ", the same in both months." : ", RM " + change.abs().toPlainString() + (change.signum() > 0 ? " higher" : " lower") + " in " + p.wageMonth() + ".");
        List<String> moved = new ArrayList<>();
        for (String c : COMPONENTS) {
            BigDecimal now = component(p, c), was = component(prev.view(), c);
            if (now == null && was == null) continue;
            BigDecimal diff = (now == null ? BigDecimal.ZERO : now).subtract(was == null ? BigDecimal.ZERO : was).setScale(2, RoundingMode.UNNECESSARY);
            if (diff.signum() != 0) moved.add(COMPONENT_LABELS.get(c) + " " + PayslipChangeComparison.signed(diff));
        }
        if (moved.isEmpty()) {
            t.append(" No saved earnings or deduction amount differs between the two months.");
        } else {
            t.append(" Saved amounts that differ (").append(p.wageMonth()).append(" minus ").append(prev.view().wageMonth()).append("): ").append(String.join("; ", moved)).append('.');
            if (change.signum() == 0) t.append(" They offset each other.");
        }
        Detail pd = prev.detail();
        if (pd != null) {
            List<String> counts = new ArrayList<>();
            addCount(counts, "Scheduled working days", pd.scheduled(), d.scheduled(), "");
            addCount(counts, "Paid working days", pd.paid(), d.paid(), "");
            addCount(counts, "Approved annual leave days", pd.annualLeave(), d.annualLeave(), "");
            addCount(counts, "Approved unpaid working days", pd.unpaid(), d.unpaid(), "");
            // A shorter month changes this count without changing pay: shown only when basic pay itself differs.
            if (pd.basicPayable().compareTo(d.basicPayable()) != 0) addCount(counts, "Days basic pay is paid for", pd.eligibleDays(), d.eligibleDays(), "");
            addCount(counts, "Overtime", pd.otMinutes(), d.otMinutes(), " minutes");
            t.append(counts.isEmpty() ? " The saved working-day counts and overtime minutes are the same in both months."
                    : " Saved counts that differ (" + prev.view().wageMonth() + " → " + p.wageMonth() + "): " + String.join("; ", counts) + ".");
        }
        t.append(' ').append(NO_CAUSE);
        List<EvidenceRef> refs = List.of(
                ref("total.net", "Net pay in " + p.wageMonth(), plain(net), MYR, link),
                ref("prev.net", "Net pay in " + prev.view().wageMonth(), plain(before), MYR, "/payslips?payslip=" + prev.view().runId()),   // the earlier month's own payslip
                ref("cmp.netChange", "Change in net pay", PayslipChangeComparison.signed(change), MYR, link));
        return Optional.of(new ExplanationStatement(MONTH_COMPARISON, t.toString(), refs));
    }

    // ---- the short answer to "what changed?"

    private static final List<String> DEDUCTION_CODES = List.of("epf", "socso", "skbbk", "eis", "pcb");

    /**
     * Plain sentences saying which saved amounts differ from the previous Paid month, most useful first. No cause is claimed and no AI is
     * involved. Empty when there is nothing to compare with, or when the saved components do not add up to the change in net pay.
     */
    static List<String> changes(OwnPayslipView p, Detail d, PreviousMonth prev) {
        if (d == null || prev == null || prev.view().wageMonth().equals(p.wageMonth())) return List.of();
        BigDecimal net = amount(p.netPay()), before = amount(prev.view().netPay());
        if (net == null || before == null) return List.of();
        BigDecimal change = net.subtract(before);
        BigDecimal basic = difference(p, prev.view(), "basicPayable"), overtime = difference(p, prev.view(), "overtimePay");
        BigDecimal deductions = BigDecimal.ZERO;
        List<String> moved = new ArrayList<>();
        for (String c : DEDUCTION_CODES) {
            BigDecimal diff = difference(p, prev.view(), c);
            deductions = deductions.add(diff);
            if (diff.signum() != 0) moved.add(COMPONENT_LABELS.get(c) + " " + ringgit(diff.abs()) + (diff.signum() > 0 ? " more" : " less"));
        }
        if (basic.add(overtime).subtract(deductions).compareTo(change) != 0) return List.of();

        String month = monthName(prev.view().wageMonth());
        BigDecimal had = component(prev.view(), "overtimePay");
        boolean overtimeIsNew = had == null || had.signum() == 0;

        // The reasons that pushed take-home pay the same way it went, the biggest first.
        record Reason(BigDecimal effect, String words) {}
        List<Reason> reasons = new ArrayList<>();
        if (overtime.signum() != 0) {
            reasons.add(new Reason(overtime, overtimeIsNew && overtime.signum() > 0
                    ? "you were paid for " + overtimeWorked(d) + ", which added " + ringgit(overtime)
                    : "overtime pay was " + ringgit(overtime.abs()) + (overtime.signum() > 0 ? " higher" : " lower")));
        }
        if (basic.signum() != 0) {
            reasons.add(new Reason(basic, "basic pay was " + ringgit(basic.abs()) + (basic.signum() > 0 ? " higher" : " lower")));
        }
        if (deductions.signum() != 0) {
            reasons.add(new Reason(deductions.negate(), "deductions were " + ringgit(deductions.abs()) + (deductions.signum() > 0 ? " higher" : " lower")));
        }
        Reason main = reasons.stream().filter(r -> r.effect().signum() == change.signum())
                .max(java.util.Comparator.comparing((Reason r) -> r.effect().abs())).orElse(null);

        List<String> out = new ArrayList<>();
        if (change.signum() == 0) {
            out.add("You took home the same as in " + month + ": " + ringgit(net) + ".");
        } else {
            String lead = "You took home " + ringgit(change.abs()) + (change.signum() > 0 ? " more" : " less") + " than in " + month;
            out.add(main == null ? lead + "." : lead + (reasons.size() == 1 ? " because " : ", mainly because ") + main.words() + ".");
        }
        for (Reason r : reasons) {
            if (r == main) continue;
            if (r.effect().compareTo(deductions.negate()) == 0 && deductions.signum() != 0) continue;   // said below, item by item
            out.add(Character.toUpperCase(r.words().charAt(0)) + r.words().substring(1) + ".");
        }
        if (!moved.isEmpty()) {
            String total = deductions.signum() == 0 ? "Your deductions changed but cancel each other out"
                    : ringgit(deductions.abs()) + (deductions.signum() > 0 ? " more" : " less") + " went to deductions";
            out.add(total + ": " + joinList(moved) + ".");
        }
        if (basic.signum() == 0) {
            out.add("Your basic pay stayed at " + ringgit(d.basicPayable())
                    + (d.annualLeave() > 0 && d.unpaid() == 0
                    ? ". Your " + count(d.annualLeave(), "day") + " of approved annual leave " + (d.annualLeave() == 1 ? "was" : "were") + " paid, so it did not reduce it."
                    : "."));
        } else {
            out.add("Your basic pay this month is " + ringgit(d.basicPayable()) + ".");
        }
        return out;
    }

    private static BigDecimal difference(OwnPayslipView now, OwnPayslipView before, String code) {
        BigDecimal a = component(now, code), b = component(before, code);
        return (a == null ? BigDecimal.ZERO : a).subtract(b == null ? BigDecimal.ZERO : b);
    }

    /** "2 hours of approved overtime on 10 February", from the saved lines. */
    private static String overtimeWorked(Detail d) {
        int h = d.otMinutes() / 60, m = d.otMinutes() % 60;
        String time = h == 0 ? count(m, "minute") : count(h, "hour") + (m == 0 ? "" : " " + count(m, "minute"));
        List<String> dates = d.otLines().stream().map(OtLine::workDate).filter(java.util.Objects::nonNull).distinct().sorted()
                .map(LocalDate::parse).map(date -> date.getDayOfMonth() + " " + date.getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH)).toList();
        return time + " of approved overtime" + (dates.isEmpty() || dates.size() > 3 ? "" : " on " + joinList(dates));
    }

    private static String monthName(String wageMonth) {
        YearMonth m = YearMonth.parse(wageMonth);
        return m.getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH) + " " + m.getYear();
    }

    private static String ringgit(BigDecimal v) {
        return "RM " + new DecimalFormat("#,##0.00", DecimalFormatSymbols.getInstance(Locale.ROOT)).format(v);
    }

    private static void addCount(List<String> out, String label, int before, int now, String unit) {
        if (before != now) out.add(label + " " + before + unit + " → " + now + unit);
    }

    private static BigDecimal component(OwnPayslipView v, String code) {
        return amount(code.equals("basicPayable") || code.equals("overtimePay") ? v.earnings().get(code) : v.deductions().get(code));
    }

    /** Fixed explanatory text, not saved evidence: what each deduction on the payslip is. It states no figure and no rate. */
    private static final Map<String, String> GLOSS = Map.of(
            "epf", "EPF is your contribution to the Employees Provident Fund, a retirement savings scheme.",
            "socso", "SOCSO is your contribution to the Social Security Organisation (PERKESO) scheme.",
            "skbbk", "SKBBK (LINDUNG 24/7) is your contribution to SOCSO's cover for injury outside work.",
            "eis", "EIS is your contribution to the Employment Insurance System, which supports workers who lose their job.",
            "pcb", "PCB is the monthly tax deduction your employer withholds from your pay as an advance on your income tax.");

    private static Optional<ExplanationStatement> glossary(OwnPayslipView p, String link) {
        boolean eisExempt = Boolean.TRUE.equals(p.deductions().get("eisExempt"));
        List<String> lines = new ArrayList<>();
        List<EvidenceRef> refs = new ArrayList<>();
        BigDecimal total = amount(p.totalDeductions());
        if (total == null) return Optional.empty();
        refs.add(ref("total.deductions", "Total deductions", plain(total), MYR, link));
        for (String code : List.of("epf", "socso", "skbbk", "eis", "pcb")) {
            BigDecimal a = amount(p.deductions().get(code));
            if (a == null || (code.equals("skbbk") && a.signum() == 0) || (code.equals("eis") && eisExempt)) continue;
            lines.add(GLOSS.get(code));
            refs.add(ref("ded." + code, code.equals("pcb") ? "PCB (monthly tax deduction)" : code.toUpperCase(java.util.Locale.ROOT), plain(a), MYR, link));
        }
        if (lines.isEmpty()) return Optional.empty();
        return Optional.of(new ExplanationStatement(DEDUCTION_GLOSSARY, "What the deductions on your payslip are. " + String.join(" ", lines), refs));
    }

    // ---- small helpers

    private static Optional<ExplanationStatement> skipped(String type) {
        log.warn("A saved payroll result does not reconcile for the {} insight; it is left out.", type);
        return Optional.empty();
    }

    private static EvidenceRef ref(String id, String label, String value, String unit, String link) {
        return new EvidenceRef(id, label, value, link, unit);
    }

    private static BigDecimal amount(Object o) {
        if (o == null || o instanceof Boolean) return null;
        try {
            return new BigDecimal(String.valueOf(o));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean equal(BigDecimal a, BigDecimal b) {
        return a != null && b != null && a.compareTo(b) == 0;
    }

    /** The saved decimal exactly as stored when it has two places; otherwise fixed to two (an exact value, never rounded). */
    static String plain(BigDecimal v) {
        return v.scale() == 2 ? v.toPlainString() : v.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
    }

    private static String count(int n, String noun) {
        return n + " " + noun + (n == 1 ? "" : "s");
    }

    private static String joinList(List<String> parts) {
        if (parts.size() == 1) return parts.get(0);
        return String.join(", ", parts.subList(0, parts.size() - 1)) + " and " + parts.get(parts.size() - 1);
    }

    /** "90 minutes (1 hour 30 minutes)": the same saved minutes, also as hours. */
    static String minutesText(int minutes) {
        String base = count(minutes, "minute");
        if (minutes < 60) return base;
        int h = minutes / 60, m = minutes % 60;
        return base + " (" + count(h, "hour") + (m == 0 ? "" : " " + count(m, "minute")) + ")";
    }
}
