package com.portfolio.hrpayroll.payroll.review;

import java.util.List;

/** The JSON contract of the AI Payroll Review (the TypeScript types in {@code frontend/src/types.ts}). Money is a decimal string. */
public final class ReviewViews {
    private ReviewViews() {}

    public record ReviewSide(String wageMonth, int revisionNo, String status) {}

    public record Suggestions(List<String> en, List<String> ms) {}

    public record ReviewOptions(String wageMonth, String runStatus, Integer displayedRevisionNo, List<Integer> revisionNos,
                                ReviewSide previousPaid, Suggestions suggestions) {}

    /** Client-held and untrusted: every field is validated and re-authorized on each request. */
    public record ReviewMemory(String comparisonKind, String baseMonth, Integer baseRevisionNo, Integer selectedRevisionNo,
                               String focusEmployeeId, String intent, List<String> topics) {}

    public record CompareRequest(String kind, String month, Integer revisionNo) {}

    public record ReviewRequest(String question, String language, Integer revisionNo, CompareRequest compare, ReviewMemory context) {}

    public record EvidenceLink(String label, String href) {}

    public record Finding(String id, String title, String detail, String basis, List<EvidenceLink> evidence) {}

    public record Comparison(String kind, ReviewSide selected, ReviewSide base, String label, List<String> notes) {}

    public record Focus(String employeeId, String employeeNo, String fullName) {}

    public record Row(String key, String label, String base, String selected, String change) {}

    public record Reconciliation(String title, List<Row> rows, String residual, boolean reconciles) {}

    public record Contributor(String employeeId, String employeeNo, String fullName, String presence, String state, String grossChange,
                              String deductionChange, String netChange, String href) {}

    public record Choice(String label, String question, ReviewMemory context) {}

    public record Clarification(String question, List<Choice> choices) {}

    public record FollowUp(String label, String question) {}

    public record ReviewAnswer(String status, String mode, String modeLabel, String language, Comparison comparison, Focus focus,
                               String headline, List<Finding> findings, Reconciliation reconciliation, List<Contributor> contributors,
                               List<String> unavailable, Clarification clarification, List<FollowUp> followUps, ReviewMemory context) {}
}
