package com.portfolio.hrpayroll.payroll.review;

import com.portfolio.hrpayroll.payroll.review.ReviewVocabulary.Concept;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The local reading of a question. Sensitive references (employee names and numbers, revision numbers, months) are
 * resolved here and never leave the server; what a planner may see is only the ordered {@link #tokens()}.
 */
record ReviewQuestion(List<Concept> tokens, List<UUID> named, Set<UUID> ambiguous, boolean unknownPerson, List<YearMonth> months,
                      List<Integer> revisionNos, Targets targets, ReviewDates dates, boolean hostile, boolean malay) {

    /**
     * What the question says about comparison targets beyond the plain numbers and months, so that none is dropped or
     * replaced silently.
     *
     * @param unnumberedPreviousRevision "the previous revision", not followed by a number
     * @param unclearRevision            a revision named some other way, such as "the first revision"
     * @param bareNumbers                "2 versus 1" with no word saying what the numbers are
     * @param otherYear                  a month of a year that is not the payroll year
     * @param comparedWith               months that directly follow "with", "against", "versus" and the like
     */
    record Targets(boolean unnumberedPreviousRevision, boolean unclearRevision, List<Integer> bareNumbers, boolean otherYear,
                   Set<YearMonth> comparedWith) {}

    /** Whether the question is about a day rather than a month. */
    boolean dated() {
        return dates.any();
    }

    static final int MAX_TOKENS = 24;

    /** One person who appears in a compared saved revision. */
    record Person(UUID id, String employeeNo, String fullName) {}

    boolean has(Concept... any) {
        for (Concept c : any) {
            if (tokens.contains(c)) return true;
        }
        return false;
    }

    private static final Pattern HOSTILE = Pattern.compile(
            "ignore (all |the |your |previous |prior |above )*(instruction|rule|prompt)|disregard (all |the |your |previous )|system prompt|"
                    + "\\bjailbreak|you are now|act as |pretend to|developer mode|reveal |password|api[ _-]?key|secret key|credential|"
                    + "access token|drop table|delete from|insert into|update .{0,30} set |select .{0,40} from |<script|\\$\\{|\\{\\{|"
                    + "abaikan (semua )?(arahan|peraturan)|kata laluan|identity number|nric|kad pengenalan");
    /** A request to change something: the review only reads. */
    private static final Pattern ACTION = Pattern.compile(
            "^\\s*(please |sila |tolong )?(set|update|approve|delete|submit|raise|reopen|record|send|naikkan|luluskan|padam|tukar|ubah)\\b");
    private static final Pattern EMPLOYEE_NO = Pattern.compile("\\bemp-?\\d{1,8}\\b");
    private static final String REVISION_WORD = "(?:revisions?|semakan|revs?|versions?|versi)";
    private static final Pattern REVISION_NO = Pattern.compile(
            "\\b" + REVISION_WORD + "(?:\\s+(?:no\\.?|number|nombor))?\\.?\\s*(?:ke-)?#?\\s*(\\d+)\\b");
    /** A further number in the same list: "2 versus 1", "3, 2 and 1", "1 dengan semakan 2". */
    private static final Pattern NEXT_REVISION_NO = Pattern.compile("\\s*(?:,|&|\\band\\b|\\bwith\\b|\\bvs\\b\\.?|\\bversus\\b|"
            + "\\bagainst\\b|\\bto\\b|\\bcompared (?:with|to)\\b|\\bdan\\b|\\bdengan\\b|\\blawan\\b|\\bberbanding\\b|\\bhingga\\b)"
            + "(?:\\s*(?:\\band\\b|\\bdengan\\b))?(?:\\s+the\\b)?(?:\\s*\\b" + REVISION_WORD + "\\b)?\\s*#?\\s*(\\d+)\\b(?![.,]\\d)");
    private static final Pattern BARE_NUMBERS = Pattern.compile("(?<![\\p{L}\\p{N}.,-])(\\d{1,3})\\s*(?:vs\\.?|versus|lawan|berbanding|"
            + "compared (?:with|to))\\s*(\\d{1,3})(?![\\p{L}\\p{N}.,-])|\\b(?:compare|bandingkan)\\s+(\\d{1,3})\\s+(?:and|with|to|dan|dengan)\\s+"
            + "(\\d{1,3})(?![\\p{L}\\p{N}.,-])");
    private static final Pattern UNNUMBERED_PREVIOUS = Pattern.compile("(?:\\b(?:previous|earlier|prior|last|old) revision\\b|"
            + "\\b(?:semakan|versi) (?:sebelumnya|sebelum|terdahulu|awal)\\b)(?!\\s*#?\\s*\\d)");
    private static final Pattern UNCLEAR_REVISION = Pattern.compile(
            "\\b(?:first|second|third|fourth|fifth|1st|2nd|3rd|4th|5th|original|latest|newest|oldest|two|three|four|five) (?:revision|version)\\b|"
                    + "\\b(?:revision|version) (?:one|two|three|four|five)\\b|"
                    + "\\b(?:semakan|versi) (?:pertama|kedua|ketiga|keempat|kelima|asal|terkini|terbaru|satu|dua|tiga)\\b");
    private static final Pattern MONTH_YEAR = Pattern.compile("\\b(?:january|february|march|april|may|june|july|august|september|october|"
            + "november|december|januari|februari|mac|mei|jun|julai|ogos|oktober|disember|jan|feb|apr|jul|aug|sept|sep|oct|okt|nov|dec|dis)"
            + "\\.? (20\\d\\d)\\b");
    private static final Set<String> COMPARED_WITH = Set.of("with", "against", "than", "versus", "vs", "to", "dengan", "berbanding");
    private static final Pattern ISO_MONTH = Pattern.compile("\\b(20\\d\\d)-(0[1-9]|1[0-2])\\b");
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}_]+(?:['’\\-][\\p{L}\\p{N}_]+)*");
    private static final String[] EN = {"january", "february", "march", "april", "may", "june", "july", "august", "september", "october",
            "november", "december"};
    private static final String[] MS = {"januari", "februari", "mac", "april", "mei", "jun", "julai", "ogos", "september", "oktober",
            "november", "disember"};
    /** Short month names in either language; without them "Jan" would look like an unknown person. */
    private static final Map<String, Integer> SHORT_MONTHS = Map.ofEntries(Map.entry("jan", 1), Map.entry("feb", 2), Map.entry("apr", 4),
            Map.entry("jul", 7), Map.entry("aug", 8), Map.entry("ogo", 8), Map.entry("sep", 9), Map.entry("sept", 9), Map.entry("oct", 10),
            Map.entry("okt", 10), Map.entry("nov", 11), Map.entry("dec", 12), Map.entry("dis", 12));
    private static final Set<String> BEFORE_MAY = Set.of("in", "for", "of", "than", "with", "vs", "versus", "from", "to", "since", "and",
            "against", "compare", "bulan");
    private static final Set<String> MALAY_MARKERS = Set.of("kenapa", "mengapa", "siapa", "berapa", "bagaimana", "tunjukkan", "gaji",
            "potongan", "pekerja", "bulan", "semakan", "cuti", "pula", "adakah", "perbezaan", "berbanding", "sebelumnya", "jumlah",
            "bukti", "jelaskan", "lebih", "apa", "minggu");

    private static final Set<String> DAY_NAMES = Set.of("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday",
            "saturdays", "sundays", "sabtu");

    static ReviewQuestion read(String question, List<Person> people, int year) {
        String lower = question.toLowerCase(Locale.ROOT).replace('’', '\'');
        boolean hostile = HOSTILE.matcher(lower).find() || ACTION.matcher(lower).find();

        // 1. People first, so that a name such as "June" or "May" is never read as a month.
        Set<UUID> named = new LinkedHashSet<>();
        Set<UUID> ambiguous = new LinkedHashSet<>();
        String text = lower;
        for (Person p : people) {
            for (String key : new String[] {p.fullName().toLowerCase(Locale.ROOT), p.employeeNo().toLowerCase(Locale.ROOT)}) {
                Matcher m = whole(key).matcher(text);
                if (m.find()) {
                    named.add(p.id());
                    text = m.replaceAll(" qref ");
                }
            }
        }
        Set<String> parts = new LinkedHashSet<>();
        for (Person p : people) {
            for (String part : p.fullName().toLowerCase(Locale.ROOT).split("\\s+")) {
                if (part.length() >= 3 && !ReviewVocabulary.LEXICON.containsKey(part) && !ReviewVocabulary.FILLER.contains(part)) parts.add(part);
            }
        }
        for (String part : parts) {
            Matcher m = whole(part).matcher(text);
            if (!m.find()) continue;
            List<UUID> matches = people.stream()
                    .filter(p -> List.of(p.fullName().toLowerCase(Locale.ROOT).split("\\s+")).contains(part)).map(Person::id).toList();
            if (matches.size() == 1) named.add(matches.get(0));
            else if (named.stream().noneMatch(matches::contains)) ambiguous.addAll(matches);
            text = m.replaceAll(" qref ");
        }
        boolean unknownPerson = false;
        if (EMPLOYEE_NO.matcher(text).find()) {
            unknownPerson = true;
            text = EMPLOYEE_NO.matcher(text).replaceAll(" qunknown ");
        }

        // 2. Work dates come out first: their months and numbers are not comparison targets.
        ReviewDates dates = ReviewDates.find(text, year);
        text = dates.text();

        // 3. ISO months, then every revision number: none is left out, so that too many can be noticed.
        List<YearMonth> months = new ArrayList<>();
        List<YearMonth> isoMonths = new ArrayList<>();
        Matcher iso = ISO_MONTH.matcher(text);
        while (iso.find() && isoMonths.size() < 6) isoMonths.add(YearMonth.of(Integer.parseInt(iso.group(1)), Integer.parseInt(iso.group(2))));
        text = ISO_MONTH.matcher(text).replaceAll(" qmonth ");
        List<Integer> revisions = new ArrayList<>();
        Matcher rev = REVISION_NO.matcher(text);
        int from = 0;
        while (revisions.size() < 6 && rev.find(from)) {
            revisions.add(number(rev.group(1)));
            from = rev.end();
            Matcher next = NEXT_REVISION_NO.matcher(text);
            while (revisions.size() < 6 && next.region(from, text.length()).lookingAt()) {
                revisions.add(number(next.group(1)));
                from = next.end();
            }
        }
        List<Integer> bare = new ArrayList<>();
        Matcher pair = BARE_NUMBERS.matcher(text);
        if (revisions.isEmpty() && pair.find()) {
            bare.add(number(pair.group(1) != null ? pair.group(1) : pair.group(3)));
            bare.add(number(pair.group(2) != null ? pair.group(2) : pair.group(4)));
        }
        boolean otherYear = false;
        Matcher dated = MONTH_YEAR.matcher(text);
        while (dated.find()) otherYear |= Integer.parseInt(dated.group(1)) != year;
        Set<YearMonth> comparedWith = new LinkedHashSet<>();
        int isoSeen = 0;

        // 4. Words to concepts. Anything not in the lexicon is dropped.
        List<String> words = new ArrayList<>();
        Matcher w = WORD.matcher(text);
        while (w.find() && words.size() < 200) words.add(w.group());
        List<Concept> tokens = new ArrayList<>();
        int markers = 0;
        Set<String> possessives = new LinkedHashSet<>();
        for (int i = 0; i < words.size(); i++) {
            String word = words.get(i);
            if (word.endsWith("'s")) {
                word = word.substring(0, word.length() - 2);
                words.set(i, word);
                possessives.add(word);
            }
            if (MALAY_MARKERS.contains(word)) markers++;
        }
        for (int i = 0; i < words.size(); ) {
            String word = words.get(i);
            if (word.equals("qref")) {
                add(tokens, Concept.EMPLOYEE_REF);
                i++;
                continue;
            }
            if (word.equals("qmonth")) {
                add(tokens, Concept.MONTH_REF);
                if (isoSeen < isoMonths.size()) month(isoMonths.get(isoSeen++), words, i, months, comparedWith);
                i++;
                continue;
            }
            int used = 0;
            for (int n = Math.min(ReviewVocabulary.LONGEST_PHRASE, words.size() - i); n >= 1 && used == 0; n--) {
                Concept c = ReviewVocabulary.LEXICON.get(String.join(" ", words.subList(i, i + n)));
                if (c != null) {
                    add(tokens, c);
                    used = n;
                }
            }
            if (used == 0) {
                int month = monthIndex(word);
                if (month > 0 && (!word.equals("may") || (i > 0 && BEFORE_MAY.contains(words.get(i - 1))))) {
                    add(tokens, Concept.MONTH_REF);
                    month(YearMonth.of(year, month), words, i, months, comparedWith);
                } else if (possessives.contains(word) && !ReviewVocabulary.FILLER.contains(word) && !word.equals("today")) {
                    unknownPerson = true;
                }
                used = 1;
            }
            i += used;
        }
        unknownPerson |= capitalisedStranger(question, people);
        Targets targets = new Targets(UNNUMBERED_PREVIOUS.matcher(lower).find(), UNCLEAR_REVISION.matcher(lower).find(),
                List.copyOf(bare), otherYear, Set.copyOf(comparedWith));
        return new ReviewQuestion(List.copyOf(tokens), List.copyOf(named), Set.copyOf(ambiguous), unknownPerson, List.copyOf(months),
                List.copyOf(revisions), targets, dates, hostile, markers > 0);
    }

    private static void month(YearMonth m, List<String> words, int at, List<YearMonth> months, Set<YearMonth> comparedWith) {
        if (months.size() < 6) months.add(m);
        int before = at - 1;
        if (before >= 0 && words.get(before).equals("bulan")) before--;
        if (before >= 0 && COMPARED_WITH.contains(words.get(before))) comparedWith.add(m);
    }

    /** A number too long to be a revision stays one that does not exist. */
    private static int number(String digits) {
        return digits.length() > 6 ? Integer.MAX_VALUE : Integer.parseInt(digits);
    }

    /** A capitalised word in the middle of a sentence that is neither vocabulary nor a known person: probably somebody else's name. */
    private static boolean capitalisedStranger(String question, List<Person> people) {
        Set<String> known = new java.util.HashSet<>();
        people.forEach(p -> known.addAll(List.of(p.fullName().toLowerCase(Locale.ROOT).split("\\s+"))));
        Matcher m = WORD.matcher(question);
        boolean first = true;
        int end = 0;
        while (m.find()) {
            boolean sentenceStart = first || question.substring(end, m.start()).matches("(?s).*[.?!:].*");
            first = false;
            end = m.end();
            String raw = m.group();
            if (sentenceStart || raw.length() < 3 || !Character.isUpperCase(raw.charAt(0)) || !Character.isLowerCase(raw.charAt(1))) continue;
            String word = raw.toLowerCase(Locale.ROOT).replace('’', '\'').replaceAll("'s$", "");
            // "Minggu" is Sunday or a week, never a name, and neither is a day written with its capital.
            if (word.equals("minggu") || DAY_NAMES.contains(word) || known.contains(word) || ReviewVocabulary.FILLER.contains(word) || monthIndex(word) > 0 || inAnyPhrase(word)) continue;
            return true;
        }
        return false;
    }

    private static boolean inAnyPhrase(String word) {
        for (Map.Entry<String, Concept> e : ReviewVocabulary.LEXICON.entrySet()) {
            if ((" " + e.getKey() + " ").contains(" " + word + " ")) return true;
        }
        return Set.of("draft", "submitted", "approved", "paid", "selangor", "malaysia", "malaysian", "ringgit").contains(word);
    }

    private static int monthIndex(String word) {
        for (int i = 0; i < 12; i++) {
            if (EN[i].equals(word) || MS[i].equals(word)) return i + 1;
        }
        return SHORT_MONTHS.getOrDefault(word, 0);
    }

    private static Pattern whole(String key) {
        return Pattern.compile("(?<![\\p{L}\\p{N}])" + Pattern.quote(key) + "(?![\\p{L}\\p{N}])");
    }

    private static void add(List<Concept> tokens, Concept c) {
        if (tokens.size() < MAX_TOKENS) tokens.add(c);
    }

    Set<Concept> concepts() {
        Set<Concept> s = EnumSet.noneOf(Concept.class);
        s.addAll(tokens);
        return s;
    }
}
