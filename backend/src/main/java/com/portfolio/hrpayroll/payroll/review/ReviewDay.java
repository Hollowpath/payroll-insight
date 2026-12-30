package com.portfolio.hrpayroll.payroll.review;

import com.portfolio.hrpayroll.payroll.review.ReviewData.Employee;
import com.portfolio.hrpayroll.payroll.review.ReviewData.Side;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.EvidenceLink;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.Finding;
import com.portfolio.hrpayroll.payroll.review.ReviewVocabulary.Concept;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * What saved revisions of one month say about one date: whether it was a paid, leave or holiday date and the approved
 * overtime on it. They hold no amount for a day, so no month figure is ever offered as one.
 */
final class ReviewDay {
    private final ReviewAnalysis words;
    private final LocalDate date;
    private final boolean ms;

    ReviewDay(ReviewAnalysis words, LocalDate date, boolean ms) {
        this.words = words;
        this.date = date;
        this.ms = ms;
    }

    private String dateText() {
        return date.getDayOfMonth() + " " + ReviewAnalysis.monthName(YearMonth.from(date), ms);
    }

    static String limit(boolean ms) {
        return ms ? "Gaji dikira bagi sebulan penuh; rekod yang disimpan tidak memberikan amaun bagi satu hari, maka tiada angka bulanan dipaparkan di sini."
                : "Pay is calculated for a whole month; the saved records give no amount for a single day, so no month figures are shown here.";
    }

    /** Everyone in the sides, or the one employee asked about. */
    private static List<UUID> people(List<Side> sides, UUID focus) {
        if (focus != null) return List.of(focus);
        return sides.stream().flatMap(s -> s.employees().keySet().stream()).distinct().toList();
    }

    private static Employee first(List<Side> sides, UUID id) {
        return sides.stream().map(s -> s.employees().get(id)).filter(Objects::nonNull).findFirst().orElse(null);
    }

    String headline(List<Side> sides, UUID focus, ReviewQuestion q) {
        String lead = q.has(Concept.NET, Concept.GROSS, Concept.BASIC, Concept.PAY, Concept.SALARY, Concept.DEDUCTION, Concept.PCB,
                Concept.EPF, Concept.SOCSO, Concept.EIS, Concept.SKBBK, Concept.TOTAL)
                ? words.t("Saved payroll has no amount for a single day. ", "Gaji yang disimpan tiada amaun bagi satu hari. ") : "";
        if (focus != null) {
            Employee who = first(sides, focus);
            if (who == null) {
                return lead + dateText() + words.t(": that employee is not in the saved revisions for this month.",
                        ": pekerja itu tiada dalam semakan yang disimpan bagi bulan ini.");
            }
            List<String> states = sides.stream().map(s -> state(s.employees().get(focus))).distinct().toList();
            return lead + who.fullName() + ", " + dateText() + ": " + states.get(0) + "."
                    + (states.size() > 1 ? words.t(" The saved revisions differ for this date; see below.",
                    " Semakan yang disimpan berbeza bagi tarikh ini; lihat di bawah.") : "");
        }
        List<String> worked = new ArrayList<>();
        for (UUID id : people(sides, null)) {
            for (Side s : sides) {
                Employee e = s.employees().get(id);
                Integer minutes = e == null || !e.included() ? null : minutes(e);
                if (minutes != null) {
                    worked.add(e.fullName() + " (" + minutes + words.t(" minutes)", " minit)"));
                    break;
                }
            }
        }
        return lead + dateText() + ": " + (worked.isEmpty()
                ? words.t("no approved overtime is saved for anyone.", "tiada kerja lebih masa diluluskan disimpan untuk sesiapa.")
                : words.t("approved overtime is saved for ", "kerja lebih masa diluluskan disimpan untuk ") + String.join(", ", worked) + ".");
    }

    List<Finding> findings(List<Side> sides, UUID focus) {
        List<Finding> out = new ArrayList<>();
        for (UUID id : people(sides, focus).stream().limit(ReviewAnalysis.MAX_PEOPLE_PER_CHECK).toList()) {
            Employee who = first(sides, id);
            if (who == null) continue;
            StringBuilder detail = new StringBuilder();
            List<EvidenceLink> links = new ArrayList<>();
            for (Side s : sides) {
                Employee e = s.employees().get(id);
                detail.append(words.side(s)).append(": ").append(state(e));
                if (e != null && e.included() && minutes(e) != null) {
                    detail.append(words.t(", valued on a monthly basic of ", ", dinilai pada gaji pokok bulanan ")).append(basicOn(e));
                }
                detail.append(". ");
                if (e != null && links.isEmpty()) {
                    links.add(new EvidenceLink(e.fullName() + " — " + ReviewAnalysis.monthName(s.month(), ms),
                            "/payroll/" + s.month() + "/employees/" + id));
                }
            }
            out.add(new Finding("day-" + who.employeeNo(), who.fullName() + ": " + dateText(), detail.toString().strip(), "PERSISTED", links));
        }
        return out;
    }

    private String state(Employee e) {
        if (e == null) return words.t("not in this saved revision", "tiada dalam semakan yang disimpan ini");
        if (!e.included()) return words.t("the result is blocked, so no day records are saved", "keputusan disekat, maka tiada rekod harian disimpan");
        Integer minutes = minutes(e);
        return (minutes == null ? words.t("no approved overtime saved", "tiada kerja lebih masa diluluskan disimpan")
                : minutes + words.t(" minutes of approved overtime", " minit kerja lebih masa yang diluluskan")) + "; " + status(e);
    }

    private String status(Employee e) {
        Object start = ReviewAnalysis.at(e, "dayCounts", "employmentStart"), end = ReviewAnalysis.at(e, "dayCounts", "employmentEnd");
        String day = date.toString();
        if (start == null || end == null || day.compareTo(start.toString()) < 0 || day.compareTo(end.toString()) > 0) {
            return words.t("outside employment", "di luar tempoh pekerjaan");
        }
        if (lists(e, "unpaidWorkingDates")) return words.t("unpaid leave", "cuti tanpa gaji");
        if (lists(e, "annualLeaveDates")) return words.t("annual leave (paid)", "cuti tahunan (dibayar)");
        if (lists(e, "paidDates")) return words.t("paid working day", "hari bekerja dibayar");
        if (lists(e, "holidayDatesExcluded")) return words.t("company holiday", "cuti umum syarikat");
        if (lists(e, "substituteDatesExcluded")) return words.t("substitute holiday", "cuti gantian");
        return words.t("not a scheduled working day", "bukan hari bekerja yang dijadualkan");
    }

    private boolean lists(Employee e, String key) {
        return ReviewAnalysis.at(e, "dayCounts", key) instanceof List<?> l && l.contains(date.toString());
    }

    private Map<?, ?> line(Employee e) {
        if (ReviewAnalysis.at(e, "overtime", "lines") instanceof List<?> lines) {
            for (Object o : lines) {
                if (o instanceof Map<?, ?> m && date.toString().equals(String.valueOf(m.get("workDate")))) return m;
            }
        }
        return null;
    }

    private Integer minutes(Employee e) {
        Map<?, ?> l = line(e);
        return l == null ? null : Integer.parseInt(l.get("minutes").toString());
    }

    private String basicOn(Employee e) {
        return ReviewAnalysis.rm(new BigDecimal(line(e).get("monthlyBasic").toString()));
    }
}
