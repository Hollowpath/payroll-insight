package com.portfolio.hrpayroll.payroll.calculator;

import java.math.BigDecimal;
import java.util.List;

/**
 * The editable facts of one simulated month, as sent and returned (dates and money are strings, so a bad value is reported
 * against its field instead of failing the whole request). Every value is untrusted: {@link ScenarioParser} validates and
 * bounds it before anything is calculated.
 */
public record CalculatorScenario(
        String month,
        String dateOfBirth,
        String joinDate,
        String lastWorkingDay,
        List<Salary> salaries,
        List<Classification> classifications,
        List<String> companyHolidays,
        List<String> unclassifiedHolidayDates,
        List<String> substituteDates,
        List<Leave> leave,
        List<Overtime> overtime,
        History act4History,
        History act800History,
        Tax tax,
        YearToDateInput yearToDate) {

    public record Salary(String effectiveFrom, String monthlyBasic) {}

    /** An occupational classification and the date it takes effect; an empty list means none is declared. */
    public record Classification(String effectiveFrom, String classification) {}

    public record Leave(String kind, String start, String end) {}

    /** {@code minutes} is a decimal so that a fraction is refused rather than truncated. */
    public record Overtime(String workDate, BigDecimal minutes) {}

    public record History(String type, String date) {}

    public record Tax(String residency, String marital, String dependants, Boolean noOtherItems) {}

    public record YearToDateInput(String gross, String epf, String pcb) {}
}
