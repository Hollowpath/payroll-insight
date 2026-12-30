package com.portfolio.hrpayroll.payroll.review;

import com.portfolio.hrpayroll.payroll.review.ReviewQuestion.Person;
import com.portfolio.hrpayroll.payroll.review.ReviewVocabulary.Concept;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A question about a weekend overtime rate or rule has a fixed answer: overtime is supported on normal working days only,
 * so there is no such rate and no saved figure may stand in for one. It is read here, never by a planner.
 *
 * @param asked    the question asks for a weekend rate or rule
 * @param rest     what else it asks and must still be answered: the other sentences, the whole question when the rate
 *                 question itself names a date or a comparison, or {@code null} when it asks nothing else
 * @param otherKind it has the shape of a weekend rate question but is about something else
 */
record ReviewWeekendRate(boolean asked, String rest, boolean otherKind) {

    private static final Pattern WEEKEND = Pattern.compile("\\b(?:week[- ]?ends?|saturdays?|sundays?|hujung minggu|sabtu|hari minggu|hari ahad)\\b");
    private static final Pattern MORE_RULE = Pattern.compile("\\b(?:allowed|supported|double|disokong|dibenarkan|how much (?:do|does)|supposed to|should|must|need to pay)\\b"
            // "Weekend overtime pay" asks for a rate as much as "weekend overtime rate" does.
            + "|\\b(?:weekend|saturday|sunday) (?:overtime |ot )?pay\\b|\\bbayaran (?:kerja )?lebih masa (?:pada )?(?:hujung minggu|hari sabtu|hari minggu)\\b");
    /** "Last Saturday" is one day, so the question is about what happened on it. */
    private static final Pattern ONE_PAST_DAY = Pattern.compile("\\b(?:last|next) (?:saturday|sunday)\\b|\\b(?:sabtu|minggu|ahad) depan\\b");
    private static final Pattern OVERTIME = Pattern.compile("\\b(?:overtime|over time|ot|lebih masa)\\b");
    private static final Pattern PAY_WORD = Pattern.compile("\\b(?:pay|pays|paid|rates?|multiplier|salary|wages?|bayar|bayaran|dibayar|kadar|gaji|upah)\\b");
    /** Without the word overtime, a rate question is about weekend pay only if it holds nothing but these words. */
    private static final Set<String> PAY_QUESTION = Set.of(("a allowed an and any are applies apply at be calculate calculated "
            + "calculation company day days do does double during employee employees entitled entitlement extra for how i in is it more "
            + "much my of on our over pay paid pays please policy policies qdate qref rate rates rule rules s salary staff supported "
            + "the there they time us used wage wages we week weekend weekends what whats which why work worked worker workers working "
            + "works you saturday saturdays sunday sundays end must need should supposed to higher lower multiplier normal weekday weekdays than same "
            + "ada adakah ahad apa apakah bagaimana bayar bayaran bekerja berapa berapakah cara dalam dan dasar dibayar dibenarkan "
            + "dikira disokong gaji hari hujung kadar kami kerja kira kita macam mana mengira minggu nak pada pekerja pengiraan "
            + "peraturan polisi sabtu sila untuk upah").split(" "));
    private static final Pattern SENTENCE = Pattern.compile("[?!;]+|\\.(?=\\s+(?!20\\d\\d)\\p{L}|\\s*$)|,?\\s+(?:and|dan)\\s+"
            + "(?=(?:what|how|why|who|is|are|do|does|did|was|berapa|berapakah|apa|apakah|bagaimana|adakah|kenapa|siapa)\\b)",
            Pattern.CASE_INSENSITIVE);
    /** Another sentence that asks something of the payroll, rather than "thanks". */
    private static final Pattern ASKS_PAYROLL = Pattern.compile("\\b(?:why|who|compare|net|gross|basic|pay|paid|salary|overtime|ot|"
            + "deductions?|leave|pcb|epf|socso|eis|change[ds]?|revision|kenapa|siapa|bandingkan|gaji|potongan|cuti|lebih masa|semakan|berubah)\\b");

    private static final ReviewWeekendRate NO = new ReviewWeekendRate(false, null, false);

    static ReviewWeekendRate read(String question, List<Person> people, int year) {
        List<String> others = new ArrayList<>();
        boolean asked = false;
        boolean otherKind = false;
        boolean rateNamesDate = false;
        for (String sentence : SENTENCE.split(question)) {
            if (sentence.isBlank()) continue;
            ReviewQuestion q = ReviewQuestion.read(sentence.strip(), people, year);
            String text = q.dates().text();
            if (!rateShaped(text)) {
                others.add(sentence.strip());
            } else if (aboutPay(text)) {
                asked = true;
                rateNamesDate |= namesMore(sentence);
            } else {
                otherKind = true;
            }
        }
        if (!asked) {
            // "Weekend overtime. What is the rate?" only says it as a whole.
            String text = ReviewQuestion.read(question, people, year).dates().text();
            if (rateShaped(text) && aboutPay(text)) return new ReviewWeekendRate(true, namesMore(question) ? question : null, false);
            return otherKind ? new ReviewWeekendRate(false, null, true) : NO;
        }
        boolean othersAsk = others.stream().anyMatch(s -> namesMore(s) || ASKS_PAYROLL.matcher(s.toLowerCase(Locale.ROOT)).find());
        String rest = rateNamesDate ? question : othersAsk ? String.join("? ", others) + "?" : null;
        return new ReviewWeekendRate(true, rest, false);
    }

    /** A weekend, a word for a rate or rule, and nothing saying it is about what happened in some period. */
    private static boolean rateShaped(String text) {
        return WEEKEND.matcher(text).find() && (ReviewDates.RULE.matcher(text).find() || MORE_RULE.matcher(text).find())
                && !ReviewDates.HAPPENED.matcher(text).find() && !ReviewDates.WEEK.matcher(text).find()
                && !ONE_PAST_DAY.matcher(text).find();
    }

    private static boolean aboutPay(String text) {
        if (OVERTIME.matcher(text).find()) return true;
        return PAY_WORD.matcher(text).find()
                && Pattern.compile("[\\p{L}\\p{N}]+").matcher(text).results().allMatch(m -> PAY_QUESTION.contains(m.group()));
    }

    /** A date, a month or a revision besides the weekend itself. */
    private static boolean namesMore(String sentence) {
        String without = WEEKEND.matcher(sentence.toLowerCase(Locale.ROOT)).replaceAll(" ");
        ReviewQuestion q = ReviewQuestion.read(without, List.of(), com.portfolio.hrpayroll.payroll.PayrollSettingsService.PAYROLL_YEAR);
        return q.dates().any() || !q.months().isEmpty() || !q.revisionNos().isEmpty() || !q.targets().bareNumbers().isEmpty()
                || q.targets().unclearRevision() || q.targets().unnumberedPreviousRevision() || q.targets().otherYear()
                || q.has(Concept.PREVIOUS_MONTH, Concept.PREVIOUS_ONE);
    }

    /** Whether anything besides the word "rate" ties a weekend rate question about something else to payroll. */
    static boolean onlyARate(ReviewQuestion q, String question) {
        return q.named().isEmpty() && q.dates().days().isEmpty() && !PAY_WORD.matcher(question.toLowerCase(Locale.ROOT).replaceAll("\\brates?\\b", " ")).find()
                && !q.has(Concept.NET, Concept.GROSS, Concept.BASIC, Concept.DEDUCTION, Concept.PCB, Concept.EPF, Concept.SOCSO,
                Concept.EIS, Concept.SKBBK, Concept.OVERTIME, Concept.LEAVE, Concept.UNPAID_LEAVE, Concept.PAYROLL);
    }

    static String answer(boolean ms) {
        return ms ? "Aplikasi ini hanya menyokong kerja lebih masa pada hari bekerja biasa, Isnin hingga Jumaat, jadi tiada kadar kerja lebih masa hujung minggu."
                : "This application supports overtime only on normal working days, Monday to Friday, so it has no weekend overtime rate.";
    }
}
