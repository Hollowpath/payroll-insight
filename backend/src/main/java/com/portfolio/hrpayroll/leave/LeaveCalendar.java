package com.portfolio.hrpayroll.leave;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;

/** Working-day counting: whole days, Monday-Friday, excluding configured company holidays. */
public final class LeaveCalendar {
    private LeaveCalendar() {}

    public static boolean isWeekday(LocalDate d) {
        DayOfWeek w = d.getDayOfWeek();
        return w != DayOfWeek.SATURDAY && w != DayOfWeek.SUNDAY;
    }

    /** Counted days per payroll month (the month each day is dated in). Empty when no working day is in range. */
    public static SortedMap<YearMonth, Integer> countByMonth(LocalDate start, LocalDate end, Set<LocalDate> holidays) {
        SortedMap<YearMonth, Integer> result = new TreeMap<>();
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            if (isWeekday(d) && !holidays.contains(d)) {
                result.merge(YearMonth.from(d), 1, Integer::sum);
            }
        }
        return result;
    }

    public static int total(SortedMap<YearMonth, Integer> byMonth) {
        return byMonth.values().stream().mapToInt(Integer::intValue).sum();
    }
}
