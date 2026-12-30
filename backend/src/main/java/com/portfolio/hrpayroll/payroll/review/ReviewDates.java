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
 * @param week    one week or several ("last week", "minggu lepas"), which the review cannot check at once. A date in the same
 *                question is still that day ("last week, I mean 10 February"), unless the date only says which week ("the week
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
    private static final Pattern AFTER_REVISION_WORD = Pattern.compile("(?:revisions?|semakan|rev|version|versi)\\.?\\s*#?\\s*$");
    private static final Pattern BEFORE_MAY_DATE = Pattern.compile("\\b(?:on|for|from|pada|tarikh|and|dan)\\s+$");
    private static final Pattern RANGE = Pattern.compile("(?<!revision )(?<!semakan )\\b\\d{1,2}(?:st|nd|rd|th|hb)?\\s*(?:-|–|to|hingga)\\s*qdate|"
            + "qdate\\s*(?:-|–|to|until|till|hingga|sampai)\\s*qdate|\\bbetween\\s+\\d{1,2}(?:st|nd|rd|th)?\\s+and\\s+qdate");
    private static final Pattern VAGUE = Pattern.compile("\\b(?:yesterday|today|that (?:day|date)|(?:the )?same (?:day|date)|"
            + "(?:last|on) (?:monday|tuesday|wednesday|thursday|friday|saturday|sunday)|semalam|hari ini|hari itu|hari tersebut|"
            + "tarikh (?:itu|tersebut)|(?:the|on) \\d{1,2}(?:st|nd|rd|th)(?! (?:revision|version))|\\d{1,2}hb|"
            // "Hari Minggu" is Sunday, not a week.
            + "hari minggu (?:ini|ni|lepas|lalu|tadi|itu|depan|sebelumnya))\\b");
    private static final Pattern POINTS_BACK = Pattern.compile("\\b(?:that (?:day|date)|(?:the )?same (?:day|date)|hari itu|hari tersebut|"
            + "tarikh (?:itu|tersebut)|(?:the|on) \\d{1,2}(?:st|nd|rd|th)(?! (?:revision|version))|\\d{1,2}hb)\\b");
    /** A week or weeks, with or without a date. "Weekly", "per week" and "weekend" are not one, nor is "hari Minggu" (Sunday). */
    private static final Pattern WEEK = Pattern.compile(
            "\\b(?:last|this|these|past|previous|prior|next|coming|following|preceding|current|that|same|first|second|third|fourth|final|"
            + "1st|2nd|3rd|4th)(?:\\s+(?:few|couple of|two|three|four|\\d{1,2}))?(?:\\s+(?:working|work|pay))?\\s+weeks?\\b(?!-end)|"
            + "\\bthe week (?:before|after)\\b|\\bweek before last\\b|\\bweeks? ago\\b|\\bthe week's\\b|"
            + "\\bthe week (?:of|starting|beginning|commencing|ending|ended)\\b|"
            + "(?<!hari )\\bminggu(?:\\s+yang)?\\s+(?:lepas|lalu|ini|ni|tadi|itu|tersebut|depan|hadapan|sebelum|sebelumnya|selepasnya|"
            + "berikutnya|seterusnya|semasa|pertama|kedua|ketiga|keempat|terakhir|ke-?\\s?\\d{1,2}|bermula|berakhir)\\b|"
            + "\\bseminggu(?:\\s+yang)?\\s+(?:lepas|lalu|sebelum|sebelumnya)\\b");
    /** A date that says which week is meant, not which day: "week ending 14 January", "minggu bermula 12 Januari". */
    private static final Pattern WEEK_OF_DATE = Pattern.compile(
            "\\bweek\\s+(?:of|starting|beginning|commencing|ending|ended|before|after)(?:\\s+on)?(?:\\s+the)?"
            + "(?:\\s+(?:mon|tues|wednes|thurs|fri|satur|sun)day,?)?(?:\\s+\\d{1,2}(?:st|nd|rd|th)?\\s*(?:-|–|to))?\\s*qdate|"
            + "(?<!hari )\\bminggu(?:\\s+yang)?\\s+(?:bermula|berakhir|mulai|sebelum|selepas)(?:\\s+pada)?\\s*qdate");
    /** "The first week of January": the month says which week, so it must not be read as a month to compare with. */
    private static final Pattern WEEK_OF_MONTH = Pattern.compile("(" + WEEK.pattern() + ")(?:\\s+(?:of|in|dalam|pada|bulan))*\\s+"
            + MONTH + "\\b(?:\\s+20\\d\\d\\b)?");
    /** Stands for a date that does not exist. */
    private static final LocalDate NONE = LocalDate.MIN;

    static ReviewDates find(String lower, int year) {
        var days = new LinkedHashSet<LocalDate>();
        boolean[] invalid = {false};
        String text = replace(lower, ISO, (before, m) -> day(m.group(1), m.group(2), m.group(3), year), days, invalid);
        text = replace(text, NUMERIC, (before, m) -> day(m.group(4), m.group(3), m.group(1), year), days, invalid);
        text = replace(text, SHORT, (before, m) -> day(null, m.group(2), m.group(1), year), days, invalid);
        text = replace(text, DAY_MONTH, (before, m) -> {
            if (AFTER_REVISION_WORD.matcher(before).find()) return null;
            // "2 may differ" is not a date.
            if (m.group(3).equals("may") && m.group(2) == null && m.group(4) == null && !BEFORE_MAY_DATE.matcher(before).find()) return null;
            return day(m.group(4), String.valueOf(monthNumber(m.group(3))), m.group(1), year);
        }, days, invalid);
        text = replace(text, MONTH_DAY, (before, m) -> {
            if (m.group(1).equals("may") && !BEFORE_MAY_DATE.matcher(before).find()) return null;
            return day(m.group(3), String.valueOf(monthNumber(m.group(1))), m.group(2), year);
        }, days, invalid);
        boolean weekOfDate = WEEK_OF_DATE.matcher(text).find();
        text = WEEK_OF_MONTH.matcher(text).replaceAll("$1");
        boolean range = weekOfDate || RANGE.matcher(text).find();
        boolean vague = VAGUE.matcher(text).find();
        return new ReviewDates(text, List.copyOf(new ArrayList<>(days)), invalid[0], vague, range, POINTS_BACK.matcher(text).find(),
                weekOfDate || WEEK.matcher(text).find());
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
