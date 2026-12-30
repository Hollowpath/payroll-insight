package com.portfolio.hrpayroll.payroll.review;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the work dates in a lower-case question and takes them out of the text, so that a date is never read as a month to
 * compare with, or its numbers as revision numbers.
 *
 * @param text    the question with every date replaced by the placeholder {@code qdate}
 * @param days    the real dates, in order, without repeats
 * @param invalid something written as a date does not exist
 * @param vague   a day is referred to without saying which date ("that day", "the 14th", "yesterday")
 * @param range   a span of days
 * @param week    more than one day: weeks, a weekend or several days ("last week", "the last few days", "minggu lepas"), which
 *                the review cannot check at once. A date in the same question is still that day ("last week, I mean 10 February"), unless the date only says which week ("the week
 *                of 10 February"): then {@code range} is set as well
 * @param pointsBack the day is one an earlier turn was about ("that day", "the 14th"), so it only means something in a conversation
 */
record ReviewDates(String text, List<LocalDate> days, boolean invalid, boolean vague, boolean range, boolean pointsBack, boolean week) {

    boolean any() {
        return !days.isEmpty() || invalid || vague || range || week;
    }

    private static final String MONTH = "(january|february|march|april|may|june|july|august|september|october|november|december|januari|"
            + "februari|mac|mei|jun|julai|ogos|oktober|disember|jan|feb|mar|apr|jul|aug|ogo|sept|sep|oct|okt|nov|dec|dis)";
    private static final String BEFORE = "(?<![\\p{L}\\p{N}.,/-])";
    private static final Pattern ISO = Pattern.compile(BEFORE + "(20\\d\\d)[-/](\\d{1,2})[-/](\\d{1,2})(?![\\p{N}/-])");
    private static final Pattern NUMERIC = Pattern.compile(BEFORE + "(\\d{1,2})([/.-])(\\d{1,2})\\2(20\\d\\d)(?![\\p{N}/-])");
    private static final Pattern SHORT = Pattern.compile("(?<=\\bon |\\bpada |\\btarikh )(\\d{1,2})/(\\d{1,2})(?![\\p{N}/]|[.,]\\p{N})");
    private static final Pattern DAY_MONTH = Pattern.compile(BEFORE + "(\\d{1,2})(st|nd|rd|th|hb)?(?:\\s+(?:of|haribulan))?\\s+" + MONTH
            + "\\b\\.?(?:,?\\s+(20\\d\\d)\\b)?");
    private static final Pattern MONTH_DAY = Pattern.compile("\\b" + MONTH + "\\b\\.?\\s+(\\d{1,2})(?:st|nd|rd|th)?(?![\\p{N}\\p{L}]|[.,/-]\\p{N})"
            + "(?!\\s+(?:revisions?|semakan|employees?|pekerja))(?:,?\\s+(20\\d\\d)\\b)?");
    private static final String LIST_DAY = "\\d{1,2}(?:st|nd|rd|th|hb)?";
    /** The last step of a list needs a joining word; a comma alone only continues one ("9, 10 and 11"). */
    private static final String JOIN = "(?:\\s*&\\s*|\\s+(?:and then|and|or|dan|atau|vs\\.?|versus|plus)\\s+)(?:the\\s+)?";
    private static final String DAY_LIST = LIST_DAY + "(?:\\s*,\\s*" + LIST_DAY + ")*(?:\\s*,)?(?:" + JOIN + LIST_DAY
            + "(?:\\s*,\\s*" + LIST_DAY + ")*(?:\\s*,)?)*" + JOIN + LIST_DAY;
    private static final Pattern DAYS_THEN_MONTH = Pattern.compile(BEFORE + "(" + DAY_LIST + ")(\\s+(?:(?:of|haribulan)\\s+)?" + MONTH
            + "\\b\\.?(?:,?\\s+20\\d\\d\\b)?)");
    private static final Pattern MONTH_THEN_DAYS = Pattern.compile("\\b(" + MONTH + "\\b\\.?)\\s+(" + DAY_LIST + ")"
            + "(?![\\p{N}\\p{L}]|[.,/-]\\p{N})(?!\\s+(?:(?:of\\s+)?" + MONTH + "\\b|(?:revisions?|semakan|employees?|pekerja|workers?|staff|orang|people|payslips?|"
            + "minutes?|mins?|minit|days?|hari|hours?|jam|percent|ringgit)\\b))(,?\\s+20\\d\\d\\b)?");
    private static final Pattern ONE_DAY = Pattern.compile(LIST_DAY);
    /** Before a list of numbers: they are revisions, money, or belong to a month or a range already begun. */
    private static final Pattern HYPHEN_PAIR = Pattern.compile("(?<![\\p{L}\\p{N}.,/-])(\\d{1,2})-(\\d{1,2}(?=\\s+" + MONTH + "\\b))");
    private static final Pattern COMMA_PAIR = Pattern.compile("(?<![\\p{L}\\p{N}.,/-])(\\d{1,2}),(\\d{1,2}(?=\\s+" + MONTH + "\\b))");
    private static final Pattern LONE_DAY_AFTER = Pattern.compile("\\b(\\d{1,2}) " + MONTH + " (and|or|dan|atau) (\\d{1,2})(?=\\s*(?:['?.!]|$))");
    /** What can join two revision numbers. A comma is not one: it starts a list. */
    private static final String PAIRED = "\\s*(?:&|and|compared\\s+(?:with|to)|with(?:\\s+the)?|vs\\.?|versus|against|to|dan|dengan|berbanding|lawan)\\s*\\d+";
    /**
     * "Revision 2 with 1, 9 and 10 February": the comma or "and" after the revision numbers starts the days. One number is
     * enough after the singular "revision" ("revision 2, 9 and 10"); "revisions" and "semakan" need the pair, so that
     * "revisions 1, 2 and 10 February" keeps both revisions. A pair is taken whole, so "revision 2 and 10 February" is left.
     */
    private static final Pattern AFTER_REVISIONS = Pattern.compile("(\\b(?:(?:revision|rev|version|versi)\\.?\\s*#?\\s*\\d+(?:" + PAIRED
            + ")?+|(?:revisions|semakan)\\s*#?\\s*\\d+(?:" + PAIRED + ")))(?:\\s*,|\\s+(?:and|dan))(?=\\s*\\d)");
    private static final Pattern NOT_DAYS_BEFORE = Pattern.compile("(?:(?:\\b(?:revisions?|semakan|rev|version|versi)\\.?\\s*#?\\s*"
            + "(?:\\d+\\s*(?:,|&|and|compared\\s+(?:with|to)|with(?:\\s+the)?|vs\\.?|versus|against|to|dan|dengan|berbanding|hingga|lawan)\\s*)*)|\\b(?:rm|ringgit|between)\\s*|\\b" + MONTH
            + "\\.?\\s+)$");
    private static final Pattern AFTER_REVISION_WORD = Pattern.compile("(?:revisions?|semakan|rev|version|versi)\\.?\\s*#?\\s*$");
    private static final Pattern BEFORE_MAY_DATE = Pattern.compile("\\b(?:on|for|from|pada|tarikh|and|dan)\\s+$");
    /** A reply that is only a date in May, such as "9 May" or "May 9 and 10?": nothing else can be meant by "may" there. */
    private static final String MAY_DAYS = "(?:(?:" + DAY_LIST + "|" + LIST_DAY + ")(?:\\s+of)?\\s+may\\b\\.?|"
            + "may\\b\\.?\\s+(?:" + DAY_LIST + "|" + LIST_DAY + "))";
    private static final Pattern ONLY_A_MAY_DATE = Pattern.compile("\\s*(?:(?:and\\s+)?(?:what|how)\\s+about\\s+|and\\s+|"
            + "(?:dan\\s+)?bagaimana\\s+(?:pula\\s+)?(?:dengan\\s+)?|dan\\s+)?" + MAY_DAYS
            + "(?:" + JOIN + "(?:" + MAY_DAYS + "|" + LIST_DAY + "))*(?:,?\\s+20\\d\\d)?(?:\\s+(?:please|pls|lah))?\\s*[.?!',]*\\s*");
    /** "9 May and 10 May": the second is read because of its "and", so the first must be too, or it is dropped. */
    private static final Pattern DAY_MAY_TWICE = Pattern.compile("\\b(\\d{1,2}) may(\\s+(?:and|or|dan|atau)\\s+)(\\d{1,2}) may\\b");
    private static final Pattern MAY_DAY_TWICE = Pattern.compile("\\bmay (\\d{1,2})(\\s+(?:and|or|dan|atau)\\s+)may (\\d{1,2})\\b");
    private static final Pattern AFTER_A_NUMBER_AND = Pattern.compile("\\d\\s+(?:and|dan)\\s+$");
    private static final Pattern RANGE = Pattern.compile("(?<!revision )(?<!semakan )\\b\\d{1,2}(?:st|nd|rd|th|hb)?\\s*(?:-|–|to|hingga)\\s*qdate|"
            + "qdate\\s*(?:-|–|to|until|till|hingga|sampai)\\s*qdate|\\bbetween\\s+\\d{1,2}(?:st|nd|rd|th)?\\s+and\\s+qdate");
    private static final Pattern VAGUE = Pattern.compile("\\b(?:yesterday|today|that (?:day|date)|(?:the )?same (?:day|date)|"
            + "(?:last|on) (?:monday|tuesday|wednesday|thursday|friday|saturday|sunday)|semalam|hari ini|hari itu|hari tersebut|"
            + "(?:\\d{1,2}|two|three|four|five|six|seven|eight|nine|ten|few|couple of|several) days ago|"
            + "tarikh (?:itu|tersebut)|(?:the|on) \\d{1,2}(?:st|nd|rd|th)(?! (?:revision|version))|\\d{1,2}hb|"
            // "Hari Minggu" is Sunday, not a week.
            + "hari minggu (?:ini|ni|lepas|lalu|tadi|itu|depan|sebelumnya))\\b");
    private static final Pattern POINTS_BACK = Pattern.compile("\\b(?:that (?:day|date)|(?:the )?same (?:day|date)|hari itu|hari tersebut|"
            + "tarikh (?:itu|tersebut)|(?:the|on) \\d{1,2}(?:st|nd|rd|th)(?! (?:revision|version))|\\d{1,2}hb)\\b");
    private static final String COUNT = "(?:few|couple(?: of)?|several|number of|two|three|four|five|six|seven|eight|nine|ten|(?:\\d{1,2} or )?\\d{1,2})";
    /** A week or weekend named by its number. Rewritten first, so that "week 3 of January" is never read as 3 January. */
    private static final Pattern NUMBERED_WEEK = Pattern.compile("(?<!\\b(?:last|this|that|next|per|a|every|each|setiap|hari) )"
            + "\\b(week|minggu)\\s+(?:ke\\s?-?\\s?)?(?:[1-9]|[1-4]\\d|5[0-3]|one|two|three|four|five)\\b(?![/.,-]\\p{N})"
            + "(?!\\s+(?:hours?|days?|jam|hari)\\b)"
            // "Minggu 8 Februari" is Sunday the 8th.
            + "(?<!\\bminggu\\s{1,3}\\d{1,2}(?=\\s{1,3}(?:jan|feb|mac|mar|apr|mei|may|jun|jul|ogos|aug|sep|okt|oct|nov|dis|dec)))");
    /**
     * Weeks, a weekend or several days, with or without a date. "Weekly", "per week", a weekend in general ("the weekend rate")
     * and "hari Minggu" (Sunday) are not one.
     */
    private static final Pattern WEEK = Pattern.compile(
            "\\b(?:last|this|these|past|previous|prior|next|coming|following|preceding|current|that|same|other|recent|first|second|third|fourth|final|"
            + "1st|2nd|3rd|4th)(?:\\s+" + COUNT + ")?(?:\\s+(?:full|working|work|pay))?\\s+weeks?\\b(?!-end)|"
            + "\\b(?:" + COUNT + "\\s+)weeks? ago\\b|\\b(?:the )?(?:whole|entire) week\\b|\\ball week\\b|\\bfortnight\\b|"
            + "\\b(?:last|this|past|previous|prior|next|coming|preceding|that|first|second|third|fourth|final)\\s+week[- ]?ends?\\b|"
            + "\\bover the week[- ]?end\\b|\\bweek[- ]?end (?:before last|of|before|after)\\b|\\bweek[- ]?ends? ago\\b|"
            + "\\b(?:last|past|previous|prior|recent|next|coming|preceding)(?:\\s+" + COUNT + ")?(?:\\s+(?:working|work))?\\s+days\\b|"
            + "\\b(?:these|those)\\s+" + COUNT + "(?:\\s+(?:working|work))?\\s+days\\b|"
            + "\\b(?:few|couple of|several) days\\b(?! ago| of\\b)|"
            + "\\b(?:beberapa|dua|tiga|empat|lima|enam|tujuh|lapan|sembilan|sepuluh|\\d{1,2})\\s+hari(?:\\s+yang)?\\s+(?:lepas|lalu|sudah|ini|ni|terakhir|"
            + "kebelakangan|sebelum ini)\\b|\\bbeberapa hari (?:sebelum|selepas)\\b|"
            + "\\bthe week (?:before last|before|after)\\b|\\bweek before last\\b|\\bweeks? ago\\b|\\bthe week's\\b|"
            + "\\bthe week (?:of|starting|beginning|commencing|ending|ended)\\b|"
            + "(?<!hari )(?<!setiap )\\bminggu(?:\\s+(?:yang|yg))?(?:\\s+baru)?\\s+(?:sudah|lepas|lalu|ini|ni|tadi|itu|tersebut|depan|hadapan|sebelum|sebelumnya|selepasnya|"
            + "berikutnya|seterusnya|semasa|pertama|kedua|ketiga|keempat|terakhir|ke-?\\s?\\d{1,2}|bermula|berakhir)\\b|"
            + "\\bseminggu(?:\\s+yang)?\\s+(?:lepas|lalu|sebelum|sebelumnya)\\b|"
            // A loose period names no day either. "The most recently saved revision" describes a revision, not a period.
            + "(?<!most )(?<!joined )\\b(?:recently|lately)\\b(?! (?:saved|approved|submitted|reopened|updated|added|joined|hired))|\\bthe other day\\b|"
            + "\\b(?:baru[- ]baru|akhir[- ]akhir) (?:ini|ni)\\b|\\bkebelakangan(?: (?:ini|ni))?\\b|"
            + "\\btempoh hari\\b(?! (?:bekerja|kerja|cuti|yang))");
    /**
     * "On the weekend" and "hujung minggu" mean the last one when something is asked about what happened, but any one when
     * the question is about a rule or a rate.
     */
    private static final Pattern WEEKEND = Pattern.compile("\\b(?:on|at|during|for) the week[- ]?end\\b|\\bhujung minggu\\b");
    private static final Pattern RULE = Pattern.compile("\\b(?:rates?|rules?|polic(?:y|ies)|multiplier|entitled|entitlement|paid (?:more|extra)|calculat(?:e|es|ed|ion)|how much is|(?:do|does) (?:we|you|they|the company) pay|berapa bayaran|is (?:[a-z]+ ){0,4}double|"
            + "dikira|kira|mengira|pengiraan|"
            + "(?:is|are) (?:[a-z]+ ){0,3}paid|kadar|peraturan|polisi|dasar|dibayar)\\b");
    private static final Pattern HAPPENED = Pattern.compile("\\b(?:was|were|did|had|lepas|lalu|tadi|sudah)\\b");
    /** A date that says which week is meant, not which day: "week ending 14 January", "minggu bermula 12 Januari". */
    private static final Pattern WEEK_OF_DATE = Pattern.compile(
            "\\b(?:few|couple of|several|two|three|\\d{1,2}) days\\s+(?:before|after|until|up to|ending)(?:\\s+on)?(?:\\s+the)?\\s*qdate|"
            + "\\bbeberapa hari\\s+(?:sebelum|selepas)(?:\\s+pada)?\\s*qdate|"
            + "\\bweek(?:[- ]?end)?\\s+(?:of|starting|beginning|commencing|ending|ended|before|after)(?:\\s+on)?(?:\\s+the)?"
            + "(?:\\s+(?:mon|tues|wednes|thurs|fri|satur|sun)day,?)?(?:\\s+\\d{1,2}(?:st|nd|rd|th)?\\s*(?:-|–|to))?\\s*qdate|"
            + "(?<!hari )\\bminggu(?:\\s+yang)?\\s+(?:bermula|berakhir|mulai|sebelum|selepas)(?:\\s+pada)?\\s*qdate");
    /** "The first week of January": the month says which week, so it must not be read as a month to compare with. */
    private static final Pattern WEEK_OF_MONTH = Pattern.compile("(" + WEEK.pattern() + ")(?:\\s+(?:of|in|dalam|pada|bulan))*\\s+"
            + MONTH + "\\b(?:\\s+20\\d\\d\\b)?");
    /** Stands for a date that does not exist. */
    private static final LocalDate NONE = LocalDate.MIN;

    /** Words that can surround a week in a follow-up without giving it another subject. */
    private static final Set<String> FOLLOW_UP = Set.of(("a about again also and are at did do does during for from hours how i in is it just "
            + "many me much of ok okay on over please same show so that the then these this those too was were what why work worked "
            + "working explain qdate s happened instead only ada sahaja saja apa atau banyak bagaimana bekerja berapa dalam dan dengan hujung itu ini jam jelaskan juga kenapa "
            + "kerja lagi lah macam mana mengapa pada paparkan pula pulak pun semasa sepanjang sila terangkan tolong tunjuk tunjukkan "
            + "untuk yang").split(" "));
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");

    /** A week question with no other subject ("And last week?"): only a conversation can say what it is about. */
    boolean onlyAWeek() {
        String rest = WEEKEND.matcher(WEEK.matcher(text).replaceAll(" ")).replaceAll(" ");
        return week && WORD.matcher(rest).results().allMatch(m -> FOLLOW_UP.contains(m.group()));
    }

    static ReviewDates find(String lower, int year) {
        var days = new LinkedHashSet<LocalDate>();
        boolean[] invalid = {false};
        boolean onlyMay = ONLY_A_MAY_DATE.matcher(lower).matches();
        String numbered = NUMBERED_WEEK.matcher(lower).replaceAll(m -> m.group(1).equals("week") ? "that week" : "minggu itu");
        String text = replace(spellOut(AFTER_REVISIONS.matcher(joined(MAY_DAY_TWICE.matcher(DAY_MAY_TWICE.matcher(numbered).replaceAll("$1th may$2$3th may")).replaceAll("$1th may$2$3th may"))).replaceAll("$1 ;"), onlyMay), ISO, (before, m) -> day(m.group(1), m.group(2), m.group(3), year), days, invalid);
        text = replace(text, NUMERIC, (before, m) -> day(m.group(4), m.group(3), m.group(1), year), days, invalid);
        text = replace(text, SHORT, (before, m) -> day(null, m.group(2), m.group(1), year), days, invalid);
        text = replace(text, DAY_MONTH, (before, m) -> {
            if (AFTER_REVISION_WORD.matcher(before).find()) return null;
            // "2 may differ" is not a date.
            if (!onlyMay && m.group(3).equals("may") && m.group(2) == null && m.group(4) == null
                    && (!BEFORE_MAY_DATE.matcher(before).find() || AFTER_A_NUMBER_AND.matcher(before).find())) return null;
            return day(m.group(4), String.valueOf(monthNumber(m.group(3))), m.group(1), year);
        }, days, invalid);
        text = replace(text, MONTH_DAY, (before, m) -> {
            if (!onlyMay && m.group(1).equals("may") && !BEFORE_MAY_DATE.matcher(before).find()) return null;
            return day(m.group(3), String.valueOf(monthNumber(m.group(1))), m.group(2), year);
        }, days, invalid);
        boolean weekOfDate = WEEK_OF_DATE.matcher(text).find();
        text = WEEK_OF_MONTH.matcher(text).replaceAll("$1");
        boolean range = weekOfDate || RANGE.matcher(text).find();
        boolean vague = VAGUE.matcher(text).find();
        return new ReviewDates(text, List.copyOf(new ArrayList<>(days)), invalid[0], vague, range, POINTS_BACK.matcher(text).find(),
                weekOfDate || WEEK.matcher(text).find() || aWeekend(text));
    }

    private static boolean aWeekend(String text) {
        return WEEKEND.matcher(text).find() && (!RULE.matcher(text).find() || HAPPENED.matcher(text).find());
    }

    /** "9-10 February" is a range; "9,10 February" and "9 February and 10" are two days of one month. */
    private static String joined(String text) {
        return LONE_DAY_AFTER.matcher(COMMA_PAIR.matcher(HYPHEN_PAIR.matcher(text).replaceAll("$1 to $2")).replaceAll("$1 and $2"))
                .replaceAll("$1 $2 $3 $4 $2");
    }

    /** Gives each day of "9 and 10 February" or "February 9 and 10" its own month and year, so that none is dropped. */
    private static String spellOut(String text, boolean onlyMay) {
        String dayFirst = spellOut(text, DAYS_THEN_MONTH, m -> {
            // "1 and 2 may differ" is not a list of dates.
            boolean may = m.group(2).strip().equals("may");
            if (may && !BEFORE_MAY_DATE.matcher(text.substring(0, m.start())).find()
                    && !text.substring(m.end()).matches("(?s)\\s*(?:['?.!,].*)?")) return null;
            // "th" marks each day of May as a date, not the word "may".
            return ONE_DAY.matcher(m.group(1)).replaceAll(d -> (may ? d.group().replaceAll("\\D", "") + "th" : d.group()) + m.group(2));
        });
        return spellOut(dayFirst, MONTH_THEN_DAYS, m -> {
            if (!onlyMay && m.group(2).equals("may") && !BEFORE_MAY_DATE.matcher(dayFirst.substring(0, m.start())).find()) return null;
            String year = m.group(5) == null ? "" : m.group(5);
            return ONE_DAY.matcher(m.group(3)).replaceAll(d -> m.group(1) + " " + d.group() + year);
        });
    }

    /** Replaces each list that is one of days; {@code days} returns null for one that is not. */
    private static String spellOut(String text, Pattern list, Function<Matcher, String> days) {
        Matcher m = list.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            if (NOT_DAYS_BEFORE.matcher(text.substring(0, m.start())).find()) continue;
            String spelled = days.apply(m);
            if (spelled != null) m.appendReplacement(out, Matcher.quoteReplacement(spelled));
        }
        m.appendTail(out);
        return out.toString();
    }

    private interface Reader {
        /** A date, {@link #NONE} for one that does not exist, or null when the match is not a date after all. */
        LocalDate read(String before, Matcher match);
    }

    private static LocalDate day(String y, String month, String dayOfMonth, int year) {
        try {
            return LocalDate.of(y == null ? year : Integer.parseInt(y), Integer.parseInt(month), Integer.parseInt(dayOfMonth));
        } catch (DateTimeException e) {
            return NONE;
        }
    }

    private static String replace(String text, Pattern pattern, Reader reader, Set<LocalDate> days, boolean[] invalid) {
        Matcher m = pattern.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            LocalDate d = reader.read(text.substring(0, m.start()), m);
            if (d == null) continue;
            if (d.equals(NONE)) invalid[0] = true;
            else days.add(d);
            m.appendReplacement(out, " qdate ");
        }
        m.appendTail(out);
        return out.toString();
    }

    private static int monthNumber(String word) {
        return switch (word.substring(0, 3)) {
            case "jan" -> 1;
            case "feb" -> 2;
            case "mar", "mac" -> 3;
            case "apr" -> 4;
            case "may", "mei" -> 5;
            case "jun" -> 6;
            case "jul" -> 7;
            case "aug", "ogo" -> 8;
            case "sep" -> 9;
            case "oct", "okt" -> 10;
            case "nov" -> 11;
            default -> 12;
        };
    }
}
