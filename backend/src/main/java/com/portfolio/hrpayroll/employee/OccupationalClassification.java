package com.portfolio.hrpayroll.employee;

/**
 * Occupational classification used for overtime eligibility (D-41). Only {@link #STANDARD_NON_MANUAL} is supported for
 * overtime. "No classification on file" is deliberately not a value here: it means undeclared and blocks overtime.
 */
public enum OccupationalClassification {
    STANDARD_NON_MANUAL,
    MANUAL_LABOUR,
    VEHICLE_OPERATOR,
    MANUAL_LABOUR_SUPERVISOR,
    DOMESTIC_EMPLOYEE
}
