package com.portfolio.hrpayroll.payroll.review;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The closed vocabulary of the review. Only the names of these enums can ever leave the server for a planner, and a planner
 * can only answer with them.
 */
final class ReviewVocabulary {
    private ReviewVocabulary() {}

    /** A canonical concept recognised in a question (English or Malay). Unknown words, names and numbers have none. */
    enum Concept {
        WHY, WHO, HOW_MUCH, SHOW, EXPLAIN, WHAT_ABOUT, NOT, UNCHANGED, CHANGE, COMPARE, INCREASE, DECREASE, MOST, CONTRIBUTE,
        NET, GROSS, BASIC, PAY, SALARY, DEDUCTION, PCB, EPF, SOCSO, EIS, SKBBK, OVERTIME, LEAVE, UNPAID_LEAVE, TOTAL, PAYROLL,
        EMPLOYEE, OFFICER, EVIDENCE, BLOCKED, RECONCILE, MISSING, MONTH_REF, PREVIOUS_MONTH, REVISION_REF, PREVIOUS_REVISION,
        PREVIOUS_ONE, EMPLOYEE_REF, PRONOUN_REF
    }

    enum Intent {
        NET_CHANGE_CAUSE, TOP_CONTRIBUTOR, EMPLOYEE_NET_CHANGE, DEDUCTION_CHANGE, REVISION_DIFFERENCE, FACTOR_CHECK,
        MISSING_EMPLOYEES, BLOCKED_EMPLOYEES, SHOW_EVIDENCE, CLARIFY
    }

    enum Check { NET_TOTALS, CONTRIBUTORS, SALARY, OVERTIME, LEAVE, DEDUCTIONS, PCB_INPUTS, STATUTORY_ROWS, PRESENCE, BLOCKED, LIMITS }

    enum NextStep {
        TOP_CONTRIBUTOR, THAT_EMPLOYEE, OVERTIME, LEAVE, DEDUCTIONS, EVIDENCE, MISSING, BLOCKED, PREVIOUS_REVISION, PREVIOUS_MONTH
    }

    /** Phrase (lower case, words separated by one space) to concept. Longer phrases are matched first. */
    static final Map<String, Concept> LEXICON = new LinkedHashMap<>();
    static final int LONGEST_PHRASE = 3;

    private static void words(Concept c, String... phrases) {
        for (String p : phrases) LEXICON.put(p, c);
    }

    static {
        words(Concept.WHY, "why", "kenapa", "mengapa", "sebab", "punca", "reason", "cause", "caused");
        words(Concept.WHO, "who", "whose", "siapa", "which employee", "which employees");
        words(Concept.HOW_MUCH, "how much", "berapa", "how many");
        words(Concept.SHOW, "show", "tunjuk", "tunjukkan", "paparkan", "list", "senaraikan");
        words(Concept.EXPLAIN, "explain", "explains", "explained", "jelaskan", "terangkan", "account for", "came from", "come from", "disebabkan", "datang daripada");
        words(Concept.WHAT_ABOUT, "what about", "how about", "bagaimana pula", "macam mana pula", "bagaimana dengan", "pula");
        words(Concept.NOT, "not", "no", "cannot", "can't", "couldn't", "tidak", "tak", "bukan");
        words(Concept.UNCHANGED, "same", "unchanged", "flat", "sama", "kekal", "tidak berubah", "did not change", "didn't change");
        words(Concept.CHANGE, "change", "changes", "changed", "changing", "different", "difference", "differences", "differ", "differs",
                "move", "moved", "movement", "berubah", "perubahan", "beza", "berbeza", "perbezaan");
        words(Concept.COMPARE, "compare", "compared", "comparison", "versus", "vs", "against", "banding", "berbanding", "bandingkan",
                "dibandingkan", "perbandingan");
        words(Concept.INCREASE, "increase", "increased", "increases", "up", "rise", "rose", "risen", "higher", "more", "meningkat",
                "peningkatan", "naik", "bertambah", "lebih tinggi");
        words(Concept.DECREASE, "decrease", "decreased", "down", "drop", "dropped", "fall", "fell", "lower", "less", "reduced", "menurun",
                "penurunan", "turun", "berkurang", "lebih rendah");
        words(Concept.MOST, "most", "largest", "biggest", "main", "paling", "paling banyak", "terbesar", "terbanyak", "utama");
        words(Concept.CONTRIBUTE, "contribute", "contributed", "contributes", "contributor", "contributors", "contribution to", "drove",
                "driver", "menyumbang", "sumbang", "sumbangan", "penyumbang");
        words(Concept.NET, "net", "net pay", "net salary", "take home", "take-home", "gaji bersih", "bersih");
        words(Concept.GROSS, "gross", "gross pay", "gross salary", "gaji kasar", "kasar");
        words(Concept.BASIC, "basic", "basic pay", "basic salary", "gaji pokok", "gaji asas", "pokok", "asas");
        words(Concept.PAY, "pay", "paid amount", "earnings", "bayaran", "pendapatan", "amount", "amounts", "figures", "angka");
        words(Concept.SALARY, "salary", "salaries", "wage", "wages", "rate", "gaji", "upah");
        words(Concept.DEDUCTION, "deduction", "deductions", "deducted", "potongan", "dipotong");
        words(Concept.PCB, "pcb", "mtd", "tax", "income tax", "cukai");
        words(Concept.EPF, "epf", "kwsp");
        words(Concept.SOCSO, "socso", "perkeso");
        words(Concept.EIS, "eis", "sip");
        words(Concept.SKBBK, "skbbk");
        words(Concept.OVERTIME, "overtime", "over time", "ot", "kerja lebih masa", "lebih masa");
        words(Concept.LEAVE, "leave", "cuti", "annual leave", "cuti tahunan");
        words(Concept.UNPAID_LEAVE, "unpaid leave", "unpaid", "cuti tanpa gaji", "tanpa gaji");
        words(Concept.TOTAL, "total", "overall", "company", "everyone", "everybody", "all", "jumlah", "keseluruhan", "semua", "syarikat");
        words(Concept.PAYROLL, "payroll", "penggajian", "run");
        words(Concept.EMPLOYEE, "employee", "employees", "staff", "worker", "pekerja", "kakitangan", "person", "people", "orang");
        words(Concept.OFFICER, "officer", "payroll officer", "pegawai", "pegawai gaji", "pegawai penggajian");
        words(Concept.EVIDENCE, "evidence", "proof", "source", "records", "bukti", "rekod", "supporting");
        words(Concept.BLOCKED, "blocked", "unsupported", "excluded", "disekat", "dikecualikan");
        words(Concept.RECONCILE, "reconcile", "reconciled", "reconciles", "reconciliation", "add up", "adds up", "selaras", "diselaraskan",
                "penyelarasan");
        words(Concept.MISSING, "missing", "absent", "new", "joined", "removed", "gone", "tiada", "hilang", "tertinggal", "baru", "berhenti");
        words(Concept.PREVIOUS_MONTH, "previous month", "last month", "prior month", "month before", "previous paid", "previous paid month",
                "bulan sebelumnya", "bulan sebelum", "bulan lepas", "bulan lalu");
        words(Concept.REVISION_REF, "revision", "revisions", "version", "semakan", "versi");
        words(Concept.PREVIOUS_REVISION, "previous revision", "earlier revision", "prior revision", "last revision", "old revision",
                "semakan sebelumnya", "semakan sebelum", "semakan terdahulu", "semakan awal", "versi sebelumnya");
        words(Concept.PREVIOUS_ONE, "previous one", "the previous one", "one before", "yang sebelumnya", "yang sebelum itu");
        words(Concept.PRONOUN_REF, "that employee", "this employee", "that person", "this person", "same employee", "he", "she", "him",
                "his", "her", "hers", "they", "them", "their", "pekerja itu", "pekerja ini", "pekerja tersebut", "orang itu", "dia",
                "beliau", "mereka");
    }

    /** Ordinary words that carry no concept; used only to tell an unrecognised person's name from a normal word. */
    static final List<String> FILLER = List.of(("a an and are as at be been by can could did do does for from had has have how i if in into is it its "
            + "me my of on one or our out please should so than that the then there these this those to us was we were what when where which "
            + "will with would you your month months year between any anything either else just only also still both ada adakah atau "
            + "bagi bagaimana boleh dalam dan dari daripada dengan di ia ialah ini itu ke kepada mana oleh pada saya sahaja tahun tentang "
            + "untuk yang bulan lagi juga antara apa apakah sila dia kami kita let here there").split(" "));

    static <E extends Enum<E>> E parse(Class<E> type, String name) {
        if (name == null || name.length() > 40) return null;
        for (E e : type.getEnumConstants()) {
            if (e.name().equals(name)) return e;
        }
        return null;
    }

    static <E extends Enum<E>> List<E> parseAll(Class<E> type, List<String> names) {
        List<E> out = new ArrayList<>();
        if (names == null) return out;
        for (int i = 0; i < names.size() && i < 32; i++) {
            E e = parse(type, names.get(i));
            if (e != null && !out.contains(e)) out.add(e);
        }
        return out;
    }
}
