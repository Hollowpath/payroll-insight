package com.portfolio.hrpayroll.payroll.review;

import com.portfolio.hrpayroll.payroll.review.ReviewViews.ReviewAnswer;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.ReviewOptions;
import com.portfolio.hrpayroll.payroll.review.ReviewViews.ReviewRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** AI Payroll Review: a read-only investigation of saved payroll revisions for the Admin and the Payroll Officer. */
@RestController
@Tag(name = "AI Payroll Review")
class ReviewController {
    private final ReviewService service;

    ReviewController(ReviewService service) {
        this.service = service;
    }

    @GetMapping("/api/payroll/runs/{month}/review")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "What can be compared for this run, with suggested questions (Admin and Payroll Officer)")
    ReviewOptions options(@PathVariable String month) {
        return service.options(month);
    }

    @PostMapping("/api/payroll/runs/{month}/review")
    @PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER')")
    @Operation(summary = "Ask about the change in a payroll run (Admin and Payroll Officer)",
            description = "Read-only. Every figure and word comes from the server and the saved revisions. An optional model, off by default, "
                    + "only chooses among fixed checks and receives no names, amounts, dates or question text.")
    ReviewAnswer ask(@PathVariable String month, @RequestBody ReviewRequest request) {
        return service.answer(month, request);
    }
}
