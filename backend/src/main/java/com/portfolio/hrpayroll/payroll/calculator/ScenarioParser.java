package com.portfolio.hrpayroll.payroll.calculator;

import com.portfolio.hrpayroll.employee.OccupationalClassification;
import com.portfolio.hrpayroll.leave.LeaveCalendar;
import com.portfolio.hrpayroll.overtime.OvertimePolicy;
import com.portfolio.hrpayroll.overtime.OvertimeSupportRule.Dated;
import com.portfolio.hrpayroll.payroll.PayrollSettingsService;
import com.portfolio.hrpayroll.payroll.calc.ContributionHistory;
import com.portfolio.hrpayroll.payroll.calc.PcbCalculator;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.LeaveFact;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.LeaveKind;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.SalaryFact;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.YearToDate;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryRules;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Turns one untrusted {@link CalculatorScenario} into typed facts, collecting field errors (keys like
 * {@code scenario.salaries[0].monthlyBasic}). Only input that is malformed, contradictory or that payroll could never hold
 * is an error here; whatever the payroll engine cannot calculate is left for the engine to report.
 */
final class ScenarioParser {
    static final int MAX_SALARIES = 24, MAX_HOLIDAYS = 60, MAX_SUBSTITUTES = 31, MAX_LEAVE = 40, MAX_OVERTIME = 31;
    private static final LocalDate EARLIEST = LocalDate.of(1900, 1, 1);
    private static final LocalDate LATEST = LocalDate.of(2100, 12, 31);
    /** Plain decimals only: no sign, exponent or more than two places, so no value can be expensive to handle. */
    private static final Pattern MONEY = Pattern.compile("[0-9]{1,10}(\\.[0-9]{1,2})?");
    private static final Pattern DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");
    private static final Pattern MONTH = Pattern.compile("[0-9]{4}-[0-9]{2}");

    record OvertimeLine(LocalDate workDate, int minutes) {}

    record Parsed(
            YearMonth month,
            LocalDate dateOfBirth,
            LocalDate joinDate,
            LocalDate lastWorkingDay,
            List<SalaryFact> salaries,
            List<Dated<OccupationalClassification>> classifications,
            TreeSet<LocalDate> companyHolidays,
            TreeSet<LocalDate> unclassifiedHolidayDates,
            TreeSet<LocalDate> substituteDates,
            List<LeaveFact> leave,
            List<OvertimeLine> overtime,
            ContributionHistory act4History,
            ContributionHistory act800History,
            PcbCalculator.Profile taxProfile,
            YearToDate yearToDate) {}

    private final String prefix;
    private final Map<String, String> errors;

    private ScenarioParser(String prefix, Map<String, String> errors) {
        this.prefix = prefix;
        this.errors = errors;
    }

    /** A supported payroll month, or null with the reason put in {@code errors} under {@code key}. */
    static YearMonth month(String text, String key, Map<String, String> errors) {
        if (text == null || !MONTH.matcher(text).matches()) {
            errors.put(key, "Use the form YYYY-MM.");
            return null;
        }
        try {
            YearMonth m = YearMonth.parse(text);
            if (m.getYear() != PayrollSettingsService.PAYROLL_YEAR) {
                errors.put(key, "Only payroll year " + PayrollSettingsService.PAYROLL_YEAR + " is supported.");
                return null;
            }
            return m;
        } catch (DateTimeParseException e) {
            errors.put(key, "Use the form YYYY-MM.");
            return null;
        }
    }

    /** Null when this scenario has any error (the errors are added to {@code errors}). */
    static Parsed parse(String prefix, CalculatorScenario s, StatutoryRules rules, Map<String, String> errors) {
        if (s == null) {
            errors.put(prefix, "This scenario is required.");
            return null;
        }
        Map<String, String> own = new LinkedHashMap<>();
        Parsed parsed = new ScenarioParser(prefix, own).read(s, rules);
        errors.putAll(own);
        return own.isEmpty() ? parsed : null;
    }

    private void error(String field, String message) {
        errors.putIfAbsent(prefix + "." + field, message);
    }

    private Parsed read(CalculatorScenario s, StatutoryRules rules) {
        YearMonth month = month(s.month(), prefix + ".month", errors);
        LocalDate dob = date(s.dateOfBirth(), "dateOfBirth", true);
        LocalDate join = date(s.joinDate(), "joinDate", true);
        LocalDate last = date(s.lastWorkingDay(), "lastWorkingDay", false);
        if (dob != null && join != null && !dob.isBefore(join)) {
            error("joinDate", "The join date must be after the date of birth.");
        }
        if (join != null && last != null && last.isBefore(join)) {
            error("lastWorkingDay", "The last working day cannot be before the join date.");
        }
        List<Dated<OccupationalClassification>> classifications = classifications(s.classifications());
        List<SalaryFact> salaries = salaries(s.salaries());
        TreeSet<LocalDate> holidays = dates(s.companyHolidays(), "companyHolidays", MAX_HOLIDAYS);
        TreeSet<LocalDate> unclassified = dates(s.unclassifiedHolidayDates(), "unclassifiedHolidayDates", MAX_HOLIDAYS);
        TreeSet<LocalDate> substitutes = new TreeSet<>();
        List<LocalDate> substituteList = dateList(s.substituteDates(), "substituteDates", MAX_SUBSTITUTES);
        for (int i = 0; i < substituteList.size(); i++) {
            LocalDate d = substituteList.get(i);
            if (d == null) {
                continue;
            }
            String field = "substituteDates[" + i + "]";
            if (!substitutes.add(d)) {
                error(field, "This substitute day is listed more than once.");
            } else if (month != null && YearMonth.from(d).equals(month)) {
                if (!LeaveCalendar.isWeekday(d)) {
                    error(field, "A substitute day must be a Monday to Friday date.");
                } else if (holidays.contains(d)) {
                    error(field, "A substitute day cannot be a company holiday.");
                }
            }
        }
        List<LeaveFact> leave = leave(s.leave(), month, join, last, holidays, substitutes);
        List<OvertimeLine> overtime = overtime(s.overtime(), month, join, last, holidays, substitutes);
        ContributionHistory act4 = history(s.act4History(), "act4History");
        ContributionHistory act800 = history(s.act800History(), "act800History");
        PcbCalculator.Profile tax = tax(s.tax());
        YearToDate ytd = yearToDate(s.yearToDate(), month, rules);
        if (!errors.isEmpty()) {
            return null;
        }
        return new Parsed(month, dob, join, last, salaries, classifications, holidays, unclassified, substitutes, leave,
                overtime, act4, act800, tax, ytd);
    }

    private LocalDate date(String text, String field, boolean required) {
        if (text == null || text.isEmpty()) {
            if (required) {
                error(field, "A date is required.");
            }
            return null;
        }
        if (DATE.matcher(text).matches()) {
            try {
                LocalDate d = LocalDate.parse(text);
                if (!d.isBefore(EARLIEST) && !d.isAfter(LATEST)) {
                    return d;
                }
                error(field, "Use a date between " + EARLIEST + " and " + LATEST + ".");
                return null;
            } catch (DateTimeParseException e) {
                // reported below
            }
        }
        error(field, "Use a real date in the form YYYY-MM-DD.");
        return null;
    }

    private BigDecimal money(String text, String field) {
        if (text == null || !MONEY.matcher(text).matches()) {
            error(field, "Enter an amount such as 3500.00 (no sign, at most 2 decimals and 10 digits before the point).");
            return null;
        }
        return new BigDecimal(text).setScale(2);
    }

    private <E extends Enum<E>> E choice(Class<E> type, String value, String field) {
        for (E e : type.getEnumConstants()) {
            if (e.name().equals(value)) {
                return e;
            }
        }
        error(field, "Choose one of " + java.util.Arrays.toString(type.getEnumConstants()) + ".");
        return null;
    }

    /** Null list means empty; an oversized list is refused without reading its items. */
    private <T> List<T> bounded(List<T> list, String field, int max) {
        if (list == null) {
            return List.of();
        }
        if (list.size() > max) {
            error(field, "Use at most " + max + " entries.");
            return List.of();
        }
        return list;
    }

    /** Parsed dates in request order; a bad item is null and already reported. */
    private List<LocalDate> dateList(List<String> in, String field, int max) {
        List<String> items = bounded(in, field, max);
        List<LocalDate> out = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            out.add(date(items.get(i), field + "[" + i + "]", true));
        }
        return out;
    }

    private TreeSet<LocalDate> dates(List<String> in, String field, int max) {
        TreeSet<LocalDate> out = new TreeSet<>();
        for (LocalDate d : dateList(in, field, max)) {
            if (d != null) {
                out.add(d);
            }
        }
        return out;
    }

    private List<Dated<OccupationalClassification>> classifications(List<CalculatorScenario.Classification> in) {
        List<CalculatorScenario.Classification> items = bounded(in, "classifications", MAX_SALARIES);
        List<Dated<OccupationalClassification>> out = new ArrayList<>();
        Set<LocalDate> seen = new HashSet<>();
        for (int i = 0; i < items.size(); i++) {
            String at = "classifications[" + i + "]";
            if (items.get(i) == null) {
                error(at, "This entry is empty.");
                continue;
            }
            LocalDate from = date(items.get(i).effectiveFrom(), at + ".effectiveFrom", true);
            var value = choice(OccupationalClassification.class, items.get(i).classification(), at + ".classification");
            if (from != null && !seen.add(from)) {
                error(at + ".effectiveFrom", "Another classification already takes effect on this date.");
            } else if (from != null && value != null) {
                out.add(new Dated<>(from, value));
            }
        }
        return out;
    }

    private List<SalaryFact> salaries(List<CalculatorScenario.Salary> in) {
        List<CalculatorScenario.Salary> items = bounded(in, "salaries", MAX_SALARIES);
        List<SalaryFact> out = new ArrayList<>();
        Set<LocalDate> seen = new HashSet<>();
        for (int i = 0; i < items.size(); i++) {
            String at = "salaries[" + i + "]";
            if (items.get(i) == null) {
                error(at, "This entry is empty.");
                continue;
            }
            LocalDate from = date(items.get(i).effectiveFrom(), at + ".effectiveFrom", true);
            BigDecimal basic = money(items.get(i).monthlyBasic(), at + ".monthlyBasic");
            if (basic != null && basic.signum() == 0) {
                error(at + ".monthlyBasic", "The monthly basic salary must be more than zero.");
            } else if (from != null && !seen.add(from)) {
                error(at + ".effectiveFrom", "Another salary already takes effect on this date.");
            } else if (from != null && basic != null) {
                out.add(new SalaryFact(from, basic));
            }
        }
        return out;
    }

    private List<LeaveFact> leave(List<CalculatorScenario.Leave> in, YearMonth month, LocalDate join, LocalDate last,
                                  Set<LocalDate> holidays, Set<LocalDate> substitutes) {
        List<CalculatorScenario.Leave> items = bounded(in, "leave", MAX_LEAVE);
        List<LeaveFact> out = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            String at = "leave[" + i + "]";
            if (items.get(i) == null) {
                error(at, "This entry is empty.");
                continue;
            }
            LeaveKind kind = choice(LeaveKind.class, items.get(i).kind(), at + ".kind");
            LocalDate start = date(items.get(i).start(), at + ".start", true);
            LocalDate end = date(items.get(i).end(), at + ".end", true);
            if (kind == null || start == null || end == null) {
                continue;
            }
            if (end.isBefore(start)) {
                error(at + ".end", "The leave cannot end before it starts.");
                continue;
            }
            if (out.stream().anyMatch(o -> !o.start().isAfter(end) && !o.end().isBefore(start))) {
                error(at + ".start", "These leave dates overlap another leave entry.");
                continue;
            }
            if (month != null && join != null && outsideEmployment(start, end, month, join, last, holidays, substitutes)) {
                error(at + ".start", "Leave on a working day must be inside employment (from the join date to the last "
                        + "working day).");
                continue;
            }
            out.add(new LeaveFact(kind, start, end));
        }
        return out;
    }

    /** Only the dates that would count (working days of the wage month) are checked, so the walk is at most 31 days. */
    private static boolean outsideEmployment(LocalDate start, LocalDate end, YearMonth month, LocalDate join,
                                             LocalDate last, Set<LocalDate> holidays, Set<LocalDate> substitutes) {
        LocalDate from = start.isAfter(month.atDay(1)) ? start : month.atDay(1);
        LocalDate to = end.isBefore(month.atEndOfMonth()) ? end : month.atEndOfMonth();
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            if (LeaveCalendar.isWeekday(d) && !holidays.contains(d) && !substitutes.contains(d)
                    && (d.isBefore(join) || last != null && d.isAfter(last))) {
                return true;
            }
        }
        return false;
    }

    private List<OvertimeLine> overtime(List<CalculatorScenario.Overtime> in, YearMonth month, LocalDate join,
                                        LocalDate last, Set<LocalDate> holidays, Set<LocalDate> substitutes) {
        List<CalculatorScenario.Overtime> items = bounded(in, "overtime", MAX_OVERTIME);
        OvertimePolicy policy = OvertimePolicy.PRODUCTION;
        List<OvertimeLine> out = new ArrayList<>();
        Set<LocalDate> seen = new HashSet<>();
        long total = 0;
        for (int i = 0; i < items.size(); i++) {
            String at = "overtime[" + i + "]";
            if (items.get(i) == null) {
                error(at, "This entry is empty.");
                continue;
            }
            LocalDate d = date(items.get(i).workDate(), at + ".workDate", true);
            int minutes = wholeMinutes(items.get(i).minutes(), policy.dailyLimitMinutes());
            if (minutes == 0) {
                error(at + ".minutes", "Enter whole minutes between 1 and " + policy.dailyLimitMinutes() + ".");
            }
            if (d == null || month == null) {
                continue;
            }
            String problem = null;
            if (!YearMonth.from(d).equals(month)) {
                problem = "The work date must be in " + month + ".";
            } else if (join != null && d.isBefore(join) || last != null && d.isAfter(last)) {
                problem = "The work date must be inside employment.";
            } else if (!LeaveCalendar.isWeekday(d)) {
                problem = "Overtime is only for normal working days, Monday to Friday.";
            } else if (holidays.contains(d)) {
                problem = "That date is a company holiday, so overtime cannot be entered for it.";
            } else if (substitutes.contains(d)) {
                problem = "That date is a substitute holiday, so overtime cannot be entered for it.";
            } else if (!seen.add(d)) {
                problem = "Only one overtime entry is allowed per date.";
            }
            if (problem != null) {
                error(at + ".workDate", problem);
            } else if (minutes != 0) {
                total += minutes;
                out.add(new OvertimeLine(d, minutes));
            }
        }
        if (total > policy.monthlyLimitMinutes()) {
            error("overtime", "Overtime is limited to " + policy.monthlyLimitMinutes() + " minutes in a month.");
        }
        return out;
    }

    /** 0 when the value is not a whole number from 1 to {@code max}. */
    private static int wholeMinutes(BigDecimal value, int max) {
        if (value == null || value.compareTo(BigDecimal.ONE) < 0 || value.compareTo(BigDecimal.valueOf(max)) > 0) {
            return 0;
        }
        return value.stripTrailingZeros().scale() > 0 ? 0 : value.intValue();
    }

    private ContributionHistory history(CalculatorScenario.History h, String field) {
        String type = h == null ? null : h.type();
        if ("UNKNOWN".equals(type)) {
            return ContributionHistory.unknown();
        }
        if ("NO_PRIOR".equals(type)) {
            return ContributionHistory.noPrior();
        }
        if ("FIRST_ON".equals(type)) {
            LocalDate d = date(h.date(), field + ".date", true);
            return d == null ? null : ContributionHistory.firstOn(d);
        }
        error(field + ".type", "Choose UNKNOWN, NO_PRIOR or FIRST_ON.");
        return null;
    }

    private PcbCalculator.Profile tax(CalculatorScenario.Tax t) {
        if (t == null) {
            error("tax", "The tax profile is required.");
            return null;
        }
        var residency = choice(PcbCalculator.Residency.class, t.residency(), "tax.residency");
        var marital = choice(PcbCalculator.Marital.class, t.marital(), "tax.marital");
        var dependants = choice(PcbCalculator.Dependants.class, t.dependants(), "tax.dependants");
        if (t.noOtherItems() == null) {
            error("tax.noOtherItems", "Say whether there are no other tax items (true or false).");
        }
        return residency == null || marital == null || dependants == null || t.noOtherItems() == null ? null
                : new PcbCalculator.Profile(residency, marital, dependants, t.noOtherItems());
    }

    private YearToDate yearToDate(CalculatorScenario.YearToDateInput y, YearMonth month, StatutoryRules rules) {
        if (y == null) {
            error("yearToDate", "The year-to-date figures are required (use 0.00 for none).");
            return null;
        }
        BigDecimal gross = money(y.gross(), "yearToDate.gross");
        BigDecimal epf = money(y.epf(), "yearToDate.epf");
        BigDecimal pcb = money(y.pcb(), "yearToDate.pcb");
        if (gross == null || epf == null || pcb == null) {
            return null;
        }
        if (epf.compareTo(gross) > 0) {
            error("yearToDate.epf", "Year-to-date EPF cannot be more than year-to-date gross pay.");
        } else if (month != null) {
            BigDecimal limit = rules.pcb(month).parameters().epfQualifyingLimit();
            if (epf.compareTo(limit) > 0) {
                error("yearToDate.epf", "Year-to-date EPF counted for tax is at most " + limit.toPlainString() + " a year.");
            }
        }
        return new YearToDate(gross, epf, pcb);
    }
}
