package com.portfolio.hrpayroll.payroll.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.portfolio.hrpayroll.payroll.review.ReviewData.Employee;
import com.portfolio.hrpayroll.payroll.review.ReviewData.Revision;
import com.portfolio.hrpayroll.payroll.review.ReviewData.Run;
import com.portfolio.hrpayroll.payroll.review.ReviewData.Side;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.Choice;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.CompareRequest;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.ReviewAnswer;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.ReviewMemory;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.ReviewRequest;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;

/** A week is not a day: weekly questions ask for one work date and show no month figures. No database: saved revisions are stubbed. */
class ReviewWeekTest {
    private static final String[] WEEKLY = {"What about overtime last week?", "What about overtime this week?",
            "Bagaimana dengan kerja lebih masa minggu lepas?", "Bagaimana dengan kerja lebih masa minggu lalu?",
            "Bagaimana dengan kerja lebih masa minggu ini?"};

    private final UUID first = UUID.randomUUID(), second = UUID.randomUUID();
    private final ReviewData data = mock(ReviewData.class);
    private ReviewService service;

    @BeforeEach
    void setUp() {
        Answer<Object> offline = call -> call.getMethod().getReturnType() == ReviewPlanning.Outcome.class
                ? new ReviewPlanning.Outcome(null, false) : Mockito.RETURNS_DEFAULTS.answer(call);
        service = new ReviewService(data, mock(ReviewPlanning.class, offline));

        Revision january = new Revision(UUID.randomUUID(), 1);
        List<Revision> february = List.of(new Revision(UUID.randomUUID(), 1), new Revision(UUID.randomUUID(), 2));
        Run jan = new Run(UUID.randomUUID(), YearMonth.of(2026, 1), "PAID", january.id(), january.id());
        Run feb = new Run(UUID.randomUUID(), YearMonth.of(2026, 2), "DRAFT", null, february.get(1).id());
        when(data.runs()).thenReturn(List.of(jan, feb));
        when(data.revisions(jan.id())).thenReturn(List.of(january));
        when(data.revisions(feb.id())).thenReturn(february);
        when(data.load(any(), any())).thenAnswer(call -> {
            Run run = call.getArgument(0);
            Map<UUID, Employee> people = new LinkedHashMap<>();
            people.put(first, new Employee(first, "EMP-0001", "Aina Test", true, List.of(), saved(run.month(), 30, 45)));
            people.put(second, new Employee(second, "EMP-0002", "Badrul Test", true, List.of(), saved(run.month(), 60, 90)));
            return new Side(run.month(), call.<Revision>getArgument(1).revisionNo(), run.status(), people, BigDecimal.ZERO,
                    BigDecimal.ZERO, BigDecimal.ZERO);
        });
    }

    /** No amounts anywhere; approved overtime on the 9th and 10th tells the two days and the two people apart. */
    private static Map<String, Object> saved(YearMonth month, int onTheNinth, int onTheTenth) {
        Map<String, Object> deductions = Map.of("epf", "0.00", "socso", "0.00", "skbbk", "0.00", "eis", "0.00", "pcb", "0.00");
        List<Map<String, Object>> overtime = List.of(line(month.atDay(9), onTheNinth), line(month.atDay(10), onTheTenth));
        return Map.of("basicPay", Map.of("monthlyBasic", "0.00"), "overtime", Map.of("lines", overtime), "totals",
                Map.of("basicPayable", "0.00", "overtimePay", "0.00", "gross", "0.00", "employeeDeductions", deductions,
                        "totalDeductions", "0.00", "netPay", "0.00"));
    }

    private static Map<String, Object> line(LocalDate date, int minutes) {
        return Map.of("workDate", date.toString(), "minutes", minutes, "monthlyBasic", "0.00");
    }

    private ReviewAnswer ask(String question, ReviewMemory context) {
        return service.answer("2026-02", new ReviewRequest(question, null, context == null ? null : context.selectedRevisionNo(), null, context));
    }

    private static void asksForADate(ReviewAnswer a, String q) {
        assertThat(a.status()).as(q + " -> " + a.headline()).isEqualTo("NEEDS_CLARIFICATION");
        assertThat(a.headline()).as(q).containsAnyOf("one day at a time", "satu hari pada satu masa").doesNotContain("RM");
        assertThat(a.comparison()).as(q).isNull();
        assertThat(a.reconciliation()).as(q).isNull();
        assertThat(a.findings()).as(q).isEmpty();
        assertThat(a.contributors()).as(q).isEmpty();
    }

    @Test
    void aWeeklyQuestionShowsNoMonthFiguresAndAsksForOneWorkDate() {
        for (String q : WEEKLY) {
            asksForADate(ask(q, null), q);
        }
    }

    @Test
    void aDateThatOnlySaysWhichWeekStillAsksForOneWorkDate() {
        ReviewMemory before = ask("Why did Badrul's net pay change compared with revision 1?", null).context();
        for (String q : new String[] {"What about overtime in the week of 10 February?",
                "Bagaimana dengan kerja lebih masa minggu bermula 9 Februari?"}) {
            ReviewAnswer a = ask(q, before);
            asksForADate(a, q);
            assertThat(a.context().baseRevisionNo()).as(q).isEqualTo(1);
            assertThat(a.context().focusEmployeeId()).as(q).isEqualTo(second.toString());
        }
    }

    @Test
    void theEmployeeAndComparisonStayForTheDateInTheReply() {
        ReviewAnswer before = ask("Why did Badrul's net pay change compared with revision 1?", null);
        assertThat(before.status()).isEqualTo("ANSWERED");
        for (String q : WEEKLY) {
            ReviewAnswer a = ask(q, before.context());
            asksForADate(a, q);
            assertThat(a.context().focusEmployeeId()).as(q).isEqualTo(second.toString());
            assertThat(a.context().comparisonKind()).as(q).isEqualTo("REVISION");
            assertThat(a.context().baseRevisionNo()).as(q).isEqualTo(1);
            assertThat(a.context().selectedRevisionNo()).as(q).isEqualTo(2);

            ReviewAnswer day = ask("10 February", a.context());
            assertThat(day.status()).as(q).isEqualTo("ANSWERED");
            assertThat(day.comparison()).as(q).isNull();
            assertThat(day.focus().employeeId()).as(q).isEqualTo(second.toString());
            assertThat(day.context().baseRevisionNo()).as(q).isEqualTo(1);
        }
    }

    @Test
    void aFirstQuestionKeepsThePersonComparisonAndDropdownChoiceItNames() {
        ReviewAnswer named = ask("Did Badrul work overtime last week?", null);
        assertThat(named.context().focusEmployeeId()).isEqualTo(second.toString());
        assertThat(named.context().comparisonKind()).isEqualTo("PREVIOUS_PAID");

        ReviewAnswer month = ask("Overtime last week compared with January?", null);
        assertThat(month.context().comparisonKind()).isEqualTo("MONTH");
        assertThat(month.context().baseMonth()).isEqualTo("2026-01");

        ReviewAnswer chosen = service.answer("2026-02",
                new ReviewRequest("Overtime this week?", null, 2, new CompareRequest("REVISION", null, 1), null));
        assertThat(chosen.context().comparisonKind()).isEqualTo("REVISION");
        assertThat(chosen.context().baseRevisionNo()).isEqualTo(1);
    }

    @Test
    void anUnclearPersonInAWeeklyQuestionIsChosenWithoutShowingMonthFigures() {
        for (String q : new String[] {"Did that employee work overtime last week?", "Adakah pekerja itu kerja lebih masa minggu lepas?"}) {
            ReviewAnswer which = ask(q, null);
            assertThat(which.status()).as(q).isEqualTo("NEEDS_CLARIFICATION");
            for (Choice c : which.clarification().choices()) {
                ReviewAnswer next = ask(c.question(), c.context());
                asksForADate(next, c.question());
                assertThat(next.context().focusEmployeeId()).as(c.label()).isEqualTo(c.context().focusEmployeeId());
            }
        }
    }

    @Test
    void choosingWhatToCompareWithInAWeeklyQuestionNeverShowsMonthFigures() {
        ReviewMemory aboutBadrul = ask("Why did Badrul's net pay change compared with revision 1?", null).context();
        for (String q : new String[] {"Overtime last week compared with the previous one?",
                "Overtime last week compared with the first revision?", "Overtime this week compared with revision 2?",
                "Kerja lebih masa minggu lepas berbanding yang sebelumnya?", "Kerja lebih masa minggu lalu berbanding semakan pertama?",
                "Kerja lebih masa minggu ini berbanding semakan 2?"}) {
            for (ReviewMemory context : new ReviewMemory[] {null, aboutBadrul}) {
                // With a revision comparison already active, "the previous one" is not unclear.
                if (context != null && (q.contains("previous one") || q.contains("yang sebelumnya"))) continue;
                ReviewAnswer which = ask(q, context);
                assertThat(which.status()).as(q).isEqualTo("NEEDS_CLARIFICATION");
                assertThat(which.comparison()).as(q).isNull();
                assertThat(which.context().focusEmployeeId()).as(q).isEqualTo(context == null ? null : second.toString());
                assertThat(which.clarification().choices()).as(q).isNotEmpty();
                for (Choice c : which.clarification().choices()) {
                    ReviewAnswer next = ask(c.question(), c.context());
                    asksForADate(next, q + " / " + c.label());
                    assertThat(next.context().comparisonKind()).as(c.label()).isEqualTo(c.context().comparisonKind());
                    assertThat(next.context().focusEmployeeId()).as(c.label()).isEqualTo(c.context().focusEmployeeId());
                }
            }
        }
    }

    @Test
    void choosingBetweenTwoPeopleInAWeeklyQuestionKeepsTheTwoRevisions() {
        ReviewMemory before = ask("Show what changed compared with revision 1.", null).context();
        for (String q : new String[] {"Did Test work overtime last week?", "Adakah Test kerja lebih masa minggu lepas?"}) {
            ReviewAnswer which = ask(q, before);
            assertThat(which.status()).as(q).isEqualTo("NEEDS_CLARIFICATION");
            assertThat(which.comparison()).as(q).isNull();
            for (Choice c : which.clarification().choices()) {
                ReviewAnswer next = ask(c.question(), c.context());
                asksForADate(next, q + " / " + c.label());
                assertThat(next.context().comparisonKind()).as(c.label()).isEqualTo("REVISION");
                assertThat(next.context().baseRevisionNo()).as(c.label()).isEqualTo(1);
                assertThat(next.context().focusEmployeeId()).as(c.label()).isEqualTo(c.context().focusEmployeeId());
            }
        }
    }

    @Test
    void twoSelectedRevisionsAndTheEmployeeSurviveWeekThenDateThenFollowUp() {
        String[][] talks = {
                {"Why did Badrul's net pay change compared with revision 1?", "What about overtime last week?", "10 February",
                        "Why did that employee's net pay change?"},
                {"Kenapa gaji bersih Badrul berubah berbanding semakan 1?", "Bagaimana dengan kerja lebih masa minggu lepas?",
                        "10 Februari", "Kenapa gaji bersih pekerja itu berubah?"}};
        for (String[] talk : talks) {
            ReviewMemory context = ask(talk[0], null).context();
            ReviewAnswer week = ask(talk[1], context);
            asksForADate(week, talk[1]);
            ReviewAnswer day = ask(talk[2], week.context());
            assertThat(day.status()).as(talk[2]).isEqualTo("ANSWERED");
            ReviewAnswer after = ask(talk[3], day.context());
            assertThat(after.status()).as(talk[3]).isEqualTo("ANSWERED");
            assertThat(after.comparison().kind()).isEqualTo("REVISION");
            assertThat(after.comparison().base().revisionNo()).isEqualTo(1);
            assertThat(after.comparison().selected().revisionNo()).isEqualTo(2);
            assertThat(after.focus().employeeId()).isEqualTo(second.toString());
        }
    }

    @Test
    void aFirstRunWithOneRevisionNeedsNoComparison() {
        onlyJanuary();
        for (String q : WEEKLY) {
            ReviewAnswer a = service.answer("2026-01", new ReviewRequest(q, null, null, null, null));
            asksForADate(a, q);
            assertThat(a.context().comparisonKind()).as(q).isNull();
            ReviewAnswer day = service.answer("2026-01", new ReviewRequest("10 January", null, 1, null, a.context()));
            assertThat(day.status()).as(q + " -> " + day.headline()).isEqualTo("ANSWERED");
            assertThat(day.comparison()).as(q).isNull();
        }
    }

    @Test
    void aComparisonThatIsNotThereStaysUnavailableForAWeek() {
        onlyJanuary();
        for (String q : new String[] {"What about overtime last week?", "Bagaimana dengan kerja lebih masa minggu lepas?"}) {
            ReviewAnswer a = service.answer("2026-01", new ReviewRequest(q, null, 1, new CompareRequest("REVISION", null, 1), null));
            assertThat(a.status()).as(q).isEqualTo("UNAVAILABLE");
            assertThat(a.comparison()).as(q).isNull();
        }
    }

    private void onlyJanuary() {
        Revision only = new Revision(UUID.randomUUID(), 1);
        Run run = new Run(UUID.randomUUID(), YearMonth.of(2026, 1), "DRAFT", null, only.id());
        when(data.runs()).thenReturn(List.of(run));
        when(data.revisions(run.id())).thenReturn(List.of(only));
    }

    @Test
    void ordinaryMonthComparisonsStillWork() {
        for (String q : new String[] {"Why did net payroll change compared with last month?",
                "Kenapa jumlah gaji bersih berubah berbanding bulan lepas?", "Kenapa gaji bersih berubah berbanding bulan lalu?"}) {
            ReviewAnswer a = ask(q, null);
            assertThat(a.status()).as(q).isEqualTo("ANSWERED");
            assertThat(a.comparison().base().wageMonth()).as(q).isEqualTo("2026-01");
        }
    }

    @Test
    void anUnrelatedQuestionAboutAWeekStaysUnsupported() {
        for (String q : new String[] {"What is the weather like this week?", "Who won the match last week?", "Cuaca minggu ini bagaimana?"}) {
            assertThat(ask(q, null).status()).as(q).isEqualTo("UNSUPPORTED_QUESTION");
        }
    }

    @Test
    void aMonthThatOnlySaysWhichWeekDoesNotReplaceTheComparison() {
        ReviewAnswer before = ask("Why did Badrul's net pay change compared with revision 1?", null);
        for (String q : new String[] {"What about overtime in the first week of January?", "Overtime last week in January?",
                "Bagaimana dengan kerja lebih masa minggu pertama Januari?"}) {
            ReviewAnswer a = ask(q, before.context());
            asksForADate(a, q);
            assertThat(a.context().comparisonKind()).as(q).isEqualTo("REVISION");
            assertThat(a.context().baseRevisionNo()).as(q).isEqualTo(1);
        }
        assertThat(ask("Overtime last week compared with January?", before.context()).context().comparisonKind()).isEqualTo("MONTH");
    }

    @Test
    void choicesReAskInTheQuestionsOwnTerms() {
        assertThat(ask("Did that employee work overtime this week?", null).clarification().choices()).allSatisfy(
                c -> assertThat(c.question()).contains("this week"));
        assertThat(ask("Adakah pekerja itu kerja lebih masa minggu ini?", null).clarification().choices()).allSatisfy(
                c -> assertThat(c.question()).contains("minggu ini"));
    }

    @Test
    void weekendsSeveralDaysAndNumberedWeeksShowNoMonthFigures() {
        for (String q : new String[] {"What about overtime last weekend?", "What about overtime the last few days?",
                "What about overtime in week 3?", "Bagaimana dengan kerja lebih masa minggu sudah?",
                "Bagaimana dengan kerja lebih masa hujung minggu lepas?", "Bagaimana dengan kerja lebih masa beberapa hari lalu?"}) {
            asksForADate(ask(q, null), q);
        }
    }

    @Test
    void aBareWeekFollowUpKeepsTheComparisonAndEmployee() {
        ReviewMemory before = ask("Why did Badrul's net pay change compared with revision 1?", null).context();
        for (String q : new String[] {"And last week?", "Dan minggu lepas?", "Last weekend?", "And the last few days?", "Week 3?",
                "Macam mana pula minggu sudah?", "Why last week?", "How about hujung minggu ini?"}) {
            ReviewAnswer a = ask(q, before);
            asksForADate(a, q);
            assertThat(a.context().comparisonKind()).as(q).isEqualTo("REVISION");
            assertThat(a.context().baseRevisionNo()).as(q).isEqualTo(1);
            assertThat(a.context().selectedRevisionNo()).as(q).isEqualTo(2);
            assertThat(a.context().focusEmployeeId()).as(q).isEqualTo(second.toString());
            assertThat(ask(q, null).status()).as(q + " without context").isEqualTo("UNSUPPORTED_QUESTION");
        }
    }

    @Test
    void anUnrelatedQuestionAboutAWeekStaysUnsupportedInAConversation() {
        ReviewMemory before = ask("Why did Badrul's net pay change compared with revision 1?", null).context();
        for (String q : new String[] {"What about the weather last week?", "Who won the match last weekend?",
                "Show me the news from the last few days.", "Bagaimana dengan cuaca minggu lepas?", "How about lunch this week?"}) {
            assertThat(ask(q, before).status()).as(q).isEqualTo("UNSUPPORTED_QUESTION");
            assertThat(ask(q, null).status()).as(q).isEqualTo("UNSUPPORTED_QUESTION");
        }
    }

    @Test
    void theDatePromptNamesTheRetainedEmployeeAndSoDoesTheReply() {
        ReviewMemory before = ask("Why did Badrul's net pay change compared with revision 1?", null).context();
        for (String q : new String[] {"What about overtime last week?", "Dan minggu lepas?", "What about overtime yesterday?",
                "Overtime on 9 February and 10 February?"}) {
            ReviewAnswer a = ask(q, before);
            assertThat(a.status()).as(q).isEqualTo("NEEDS_CLARIFICATION");
            assertThat(a.focus()).as(q).isNotNull();
            assertThat(a.focus().employeeId()).as(q).isEqualTo(second.toString());
            assertThat(a.focus().employeeNo()).as(q).isEqualTo("EMP-0002");
            assertThat(a.focus().fullName()).as(q).isEqualTo("Badrul Test");
            assertThat(ask("10 February", a.context()).focus()).as(q).isEqualTo(a.focus());
        }
        assertThat(ask("What about overtime last week?", null).focus()).isNull();
        assertThat(ask("What about overtime yesterday?", null).focus()).isNull();
        // Another person is asked about: the earlier one is not put beside "Which date?".
        assertThat(ask("Did Aina work overtime yesterday?", before).focus().fullName()).isEqualTo("Aina Test");
    }

    @Test
    void anEmployeeOutsideTheComparedRevisionsIsNeverNamed() {
        ReviewMemory stranger = new ReviewMemory("REVISION", "2026-02", 1, 2, UUID.randomUUID().toString(), null, List.of());
        for (String q : new String[] {"What about total overtime last week?", "What about overtime yesterday?"}) {
            ReviewAnswer a = ask(q, stranger);
            assertThat(a.focus()).as(q).isNull();
        }
    }

    @Test
    void theDatePromptWording() {
        assertThat(ask("What about overtime last week?", null).headline()).isEqualTo(
                "I can check one day at a time, not a week or several days. Which work date? Write the day and month.");
        assertThat(ask("Bagaimana dengan kerja lebih masa minggu lepas?", null).headline()).isEqualTo(
                "Saya hanya boleh menyemak satu hari pada satu masa, bukan seminggu atau beberapa hari. Tarikh kerja yang mana? "
                        + "Tulis hari dan bulan.");
    }

    /** The examples the review guide and README give. */
    @Test
    void theDocumentedWeeklyPhrasesAskForADate() {
        for (String phrase : new String[] {"in the past two weeks", "two weeks ago", "in the week of 10 February",
                "in the first week of January"}) {
            String q = "What about overtime " + phrase + "?";
            asksForADate(ask(q, null), q);
        }
        String q = "Bagaimana dengan kerja lebih masa minggu bermula 9 Februari?";
        asksForADate(ask(q, null), q);
    }

    @Test
    void aSundayDateKeepsItsDate() {
        for (String q : new String[] {"Kerja lebih masa pada hari Minggu 8 Februari?", "Kerja lebih masa pada Minggu 8 Februari?"}) {
            ReviewAnswer a = ask(q, null);
            assertThat(a.headline()).as(q).contains("8 Februari 2026");
        }
    }

    @Test
    void moreSpansAndFollowUpsAskForADate() {
        ReviewAnswer before = ask("Why did Badrul's net pay change compared with revision 1?", null);
        for (String q : new String[] {"And two weeks ago?", "And 3 weeks ago?", "And the week before last?", "What about last week instead?",
                "What happened last week?", "Dan minggu lepas sahaja?", "Overtime in the last five weeks?", "Overtime in the last ten days?",
                "Overtime ten days ago?", "Overtime in the last full week?", "Overtime for the whole week?", "Overtime in the last fortnight?",
                "Overtime in the last 2 or 3 days?", "Kerja lebih masa minggu yg lepas?", "Kerja lebih masa minggu yang baru lalu?",
                "Kerja lebih masa sepuluh hari lepas?"}) {
            ReviewAnswer a = ask(q, before.context());
            assertThat(a.status()).as(q).isEqualTo("NEEDS_CLARIFICATION");
            assertThat(a.comparison()).as(q).isNull();
            assertThat(a.headline()).as(q).doesNotContain("RM");
        }
        ReviewAnswer leave = ask("Did several days of unpaid leave reduce net pay?", before.context());
        assertThat(leave.headline()).doesNotContain("one day at a time");
    }

    @Test
    void aCompanyWideDatePromptKeepsNoEmployee() {
        ReviewAnswer before = ask("Why did Badrul's net pay change compared with revision 1?", null);
        for (String q : new String[] {"Who worked overtime last week?", "What about total overtime last week?",
                "Did everyone work overtime yesterday?", "Siapa kerja lebih masa minggu lepas?"}) {
            ReviewAnswer a = ask(q, before.context());
            assertThat(a.focus()).as(q).isNull();
            assertThat(a.context().focusEmployeeId()).as(q).isNull();
            assertThat(a.context().baseRevisionNo()).as(q).isEqualTo(1);
        }
    }

    @Test
    void aDatePromptAboutAnotherEmployeeCarriesThatEmployee() {
        ReviewAnswer before = ask("Why did Badrul's net pay change compared with revision 1?", null);
        ReviewAnswer prompt = ask("Did Aina work overtime yesterday?", before.context());
        assertThat(prompt.focus().fullName()).isEqualTo("Aina Test");
        assertThat(ask("10 February", prompt.context()).focus().fullName()).isEqualTo("Aina Test");
        ReviewAnswer dates = ask("Did Aina work overtime on 9 February and 10 February?", before.context());
        assertThat(dates.clarification().choices()).allSatisfy(
                c -> assertThat(c.context().focusEmployeeId()).isEqualTo(prompt.context().focusEmployeeId()));
    }

    /** As the screen sends it: the chosen answer language, and the context's revision. */
    private ReviewAnswer ask(String month, String language, String question, ReviewMemory context) {
        return service.answer(month, new ReviewRequest(question, language,
                context == null ? null : context.selectedRevisionNo(), null, context));
    }

    /** Both dates are offered, and each choice answers for its own day with the same employee and comparison. */
    private void eachDateCanBeChosen(String month, String language, String question, ReviewMemory before, UUID focus,
                                     ReviewMemory pair, String expected) {
        YearMonth m = YearMonth.parse(month);
        ReviewAnswer which = ask(month, language, question, before);
        assertThat(which.status()).as(question + " -> " + which.headline()).isEqualTo("NEEDS_CLARIFICATION");
        assertThat(which.language()).as(question).isEqualTo(language);
        assertThat(which.headline()).as(question).isEqualTo(language.equals("ms")
                ? "Saya boleh menyemak satu tarikh pada satu masa. Tarikh yang mana?" : "I can check one date at a time. Which date?");
        assertThat(which.comparison()).as(question).isNull();
        assertThat(which.clarification()).as(question).isNotNull();
        assertThat(which.clarification().choices()).as(question).extracting(Choice::label)
                .containsExactly(m.atDay(9).toString(), m.atDay(10).toString());
        String name = m.getMonthValue() == 1 ? (language.equals("ms") ? "Januari" : "January")
                : language.equals("ms") ? "Februari" : "February";
        for (int i = 0; i < 2; i++) {
            Choice c = which.clarification().choices().get(i);
            int day = 9 + i;
            assertThat(c.context().focusEmployeeId()).as(c.question()).isEqualTo(focus == null ? null : focus.toString());
            assertThat(c.context().comparisonKind()).as(c.question()).isEqualTo(pair == null ? null : pair.comparisonKind());
            assertThat(c.context().baseMonth()).as(c.question()).isEqualTo(pair == null ? null : pair.baseMonth());
            assertThat(c.context().baseRevisionNo()).as(c.question()).isEqualTo(pair == null ? null : pair.baseRevisionNo());
            assertThat(c.context().selectedRevisionNo()).as(c.question()).isEqualTo(pair == null ? 1 : pair.selectedRevisionNo());

            ReviewAnswer chosen = ask(month, language, c.question(), c.context());
            assertThat(chosen.status()).as(c.question() + " -> " + chosen.headline()).isEqualTo("ANSWERED");
            assertThat(chosen.language()).isEqualTo(language);
            assertThat(chosen.comparison()).isNull();
            assertThat(chosen.headline()).as(c.question()).contains(expected.replace("{date}", day + " " + name)
                    .replace("{badrul}", String.valueOf(day == 9 ? 60 : 90)).replace("{aina}", String.valueOf(day == 9 ? 30 : 45)))
                    .doesNotContain((19 - day) + " " + name);
            if (focus == null) assertThat(chosen.focus()).isNull();
            else assertThat(chosen.focus().employeeId()).isEqualTo(focus.toString());
            assertThat(chosen.context().focusEmployeeId()).isEqualTo(c.context().focusEmployeeId());
            assertThat(chosen.context().comparisonKind()).isEqualTo(c.context().comparisonKind());
            assertThat(chosen.context().baseRevisionNo()).isEqualTo(c.context().baseRevisionNo());
            assertThat(chosen.context().selectedRevisionNo()).isEqualTo(c.context().selectedRevisionNo());
        }
    }

    private static final String BADRUL_EN = "Badrul Test, {date} 2026: {badrul} minutes of approved overtime";
    private static final String BADRUL_MS = "Badrul Test, {date} 2026: {badrul} minit kerja lebih masa";

    @Test
    void sharedMonthDatesAreBothOfferedForANamedEmployeeAfterATwoRevisionComparison() {
        ReviewMemory before = ask("Why did Badrul's net pay change compared with revision 1?", null).context();
        eachDateCanBeChosen("2026-02", "en", "Did Badrul work overtime on 9 and 10 February?", before, second, before, BADRUL_EN);
        eachDateCanBeChosen("2026-02", "ms", "Adakah Badrul kerja lebih masa pada 9 dan 10 Februari?", before, second, before, BADRUL_MS);
    }

    @Test
    void sharedMonthDatesKeepTheRememberedEmployee() {
        ReviewMemory before = ask("Why did Badrul's net pay change compared with revision 1?", null).context();
        eachDateCanBeChosen("2026-02", "en", "Was there overtime on 9 and 10 February?", before, second, before, BADRUL_EN);
        eachDateCanBeChosen("2026-02", "ms", "Ada kerja lebih masa pada 9 dan 10 Februari?", before, second, before, BADRUL_MS);
    }

    @Test
    void sharedMonthDatesCanBeChosenOnAFirstRunWithNoComparison() {
        onlyJanuary();
        eachDateCanBeChosen("2026-01", "en", "Did Badrul work overtime on 9 and 10 January?", null, second, null, BADRUL_EN);
        eachDateCanBeChosen("2026-01", "ms", "Adakah Badrul kerja lebih masa pada 9 dan 10 Januari?", null, second, null, BADRUL_MS);
        ReviewMemory remembered = ask("2026-01", "en", "Did Badrul work overtime yesterday?", null).context();
        eachDateCanBeChosen("2026-01", "en", "Was there overtime on 9 and 10 January?", remembered, second, null, BADRUL_EN);
        eachDateCanBeChosen("2026-01", "ms", "Ada kerja lebih masa pada 9 dan 10 Januari?", remembered, second, null, BADRUL_MS);
        eachDateCanBeChosen("2026-01", "en", "Who worked overtime on 9 and 10 January?", null, null, null,
                "{date} 2026: approved overtime is saved for Aina Test ({aina} minutes), Badrul Test ({badrul} minutes).");
    }

    @Test
    void sharedMonthDatesAboutTheCompanyKeepNoEmployee() {
        ReviewMemory before = ask("Why did Badrul's net pay change compared with revision 1?", null).context();
        for (ReviewMemory context : new ReviewMemory[] {before, null}) {
            ReviewMemory pair = context != null ? context
                    : ask("Why did net payroll change compared with the previous month?", null).context();
            eachDateCanBeChosen("2026-02", "en", "Who worked overtime on 9 and 10 February?", context, null, pair,
                    "{date} 2026: approved overtime is saved for Aina Test ({aina} minutes), Badrul Test ({badrul} minutes).");
            eachDateCanBeChosen("2026-02", "ms", "Siapa kerja lebih masa pada 9 dan 10 Februari?", context, null, pair,
                    "{date} 2026: kerja lebih masa diluluskan disimpan untuk Aina Test ({aina} minit), Badrul Test ({badrul} minit).");
        }
    }

    @Test
    void sharedMonthDatesAboutAnotherEmployeeCarryThatEmployee() {
        ReviewMemory before = ask("Why did Badrul's net pay change compared with revision 1?", null).context();
        eachDateCanBeChosen("2026-02", "en", "Did Aina work overtime on 9 and 10 February?", before, first, before,
                "Aina Test, {date} 2026: {aina} minutes of approved overtime");
        eachDateCanBeChosen("2026-02", "ms", "Adakah Aina kerja lebih masa pada 9 dan 10 Februari?", before, first, before,
                "Aina Test, {date} 2026: {aina} minit kerja lebih masa");
    }

    @Test
    void sharedMonthDatesAboutThePayrollOfficerKeepTheOfficer() {
        when(data.officerEmployeeId()).thenReturn(java.util.Optional.of(first));
        ReviewMemory before = ask("Why did Badrul's net pay change compared with revision 1?", null).context();
        eachDateCanBeChosen("2026-02", "en", "Did the payroll officer work overtime on 9 and 10 February?", before, first, before,
                "Aina Test, {date} 2026: {aina} minutes of approved overtime");
    }

    @Test
    void aDateChoiceStillSaysThatNoPayAmountExistsForADay() {
        String[][] asked = {{"en", "What was Badrul's pay on 9 and 10 February?", "Saved payroll has no amount for a single day."},
                {"ms", "Berapakah gaji Badrul pada 9 dan 10 Februari?", "Gaji yang disimpan tiada amaun bagi satu hari."}};
        for (String[] a : asked) {
            for (Choice c : ask("2026-02", a[0], a[1], null).clarification().choices()) {
                assertThat(ask("2026-02", a[0], c.question(), c.context()).headline()).as(c.question()).startsWith(a[2]);
            }
        }
    }

    @Test
    void aLoosePeriodAsksForADateWithoutMonthFigures() {
        ReviewMemory before = ask("Why did Badrul's net pay change compared with revision 1?", null).context();
        String[][] asked = {{"en", "What about overtime on the weekend?"}, {"en", "What about overtime recently?"},
                {"en", "Has there been any overtime lately?"}, {"en", "Did Badrul work overtime the other day?"},
                {"ms", "Bagaimana dengan kerja lebih masa hujung minggu?"}, {"ms", "Adakah Badrul kerja lebih masa pada hujung minggu?"}};
        for (String[] a : asked) {
            asksForADate(ask("2026-02", a[0], a[1], null), a[1]);
            ReviewAnswer after = ask("2026-02", a[0], a[1], before);
            asksForADate(after, a[1]);
            assertThat(after.focus().employeeId()).as(a[1]).isEqualTo(second.toString());
            assertThat(after.context().comparisonKind()).as(a[1]).isEqualTo("REVISION");
            assertThat(after.context().baseRevisionNo()).as(a[1]).isEqualTo(1);
        }
    }

    /** Recorded before loose periods were read: a question about a rate or a rule is answered as any other. */
    @Test
    void aGeneralWeekendRateQuestionIsAnsweredAsBefore() {
        ReviewMemory before = ask("Why did Badrul's net pay change compared with revision 1?", null).context();
        String overtimeAndBasic = "Overtime pay RM0.00; Basic pay RM0.00. ", overtime = "Overtime pay RM0.00. ";
        String[][] asked = {{"en", "What is the overtime rate on the weekend?", overtimeAndBasic},
                {"en", "What is the weekend overtime rate?", overtimeAndBasic},
                {"en", "How is overtime on weekends calculated?", overtime},
                {"en", "Why is the overtime rate higher on the weekend?", overtimeAndBasic},
                {"en", "What rate applies to overtime at the weekend?", "Basic pay RM0.00; Overtime pay RM0.00. "},
                {"en", "What is the weekend rate?", "Basic pay RM0.00. "},
                {"ms", "Berapakah kadar kerja lebih masa hujung minggu?", "Bayaran kerja lebih masa RM0.00. "},
                {"ms", "Bagaimana kerja lebih masa hujung minggu dikira?", "Bayaran kerja lebih masa RM0.00. "}};
        for (String[] a : asked) {
            boolean ms = a[0].equals("ms");
            ReviewAnswer company = ask("2026-02", a[0], a[1], null);
            assertThat(company.status()).as(a[1]).isEqualTo("ANSWERED");
            assertThat(company.headline()).as(a[1])
                    .isEqualTo(a[2] + (ms ? "Gaji bersih syarikat tidak berubah." : "Company net pay did not change."));
            ReviewAnswer one = ask("2026-02", a[0], a[1], before);
            assertThat(one.status()).as(a[1]).isEqualTo("ANSWERED");
            assertThat(one.headline()).as(a[1])
                    .isEqualTo(a[2] + (ms ? "Badrul Test: gaji bersih tidak berubah." : "Badrul Test: net pay did not change."));
        }
    }

    @Test
    void anUnrelatedQuestionAboutALoosePeriodStaysUnsupported() {
        ReviewMemory before = ask("Why did Badrul's net pay change compared with revision 1?", null).context();
        for (String q : new String[] {"What is the weather like on the weekend?", "Any good films lately?",
                "Who won the match the other day?", "Have you seen the news recently?", "Cuaca hujung minggu bagaimana?"}) {
            assertThat(ask(q, before).status()).as(q).isEqualTo("UNSUPPORTED_QUESTION");
            assertThat(ask(q, null).status()).as(q).isEqualTo("UNSUPPORTED_QUESTION");
        }
    }

    @Test
    void datesBesideAnUnmatchedNameOfferNoCompanyWideChoice() {
        ReviewAnswer a = ask("Did Zainal work overtime on 9 and 10 February?", null);
        assertThat(a.status()).isEqualTo("NEEDS_CLARIFICATION");
        assertThat(a.clarification()).isNull();
        assertThat(a.headline()).contains("Which employee");
    }
}
