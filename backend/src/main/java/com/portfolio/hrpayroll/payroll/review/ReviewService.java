package com.portfolio.hrpayroll.payroll.review;

import com.portfolio.hrpayroll.common.ApiExceptions.NotFoundException;
import com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException;
import com.portfolio.hrpayroll.payroll.PayrollSettingsService;
import com.portfolio.hrpayroll.payroll.review.ReviewAnalysis.Delta;
import com.portfolio.hrpayroll.payroll.review.ReviewData.Employee;
import com.portfolio.hrpayroll.payroll.review.ReviewData.Revision;
import com.portfolio.hrpayroll.payroll.review.ReviewData.Run;
import com.portfolio.hrpayroll.payroll.review.ReviewData.Side;
import com.portfolio.hrpayroll.payroll.review.ReviewQuestion.Person;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.Choice;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.Clarification;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.CompareRequest;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.Comparison;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.Focus;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.FollowUp;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.ReviewAnswer;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.ReviewMemory;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.ReviewOptions;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.ReviewRequest;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.ReviewSide;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.Suggestions;
import com.portfolio.hrpayroll.payroll.review.ReviewVocabulary.Check;
import com.portfolio.hrpayroll.payroll.review.ReviewVocabulary.Concept;
import com.portfolio.hrpayroll.payroll.review.ReviewVocabulary.Intent;
import com.portfolio.hrpayroll.payroll.review.ReviewVocabulary.NextStep;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * Question to answer: read locally, resolve and authorize the records on the server, optionally let a planner choose among
 * fixed checks, then compute from the saved revisions. No method here writes anything, and no database transaction is open
 * while a planner is called (each read is its own short read-only one; revisions are immutable).
 */
@Service
class ReviewService {
    static final int MAX_QUESTION = 500;
    private static final int YEAR = PayrollSettingsService.PAYROLL_YEAR;
    static final String MODE_AI = "AI-assisted planning — a model chose which checks to list first. Follow-up questions are its suggestions, then the "
            + "application's built-in ones, without repeats. The model received only coded topic words, no names, amounts or question text. "
            + "The server computed every figure and wrote every word.";
    static final String MODE_AI_READ = "AI-assisted planning — the wording was ambiguous to the built-in rules, so a model chose how to read it and "
            + "which checks to list first. It received only coded topic words. The server computed every figure and wrote every word.";
    static final String MODE_AI_UNCLEAR = "AI-assisted planning — the wording was ambiguous to the built-in rules and a model judged it unclear, "
            + "so you are asked what you meant. It received only coded topic words.";
    static final String MODE_OFFLINE = "No AI model was used. Built-in rules chose the checks; the server computed every figure and wrote every word.";
    static final String MODE_FALLBACK = "No AI model output was used: AI planning was unavailable or its reply was rejected. Built-in rules chose the "
            + "checks; the server computed every figure and wrote every word.";

    private static final Map<String, String> MODE_MALAY = Map.of(
            MODE_AI_UNCLEAR, "Perancangan berbantukan AI — ayat soalan tidak jelas kepada peraturan terbina dan model menilainya tidak jelas, "
                    + "maka anda ditanya maksud anda. Ia hanya menerima kod topik.",
            MODE_AI, "Perancangan berbantukan AI — model memilih pemeriksaan yang disenaraikan dahulu. Soalan susulan ialah cadangannya, diikuti "
                    + "cadangan terbina aplikasi, tanpa ulangan. Model hanya menerima kod topik, tanpa nama, amaun atau teks soalan. Pelayan "
                    + "mengira setiap angka dan menulis setiap perkataan.",
            MODE_AI_READ, "Perancangan berbantukan AI — ayat soalan tidak jelas kepada peraturan terbina, maka model memilih cara membacanya dan "
                    + "pemeriksaan yang disenaraikan dahulu. Ia hanya menerima kod topik. Pelayan mengira setiap angka dan menulis setiap perkataan.",
            MODE_OFFLINE, "Tiada model AI digunakan. Peraturan terbina memilih pemeriksaan; pelayan mengira setiap angka dan menulis setiap perkataan.",
            MODE_FALLBACK, "Tiada output model AI digunakan: perancangan AI tidak tersedia atau balasannya ditolak. Peraturan terbina memilih "
                    + "semakan; pelayan mengira setiap angka dan menulis setiap perkataan.");

    private final ReviewData data;
    private final ReviewPlanning planning;

    ReviewService(ReviewData data, ReviewPlanning planning) {
        this.data = data;
        this.planning = planning;
    }

    // ---- options

    ReviewOptions options(String monthText) {
        List<Run> runs = data.runs();
        Run run = run(runs, monthText);
        List<Revision> revisions = data.revisions(run.id());
        Integer displayed = revisions.stream().filter(r -> r.id().equals(run.displayedRevision())).map(Revision::revisionNo).findFirst().orElse(null);
        ReviewSide previous = null;
        Run paid = previousPaid(runs, run.month());
        if (paid != null) {
            previous = data.revisions(paid.id()).stream().filter(r -> r.id().equals(paid.approvedRevision())).findFirst()
                    .map(r -> new ReviewSide(paid.month().toString(), r.revisionNo(), paid.status())).orElse(null);
        }
        return new ReviewOptions(run.month().toString(), run.status(), displayed, revisions.stream().map(Revision::revisionNo).toList(), previous,
                new Suggestions(List.of("Why did net payroll change compared with the previous month?", "Who contributed most to this change?",
                        "Why did deductions change when gross pay stayed the same?", "Show what changed compared with the previous revision."),
                        List.of("Kenapa jumlah gaji bersih berubah berbanding bulan sebelumnya?", "Siapa yang paling banyak menyumbang kepada perubahan ini?",
                                "Kenapa potongan berubah walaupun gaji kasar sama?", "Tunjukkan perbezaan dengan semakan sebelumnya.")));
    }

    private static Run run(List<Run> runs, String monthText) {
        YearMonth month = month(monthText);
        if (month == null) throw new ValidationFailedException("month", "Use the form YYYY-MM for payroll year " + YEAR + ".");
        return runs.stream().filter(r -> r.month().equals(month)).findFirst()
                .orElseThrow(() -> new NotFoundException("There is no payroll run for " + month + "."));
    }

    private static YearMonth month(String text) {
        if (text == null || text.length() != 7) return null;
        try {
            YearMonth m = YearMonth.parse(text);
            return m.getYear() == YEAR ? m : null;
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static Run previousPaid(List<Run> runs, YearMonth month) {
        Run found = null;
        for (Run r : runs) {
            if (r.month().isBefore(month) && r.status().equals("PAID") && r.approvedRevision() != null) found = r;   // runs are in month order
        }
        return found;
    }

    // ---- the answer

    /** The client's memory after validation: enums, a payroll month, small numbers and an id, or nothing. */
    private record Memory(String kind, YearMonth baseMonth, Integer baseRevisionNo, Integer selectedRevisionNo, UUID focus, Intent intent,
                          List<Check> topics) {}

    /** The two saved revisions in play, as the client gets them back and repeats them on the next turn. */
    private record Pair(String kind, YearMonth baseMonth, Integer baseRevisionNo, int selectedRevisionNo) {
        ReviewMemory memory(UUID focus, Intent intent, List<Check> topics) {
            return new ReviewMemory(kind, baseMonth == null ? null : baseMonth.toString(), baseRevisionNo, selectedRevisionNo,
                    focus == null ? null : focus.toString(), intent == null ? null : intent.name(), topics.stream().map(Check::name).toList());
        }
    }

    private static Memory memory(ReviewMemory c) {
        if (c == null) return null;
        String kind = c.comparisonKind() != null && List.of("PREVIOUS_PAID", "REVISION", "MONTH").contains(c.comparisonKind())
                ? c.comparisonKind() : null;
        UUID focus = null;
        if (c.focusEmployeeId() != null && c.focusEmployeeId().length() == 36) {
            try {
                focus = UUID.fromString(c.focusEmployeeId());
            } catch (IllegalArgumentException e) {
                focus = null;
            }
        }
        return new Memory(kind, month(c.baseMonth()), c.baseRevisionNo(), c.selectedRevisionNo(), focus,
                ReviewVocabulary.parse(Intent.class, c.intent()),
                ReviewVocabulary.parseAll(Check.class, c.topics()));
    }

    /** Thrown to end early with a clarification or an unavailable answer. Nothing has been written, so nothing to undo. */
    private static final class Stop extends RuntimeException {
        final transient ReviewAnswer answer;

        Stop(ReviewAnswer answer) {
            super(null, null, false, false);
            this.answer = answer;
        }
    }

    ReviewAnswer answer(String monthText, ReviewRequest request) {
        String question = request == null || request.question() == null ? "" : request.question().strip();
        if (question.isEmpty() || question.length() > MAX_QUESTION) {
            throw new ValidationFailedException("question", "Ask a question of at most " + MAX_QUESTION + " characters.");
        }
        if (request.language() != null && !List.of("en", "ms").contains(request.language())) {
            throw new ValidationFailedException("language", "Use en or ms.");
        }
        CompareRequest compare = request.compare();
        if (compare != null && (compare.kind() == null || !List.of("PREVIOUS_PAID", "REVISION", "MONTH").contains(compare.kind()))) {
            throw new ValidationFailedException("compare.kind", "Use PREVIOUS_PAID, REVISION or MONTH.");
        }
        List<Run> runs = data.runs();
        Run run = run(runs, monthText);
        List<Revision> revisions = data.revisions(run.id());
        // The revision under review: the request's own choice, else the one the conversation is on, else the displayed one.
        Integer remembered = request.context() == null ? null : request.context().selectedRevisionNo();
        Integer active = request.revisionNo() != null ? request.revisionNo() : remembered;
        Revision selectedRevision = revisions.stream().filter(r -> active == null
                ? r.id().equals(run.displayedRevision()) : r.revisionNo() == active).findFirst().orElse(null);
        if (selectedRevision == null && request.revisionNo() != null) {
            throw new NotFoundException("Revision " + request.revisionNo() + " does not exist for " + run.month() + ".");
        }
        try {
            return inItsLanguage(investigate(request, question, runs, run, revisions, selectedRevision));
        } catch (Stop stop) {
            return inItsLanguage(stop.answer);
        }
    }

    private static ReviewAnswer inItsLanguage(ReviewAnswer a) {
        if (!a.language().equals("ms")) return a;
        return new ReviewAnswer(a.status(), a.mode(), MODE_MALAY.getOrDefault(a.modeLabel(), a.modeLabel()), a.language(), a.comparison(),
                a.focus(), a.headline(), a.findings(), a.reconciliation(), a.contributors(), a.unavailable(), a.clarification(),
                a.followUps(), a.context());
    }

    private ReviewAnswer investigate(ReviewRequest request, String question, List<Run> runs, Run run, List<Revision> revisions,
                                     Revision selectedRevision) {
        Memory memory = memory(request.context());
        ReviewQuestion first = ReviewQuestion.read(question, List.of(), YEAR);
        boolean ms = request.language() != null ? request.language().equals("ms") : first.malay();
        if (selectedRevision == null && memory != null && memory.selectedRevisionNo() != null) {
            throw stop(unavailable(ms, ms ? "Semakan yang sedang dibincangkan tidak wujud bagi larian ini."
                    : "The revision this conversation was about does not exist for this run."));
        }
        if (selectedRevision == null) {
            throw stop(unavailable(ms, ms ? "Larian ini tiada semakan yang dipaparkan untuk disemak." : "This run has no displayed revision to review yet."));
        }
        Side selected = data.load(run, selectedRevision);
        ReviewQuestion q = ReviewQuestion.read(question, people(selected, null), YEAR);
        if (q.hostile()) {
            throw stop(unsupported(ms));
        }
        ReviewWeekendRate weekend = ReviewWeekendRate.read(question, people(selected, null), YEAR);
        if (weekend.asked()) {
            return noWeekendRate(weekend, request, q, memory, runs, run, revisions, selectedRevision, selected, ms);
        }
        if (weekend.otherKind() && ReviewWeekendRate.onlyARate(q, question)) {
            throw stop(unsupported(ms));
        }
        return payroll(request, question, q, memory, runs, run, revisions, selectedRevision, selected, ms);
    }

    /**
     * There is no weekend overtime rate. Said alone it carries no figures and keeps the conversation as it was; beside another
     * question it goes before that question's own answer, so that neither is dropped. No planner can change it.
     */
    private ReviewAnswer noWeekendRate(ReviewWeekendRate weekend, ReviewRequest request, ReviewQuestion q, Memory memory, List<Run> runs,
                                       Run run, List<Revision> revisions, Revision selectedRevision, Side selected, boolean ms) {
        String none = ReviewWeekendRate.answer(ms);
        if (weekend.rest() == null) {
            UUID focus = q.named().size() == 1 ? q.named().get(0) : memory == null ? null : memory.focus();
            Pair pair;
            if (request.compare() == null && memory != null && memory.kind() != null) {
                pair = new Pair(memory.kind(), memory.baseMonth(), memory.baseRevisionNo(), selectedRevision.revisionNo());
            } else {
                Active active = active(request, memory, runs, run, revisions, selectedRevision.revisionNo(), ms);
                pair = active == null ? new Pair(null, null, null, selectedRevision.revisionNo())
                        : new Pair(active.kind(), active.run().month(), active.revision().revisionNo(), selectedRevision.revisionNo());
            }
            return early("ANSWERED", "OFFLINE", MODE_OFFLINE, ms, none, null, List.of(),
                    pair.memory(focus, memory == null ? null : memory.intent(), memory == null ? List.of() : memory.topics()));
        }
        ReviewRequest other = new ReviewRequest(weekend.rest(), ms ? "ms" : "en", request.revisionNo(), request.compare(), request.context());
        ReviewQuestion rest = ReviewQuestion.read(weekend.rest(), people(selected, null), YEAR);
        ReviewAnswer a;
        try {
            a = payroll(other, weekend.rest(), rest, memory, runs, run, revisions, selectedRevision, selected, ms);
        } catch (Stop stop) {
            a = stop.answer;
        }
        return new ReviewAnswer(a.status(), a.mode(), a.modeLabel(), a.language(), a.comparison(), a.focus(), none + " " + a.headline(),
                a.findings(), a.reconciliation(), a.contributors(), a.unavailable(), a.clarification(), a.followUps(), a.context());
    }

    private ReviewAnswer payroll(ReviewRequest request, String question, ReviewQuestion q, Memory memory, List<Run> runs, Run run,
                                 List<Revision> revisions, Revision selectedRevision, Side selected, boolean ms) {
        if (!relevant(q, memory)) {
            throw stop(unsupported(ms));
        }
        if (q.dated()) {
            return day(request, q, memory, runs, run, revisions, selectedRevision, selected, ms);
        }

        Resolved resolved = resolve(q, memory, request.compare(), runs, run, revisions, selectedRevision, selected, ms);
        Pair pair = resolved.pair();
        Side base = resolved.base();
        selectedRevision = resolved.selectedRevision();
        selected = resolved.selected();
        String kind = pair.kind();
        Run baseRun = resolved.baseRun();
        Revision baseRevision = resolved.baseRevision();
        boolean remembered = resolved.remembered();
        CompareRequest asked = request.compare();
        List<String> notes = resolved.notes();
        boolean displayed = selectedRevision.id().equals(run.displayedRevision());
        ReviewAnalysis analysis = new ReviewAnalysis(base, selected, ms, displayed);
        List<Person> people = people(selected, base);
        q = ReviewQuestion.read(question, people, YEAR);

        // ---- the intent the rules can tell, then who it is about
        Ruled ruled = rules(q, memory);
        Subject subject = subject(q, memory, ruled.intent(), analysis, people, pair, ms);
        UUID focusId = subject.id();
        Intent intent = adjust(ruled.intent(), focusId);
        if (subject.officer()) {
            notes.add(ms ? "Pegawai Gaji dikenal pasti melalui peranan akaun semasa, bukan daripada semakan yang disimpan."
                    : "The Payroll Officer is identified by the current account role, not by the saved revision.");
        }

        // ---- the optional planner: it sees enum names and booleans only
        ReviewPlanning.Outcome outcome = planning.ask(planning.payload(ms, q.tokens(), memory == null ? null : memory.intent(),
                memory == null ? List.of() : memory.topics(), memory != null && memory.focus() != null && analysis.delta(memory.focus()) != null));
        ReviewPlanning.Plan model = outcome.plan();
        // Where the question's own words do not decide it and the model says it is unclear, ask; do not fall back to a guess.
        if (model != null && !ruled.sure() && model.intent() == Intent.CLARIFY) {
            throw stop(clarifyIntent(ms, "AI_PLANNED", MODE_AI_UNCLEAR, pair, memory));
        }
        String mode = outcome.attempted() ? "FALLBACK" : "OFFLINE";
        String modeLabel = outcome.attempted() ? MODE_FALLBACK : MODE_OFFLINE;
        boolean modelRead = false;
        if (model != null) {
            boolean acceptable = compatible(model.intent(), focusId);
            if (ruled.sure() || acceptable) {
                mode = "AI_PLANNED";
                if (!ruled.sure()) {
                    modelRead = model.intent() != intent;
                    intent = model.intent();
                }
                modeLabel = modelRead ? MODE_AI_READ : MODE_AI;
            } else {
                model = null;
            }
        }
        if (intent == null) {
            throw stop(clarifyIntent(ms, mode, modeLabel, pair, memory));
        }

        // ---- checks: the plan orders them; what the question named is always included
        List<Check> named = namedChecks(q);
        var checks = new LinkedHashSet<Check>();
        ReviewPlanning.Plan fallback = ReviewPlanning.rules(intent);
        if (model != null) {
            checks.addAll(model.checks());
            checks.addAll(named);
            if (intent == Intent.SHOW_EVIDENCE) checks.add(Check.STATUTORY_ROWS);
            if (intent == Intent.MISSING_EMPLOYEES || intent == Intent.BLOCKED_EMPLOYEES) checks.addAll(fallback.checks());
        } else {
            checks.addAll(named);
            checks.addAll(fallback.checks());
        }
        // The model's suggestions come first, then the built-in ones; nothing is offered twice or offers back what was just asked.
        java.util.Set<NextStep> offered = new java.util.LinkedHashSet<>(model == null ? List.of() : model.next());
        offered.addAll(fallback.next());
        offered.removeAll(asked(intent, kind, ReviewQuestion.read(question, List.of(), YEAR)));
        List<NextStep> next = List.copyOf(offered);

        // ---- compose
        Delta focus = focusId == null ? null : analysis.delta(focusId);
        Delta shown = focus;
        if (shown == null && intent == Intent.TOP_CONTRIBUTOR && analysis.largest().size() == 1) shown = analysis.largest().get(0);
        if (!selected.status().equals("PAID")) notes.add(notPaid(analysis, selected, ms));
        if (!base.status().equals("PAID") && !base.month().equals(selected.month())) notes.add(notPaid(analysis, base, ms));
        if (!displayed || base.month().equals(selected.month())) {
            notes.add(ms ? "Halaman butiran pekerja hanya memaparkan semakan yang dipaparkan oleh larian."
                    : "Employee detail pages show only the revision the run displays.");
        }
        String label = analysis.side(selected) + (ms ? " berbanding " : " compared with ") + analysis.side(base)
                + (kind.equals("PREVIOUS_PAID") ? (ms ? ", bulan Dibayar sebelumnya" : ", the previous Paid month")
                : kind.equals("REVISION") ? (ms ? ", semakan yang lebih awal" : ", an earlier revision") : (ms ? ", bulan yang dinamakan" : ", the named month"));
        Comparison comparison = new Comparison(kind, side(selected), side(base), label, notes);
        List<String> unavailable = new ArrayList<>(analysis.limits());
        if (analysis.people.stream().anyMatch(Delta::blocked)) {
            unavailable.add(ms ? "Tiada amaun disimpan bagi keputusan yang disekat, jadi tiada perubahan boleh dikira untuknya."
                    : "No amounts are saved for a blocked result, so no change can be calculated for it.");
        }
        ReviewMemory context = pair.memory(shown == null ? null : shown.who().id(), intent, List.copyOf(checks));
        return new ReviewAnswer("ANSWERED", mode, modeLabel, ms ? "ms" : "en", comparison,
                shown == null ? null : new Focus(shown.who().id().toString(), shown.who().employeeNo(), shown.who().fullName()),
                headline(analysis, intent, q, focus, List.copyOf(checks)), analysis.findings(focus, intent, List.copyOf(checks)),
                analysis.reconciliation(focus), analysis.contributors(focus), unavailable, null,
                followUps(next, ms, shown != null, selected.revisionNo() > 1).stream().filter(f -> !same(f.question(), question)).toList(), context);
    }

    private static String notPaid(ReviewAnalysis a, Side s, boolean ms) {
        return ReviewAnalysis.monthName(s.month(), ms) + (ms ? " berstatus " + a.status(s.status()) + ", belum Dibayar: angkanya boleh berubah."
                : " is " + a.status(s.status()) + ", not Paid: its figures may change.");
    }

    private static ReviewSide side(Side s) {
        return new ReviewSide(s.month().toString(), s.revisionNo(), s.status());
    }

    private Revision revision(List<Revision> revisions, int no, boolean ms) {
        return revisions.stream().filter(r -> r.revisionNo() == no).findFirst().orElseThrow(() -> stop(unavailable(ms,
                ms ? "Semakan yang diminta tidak wujud bagi larian ini." : "The requested revision does not exist for this run.")));
    }

    private static List<Person> people(Side selected, Side base) {
        Map<UUID, Person> out = new LinkedHashMap<>();
        for (Side s : base == null ? List.of(selected) : List.of(selected, base)) {
            for (Employee e : s.employees().values()) out.putIfAbsent(e.id(), new Person(e.id(), e.employeeNo(), e.fullName()));
        }
        return List.copyOf(out.values());
    }

    private static boolean relevant(ReviewQuestion q, Memory memory) {
        if (!q.named().isEmpty() || !q.ambiguous().isEmpty()) return true;
        // A real date is a payroll question here; "today" alone is not, unless it points back into the conversation.
        ReviewDates dates = q.dates();
        if (!dates.days().isEmpty() || dates.invalid() || dates.range() || memory != null && dates.pointsBack()) return true;
        if (q.has(Concept.NET, Concept.GROSS, Concept.BASIC, Concept.PAY, Concept.SALARY, Concept.DEDUCTION, Concept.PCB, Concept.EPF,
                Concept.SOCSO, Concept.EIS, Concept.SKBBK, Concept.OVERTIME, Concept.LEAVE, Concept.UNPAID_LEAVE, Concept.PAYROLL,
                Concept.EMPLOYEE, Concept.OFFICER, Concept.EVIDENCE, Concept.REVISION_REF, Concept.PREVIOUS_REVISION, Concept.PREVIOUS_MONTH,
                Concept.BLOCKED, Concept.RECONCILE, Concept.MISSING, Concept.CONTRIBUTE, Concept.CHANGE, Concept.COMPARE, Concept.PRONOUN_REF,
                Concept.PREVIOUS_ONE)) {
            return true;
        }
        if (memory == null) return false;
        // "What about ..." carries any subject, so beside a week it must be the week alone: the weather last week is not payroll.
        if (dates.week()) return dates.onlyAWeek();
        return q.has(Concept.WHAT_ABOUT, Concept.MOST, Concept.SHOW, Concept.WHY, Concept.HOW_MUCH, Concept.EXPLAIN);
    }

    /** {@code sure} means the question's own words decide it; otherwise a planner may read it differently. */
    private record Ruled(Intent intent, boolean sure) {}

    private static Ruled sure(Intent i) {
        return new Ruled(i, true);
    }

    private static Ruled rules(ReviewQuestion q, Memory memory) {
        boolean net = q.has(Concept.NET);
        boolean factor = q.has(Concept.SALARY, Concept.BASIC, Concept.OVERTIME, Concept.LEAVE, Concept.UNPAID_LEAVE);
        if (q.has(Concept.BLOCKED) || (q.has(Concept.RECONCILE) && q.has(Concept.NOT))) return sure(Intent.BLOCKED_EMPLOYEES);
        if (q.has(Concept.MISSING)) return sure(Intent.MISSING_EMPLOYEES);
        if (q.has(Concept.EVIDENCE)) return sure(Intent.SHOW_EVIDENCE);
        if ((q.has(Concept.WHO) && q.has(Concept.MOST, Concept.CONTRIBUTE, Concept.CHANGE, Concept.INCREASE, Concept.DECREASE))
                || q.has(Concept.CONTRIBUTE) || (q.has(Concept.MOST) && q.has(Concept.EMPLOYEE))) return sure(Intent.TOP_CONTRIBUTOR);
        if (q.has(Concept.DEDUCTION, Concept.PCB, Concept.EPF, Concept.SOCSO, Concept.EIS, Concept.SKBBK)) return sure(Intent.DEDUCTION_CHANGE);
        if (factor && (!net || q.has(Concept.EXPLAIN, Concept.HOW_MUCH, Concept.OVERTIME, Concept.LEAVE, Concept.SALARY))) return sure(Intent.FACTOR_CHECK);
        boolean revision = q.has(Concept.PREVIOUS_REVISION, Concept.REVISION_REF);
        boolean moved = q.has(Concept.WHY, Concept.CHANGE, Concept.INCREASE, Concept.DECREASE, Concept.COMPARE, Concept.HOW_MUCH);
        if (revision && !net) return sure(Intent.REVISION_DIFFERENCE);
        if (q.has(Concept.NET, Concept.GROSS, Concept.PAY, Concept.PAYROLL) && moved) return sure(Intent.NET_CHANGE_CAUSE);
        boolean followUp = q.has(Concept.WHAT_ABOUT, Concept.PRONOUN_REF, Concept.OFFICER, Concept.PREVIOUS_ONE, Concept.PREVIOUS_MONTH,
                Concept.EMPLOYEE_REF, Concept.MONTH_REF);
        if (followUp && memory != null && memory.intent() != null && memory.intent() != Intent.CLARIFY) return new Ruled(memory.intent(), false);
        if (q.has(Concept.EMPLOYEE_REF, Concept.OFFICER)) return new Ruled(Intent.EMPLOYEE_NET_CHANGE, false);
        if (q.has(Concept.PREVIOUS_MONTH, Concept.MONTH_REF) && q.has(Concept.CHANGE, Concept.COMPARE)) return new Ruled(Intent.NET_CHANGE_CAUSE, false);
        return new Ruled(null, false);
    }

    private static boolean aggregateIntent(Intent i) {
        return i == Intent.TOP_CONTRIBUTOR || i == Intent.MISSING_EMPLOYEES || i == Intent.BLOCKED_EMPLOYEES;
    }

    private static Intent adjust(Intent intent, UUID focus) {
        if (focus != null && intent == Intent.NET_CHANGE_CAUSE) return Intent.EMPLOYEE_NET_CHANGE;
        if (focus == null && intent == Intent.EMPLOYEE_NET_CHANGE) return Intent.NET_CHANGE_CAUSE;
        return intent;
    }

    private static boolean compatible(Intent intent, UUID focus) {
        if (intent == Intent.CLARIFY) return false;
        if (focus == null) return intent != Intent.EMPLOYEE_NET_CHANGE;
        return intent != Intent.NET_CHANGE_CAUSE && !aggregateIntent(intent);
    }

    private record Subject(UUID id, boolean officer) {}

    /** The one employee a question is about, or nobody. A reference is only ever accepted from the two compared revisions. */
    private Subject subject(ReviewQuestion q, Memory memory, Intent intent, ReviewAnalysis analysis, List<Person> people, Pair pair,
                            boolean ms) {
        Subject nobody = new Subject(null, false);
        if (q.unknownPerson()) {
            throw stop(whichPerson(ms, people, ms ? "Saya tidak dapat memadankan orang itu dengan sesiapa dalam semakan yang dibandingkan. Siapa yang anda maksudkan?"
                    : "I could not match that person to anyone in the compared revisions. Who do you mean?", pair, memory));
        }
        var named = new LinkedHashSet<>(q.named());
        boolean officer = false;
        if (q.has(Concept.OFFICER)) {
            UUID id = data.officerEmployeeId().orElse(null);
            if (id == null || analysis.delta(id) == null) {
                throw stop(unavailable(ms, ms ? "Pegawai Gaji tiada dalam semakan yang dibandingkan." : "The Payroll Officer is not in the compared revisions."));
            }
            named.add(id);
            officer = true;
        }
        if (named.size() > 1 || (named.isEmpty() && !q.ambiguous().isEmpty())) {
            var ids = named.isEmpty() ? q.ambiguous() : named;
            throw stop(whichPerson(ms, people.stream().filter(p -> ids.contains(p.id())).toList(),
                    ms ? "Lebih daripada seorang sepadan. Siapa yang anda maksudkan?" : "More than one person matches. Who do you mean?", pair, memory));
        }
        if (named.size() == 1) return new Subject(named.iterator().next(), officer);

        boolean pronoun = q.has(Concept.PRONOUN_REF);
        boolean aggregate = q.has(Concept.TOTAL, Concept.PAYROLL, Concept.WHO, Concept.MOST) || aggregateIntent(intent);
        boolean carries = memory != null && memory.focus() != null && !aggregate && intent != null
                && (intent != Intent.REVISION_DIFFERENCE);
        if (!pronoun && !carries) return nobody;
        if (memory == null || memory.focus() == null) {
            throw stop(whichPerson(ms, people, ms ? "Pekerja yang mana?" : "Which employee do you mean?", pair, memory));
        }
        if (analysis.delta(memory.focus()) == null) {
            // The same answer whether or not such an employee exists.
            throw stop(unavailable(ms, ms ? "Rujukan pekerja itu bukan sebahagian daripada perbandingan ini."
                    : "That employee reference is not part of this comparison."));
        }
        return new Subject(memory.focus(), false);
    }

    private static List<Check> namedChecks(ReviewQuestion q) {
        List<Check> out = new ArrayList<>();
        for (Concept c : q.tokens()) {
            Check check = switch (c) {
                case SALARY, BASIC -> Check.SALARY;
                case OVERTIME -> Check.OVERTIME;
                case LEAVE, UNPAID_LEAVE -> Check.LEAVE;
                case DEDUCTION, EPF, SOCSO, SKBBK, EIS -> Check.DEDUCTIONS;
                case PCB -> Check.PCB_INPUTS;
                default -> null;
            };
            if (check != null && !out.contains(check)) out.add(check);
        }
        return out;
    }

    // ---- headline

    private String headline(ReviewAnalysis a, Intent intent, ReviewQuestion q, Delta focus, List<Check> checks) {
        BigDecimal net = a.changeOf(focus, "net");
        String who = focus == null ? a.t("Company net pay", "Gaji bersih syarikat") : focus.who().fullName() + a.t(": net pay", ": gaji bersih");
        if (focus != null && !focus.comparable()) {
            return focus.who().fullName() + a.t(" cannot be compared: a saved amount is missing on one side (absent or blocked).",
                    " tidak boleh dibandingkan: amaun yang disimpan tiada pada satu pihak (tiada atau disekat).");
        }
        String moved = who + " " + a.moved(net) + ".";
        return switch (intent) {
            case TOP_CONTRIBUTOR -> {
                List<Delta> top = a.largest();
                if (top.isEmpty()) yield a.t("No employee moved company net pay.", "Tiada pekerja mengubah gaji bersih syarikat.");
                String names = String.join(", ", top.stream().map(d -> d.who().fullName() + " (" + d.who().employeeNo() + ", "
                        + ReviewAnalysis.change(d.effect("net")) + ")").toList());
                yield a.t(top.size() == 1 ? "Largest contributor: " : "Equal largest contributors: ", "Penyumbang terbesar: ") + names + ". " + moved;
            }
            case DEDUCTION_CHANGE -> {
                String s = (focus == null ? a.t("Company total deductions", "Jumlah potongan syarikat")
                        : focus.who().fullName() + a.t(": total deductions", ": jumlah potongan")) + " " + a.moved(a.changeOf(focus, "totalDeductions")) + ".";
                if (focus != null) {
                    yield s + (focus.effect("gross").signum() == 0 ? a.t(" Gross pay was unchanged.", " Gaji kasar tidak berubah.")
                            : a.t(" Gross pay changed too: ", " Gaji kasar turut berubah: ") + ReviewAnalysis.change(focus.effect("gross")) + ".");
                }
                List<String> flat = a.people.stream().filter(d -> d.comparable() && d.effect("gross").signum() == 0 && d.effect("totalDeductions").signum() != 0)
                        .limit(ReviewAnalysis.MAX_PEOPLE_PER_CHECK)
                        .map(d -> d.who().fullName() + " (" + ReviewAnalysis.change(d.effect("totalDeductions")) + ")").toList();
                if (q.has(Concept.UNCHANGED) && a.changeOf(null, "gross").signum() != 0) {
                    s += a.t(" Company gross pay was not the same: it changed by ", " Gaji kasar syarikat tidak sama: ia berubah sebanyak ")
                            + ReviewAnalysis.change(a.changeOf(null, "gross")) + ".";
                }
                yield s + (flat.isEmpty() ? a.t(" No compared employee has changed deductions with unchanged gross pay.",
                        " Tiada pekerja yang potongannya berubah dengan gaji kasar yang sama.")
                        : a.t(" Deductions changed with unchanged gross pay for: ", " Potongan berubah walaupun gaji kasar sama bagi: ") + String.join(", ", flat) + ".");
            }
            case FACTOR_CHECK -> {
                List<String> parts = new ArrayList<>();
                for (Check c : namedChecks(q).isEmpty() ? checks : namedChecks(q)) {
                    if (c == Check.SALARY) parts.add(a.label("basic") + " " + ReviewAnalysis.change(a.changeOf(focus, "basic")));
                    if (c == Check.OVERTIME) parts.add(a.label("overtime") + " " + ReviewAnalysis.change(a.changeOf(focus, "overtime")));
                    if (c == Check.DEDUCTIONS) parts.add(a.label("totalDeductions") + " " + ReviewAnalysis.change(a.changeOf(focus, "totalDeductions")));
                    if (c == Check.PCB_INPUTS) parts.add("PCB " + ReviewAnalysis.change(a.changeOf(focus, "pcb")));
                    if (c == Check.LEAVE) {
                        boolean unpaid = (focus == null ? a.people : List.of(focus)).stream().filter(Delta::comparable)
                                .anyMatch(d -> !String.valueOf(ReviewAnalysis.at(d.before(), "dayCounts", "approvedUnpaidWorkingDays"))
                                        .equals(String.valueOf(ReviewAnalysis.at(d.after(), "dayCounts", "approvedUnpaidWorkingDays"))));
                        parts.add(unpaid ? a.t("unpaid leave days differ and reduce basic pay", "hari cuti tanpa gaji berbeza dan mengurangkan gaji pokok")
                                : a.t("leave: no difference in unpaid days, so leave did not change pay", "cuti: tiada perbezaan hari tanpa gaji, jadi cuti tidak mengubah bayaran"));
                    }
                }
                yield String.join("; ", parts) + ". " + moved;
            }
            case MISSING_EMPLOYEES -> {
                long sel = a.people.stream().filter(d -> d.presence().equals("ONLY_SELECTED")).count();
                long base = a.people.stream().filter(d -> d.presence().equals("ONLY_BASE")).count();
                yield sel + base == 0 ? a.t("Nobody is missing from either side of the comparison.", "Tiada sesiapa yang tiada pada mana-mana pihak perbandingan.")
                        : a.t(sel + " only in the selected side and " + base + " only in the comparison side.",
                        sel + " hanya pada pihak dipilih dan " + base + " hanya pada pihak perbandingan.");
            }
            case BLOCKED_EMPLOYEES -> {
                long blocked = a.people.stream().filter(Delta::blocked).count();
                var r = a.reconciliation(null);
                yield a.t(blocked + " employee(s) have a blocked result. The saved company totals " + (r.reconciles() ? "reconcile" : "do NOT reconcile")
                                + " (residual " + r.residual() + ").",
                        blocked + " pekerja mempunyai keputusan disekat. Jumlah syarikat yang disimpan " + (r.reconciles() ? "selaras" : "TIDAK selaras")
                                + " (baki " + r.residual() + ").");
            }
            case SHOW_EVIDENCE -> a.t("The saved records behind this comparison are listed below with links. ",
                    "Rekod yang disimpan bagi perbandingan ini disenaraikan di bawah berserta pautan. ") + moved;
            case REVISION_DIFFERENCE -> {
                long differ = a.people.stream().filter(d -> !d.comparable() || d.effect("net").signum() != 0 || d.effect("gross").signum() != 0
                        || d.effect("totalDeductions").signum() != 0).count();
                yield moved + a.t(" " + differ + " employee(s) have different saved results.", " " + differ + " pekerja mempunyai keputusan yang berbeza.");
            }
            default -> {
                // Every part that moved money is named, from the saved figures alone: a model's choice of checks never changes this sentence.
                String lead = causes(a, focus);
                if (focus == null && a.largest().size() == 1) {
                    lead += a.t(" Largest contributor: ", " Penyumbang terbesar: ") + a.largest().get(0).who().fullName() + " ("
                            + ReviewAnalysis.change(a.largest().get(0).effect("net")) + ").";
                }
                yield who + " " + a.moved(net) + lead;
            }
        };
    }

    /**
     * Completes "net pay rose by RM x": the biggest saved part that moved it that way, then the others. Just a full stop when the parts
     * do not reconcile, so no reason is ever offered that the figures do not carry.
     */
    private static String causes(ReviewAnalysis a, Delta focus) {
        BigDecimal net = a.changeOf(focus, "net"), basic = a.changeOf(focus, "basic"), overtime = a.changeOf(focus, "overtime"),
                deductions = a.changeOf(focus, "totalDeductions");
        if (!a.reconciliation(focus).reconciles() || (basic.signum() == 0 && overtime.signum() == 0 && deductions.signum() == 0)) return ".";
        record Part(BigDecimal effect, String words) {}
        List<Part> parts = new ArrayList<>();
        if (overtime.signum() != 0) {
            parts.add(new Part(overtime, a.t("overtime pay " + (overtime.signum() > 0 ? "added " : "fell by "),
                    "bayaran kerja lebih masa " + (overtime.signum() > 0 ? "menambah " : "berkurang ")) + ReviewAnalysis.rm(overtime.abs())));
        }
        if (basic.signum() != 0) {
            parts.add(new Part(basic, a.t("basic pay " + (basic.signum() > 0 ? "added " : "fell by "),
                    "gaji pokok " + (basic.signum() > 0 ? "menambah " : "berkurang ")) + ReviewAnalysis.rm(basic.abs())));
        }
        if (deductions.signum() != 0) {
            parts.add(new Part(deductions.negate(), a.t("deductions took " + ReviewAnalysis.rm(deductions.abs()) + (deductions.signum() > 0 ? " more" : " less"),
                    "potongan " + (deductions.signum() > 0 ? "bertambah " : "berkurang ") + ReviewAnalysis.rm(deductions.abs()))));
        }
        Part main = parts.stream().filter(p -> p.effect().signum() == net.signum())
                .max(java.util.Comparator.comparing((Part p) -> p.effect().abs())).orElse(null);
        StringBuilder out = new StringBuilder(main == null ? "." : a.t(parts.size() == 1 ? " because " : ", mainly because ",
                parts.size() == 1 ? " kerana " : ", terutamanya kerana ") + main.words() + ".");
        for (Part p : parts) {
            if (p != main) out.append(' ').append(Character.toUpperCase(p.words().charAt(0))).append(p.words().substring(1)).append('.');
        }
        if (basic.signum() == 0) out.append(a.t(" Basic pay did not change.", " Gaji pokok tidak berubah."));
        return out.toString();
    }

    // ---- follow-ups and early answers

    /** The steps that would only repeat the question just answered. */
    private static List<NextStep> asked(Intent intent, String kind, ReviewQuestion q) {
        List<NextStep> out = new ArrayList<>();
        switch (intent) {
            case NET_CHANGE_CAUSE -> { if (kind.equals("PREVIOUS_PAID")) out.add(NextStep.PREVIOUS_MONTH); }
            case TOP_CONTRIBUTOR -> out.add(NextStep.TOP_CONTRIBUTOR);
            case EMPLOYEE_NET_CHANGE -> out.add(NextStep.THAT_EMPLOYEE);
            case DEDUCTION_CHANGE -> out.add(NextStep.DEDUCTIONS);
            case SHOW_EVIDENCE -> out.add(NextStep.EVIDENCE);
            case MISSING_EMPLOYEES -> out.add(NextStep.MISSING);
            case BLOCKED_EMPLOYEES -> out.add(NextStep.BLOCKED);
            default -> { }
        }
        List<Check> named = namedChecks(q);
        if (named.contains(Check.OVERTIME)) out.add(NextStep.OVERTIME);
        if (named.contains(Check.LEAVE)) out.add(NextStep.LEAVE);
        return out;
    }

    private static boolean same(String a, String b) {
        return a.replaceAll("[^\\p{L}\\p{N}]", "").equalsIgnoreCase(b.replaceAll("[^\\p{L}\\p{N}]", ""));
    }

    private static List<FollowUp> followUps(List<NextStep> next, boolean ms, boolean focus, boolean earlierRevision) {
        List<FollowUp> out = new ArrayList<>();
        for (NextStep step : next) {
            if (step == NextStep.THAT_EMPLOYEE && !focus) continue;
            if (step == NextStep.PREVIOUS_REVISION && !earlierRevision) continue;
            String question = question(step, ms);
            out.add(new FollowUp(question, question));
        }
        return out;
    }

    static String question(NextStep step, boolean ms) {
        return switch (step) {
            case TOP_CONTRIBUTOR -> ms ? "Siapa yang paling banyak menyumbang kepada perubahan ini?" : "Who contributed most to this change?";
            case THAT_EMPLOYEE -> ms ? "Kenapa gaji bersih pekerja itu berubah?" : "Why did that employee's net pay change?";
            case OVERTIME -> ms ? "Bagaimana pula dengan kerja lebih masa?" : "What about overtime?";
            case LEAVE -> ms ? "Bagaimana pula dengan cuti?" : "What about leave?";
            case DEDUCTIONS -> ms ? "Kenapa potongan berubah?" : "Why did deductions change?";
            case EVIDENCE -> ms ? "Tunjukkan bukti." : "Show the evidence.";
            case MISSING -> ms ? "Siapa yang tiada dalam mana-mana perbandingan?" : "Who is missing from either comparison?";
            case BLOCKED -> ms ? "Keputusan mana yang disekat atau tidak boleh diselaraskan?" : "Which results are blocked or cannot be reconciled?";
            case PREVIOUS_REVISION -> ms ? "Tunjukkan perbezaan dengan semakan sebelumnya." : "Show what changed compared with the previous revision.";
            case PREVIOUS_MONTH -> ms ? "Kenapa jumlah gaji bersih berubah berbanding bulan sebelumnya?"
                    : "Why did net payroll change compared with the previous month?";
        };
    }

    private static Stop stop(ReviewAnswer answer) {
        return new Stop(answer);
    }

    private static ReviewAnswer early(String status, String mode, String modeLabel, boolean ms, String headline, Clarification clarification,
                                      List<FollowUp> followUps) {
        return early(status, mode, modeLabel, ms, headline, clarification, followUps, null);
    }

    /** {@code context} is given when the pair was resolved before the question had to stop, so that it stays the active one. */
    private static ReviewAnswer early(String status, String mode, String modeLabel, boolean ms, String headline, Clarification clarification,
                                      List<FollowUp> followUps, ReviewMemory context) {
        return new ReviewAnswer(status, mode, modeLabel, ms ? "ms" : "en", null, null, headline, List.of(), null, List.of(), List.of(),
                clarification, followUps, context);
    }

    private static ReviewAnswer unavailable(boolean ms, String why) {
        return early("UNAVAILABLE", "OFFLINE", MODE_OFFLINE, ms, why, null, followUps(List.of(NextStep.PREVIOUS_MONTH), ms, false, false));
    }

    private static ReviewAnswer unsupported(boolean ms) {
        return early("UNSUPPORTED_QUESTION", "OFFLINE", MODE_OFFLINE, ms, ms
                        ? "Saya hanya boleh menyiasat perubahan dalam gaji yang disimpan (baca sahaja): gaji bersih, potongan, kerja lebih masa, cuti, penyumbang dan bukti."
                        : "I can only investigate changes in saved payroll, read-only: net pay, deductions, overtime, leave, contributors and evidence.",
                null, followUps(List.of(NextStep.PREVIOUS_MONTH, NextStep.TOP_CONTRIBUTOR, NextStep.DEDUCTIONS), ms, false, false));
    }

    /** A question with no comparison words in it, so that a choice's own context decides what is compared. */
    private static String neutral(boolean ms) {
        return ms ? "Kenapa gaji bersih berubah?" : "Why did net pay change?";
    }

    private static ReviewMemory keep(Pair pair, Memory memory) {
        return memory == null ? pair.memory(null, null, List.of()) : pair.memory(memory.focus(), memory.intent(), memory.topics());
    }

    private static ReviewAnswer whichPerson(boolean ms, List<Person> people, String ask, Pair pair, Memory memory) {
        List<Choice> choices = new ArrayList<>();
        for (Person p : people.stream().limit(6).toList()) {
            choices.add(new Choice(p.fullName() + " (" + p.employeeNo() + ")", question(NextStep.THAT_EMPLOYEE, ms),
                    pair.memory(p.id(), null, List.of())));
        }
        choices.add(new Choice(ms ? "Seluruh syarikat" : "The whole company", neutral(ms), pair.memory(null, null, List.of())));
        return early("NEEDS_CLARIFICATION", "OFFLINE", MODE_OFFLINE, ms, ask, new Clarification(ask, choices), List.of(), keep(pair, memory));
    }

    private static ReviewAnswer whichPrevious(boolean ms, Memory memory, int selected) {
        String ask = ms ? "Yang sebelumnya yang mana?" : "Which previous one do you mean?";
        UUID focus = memory == null ? null : memory.focus();
        List<Choice> choices = List.of(
                new Choice(ms ? "Bulan Dibayar sebelumnya" : "The previous Paid month", question(NextStep.PREVIOUS_MONTH, ms),
                        new Pair("PREVIOUS_PAID", null, null, selected).memory(focus, null, List.of())),
                new Choice(ms ? "Semakan sebelumnya bagi larian ini" : "The previous revision of this run", question(NextStep.PREVIOUS_REVISION, ms),
                        new Pair("REVISION", null, null, selected).memory(focus, null, List.of())));
        return early("NEEDS_CLARIFICATION", "OFFLINE", MODE_OFFLINE, ms, ask, new Clarification(ask, choices), List.of());
    }

    private static ReviewAnswer clarifyIntent(boolean ms, String mode, String modeLabel, Pair pair, Memory memory) {
        String ask = ms ? "Apa yang anda mahu saya periksa?" : "What would you like me to check?";
        List<Choice> choices = new ArrayList<>();
        for (NextStep s : List.of(NextStep.PREVIOUS_MONTH, NextStep.TOP_CONTRIBUTOR, NextStep.DEDUCTIONS, NextStep.PREVIOUS_REVISION)) {
            choices.add(new Choice(question(s, ms), question(s, ms), pair.memory(null, null, List.of())));
        }
        return early("NEEDS_CLARIFICATION", mode, modeLabel, ms, ask, new Clarification(ask, choices), List.of(), keep(pair, memory));
    }

    /** A resolved pair: the revisions both sides are read from, and anything to say about the choice. */
    private record Resolved(Pair pair, Revision selectedRevision, Side selected, Run baseRun, Revision baseRevision, Side base,
                              boolean remembered, List<String> notes) {}

    /**
     * The two saved revisions a question asks for, after every target check. Ends early, as a clarification or unavailable, rather
     * than comparing anything other than what was named.
     */
    private Resolved resolve(ReviewQuestion q, Memory memory, CompareRequest asked, List<Run> runs, Run run,
                                  List<Revision> revisions, Revision selectedRevision, Side selected, boolean ms) {
        // ---- which two saved revisions: the question's words, else the request's choice, else the conversation's pair
        refuseUnclearTargets(q, memory, runs, run, revisions, selectedRevision.revisionNo(), ms);
        boolean previousRevision = q.targets().unnumberedPreviousRevision();
        List<Integer> numbers = q.revisionNos().stream().distinct().toList();
        YearMonth namedMonth = q.months().stream().filter(m -> !m.equals(run.month())).findFirst().orElse(null);
        boolean remembered = false;
        String kind;
        if (previousRevision || q.has(Concept.REVISION_REF) && namedMonth == null && !q.has(Concept.PREVIOUS_MONTH) || !numbers.isEmpty()) {
            kind = "REVISION";
        } else if (namedMonth != null) kind = "MONTH";
        else if (q.has(Concept.PREVIOUS_MONTH)) kind = "PREVIOUS_PAID";
        else if (q.has(Concept.PREVIOUS_ONE)) {
            if (memory == null || !"REVISION".equals(memory.kind())) {
                throw stop(whichPrevious(ms, memory, selectedRevision.revisionNo()));
            }
            kind = "REVISION";
        } else if (asked != null) kind = asked.kind();
        else if (memory != null && memory.kind() != null) {
            kind = memory.kind();
            remembered = true;
        } else kind = "PREVIOUS_PAID";

        List<String> notes = new ArrayList<>();
        Run baseRun = run;
        Revision baseRevision;
        if (kind.equals("REVISION")) {
            Integer wanted = null;
            if (numbers.size() == 2) {
                int hi = Math.max(numbers.get(0), numbers.get(1));
                wanted = Math.min(numbers.get(0), numbers.get(1));
                selectedRevision = revision(revisions, hi, ms);
                selected = data.load(run, selectedRevision);
            } else if (numbers.size() == 1) {
                int n = revision(revisions, numbers.get(0), ms).revisionNo();
                if (previousRevision) {
                    // "revision 2 and the previous revision": 2 against the one before it.
                    selectedRevision = revision(revisions, n, ms);
                    selected = data.load(run, selectedRevision);
                } else if (n > selectedRevision.revisionNo()) {
                    wanted = selectedRevision.revisionNo();
                    selectedRevision = revision(revisions, n, ms);
                    selected = data.load(run, selectedRevision);
                } else {
                    wanted = n;
                }
            } else if (q.has(Concept.PREVIOUS_ONE) && memory != null && memory.baseRevisionNo() != null) {
                int before = memory.baseRevisionNo();
                wanted = revisions.stream().map(Revision::revisionNo).filter(n -> n < before).reduce((a, b) -> b).orElse(0);
            } else if (!previousRevision && asked != null && "REVISION".equals(asked.kind())) {
                wanted = asked.revisionNo();
            } else if (!previousRevision && memory != null && "REVISION".equals(memory.kind())) {
                wanted = memory.baseRevisionNo();
            }
            int current = selectedRevision.revisionNo();
            if (wanted == null) wanted = revisions.stream().map(Revision::revisionNo).filter(n -> n < current).reduce((a, b) -> b).orElse(0);
            if (wanted >= current || wanted < 1) {
                throw stop(unavailable(ms, ms ? "Tiada semakan yang lebih awal daripada semakan " + current + " untuk dibandingkan."
                        : "There is no revision earlier than revision " + current + " to compare with."));
            }
            baseRevision = revision(revisions, wanted, ms);
        } else {
            // A remembered comparison names the exact base revision; it is looked up again, never replaced by a newer one.
            Integer exact = remembered ? memory.baseRevisionNo() : null;
            if (kind.equals("MONTH")) {
                YearMonth wanted = namedMonth != null ? namedMonth
                        : asked != null && "MONTH".equals(asked.kind()) ? month(asked.month()) : memory == null ? null : memory.baseMonth();
                if (wanted == null || wanted.equals(run.month())) {
                    throw stop(unavailable(ms, ms ? "Namakan bulan lain dalam tahun gaji ini untuk dibandingkan." : "Name another month of this payroll year to compare with."));
                }
                baseRun = runs.stream().filter(r -> r.month().equals(wanted)).findFirst().orElse(null);
            } else {
                baseRun = previousPaid(runs, run.month());
                if (remembered && baseRun != null && memory.baseMonth() != null && !memory.baseMonth().equals(baseRun.month())) {
                    throw stop(unavailable(ms, ms ? "Bulan Dibayar sebelumnya telah berubah sejak soalan terakhir. Tanya semula tentang bulan sebelumnya."
                            : "The previous Paid month has changed since your last question. Ask about the previous month again."));
                }
                if (baseRun != null && !baseRun.month().equals(run.month().minusMonths(1))) {
                    notes.add((ms ? "Ini bukan bulan sejurus sebelumnya; ia bulan Dibayar terkini sebelum " : "This is not the immediately preceding month; it is the latest Paid month before ")
                            + ReviewAnalysis.monthName(run.month(), ms) + ".");
                }
            }
            UUID baseId = baseRun == null ? null : kind.equals("MONTH") ? baseRun.displayedRevision() : baseRun.approvedRevision();
            List<Revision> baseRevisions = baseRun == null ? List.of() : data.revisions(baseRun.id());
            baseRevision = baseRevisions.stream()
                    .filter(r -> exact == null ? r.id().equals(baseId) : r.revisionNo() == exact).findFirst().orElse(null);
            if (baseRevision == null || exact != null && kind.equals("PREVIOUS_PAID") && !baseRevision.id().equals(baseId)) {
                throw stop(unavailable(ms, kind.equals("MONTH")
                        ? (ms ? "Bulan yang dinamakan tiada semakan gaji yang disimpan itu." : "The named month has no such saved payroll revision.")
                        : (ms ? "Tiada bulan terdahulu yang Dibayar dengan semakan itu untuk dibandingkan." : "There is no earlier Paid month with that revision to compare with.")));
            }
        }
        Pair pair = new Pair(kind, baseRun.month(), baseRevision.revisionNo(), selectedRevision.revisionNo());
        Side base = data.load(baseRun, baseRevision);
        return new Resolved(pair, selectedRevision, selected, baseRun, baseRevision, base, remembered, notes);
    }

    // ---- one work date

    /** The pair the conversation is on, looked up again; a date in a question never chooses or changes it. */
    private record Active(String kind, Run run, Revision revision) {}

    private Active active(ReviewRequest request, Memory memory, List<Run> runs, Run run, List<Revision> revisions, int selected, boolean ms) {
        CompareRequest asked = request.compare();
        boolean remembered = asked == null && memory != null && memory.kind() != null;
        String kind = asked != null ? asked.kind() : remembered ? memory.kind() : "PREVIOUS_PAID";
        Run baseRun = switch (kind) {
            case "REVISION" -> run;
            case "MONTH" -> {
                YearMonth m = asked != null ? month(asked.month()) : memory.baseMonth();
                yield runs.stream().filter(r -> r.month().equals(m)).findFirst().orElse(null);
            }
            default -> previousPaid(runs, run.month());
        };
        Integer exact = asked != null ? asked.revisionNo() : remembered ? memory.baseRevisionNo() : null;
        List<Revision> of = baseRun == null ? List.of() : baseRun.id().equals(run.id()) ? revisions : data.revisions(baseRun.id());
        Revision base = of.stream().filter(r -> {
            if (kind.equals("REVISION")) return r.revisionNo() < selected && (exact == null || r.revisionNo() == exact);
            UUID shown = kind.equals("MONTH") ? baseRun.displayedRevision() : baseRun.approvedRevision();
            if (exact == null) return r.id().equals(shown);
            return r.revisionNo() == exact && (kind.equals("MONTH") || r.id().equals(shown));
        }).reduce((a, b) -> b).orElse(null);
        if (base != null) return new Active(kind, baseRun, base);
        if (remembered) {
            throw stop(unavailable(ms, ms ? "Perbandingan yang sedang dibincangkan tidak lagi tersedia. Pilih semula perbandingan."
                    : "The comparison this conversation was about is no longer available. Choose it again."));
        }
        return null;
    }

    /** The question that asks for one day's records, with no comparison words in it. One about money stays about money. */
    /** "9 February 2026": a choice label is shown in the transcript, so it reads as a date. */
    private static String dayLabel(LocalDate d, boolean ms) {
        return d.getDayOfMonth() + " " + ReviewAnalysis.monthName(YearMonth.from(d), ms);
    }

    private static String dayQuestion(LocalDate date, boolean money, boolean ms) {
        String ask = money ? (ms ? "Berapakah gaji pada " : "What was the pay on ")
                : ms ? "Apakah yang ditunjukkan oleh rekod pada " : "What do the records show on ";
        return ask + date + "?";
    }

    /** Asks for an amount, so that the answer for a day says there is none. */
    private static boolean aboutMoney(ReviewQuestion q) {
        return q.has(Concept.NET, Concept.GROSS, Concept.BASIC, Concept.PAY, Concept.SALARY, Concept.DEDUCTION, Concept.PCB, Concept.EPF,
                Concept.SOCSO, Concept.EIS, Concept.SKBBK, Concept.TOTAL);
    }

    private ReviewAnswer day(ReviewRequest request, ReviewQuestion q, Memory memory, List<Run> runs, Run run, List<Revision> revisions,
                             Revision selectedRevision, Side selected, boolean ms) {
        ReviewDates dates = q.dates();
        if (dates.invalid()) {
            throw stop(unavailable(ms, ms ? "Tarikh itu tidak wujud. Tulis hari, bulan dan tahun." : "That is not a real date. Write the day, month and year."));
        }
        int selectedNo = selectedRevision.revisionNo();
        Active active = active(request, memory, runs, run, revisions, selectedNo, ms);
        Pair pair = active == null ? null : new Pair(active.kind(), active.run().month(), active.revision().revisionNo(), selectedNo);
        // A date that only says which week ("the week of 10 February") comes with range set: still no single day.
        if (dates.week() && (dates.days().isEmpty() || dates.range())) {
            return week(request, q, memory, runs, run, revisions, selectedRevision, selected, active, ms);
        }
        boolean compares = namesComparison(q, run);
        // A choice cannot carry somebody who cannot be told apart, so it would answer for everyone.
        boolean unclear = q.unknownPerson() || !q.ambiguous().isEmpty();
        if (dates.range() || dates.days().size() != 1 || compares && unclear) {
            String ask = dates.days().isEmpty() && !dates.range()
                    ? (ms ? "Tarikh yang mana? Tulis hari dan bulan." : "Which date? Write the day and month.")
                    : (ms ? "Saya boleh menyemak satu tarikh pada satu masa. Tarikh yang mana?" : "I can check one date at a time. Which date?");
            // With nothing to compare with, the dates are still offered: the revision and the employee stay.
            Pair held = pair != null ? pair : new Pair(null, null, null, selectedNo);
            boolean who = unclear && (compares || dates.days().size() > 1);
            if (who) {
                ask = ms ? "Saya tidak dapat mengenal pasti pekerja itu. Pekerja yang mana, dan tarikh yang mana? Namakan seorang dan satu tarikh."
                        : "I cannot tell who you mean. Which employee, and which date? Name one employee and one date.";
            }
            List<LocalDate> offered = who || dates.range() || dates.days().size() < 2 ? List.of() : dates.days().stream().limit(4).toList();
            // A comparison the question names goes through the same target checks as any other: it is never dropped.
            Resolved named = compares ? resolve(q, memory, request.compare(), runs, run, revisions, selectedRevision, selected, ms) : null;
            if (named != null && !offered.isEmpty()) {
                throw stop(dayOrComparison(q, memory, run, named, offered, held, ms));
            }
            // Without a date to choose, the reply is only a date, so the named pair has to travel with the prompt.
            if (named != null) held = named.pair();
            Pair keptPair = held;
            List<Choice> choices = offered.stream()
                    .map(d -> new Choice(dayLabel(d, ms), dayQuestion(d, aboutMoney(q), ms), keep(keptPair, memory))).toList();
            ReviewAnswer which = early("NEEDS_CLARIFICATION", "OFFLINE", MODE_OFFLINE, ms, ask,
                    choices.isEmpty() ? null : new Clarification(ask, choices), List.of());
            Side other = named != null ? named.base() : active == null ? selected : data.load(active.run(), active.revision());
            throw stop(besideTheEmployee(which, q, memory, held, other, named != null ? named.selected() : selected, named != null, ms));
        }
        LocalDate date = dates.days().get(0);
        YearMonth month = YearMonth.from(date);
        if (date.getYear() != YEAR) {
            throw stop(unavailable(ms, ms ? "Hanya semakan gaji yang disimpan bagi tahun " + YEAR + " boleh disemak."
                    : "Only saved payroll revisions of " + YEAR + " can be checked."));
        }
        // A conversation without a comparison still has a revision and, once chosen, an employee.
        Pair kept = pair != null ? pair : new Pair(null, null, null, selectedNo);
        if (compares) {
            Resolved named = resolve(q, memory, request.compare(), runs, run, revisions, selectedRevision, selected, ms);
            throw stop(dayOrComparison(q, memory, run, named, List.of(date), kept, ms));
        }

        // Which saved revisions hold that date: those of the pair that are in its month, else that month's displayed one.
        Side base = active == null ? selected : data.load(active.run(), active.revision());
        List<Side> sides = new ArrayList<>();
        if (month.equals(run.month())) {
            sides.add(selected);
            if (active != null && active.kind().equals("REVISION")) sides.add(base);
        } else if (active != null && active.run().month().equals(month)) {
            sides.add(base);
        } else {
            Run other = runs.stream().filter(r -> r.month().equals(month)).findFirst().orElse(null);
            Revision shown = other == null ? null : data.revisions(other.id()).stream()
                    .filter(r -> r.id().equals(other.displayedRevision())).findFirst().orElse(null);
            if (shown == null) {
                throw stop(unavailable(ms, (ms ? "Tiada semakan gaji yang disimpan meliputi " : "No saved payroll revision covers ")
                        + ReviewAnalysis.monthName(month, ms) + "."));
            }
            sides.add(data.load(other, shown));
        }

        ReviewAnalysis analysis = new ReviewAnalysis(base, selected, ms, selectedRevision.id().equals(run.displayedRevision()));
        var everyone = new LinkedHashMap<UUID, Person>();
        people(selected, base).forEach(p -> everyone.put(p.id(), p));
        sides.forEach(s -> people(s, null).forEach(p -> everyone.putIfAbsent(p.id(), p)));
        List<Person> people = List.copyOf(everyone.values());
        ReviewQuestion named = ReviewQuestion.read(request.question().strip(), people, YEAR);
        Subject subject;
        try {
            subject = subject(named, memory, Intent.EMPLOYEE_NET_CHANGE, analysis, people, kept, ms);
        } catch (Stop stop) {
            throw stop(aboutTheDay(stop.answer, date, aboutMoney(q), ms));
        }
        ReviewDay day = new ReviewDay(analysis, date, ms);
        Delta shown = subject.id() == null ? null : analysis.delta(subject.id());
        UUID focus = shown != null ? subject.id() : memory == null ? null : memory.focus();
        List<String> unavailable = new ArrayList<>(List.of(ReviewDay.limit(ms)));
        unavailable.addAll(analysis.limits());
        if (subject.officer()) {
            unavailable.add(ms ? "Pegawai Gaji dikenal pasti melalui peranan akaun semasa, bukan daripada semakan yang disimpan."
                    : "The Payroll Officer is identified by the current account role, not by the saved revision.");
        }
        return new ReviewAnswer("ANSWERED", "OFFLINE", MODE_OFFLINE, ms ? "ms" : "en", null,
                shown == null ? null : new Focus(shown.who().id().toString(), shown.who().employeeNo(), shown.who().fullName()),
                day.headline(sides, subject.id(), named), day.findings(sides, subject.id()), null, List.of(), unavailable, null, List.of(),
                kept.memory(focus, memory == null ? null : memory.intent(), memory == null ? List.of() : memory.topics()));
    }

    private static boolean namesComparison(ReviewQuestion q, Run run) {
        var targets = q.targets();
        return q.months().stream().anyMatch(m -> !m.equals(run.month())) || !q.revisionNos().isEmpty() || !targets.bareNumbers().isEmpty()
                || !targets.comparedWith().isEmpty() || targets.unclearRevision() || targets.unnumberedPreviousRevision()
                || targets.otherYear() || q.has(Concept.PREVIOUS_MONTH, Concept.PREVIOUS_ONE);
    }

    /**
     * A week cannot be checked: ask for one work date, show no figures, and keep the comparison and employee for the reply. A
     * comparison the question or the request names goes through the same target checks as any other.
     */
    private ReviewAnswer week(ReviewRequest request, ReviewQuestion q, Memory memory, List<Run> runs, Run run, List<Revision> revisions,
                              Revision selectedRevision, Side selected, Active active, boolean ms) {
        Pair pair = new Pair(null, null, null, selectedRevision.revisionNo());
        Side base = selected;
        // Choices re-ask in the question's own terms.
        String asked = request.question().toLowerCase(Locale.ROOT);
        boolean thisWeek = asked.contains("this week") || asked.contains("minggu ini");
        // A requested comparison that is not there is resolved too, so that it is refused rather than dropped.
        if (namesComparison(q, run) || active == null && request.compare() != null) {
            Resolved named;
            try {
                named = resolve(q, memory, request.compare(), runs, run, revisions, selectedRevision, selected, ms);
            } catch (Stop stop) {
                // "Which revision?" and "which previous one?" offer choices that must stay about the week.
                Pair current = active == null ? pair
                        : new Pair(active.kind(), active.run().month(), active.revision().revisionNo(), selectedRevision.revisionNo());
                UUID focus = q.named().size() == 1 ? q.named().get(0) : memory == null ? null : memory.focus();
                throw stop(aboutTheWeek(stop.answer, current.memory(focus, memory == null ? null : memory.intent(),
                        memory == null ? List.of() : memory.topics()), ms, thisWeek));
            }
            pair = named.pair();
            base = named.base();
            selected = named.selected();
        } else if (active != null) {
            pair = new Pair(active.kind(), active.run().month(), active.revision().revisionNo(), selectedRevision.revisionNo());
            base = data.load(active.run(), active.revision());
        }
        ReviewAnalysis analysis = new ReviewAnalysis(base, selected, ms, selectedRevision.id().equals(run.displayedRevision()));
        List<Person> people = people(selected, base);
        boolean everyone = aboutEveryone(q);
        Subject subject;
        try {
            subject = everyone ? new Subject(null, false) : subject(ReviewQuestion.read(request.question().strip(), people, YEAR), memory,
                    Intent.EMPLOYEE_NET_CHANGE, analysis, people, pair, ms);
        } catch (Stop stop) {
            throw stop(aboutTheWeek(stop.answer, stop.answer.context(), ms, thisWeek));
        }
        UUID focus = everyone ? null : subject.id() != null ? subject.id() : memory == null ? null : memory.focus();
        String ask = ms ? "Saya hanya boleh menyemak satu hari pada satu masa, bukan seminggu atau beberapa hari. Tarikh kerja yang mana? "
                + "Tulis hari dan bulan."
                : "I can check one day at a time, not a week or several days. Which work date? Write the day and month.";
        return withFocus(early("NEEDS_CLARIFICATION", "OFFLINE", MODE_OFFLINE, ms, ask, null, List.of(),
                pair.memory(focus, memory == null ? null : memory.intent(), memory == null ? List.of() : memory.topics())), analysis, focus);
    }

    /** Names the employee a date prompt is still about, only if the compared revisions have them. */
    private static ReviewAnswer withFocus(ReviewAnswer a, ReviewAnalysis analysis, UUID id) {
        Delta d = id == null ? null : analysis.delta(id);
        if (d == null) return a;
        Focus focus = new Focus(d.who().id().toString(), d.who().employeeNo(), d.who().fullName());
        return new ReviewAnswer(a.status(), a.mode(), a.modeLabel(), a.language(), a.comparison(), focus, a.headline(), a.findings(),
                a.reconciliation(), a.contributors(), a.unavailable(), a.clarification(), a.followUps(), a.context());
    }

    private static final Pattern EVERYONE = Pattern.compile("\\b(?:who|everyone|everybody|anyone|anybody|all (?:the )?(?:employees|staff)|"
            + "company|total|team|staff|employees|siapa|semua|syarikat|keseluruhan)\\b");

    /** The question is about the whole company, so the conversation's employee does not carry into it. */
    private static boolean aboutEveryone(ReviewQuestion q) {
        return q.named().isEmpty() && !q.has(Concept.PRONOUN_REF) && EVERYONE.matcher(q.dates().text()).find();
    }

    /**
     * The employee a date prompt or choice is about: the one the question names, else the conversation's. A question about
     * everyone, or about somebody who cannot be told apart, keeps nobody.
     */
    private UUID askedAbout(ReviewQuestion q, Memory memory) {
        if (q.named().size() == 1) return q.named().get(0);
        if (q.named().isEmpty() && q.has(Concept.OFFICER)) return data.officerEmployeeId().orElse(null);
        boolean nobody = aboutEveryone(q) || q.unknownPerson() || !q.ambiguous().isEmpty() || q.named().size() > 1;
        return nobody || memory == null ? null : memory.focus();
    }

    /**
     * "Which date?" keeps and names the employee the reply will be about. {@code newPair} says that the question named the pair,
     * so the prompt has to carry it even when there is nobody to keep.
     */
    private ReviewAnswer besideTheEmployee(ReviewAnswer a, ReviewQuestion q, Memory memory, Pair pair, Side base, Side selected,
                                           boolean newPair, boolean ms) {
        UUID id = askedAbout(q, memory);
        if (!newPair && id == null && (memory == null || memory.focus() == null)) return a;
        ReviewAnalysis analysis = new ReviewAnalysis(base, selected, ms, true);
        if (id != null && analysis.delta(id) == null) id = null;
        ReviewMemory context = pair.memory(id, memory == null ? null : memory.intent(), memory == null ? List.of() : memory.topics());
        Clarification asked = a.clarification() == null ? null : new Clarification(a.clarification().question(),
                a.clarification().choices().stream().map(c -> new Choice(c.label(), c.question(), context)).toList());
        ReviewAnswer kept = new ReviewAnswer(a.status(), a.mode(), a.modeLabel(), a.language(), null, null, a.headline(), a.findings(),
                null, a.contributors(), a.unavailable(), asked, a.followUps(), context);
        return withFocus(kept, analysis, id);
    }

    /** A clarification of a weekly question (who, or compared with what): no choice may lead to month figures. */
    private static ReviewAnswer aboutTheWeek(ReviewAnswer a, ReviewMemory context, boolean ms, boolean thisWeek) {
        if (a.clarification() == null) return a;
        String week = ms ? (thisWeek ? "minggu ini" : "minggu lepas") : (thisWeek ? "this week" : "last week");
        List<Choice> choices = a.clarification().choices().stream().map(c -> new Choice(c.label(),
                c.context() == null || c.context().focusEmployeeId() == null
                        ? (ms ? "Bagaimana dengan " : "What about ") + week + "?"
                        : (ms ? "Bagaimana dengan pekerja itu " : "What about that employee ") + week + "?", c.context())).toList();
        return new ReviewAnswer(a.status(), a.mode(), a.modeLabel(), a.language(), null, null, a.headline(), List.of(), null, List.of(),
                List.of(), new Clarification(a.clarification().question(), choices), List.of(), context);
    }

    /** "Which employee?" for a day question: every choice keeps asking about that day. */
    private static ReviewAnswer aboutTheDay(ReviewAnswer a, LocalDate date, boolean money, boolean ms) {
        if (a.clarification() == null) return a;
        List<Choice> choices = a.clarification().choices().stream().map(c -> new Choice(c.label(),
                c.context() == null || c.context().focusEmployeeId() == null ? dayQuestion(date, money, ms)
                        : (money ? (ms ? "Berapakah gaji pekerja itu pada " : "What was that employee's pay on ")
                                : ms ? "Apakah yang ditunjukkan oleh rekod bagi pekerja itu pada " : "What do the records show for that employee on ")
                                + date + "?", c.context())).toList();
        return new ReviewAnswer(a.status(), a.mode(), a.modeLabel(), a.language(), null, null, a.headline(), List.of(), null, List.of(),
                List.of(), new Clarification(a.clarification().question(), choices), List.of(), a.context());
    }

    /**
     * Dates and a comparison in one question are different questions: offer the comparison and each date exactly. A revision
     * comparison is also where a day's records are read from, so the dates keep the two named revisions; a comparison of whole
     * months is only offered, and the dates keep {@code held}, the pair of the conversation.
     */
    private ReviewAnswer dayOrComparison(ReviewQuestion q, Memory memory, Run run, Resolved named, List<LocalDate> dates, Pair held,
                                         boolean ms) {
        String ask = dates.size() == 1
                ? (ms ? "Itu menamakan satu tarikh dan juga satu perbandingan. Rekod sehari dan perbandingan bulanan ialah soalan yang berbeza. Yang mana dahulu?"
                        : "That names a date and a comparison. A day's records and a month comparison are different questions. Which first?")
                : (ms ? "Itu menamakan satu perbandingan dan lebih daripada satu tarikh. Saya boleh menyemak satu tarikh pada satu masa. Yang mana dahulu?"
                        : "That names a comparison and more than one date. I can check one date at a time. Which first?");
        Pair pair = named.pair();
        boolean revisions = pair.kind().equals("REVISION");
        String label = revisions
                ? (ms ? "Semakan " + pair.selectedRevisionNo() + " berbanding semakan " : "Revision " + pair.selectedRevisionNo() + " compared with revision ")
                + pair.baseRevisionNo()
                : (ms ? "Perbandingan sebulan penuh: " : "Compare whole months: ") + ReviewAnalysis.monthName(run.month(), ms)
                + (ms ? " berbanding " : " with ") + ReviewAnalysis.monthName(pair.baseMonth(), ms);
        ReviewAnalysis analysis = new ReviewAnalysis(named.base(), named.selected(), ms, true);
        UUID asked = askedAbout(q, memory);
        UUID focus = asked != null && analysis.delta(asked) != null ? asked : null;
        ReviewMemory records = (revisions ? pair : held).memory(focus, memory == null ? null : memory.intent(),
                memory == null ? List.of() : memory.topics());
        List<Choice> choices = new ArrayList<>();
        choices.add(new Choice(label, neutral(ms), pair.memory(focus, null, List.of())));
        for (LocalDate d : dates) {
            choices.add(new Choice((ms ? "Rekod pada " : "The records for ") + dayLabel(d, ms), dayQuestion(d, aboutMoney(q), ms), records));
        }
        // A date typed instead of chosen keeps the same pair and employee as the date choices.
        return withFocus(early("NEEDS_CLARIFICATION", "OFFLINE", MODE_OFFLINE, ms, ask, new Clarification(ask, choices), List.of(), records),
                analysis, focus);
    }

    // ---- comparison targets

    /** Ends with a clarification, or as unavailable, when what the question names cannot be compared exactly as named. */
    private void refuseUnclearTargets(ReviewQuestion q, Memory memory, List<Run> runs, Run run, List<Revision> revisions, int selected,
                                      boolean ms) {
        var targets = q.targets();
        if (targets.otherYear()) {
            throw stop(unavailable(ms, ms ? "Hanya semakan gaji yang disimpan bagi tahun " + YEAR + " boleh dibandingkan."
                    : "Only saved payroll revisions of " + YEAR + " can be compared."));
        }
        List<Integer> numbers = q.revisionNos().stream().distinct().toList();
        List<YearMonth> mentioned = q.months().stream().distinct().toList();
        List<YearMonth> others = mentioned.stream().filter(m -> !m.equals(run.month())).toList();
        boolean byRevision = !numbers.isEmpty() || targets.unnumberedPreviousRevision();
        String month = ReviewAnalysis.monthName(run.month(), ms);
        String ask = null;
        if (targets.unclearRevision()) {
            ask = ms ? "Semakan yang mana? Namakan dengan nombornya." : "Which revision? Name it by its number.";
        } else if (!targets.bareNumbers().isEmpty()) {
            ask = ms ? "Adakah nombor itu nombor semakan?" : "Are those numbers revision numbers?";
        } else if (byRevision && (!others.isEmpty() || q.has(Concept.PREVIOUS_MONTH))) {
            ask = ms ? "Itu menamakan semakan dan juga bulan. Perbandingan semakan kekal dalam " + month + ". Yang mana satu?"
                    : "That names both a revision and a month. A revision comparison stays within " + month + ". Which do you mean?";
        } else if (others.size() > 1) {
            ask = ms ? "Siasatan ini membandingkan " + month + " dengan satu bulan lain pada satu masa. Yang mana satu? "
                    + "Untuk membandingkan dua bulan lain, buka larian salah satu daripadanya."
                    : "This review compares " + month + " with one other month at a time. Which one? To compare two other months, "
                    + "open the run of one of them.";
        } else if (q.has(Concept.PREVIOUS_MONTH) && others.size() == 1
                && (previousPaid(runs, run.month()) == null || !others.get(0).equals(previousPaid(runs, run.month()).month()))) {
            ask = ms ? "Bulan yang dinamakan bukan bulan Dibayar sebelumnya. Yang mana satu?"
                    : "The month you named is not the previous Paid month. Which do you mean?";
        } else if (numbers.size() > 2) {
            ask = ms ? "Dua semakan boleh dibandingkan pada satu masa. Yang mana dua?" : "Two revisions can be compared at a time. Which two?";
        } else if (q.revisionNos().size() > 1 && numbers.size() == 1 && q.has(Concept.COMPARE)) {
            ask = ms ? "Anda menamakan semakan yang sama dua kali. Bandingkan semakan " + selected + " dengan yang mana?"
                    : "You named the same revision twice. Compare revision " + selected + " with which one?";
        } else if (numbers.size() == 1 && numbers.get(0) == selected && !targets.unnumberedPreviousRevision()) {
            ask = ms ? "Semakan " + selected + " ialah yang sedang disemak. Bandingkan dengan yang mana?"
                    : "Revision " + selected + " is the one being reviewed. Compare it with which one?";
        } else if (!byRevision && others.isEmpty() && !q.has(Concept.PREVIOUS_MONTH)
                && (targets.comparedWith().contains(run.month()) || q.months().size() > 1 && q.has(Concept.COMPARE))) {
            ask = ms ? month + " ialah bulan yang sedang disemak. Bandingkan dengan yang mana?"
                    : month + " is the month being reviewed. Compare it with which one?";
        } else if (!byRevision && mentioned.size() == 1 && q.months().size() > 1 && targets.comparedWith().containsAll(others)
                && q.has(Concept.COMPARE)) {
            String twice = ReviewAnalysis.monthName(others.get(0), ms);
            ask = ms ? "Anda menamakan " + twice + " dua kali. Bandingkan " + month + " dengan " + twice + "?"
                    : "You named " + twice + " twice. Compare " + month + " with " + twice + "?";
        }
        if (ask == null) return;
        List<Choice> choices = targetChoices(q, memory, runs, run, revisions, selected, others, ms);
        if (choices.isEmpty()) {
            throw stop(unavailable(ms, ms ? "Tiada semakan atau bulan lain yang boleh dibandingkan seperti yang dinamakan."
                    : "There is no other revision or month to compare with as named."));
        }
        throw stop(early("NEEDS_CLARIFICATION", "OFFLINE", MODE_OFFLINE, ms, ask, new Clarification(ask, choices), List.of()));
    }

    /** Exact pairs the server holds: earlier revisions of this run, then the named or previous months. */
    private List<Choice> targetChoices(ReviewQuestion q, Memory memory, List<Run> runs, Run run, List<Revision> revisions, int selected,
                                       List<YearMonth> others, boolean ms) {
        UUID focus = q.named().size() == 1 ? q.named().get(0) : memory == null ? null : memory.focus();
        List<Choice> out = new ArrayList<>();
        boolean aboutRevisions = !q.revisionNos().isEmpty() || !q.targets().bareNumbers().isEmpty() || q.targets().unclearRevision()
                || q.targets().unnumberedPreviousRevision();
        if (aboutRevisions) {
            revisions.stream().map(Revision::revisionNo).filter(n -> n < selected).sorted((a, b) -> b - a).limit(4).forEach(n -> out.add(
                    new Choice((ms ? "Semakan " + selected + " berbanding semakan " : "Revision " + selected + " compared with revision ") + n,
                            neutral(ms), new Pair("REVISION", run.month(), n, selected).memory(focus, null, List.of()))));
        }
        for (YearMonth m : others.stream().limit(3).toList()) {
            if (runs.stream().anyMatch(r -> r.month().equals(m) && r.displayedRevision() != null)) {
                out.add(new Choice(ReviewAnalysis.monthName(run.month(), ms) + (ms ? " berbanding " : " compared with ")
                        + ReviewAnalysis.monthName(m, ms), neutral(ms), new Pair("MONTH", m, null, selected).memory(focus, null, List.of())));
            }
        }
        if ((others.isEmpty() || q.has(Concept.PREVIOUS_MONTH)) && previousPaid(runs, run.month()) != null) {
            out.add(new Choice(ms ? "Bulan Dibayar sebelumnya" : "The previous Paid month", neutral(ms),
                    new Pair("PREVIOUS_PAID", null, null, selected).memory(focus, null, List.of())));
        }
        return out;
    }
}
