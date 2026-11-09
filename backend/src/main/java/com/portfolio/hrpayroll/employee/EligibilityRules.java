package com.portfolio.hrpayroll.employee;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Record-level checks that follow confirmed product decisions: Malaysian citizens only, aged 18 or over on the join
 * date, and the whole month of the 60th birthday onward is unsupported (decision D-26: a conservative product
 * cutoff, not a verified statutory finding). Payroll-period flags for existing employees come in a later phase.
 */
final class EligibilityRules {
    private EligibilityRules() {}

    static final int MIN_AGE = 18;
    static final int UNSUPPORTED_FROM_AGE = 60;
    private static final Pattern IDENTITY = Pattern.compile("^[0-9]{12}$");
    private static final Pattern PHONE = Pattern.compile("^\\+?[0-9][0-9 \\-]{6,18}$");

    /** Accepts digits with optional hyphens/spaces (e.g. 000000-00-0001); returns 12 digits or null. */
    static String normalizeIdentityNumber(String raw) {
        if (raw == null) return null;
        String digits = raw.replace("-", "").replace(" ", "").trim();
        return IDENTITY.matcher(digits).matches() ? digits : null;
    }

    static String normalizePhone(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();
        return PHONE.matcher(trimmed).matches() ? trimmed : "INVALID";
    }

    static Map<String, String> validateEmployment(LocalDate dateOfBirth, LocalDate joinDate, LocalDate lastWorkingDay,
                                                  LocalDate today) {
        Map<String, String> errors = new LinkedHashMap<>();
        if (dateOfBirth.isAfter(today)) {
            errors.put("dateOfBirth", "Date of birth cannot be in the future.");
        } else if (joinDate.isBefore(dateOfBirth.plusYears(MIN_AGE))) {
            errors.put("joinDate", "The employee must be at least " + MIN_AGE + " on the join date.");
        } else if (!YearMonth.from(joinDate).isBefore(YearMonth.from(dateOfBirth.plusYears(UNSUPPORTED_FROM_AGE)))) {
            errors.put("joinDate", "Employees from the month they turn " + UNSUPPORTED_FROM_AGE
                    + " are not supported by this application.");
        }
        if (lastWorkingDay != null && lastWorkingDay.isBefore(joinDate)) {
            errors.put("lastWorkingDay", "The last working day cannot be before the join date.");
        }
        return errors;
    }
}
