package com.portfolio.hrpayroll.payroll.review;

import com.portfolio.hrpayroll.payroll.review.ReviewData.Employee;
import com.portfolio.hrpayroll.payroll.review.ReviewData.Side;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.Contributor;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.EvidenceLink;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.Finding;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.Reconciliation;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.Row;
import com.portfolio.hrpayroll.payroll.review.ReviewVocabulary.Check;
import com.portfolio.hrpayroll.payroll.review.ReviewVocabulary.Intent;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * The deterministic investigation of two immutable saved revisions: exact BigDecimal differences, reconciliation and every
 * word of the answer. A plan only orders checks and adds optional ones; a difference that moved money is always reported.
 * Nothing here states why a saved input changed.
 */
final class ReviewAnalysis {
    static final int MAX_PEOPLE_PER_CHECK = 10;
    private static final String[] KEYS = {"basic", "overtime", "gross", "epf", "socso", "skbbk", "eis", "pcb", "totalDeductions", "net"};
    private static final String[][] PATHS = {{"basicPayable"}, {"overtimePay"}, {"gross"}, {"employeeDeductions", "epf"},
            {"employeeDeductions", "socso"}, {"employeeDeductions", "skbbk"}, {"employeeDeductions", "eis"}, {"employeeDeductions", "pcb"},
            {"totalDeductions"}, {"netPay"}};
    private static final String[] DEDUCTIONS = {"epf", "socso", "skbbk", "eis", "pcb"};
    private static final BigDecimal ZERO = new BigDecimal("0.00");

    private final Side base;
    private final Side selected;
    private final boolean ms;
    private final boolean selectedIsDisplayed;
    final List<Delta> people = new ArrayList<>();

    ReviewAnalysis(Side base, Side selected, boolean ms, boolean selectedIsDisplayed) {
        this.base = base;
        this.selected = selected;
        this.ms = ms;
        this.selectedIsDisplayed = selectedIsDisplayed;
        var ids = new LinkedHashSet<>(selected.employees().keySet());
        ids.addAll(base.employees().keySet());
        for (UUID id : ids) people.add(new Delta(base.employees().get(id), selected.employees().get(id)));
        people.sort(Comparator.comparing((Delta d) -> d.effect("net").abs()).reversed().thenComparing(d -> d.who().employeeNo()));
    }

    /** One person across the two revisions. A blocked or absent side contributes no amount. */
    record Delta(Employee before, Employee after) {
        Employee who() {
            return after != null ? after : before;
        }

        String presence() {
            return before != null && after != null ? "BOTH" : after != null ? "ONLY_SELECTED" : "ONLY_BASE";
        }

        boolean comparable() {
            return before != null && after != null && before.included() && after.included();
        }

        boolean blocked() {
            return (before != null && !before.included()) || (after != null && !after.included());
        }

        String state() {
            if (before != null && after != null) {
                if (comparable()) return "COMPARED";
                return !before.included() && !after.included() ? "BLOCKED_BOTH" : before.included() ? "BLOCKED_IN_SELECTED" : "BLOCKED_IN_BASE";
            }
            return who().included() ? "INCLUDED" : "BLOCKED";
        }

        static BigDecimal amount(Employee e, String key) {
            if (e == null || !e.included()) return null;
            for (int i = 0; i < KEYS.length; i++) {
                if (KEYS[i].equals(key)) {
                    Object v = at(e, "totals");
                    for (String p : PATHS[i]) v = ((Map<?, ?>) v).get(p);
                    return new BigDecimal((String) v);
                }
            }
            throw new IllegalArgumentException(key);
        }

        /** What this person adds to the change in the company total. */
        BigDecimal effect(String key) {
            BigDecimal a = amount(after, key), b = amount(before, key);
            return (a == null ? ZERO : a).subtract(b == null ? ZERO : b);
        }
    }

    static Object at(Employee e, String... path) {
        Object v = e.result();
        for (String p : path) {
            v = v instanceof Map<?, ?> m ? m.get(p) : null;
        }
        return v;
    }

    private static String text(Employee e, String... path) {
        Object v = at(e, path);
        return v == null ? null : v.toString();
    }

    private static BigDecimal number(Employee e, String... path) {
        String t = text(e, path);
        return t == null ? null : new BigDecimal(t);
    }

    // ---- wording helpers

    String t(String en, String malay) {
        return ms ? malay : en;
    }

    static String signed(BigDecimal v) {
        return v.signum() > 0 ? "+" + v.toPlainString() : v.toPlainString();
    }

    private static String grouped(BigDecimal v) {
        return new DecimalFormat("#,##0.00", DecimalFormatSymbols.getInstance(Locale.ROOT)).format(v.setScale(2, RoundingMode.HALF_UP));
    }

    static String rm(BigDecimal v) {
        return (v.signum() < 0 ? "-RM " : "RM ") + grouped(v.abs());
    }

    static String change(BigDecimal v) {
        return (v.signum() > 0 ? "+" : "") + rm(v);
    }

    static String monthName(YearMonth m, boolean ms) {
        String[] en = {"January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December"};
        String[] my = {"Januari", "Februari", "Mac", "April", "Mei", "Jun", "Julai", "Ogos", "September", "Oktober", "November", "Disember"};
        return (ms ? my : en)[m.getMonthValue() - 1] + " " + m.getYear();
    }

    String side(Side s) {
        return monthName(s.month(), ms) + t(" (revision ", " (semakan ") + s.revisionNo() + ", " + status(s.status()) + ")";
    }

    String status(String s) {
        if (!ms) return switch (s) {
            case "DRAFT" -> "Draft";
            case "SUBMITTED" -> "Submitted";
            case "APPROVED" -> "Approved";
            case "PAID" -> "Paid";
            default -> "Blocked";
        };
        return switch (s) {
            case "DRAFT" -> "Draf";
            case "SUBMITTED" -> "Dihantar";
            case "APPROVED" -> "Diluluskan";
            case "PAID" -> "Dibayar";
            default -> "Disekat";
        };
    }

    private String shortName(Side s) {
        return base.month().equals(selected.month()) ? t("revision ", "semakan ") + s.revisionNo() : monthName(s.month(), ms);
    }

    String label(String key) {
        return switch (key) {
            case "basic" -> t("Basic pay", "Gaji pokok");
            case "overtime" -> t("Overtime pay", "Bayaran kerja lebih masa");
            case "gross" -> t("Gross pay", "Gaji kasar");
            case "epf" -> "EPF";
            case "socso" -> "SOCSO";
            case "skbbk" -> "SKBBK";
            case "eis" -> "EIS";
            case "pcb" -> "PCB";
            case "totalDeductions" -> t("Total deductions", "Jumlah potongan");
            default -> t("Net pay", "Gaji bersih");
        };
    }

    /** "rose by RM1.00" / "fell by RM1.00" / "did not change". */
    String moved(BigDecimal d) {
        if (d.signum() == 0) return t("did not change", "tidak berubah");
        return (d.signum() > 0 ? t("rose by ", "meningkat sebanyak ") : t("fell by ", "menurun sebanyak ")) + rm(d.abs());
    }

    // ---- evidence

    private EvidenceLink employeePage(Side s, Employee e) {
        String note = s == selected && !selectedIsDisplayed || base.month().equals(selected.month())
                ? t(" (page shows the displayed revision)", " (halaman memaparkan semakan yang dipaparkan)") : "";
        return new EvidenceLink(e.fullName() + " — " + monthName(s.month(), ms) + note, "/payroll/" + s.month() + "/employees/" + e.id());
    }

    List<EvidenceLink> links(Delta d) {
        List<EvidenceLink> out = new ArrayList<>();
        if (d.after() != null) out.add(employeePage(selected, d.after()));
        if (d.before() != null && !base.month().equals(selected.month())) out.add(employeePage(base, d.before()));
        return out;
    }

    List<EvidenceLink> runLinks() {
        List<EvidenceLink> out = new ArrayList<>();
        out.add(new EvidenceLink(t("Payroll run ", "Larian gaji ") + monthName(selected.month(), ms), "/payroll/" + selected.month()));
        if (!base.month().equals(selected.month())) {
            out.add(new EvidenceLink(t("Payroll run ", "Larian gaji ") + monthName(base.month(), ms), "/payroll/" + base.month()));
            out.add(new EvidenceLink(t("Company comparison", "Perbandingan syarikat"), "/payroll/" + selected.month() + "/changes/" + base.month()));
        }
        return out;
    }

    // ---- figures

    private BigDecimal total(Side s, String key) {
        BigDecimal sum = ZERO;
        for (Employee e : s.employees().values()) {
            BigDecimal v = Delta.amount(e, key);
            if (v != null) sum = sum.add(v);
        }
        return sum;
    }

    /** The company change as the saved result rows give it (the figures the run pages show). */
    BigDecimal companyChange(String key) {
        return switch (key) {
            case "gross" -> selected.gross().subtract(base.gross());
            case "totalDeductions" -> selected.deductions().subtract(base.deductions());
            case "net" -> selected.net().subtract(base.net());
            default -> total(selected, key).subtract(total(base, key));
        };
    }

    BigDecimal changeOf(Delta focus, String key) {
        return focus == null ? companyChange(key) : focus.effect(key);
    }

    Delta delta(UUID id) {
        return people.stream().filter(d -> d.who().id().equals(id)).findFirst().orElse(null);
    }

    /** Null when one side of the focused employee has no saved amounts: nothing is reconciled against zero. */
    Reconciliation reconciliation(Delta focus) {
        if (focus != null && !focus.comparable()) return null;
        List<Row> rows = new ArrayList<>();
        Map<String, BigDecimal> c = new LinkedHashMap<>();
        for (String key : KEYS) {
            BigDecimal b = focus == null ? total(base, key) : Delta.amount(focus.before(), key);
            BigDecimal a = focus == null ? total(selected, key) : Delta.amount(focus.after(), key);
            if (focus == null) {
                if (key.equals("gross")) { b = base.gross(); a = selected.gross(); }
                if (key.equals("totalDeductions")) { b = base.deductions(); a = selected.deductions(); }
                if (key.equals("net")) { b = base.net(); a = selected.net(); }
            }
            c.put(key, a.subtract(b));
            rows.add(new Row(key, label(key), b.toPlainString(), a.toPlainString(), signed(a.subtract(b))));
        }
        BigDecimal lines = ZERO;
        for (String k : DEDUCTIONS) lines = lines.add(c.get(k));
        // Net change rebuilt from the earnings and deduction lines; anything left over is shown, never hidden.
        BigDecimal residual = c.get("net").subtract(c.get("basic").add(c.get("overtime")).subtract(lines));
        boolean ok = residual.signum() == 0
                && c.get("gross").compareTo(c.get("basic").add(c.get("overtime"))) == 0
                && c.get("totalDeductions").compareTo(lines) == 0;
        if (focus == null) {
            BigDecimal byPeople = people.stream().map(d -> d.effect("net")).reduce(ZERO, BigDecimal::add);
            ok &= byPeople.compareTo(c.get("net")) == 0;
            if (byPeople.compareTo(c.get("net")) != 0) residual = c.get("net").subtract(byPeople);
        }
        String who = focus == null ? t("Company totals (included employees)", "Jumlah syarikat (pekerja yang dimasukkan)") : focus.who().fullName();
        return new Reconciliation(who + ": " + shortName(base) + " → " + shortName(selected), rows, residual.toPlainString(), ok);
    }

    List<Contributor> contributors(Delta focus) {
        List<Contributor> out = new ArrayList<>();
        for (Delta d : focus == null ? people : List.of(focus)) {
            boolean known = d.comparable() || (!d.presence().equals("BOTH") && d.who().included());
            Side page = d.after() != null ? selected : base;
            out.add(new Contributor(d.who().id().toString(), d.who().employeeNo(), d.who().fullName(), d.presence(), d.state(),
                    known ? signed(d.effect("gross")) : null, known ? signed(d.effect("totalDeductions")) : null,
                    known ? signed(d.effect("net")) : null, "/payroll/" + page.month() + "/employees/" + d.who().id()));
        }
        return out;
    }

    /** The people with the largest absolute effect on the company net change; empty when nobody moved it. */
    List<Delta> largest() {
        if (people.isEmpty() || people.get(0).effect("net").signum() == 0) return List.of();
        BigDecimal top = people.get(0).effect("net").abs();
        return people.stream().filter(d -> d.effect("net").abs().compareTo(top) == 0).toList();
    }

    // ---- findings

    List<Finding> findings(Delta focus, Intent intent, List<Check> plan) {
        Map<Check, List<Finding>> byCheck = new LinkedHashMap<>();
        for (Check c : Check.values()) byCheck.put(c, new ArrayList<>());
        List<Delta> scope = focus == null ? people : List.of(focus);

        byCheck.get(Check.NET_TOTALS).add(netFinding(focus));
        if (focus == null || focus.comparable()) byCheck.get(Check.NET_TOTALS).add(composition(focus));

        if (focus == null && (plan.contains(Check.CONTRIBUTORS) || intent == Intent.TOP_CONTRIBUTOR)) {
            byCheck.get(Check.CONTRIBUTORS).add(contributorsFinding());
        }
        int salary = 0, overtime = 0, deductions = 0, leave = 0, pcb = 0, rows = 0;
        for (Delta d : scope) {
            if (!d.comparable()) continue;
            Finding f;
            if ((f = salaryFinding(d)) != null && salary++ < MAX_PEOPLE_PER_CHECK) byCheck.get(Check.SALARY).add(f);
            if ((f = overtimeFinding(d)) != null && overtime++ < MAX_PEOPLE_PER_CHECK) byCheck.get(Check.OVERTIME).add(f);
            if ((f = deductionFinding(d)) != null && deductions++ < MAX_PEOPLE_PER_CHECK) byCheck.get(Check.DEDUCTIONS).add(f);
            if (d.effect("pcb").signum() != 0 && pcb++ < MAX_PEOPLE_PER_CHECK) byCheck.get(Check.PCB_INPUTS).add(pcbFinding(d));
            if (plan.contains(Check.LEAVE) && (f = leaveFinding(d)) != null && leave++ < MAX_PEOPLE_PER_CHECK) byCheck.get(Check.LEAVE).add(f);
            if (plan.contains(Check.STATUTORY_ROWS) && rows++ < MAX_PEOPLE_PER_CHECK) byCheck.get(Check.STATUTORY_ROWS).add(rowsFinding(d));
        }
        // Ruled out: only for checks the plan asks about, and only when there is something comparable to look at.
        boolean comparable = scope.stream().anyMatch(Delta::comparable);
        if (comparable) {
            if (salary == 0 && plan.contains(Check.SALARY)) byCheck.get(Check.SALARY).add(ruledOut("salary-unchanged",
                    t("Salary did not move pay", "Gaji tidak mengubah bayaran"),
                    t("No compared employee has a different contractual monthly basic or basic payable.",
                            "Tiada pekerja yang dibandingkan mempunyai gaji pokok bulanan atau gaji pokok dibayar yang berbeza.")));
            if (overtime == 0 && plan.contains(Check.OVERTIME)) byCheck.get(Check.OVERTIME).add(ruledOut("overtime-unchanged",
                    t("Overtime did not move pay", "Kerja lebih masa tidak mengubah bayaran"),
                    t("No compared employee has different saved overtime minutes or overtime pay.",
                            "Tiada pekerja yang dibandingkan mempunyai minit atau bayaran kerja lebih masa yang berbeza.")));
            if (deductions == 0 && plan.contains(Check.DEDUCTIONS)) byCheck.get(Check.DEDUCTIONS).add(ruledOut("deductions-unchanged",
                    t("Deductions did not change", "Potongan tidak berubah"),
                    t("Every saved deduction line is the same for each compared employee.",
                            "Setiap baris potongan yang disimpan adalah sama bagi setiap pekerja yang dibandingkan.")));
            if (leave == 0 && plan.contains(Check.LEAVE)) byCheck.get(Check.LEAVE).add(ruledOut("leave-none",
                    t("No leave difference recorded", "Tiada perbezaan cuti direkodkan"),
                    t("The saved day counts show the same annual and unpaid leave days for each compared employee.",
                            "Kiraan hari yang disimpan menunjukkan hari cuti tahunan dan tanpa gaji yang sama bagi setiap pekerja.")));
        }
        presence(scope, plan, byCheck);

        List<Finding> out = new ArrayList<>();
        var order = new LinkedHashSet<>(plan);
        order.addAll(List.of(Check.values()));
        for (Check c : order) {
            if (c != Check.LIMITS) out.addAll(byCheck.get(c));
        }
        out.add(limitsFinding());
        return out;
    }

    private static Finding ruledOut(String id, String title, String detail) {
        return new Finding(id, title, detail, "PERSISTED", List.of());
    }

    private Finding netFinding(Delta focus) {
        if (focus != null && !focus.comparable()) {
            Employee e = focus.who();
            StringBuilder b = new StringBuilder();
            for (Side s : List.of(base, selected)) {
                Employee side = s.employees().get(e.id());
                b.append(shortName(s)).append(": ");
                if (side == null) b.append(t("not in this saved revision", "tiada dalam semakan yang disimpan ini"));
                else if (!side.included()) b.append(t("blocked, no amounts saved", "disekat, tiada amaun disimpan"));
                else b.append(label("net")).append(' ').append(rm(Delta.amount(side, "net")));
                b.append(". ");
            }
            b.append(t("No change is calculated against a missing amount.", "Tiada perubahan dikira terhadap amaun yang tiada."));
            return new Finding("net-change", e.fullName() + t(": not comparable", ": tidak boleh dibandingkan"), b.toString(), "PERSISTED", links(focus));
        }
        BigDecimal before = focus == null ? base.net() : Delta.amount(focus.before(), "net");
        BigDecimal after = focus == null ? selected.net() : Delta.amount(focus.after(), "net");
        String who = focus == null ? t("Company net pay", "Gaji bersih syarikat") : focus.who().fullName() + t(": net pay", ": gaji bersih");
        return new Finding("net-change", who + " " + change(after.subtract(before)),
                rm(before) + " (" + side(base) + ") → " + rm(after) + " (" + side(selected) + "). "
                        + t("Net pay ", "Gaji bersih ") + moved(after.subtract(before)) + ".",
                "DERIVED", focus == null ? runLinks() : links(focus));
    }

    private Finding composition(Delta focus) {
        StringBuilder lines = new StringBuilder();
        for (String k : DEDUCTIONS) {
            BigDecimal v = changeOf(focus, k);
            if (v.signum() != 0) lines.append(lines.length() == 0 ? "" : ", ").append(label(k)).append(' ').append(signed(v));
        }
        String detail = label("gross") + " " + signed(changeOf(focus, "gross")) + " = " + label("basic") + " " + signed(changeOf(focus, "basic"))
                + " + " + label("overtime") + " " + signed(changeOf(focus, "overtime")) + ". "
                + label("totalDeductions") + " " + signed(changeOf(focus, "totalDeductions"))
                + (lines.length() == 0 ? "" : " (" + lines + ")") + ". " + label("net") + " " + signed(changeOf(focus, "net"))
                + t(" = gross change minus deductions change.", " = perubahan gaji kasar tolak perubahan potongan.");
        return new Finding("composition", t("How the change adds up", "Cara perubahan dijumlahkan"), detail, "DERIVED",
                focus == null ? runLinks() : links(focus));
    }

    private Finding contributorsFinding() {
        StringBuilder b = new StringBuilder();
        int n = 0;
        for (Delta d : people) {
            if (n++ == MAX_PEOPLE_PER_CHECK) break;
            b.append(n).append(". ").append(d.who().fullName()).append(" (").append(d.who().employeeNo()).append("): ")
                    .append(change(d.effect("net")));
            if (!d.comparable()) b.append(t(" (counted on one side only or blocked)", " (dikira pada satu pihak sahaja atau disekat)"));
            b.append(". ");
        }
        b.append(t("Company change: ", "Perubahan syarikat: ")).append(change(companyChange("net"))).append('.');
        return new Finding("contributors", t("Contribution to the company net change", "Sumbangan kepada perubahan gaji bersih syarikat"),
                b.toString(), "DERIVED", people.stream().limit(3).flatMap(d -> links(d).stream().limit(1)).toList());
    }

    private Finding salaryFinding(Delta d) {
        BigDecimal r0 = number(d.before(), "basicPay", "monthlyBasic"), r1 = number(d.after(), "basicPay", "monthlyBasic");
        BigDecimal basic = d.effect("basic");
        boolean rate = r0.compareTo(r1) != 0;
        if (!rate && basic.signum() == 0) return null;
        String days0 = text(d.before(), "basicPay", "eligibleCalendarDays") + "/" + text(d.before(), "basicPay", "calendarDaysInMonth");
        String days1 = text(d.after(), "basicPay", "eligibleCalendarDays") + "/" + text(d.after(), "basicPay", "calendarDaysInMonth");
        String unpaid0 = text(d.before(), "dayCounts", "approvedUnpaidWorkingDays");
        String unpaid1 = text(d.after(), "dayCounts", "approvedUnpaidWorkingDays");
        String detail = (rate ? t("Saved contractual monthly basic ", "Gaji pokok bulanan kontrak yang disimpan ") + rm(r0) + " → " + rm(r1) + ". "
                : t("The contractual monthly basic is unchanged at ", "Gaji pokok bulanan kontrak tidak berubah pada ") + rm(r1) + ". ")
                + t("Basic payable ", "Gaji pokok dibayar ") + rm(Delta.amount(d.before(), "basic")) + " → " + rm(Delta.amount(d.after(), "basic"))
                + " (" + signed(basic) + "); " + t("eligible calendar days ", "hari kalendar layak ") + days0 + " → " + days1
                + t(", unpaid working days ", ", hari bekerja tanpa gaji ") + unpaid0 + " → " + unpaid1 + ".";
        return new Finding("salary-" + d.who().employeeNo(), d.who().fullName() + ": " + (rate ? t("salary ", "gaji ") : t("basic pay ", "gaji pokok "))
                + signed(basic), detail, "PERSISTED", links(d));
    }

    private Finding overtimeFinding(Delta d) {
        String m0 = text(d.before(), "overtime", "totalMinutes"), m1 = text(d.after(), "overtime", "totalMinutes");
        BigDecimal pay = d.effect("overtime");
        if (Objects.equals(m0, m1) && pay.signum() == 0) return null;
        String detail = shortName(base) + ": " + m0 + t(" minutes, ", " minit, ") + rm(Delta.amount(d.before(), "overtime")) + dates(d.before()) + "; "
                + shortName(selected) + ": " + m1 + t(" minutes, ", " minit, ") + rm(Delta.amount(d.after(), "overtime")) + dates(d.after()) + ". "
                + t("Change in overtime pay: ", "Perubahan bayaran kerja lebih masa: ") + signed(pay) + ".";
        return new Finding("overtime-" + d.who().employeeNo(), d.who().fullName() + ": " + t("overtime ", "kerja lebih masa ") + signed(pay), detail,
                "PERSISTED", links(d));
    }

    private String dates(Employee e) {
        List<String> out = new ArrayList<>();
        if (at(e, "overtime", "lines") instanceof List<?> lines) {
            for (Object o : lines) out.add(String.valueOf(((Map<?, ?>) o).get("workDate")));
        }
        return out.isEmpty() ? "" : t(" (work dates ", " (tarikh kerja ") + String.join(", ", out) + ")";
    }

    private Finding leaveFinding(Delta d) {
        String a0 = text(d.before(), "dayCounts", "approvedAnnualLeaveDays"), a1 = text(d.after(), "dayCounts", "approvedAnnualLeaveDays");
        String u0 = text(d.before(), "dayCounts", "approvedUnpaidWorkingDays"), u1 = text(d.after(), "dayCounts", "approvedUnpaidWorkingDays");
        if (Objects.equals(a0, a1) && Objects.equals(u0, u1)) return null;
        String detail = t("Annual leave days ", "Hari cuti tahunan ") + a0 + " → " + a1 + t("; unpaid working days ", "; hari bekerja tanpa gaji ")
                + u0 + " → " + u1 + ". " + t("Annual leave is paid; only unpaid days reduce basic pay.",
                "Cuti tahunan dibayar; hanya hari tanpa gaji mengurangkan gaji pokok.");
        return new Finding("leave-" + d.who().employeeNo(), d.who().fullName() + t(": leave days", ": hari cuti"), detail, "DERIVED", links(d));
    }

    private Finding deductionFinding(Delta d) {
        StringBuilder b = new StringBuilder();
        for (String k : DEDUCTIONS) {
            BigDecimal v = d.effect(k);
            if (v.signum() != 0) {
                b.append(label(k)).append(' ').append(rm(Delta.amount(d.before(), k))).append(" → ").append(rm(Delta.amount(d.after(), k)))
                        .append(" (").append(signed(v)).append("). ");
            }
        }
        if (b.length() == 0) return null;
        boolean flat = d.effect("gross").signum() == 0;
        String detail = b + (flat ? t("Gross pay is unchanged at ", "Gaji kasar tidak berubah pada ") + rm(Delta.amount(d.after(), "gross")) + "."
                : t("Gross pay changed by ", "Gaji kasar berubah sebanyak ") + signed(d.effect("gross")) + ".");
        return new Finding("deductions-" + d.who().employeeNo(), d.who().fullName() + ": " + t("deductions ", "potongan ")
                + signed(d.effect("totalDeductions")) + (flat ? t(" with unchanged gross", " walaupun gaji kasar sama") : ""), detail, "PERSISTED", links(d));
    }

    private Finding pcbFinding(Delta d) {
        Employee b = d.before(), a = d.after();
        StringBuilder s = new StringBuilder();
        s.append("PCB ").append(rm(Delta.amount(b, "pcb"))).append(" → ").append(rm(Delta.amount(a, "pcb"))).append(". ");
        s.append(t("Saved inputs: accumulated gross ", "Input disimpan: gaji kasar terkumpul ")).append(pair(b, a, "pcb", "inputs", "accumulatedGross"));
        s.append(t(", accumulated EPF ", ", EPF terkumpul ")).append(pair(b, a, "pcb", "inputs", "accumulatedEpf"));
        s.append(t(", accumulated PCB ", ", PCB terkumpul ")).append(pair(b, a, "pcb", "inputs", "accumulatedPcb"));
        s.append(t(", this month's gross ", ", gaji kasar bulan ini ")).append(pair(b, a, "pcb", "inputs", "currentGross"));
        s.append(t(", remaining months ", ", baki bulan ")).append(pair(b, a, "pcb", "remainingMonths"));
        s.append(t(", EPF estimated per later month ", ", anggaran EPF bagi setiap bulan berikutnya ")).append(pair(b, a, "pcb", "k2"));
        s.append(t(". Chargeable income used (P) ", ". Pendapatan bercukai yang digunakan (P) ")).append(pair(b, a, "pcb", "p"));
        s.append(t("; tax table row ", "; baris jadual cukai ")).append(pair(b, a, "pcb", "band", "row"));
        s.append(t("; annual tax figure ", "; angka cukai tahunan ")).append(pair(b, a, "pcb", "annualTax")).append('.');
        if (!Objects.equals(text(b, "pcb", "band", "row"), text(a, "pcb", "band", "row"))) {
            s.append(t(" The calculation moved to a different saved tax table row, which changes the annual tax figure PCB is derived from.",
                    " Pengiraan beralih ke baris jadual cukai yang lain, lalu mengubah angka cukai tahunan yang menjadi asas PCB."));
        }
        return new Finding("pcb-" + d.who().employeeNo(), d.who().fullName() + t(": saved PCB inputs", ": input PCB yang disimpan"),
                s.toString(), "DERIVED", links(d));
    }

    private static String pair(Employee b, Employee a, String... path) {
        String x = text(b, path), y = text(a, path);
        return Objects.equals(x, y) ? String.valueOf(x) : x + " → " + y;
    }

    private Finding rowsFinding(Delta d) {
        Employee b = d.before(), a = d.after();
        String detail = t("EPF wage ", "Upah EPF ") + pair(b, a, "statutory", "wageBases", "epfWage")
                + t(", table row ", ", baris jadual ") + pair(b, a, "statutory", "epf", "row")
                + " (" + pair(b, a, "statutory", "epf", "ruleId") + "). "
                + t("SOCSO/EIS wage ", "Upah SOCSO/EIS ") + pair(b, a, "statutory", "wageBases", "socsoEisWage")
                + t(", SOCSO row ", ", baris SOCSO ") + pair(b, a, "statutory", "socso", "row")
                + " (" + pair(b, a, "statutory", "socso", "ruleId") + "), EIS " + t("row ", "baris ") + pair(b, a, "statutory", "eis", "row")
                + ". PCB (" + pair(b, a, "pcb", "ruleId") + ").";
        return new Finding("rows-" + d.who().employeeNo(), d.who().fullName() + t(": statutory wage bases and rows", ": asas upah dan baris berkanun"),
                detail, "PERSISTED", links(d));
    }

    private void presence(List<Delta> scope, List<Check> plan, Map<Check, List<Finding>> byCheck) {
        List<Delta> only = scope.stream().filter(d -> !d.presence().equals("BOTH")).toList();
        if (!only.isEmpty()) {
            StringBuilder b = new StringBuilder();
            for (Delta d : only) {
                b.append(d.who().fullName()).append(" (").append(d.who().employeeNo()).append("): ")
                        .append(t("only in ", "hanya dalam ")).append(shortName(d.after() != null ? selected : base))
                        .append(d.who().included() ? ", " + label("net") + " " + signed(d.effect("net")) : t(", blocked", ", disekat")).append(". ");
            }
            byCheck.get(Check.PRESENCE).add(new Finding("presence", t("In one side of the comparison only", "Hanya pada satu pihak perbandingan"),
                    b.toString(), "PERSISTED", only.stream().flatMap(d -> links(d).stream()).limit(6).toList()));
        } else if (plan.contains(Check.PRESENCE)) {
            byCheck.get(Check.PRESENCE).add(new Finding("presence", t("Nobody is missing", "Tiada sesiapa yang tiada"),
                    t("Every employee in either saved revision appears in both.", "Setiap pekerja dalam mana-mana semakan muncul dalam kedua-duanya."),
                    "PERSISTED", runLinks()));
        }
        List<Delta> blocked = scope.stream().filter(Delta::blocked).toList();
        if (!blocked.isEmpty()) {
            StringBuilder b = new StringBuilder();
            for (Delta d : blocked) {
                for (Side s : List.of(base, selected)) {
                    Employee e = s.employees().get(d.who().id());
                    if (e != null && !e.included()) {
                        b.append(e.fullName()).append(" (").append(e.employeeNo()).append("), ").append(shortName(s)).append(": ")
                                .append(String.join("; ", e.blockedReasons())).append(". ");
                    }
                }
                if (d.state().startsWith("BLOCKED_IN_")) {
                    b.append(t("The amounts from the other side are counted on that side only, effect on net ",
                            "Amaun pihak satu lagi dikira pada pihak itu sahaja, kesan pada gaji bersih ")).append(signed(d.effect("net"))).append(". ");
                }
            }
            byCheck.get(Check.BLOCKED).add(new Finding("blocked", t("Blocked results (no amounts)", "Keputusan disekat (tiada amaun)"),
                    b.toString(), "PERSISTED", blocked.stream().flatMap(d -> links(d).stream()).limit(6).toList()));
        } else if (plan.contains(Check.BLOCKED)) {
            byCheck.get(Check.BLOCKED).add(new Finding("blocked", t("Nobody is blocked", "Tiada sesiapa disekat"),
                    t("No employee result is blocked in either saved revision.", "Tiada keputusan pekerja disekat dalam mana-mana semakan."),
                    "PERSISTED", runLinks()));
        }
    }

    private Finding limitsFinding() {
        return new Finding("limits", t("What the records cannot prove", "Perkara yang tidak dapat dibuktikan oleh rekod"),
                String.join(" ", limits()), "UNAVAILABLE", List.of());
    }

    List<String> limits() {
        return List.of(t("The saved revisions record the inputs and results used, not why a salary, declaration, leave or overtime entry changed, "
                        + "who decided it, or any business reason.",
                "Semakan yang disimpan merekodkan input dan keputusan yang digunakan, bukan sebab gaji, pengisytiharan, cuti atau kerja lebih masa "
                        + "berubah, siapa yang memutuskannya, atau sebab perniagaan."));
    }
}
