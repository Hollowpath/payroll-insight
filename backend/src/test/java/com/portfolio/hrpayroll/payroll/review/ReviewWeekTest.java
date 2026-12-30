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
            people.put(first, new Employee(first, "EMP-0001", "Aina Test", true, List.of(), saved()));
            people.put(second, new Employee(second, "EMP-0002", "Badrul Test", true, List.of(), saved()));
            return new Side(run.month(), call.<Revision>getArgument(1).revisionNo(), run.status(), people, BigDecimal.ZERO,
                    BigDecimal.ZERO, BigDecimal.ZERO);
        });
    }

    private static Map<String, Object> saved() {
        Map<String, Object> deductions = Map.of("epf", "0.00", "socso", "0.00", "skbbk", "0.00", "eis", "0.00", "pcb", "0.00");
        return Map.of("basicPay", Map.of("monthlyBasic", "0.00"), "totals", Map.of("basicPayable", "0.00", "overtimePay", "0.00",
                "gross", "0.00", "employeeDeductions", deductions, "totalDeductions", "0.00", "netPay", "0.00"));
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
}
