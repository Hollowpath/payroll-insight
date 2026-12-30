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

/** Date questions that also name a comparison, or that have no comparison to lean on. No database: saved revisions are stubbed. */
class ReviewDayTargetsTest {
    private final UUID first = UUID.randomUUID(), second = UUID.randomUUID();
    private final ReviewData data = mock(ReviewData.class);
    private ReviewService service;

    @BeforeEach
    void setUp() {
        // Nothing configured: the planner reports that it was not tried.
        Answer<Object> offline = call -> call.getMethod().getReturnType() == ReviewPlanning.Outcome.class
                ? new ReviewPlanning.Outcome(null, false) : Mockito.RETURNS_DEFAULTS.answer(call);
        service = new ReviewService(data, mock(ReviewPlanning.class, offline));
    }

    /** The amounts every saved included result has; all zero, since no test here reads an amount. */
    private static Map<String, Object> saved() {
        Map<String, Object> deductions = Map.of("epf", "0.00", "socso", "0.00", "skbbk", "0.00", "eis", "0.00", "pcb", "0.00");
        return Map.of("basicPay", Map.of("monthlyBasic", "0.00"), "totals", Map.of("basicPayable", "0.00", "overtimePay", "0.00", "gross", "0.00", "employeeDeductions", deductions,
                "totalDeductions", "0.00", "netPay", "0.00"));
    }

    /** One run for February with this many revisions, the last one displayed, and no earlier month. */
    private void februaryWithRevisions(int count) {
        List<Revision> revisions = java.util.stream.IntStream.rangeClosed(1, count)
                .mapToObj(n -> new Revision(UUID.randomUUID(), n)).toList();
        Run run = new Run(UUID.randomUUID(), YearMonth.of(2026, 2), "DRAFT", null, revisions.get(count - 1).id());
        when(data.runs()).thenReturn(List.of(run));
        when(data.revisions(run.id())).thenReturn(revisions);
        when(data.load(any(), any())).thenAnswer(call -> {
            Map<UUID, Employee> people = new LinkedHashMap<>();
            people.put(first, new Employee(first, "EMP-0001", "Aina Test", true, List.of(), saved()));
            people.put(second, new Employee(second, "EMP-0002", "Badrul Test", true, List.of(), saved()));
            return new Side(YearMonth.of(2026, 2), call.<Revision>getArgument(1).revisionNo(), "DRAFT", people, BigDecimal.ZERO,
                    BigDecimal.ZERO, BigDecimal.ZERO);
        });
    }

    private ReviewAnswer ask(String question, ReviewMemory context) {
        return service.answer("2026-02", new ReviewRequest(question, null, context == null ? null : context.selectedRevisionNo(), null, context));
    }

    private static List<String> revisionPairs(ReviewAnswer a) {
        return a.clarification().choices().stream().map(Choice::context).filter(c -> c != null && "REVISION".equals(c.comparisonKind()))
                .map(c -> c.selectedRevisionNo() + " vs " + c.baseRevisionNo()).toList();
    }

    @Test
    void aMixedQuestionOffersExactlyTheNamedRevisionsAndReturnsThemWhenChosen() {
        februaryWithRevisions(3);
        for (String q : new String[] {"Compare revision 2 with 1. What about overtime on 10 February?",
                "Bandingkan semakan 2 dengan 1. Bagaimana dengan kerja lebih masa pada 10 Februari?"}) {
            ReviewAnswer a = ask(q, null);
            assertThat(a.status()).as(q).isEqualTo("NEEDS_CLARIFICATION");
            assertThat(revisionPairs(a)).as(q).containsExactly("2 vs 1", "2 vs 1");
            Choice choice = a.clarification().choices().get(0);
            ReviewAnswer chosen = ask(choice.question(), choice.context());
            assertThat(chosen.comparison().selected().revisionNo()).as(q).isEqualTo(2);
            assertThat(chosen.comparison().base().revisionNo()).as(q).isEqualTo(1);
        }
    }

    @Test
    void aMixedQuestionNeverOffersARevisionThatIsNotThereOrAnotherInItsPlace() {
        februaryWithRevisions(3);
        for (String q : new String[] {"Compare revision 5 with 1. What about overtime on 10 February?",
                "Bandingkan semakan 5 dengan 1. Kerja lebih masa pada 10 Februari?"}) {
            ReviewAnswer a = ask(q, null);
            assertThat(a.status()).as(q + " " + a.headline()).isEqualTo("UNAVAILABLE");
            assertThat(a.clarification()).as(q).isNull();
        }
        ReviewAnswer three = ask("Compare revisions 1, 2 and 3. Overtime on 10 February?", null);
        assertThat(three.status()).isEqualTo("NEEDS_CLARIFICATION");
        assertThat(three.headline()).startsWith("Two revisions can be compared at a time");
    }

    @Test
    void choosingAnEmployeeOnAFirstRunAnswersAboutThatDayWithoutAComparison() {
        februaryWithRevisions(1);
        for (String q : new String[] {"Did that employee work overtime on 10 February?",
                "Adakah pekerja itu kerja lebih masa pada 10 Februari?"}) {
            ReviewAnswer which = ask(q, null);
            assertThat(which.status()).as(q).isEqualTo("NEEDS_CLARIFICATION");
            Choice chosen = which.clarification().choices().stream().filter(c -> c.label().startsWith("Badrul")).findFirst().orElseThrow();

            ReviewAnswer day = ask(chosen.question(), chosen.context());
            assertThat(day.status()).as(q + " " + day.headline()).isEqualTo("ANSWERED");
            assertThat(day.focus().fullName()).as(q).isEqualTo("Badrul Test");
            assertThat(day.comparison()).as(q).isNull();
            assertThat(day.context().focusEmployeeId()).as(q).isEqualTo(second.toString());
            assertThat(day.context().comparisonKind()).as(q).isNull();

            ReviewAnswer next = ask("What about that employee on 11 February?", day.context());
            assertThat(next.focus().fullName()).as(q).isEqualTo("Badrul Test");
        }
    }

    @Test
    void anOffTopicQuestionThatMentionsTodayStaysUnsupported() {
        februaryWithRevisions(1);
        ReviewMemory conversation = new ReviewMemory(null, null, null, 1, first.toString(), null, List.of());
        for (String q : new String[] {"What is the weather like today?", "Tell me a joke about yesterday", "Apa cuaca hari ini?"}) {
            assertThat(ask(q, null).status()).as(q).isEqualTo("UNSUPPORTED_QUESTION");
            assertThat(ask(q, conversation).status()).as(q).isEqualTo("UNSUPPORTED_QUESTION");
        }
        assertThat(ask("Any overtime today?", null).status()).isEqualTo("NEEDS_CLARIFICATION");
        assertThat(ask("What about that day?", conversation).status()).isEqualTo("NEEDS_CLARIFICATION");
    }

    @Test
    void aForgedEmployeeIsRefusedAgainstTheSavedRevision() {
        februaryWithRevisions(1);
        ReviewAnswer a = ask("What about that employee on 10 February?",
                new ReviewMemory(null, null, null, 1, UUID.randomUUID().toString(), null, List.of()));
        assertThat(a.status()).isEqualTo("UNAVAILABLE");
        assertThat(a.focus()).isNull();
    }
}
