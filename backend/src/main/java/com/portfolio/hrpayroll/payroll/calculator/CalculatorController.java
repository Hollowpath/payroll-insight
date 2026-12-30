package com.portfolio.hrpayroll.payroll.calculator;

import com.portfolio.hrpayroll.common.GlobalExceptionHandler;
import com.portfolio.hrpayroll.payroll.calculator.CalculatorViews.CompareRequest;
import com.portfolio.hrpayroll.payroll.calculator.CalculatorViews.Comparison;
import com.portfolio.hrpayroll.payroll.calculator.CalculatorViews.Defaults;
import com.portfolio.hrpayroll.security.AppPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/calculator")
@PreAuthorize("hasAnyRole('ADMIN','PAYROLL_OFFICER','EMPLOYEE')")
@Tag(name = "Payroll calculator")
class CalculatorController {
    private final CalculatorService service;

    CalculatorController(CalculatorService service) {
        this.service = service;
    }

    @GetMapping("/defaults")
    @Operation(summary = "Starting values for a simulation of one 2026 month (read-only)",
            description = "The caller's own records, or clearly synthetic values when the caller has none. There is no "
                    + "employee parameter.")
    Defaults defaults(@AuthenticationPrincipal AppPrincipal principal, @RequestParam(required = false) String month) {
        return service.defaults(principal, month);
    }

    @PostMapping("/compare")
    @Operation(summary = "Calculate and compare two scenarios (read-only, nothing is saved)")
    Comparison compare(@RequestBody CompareRequest request) {
        return service.compare(request.baseline(), request.scenario());
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    ResponseEntity<ProblemDetail> unsupportedMediaType() {
        return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE).body(GlobalExceptionHandler.problem(
                HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Unsupported media type", "Send the request as JSON.", null));
    }
}
