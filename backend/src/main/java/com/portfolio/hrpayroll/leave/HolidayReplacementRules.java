package com.portfolio.hrpayroll.leave;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * The D-61 general substitution rules as a pure, deterministic function (no clock, database or randomness).
 *
 * <p>A paid holiday that falls on the designated Sunday rest day, or on the same date as another paid holiday, is
 * replaced by the next working day (Monday to Friday) that is not already a paid holiday or an earlier replacement:
 * Sunday 1 Feb 2026 with FT Day and Thaipusam gives Monday 2 Feb and Tuesday 3 Feb (HX-3); Sunday 31 May with Monday
 * 1 Jun already a holiday gives Tuesday 2 Jun (HX-3b); a Sunday alone gives Monday (HX-2). A Saturday holiday on its
 * own receives <strong>no</strong> automatic substitute (HX-2b), and individually agreed alternative dates are not
 * supported (D-61).
 *
 * <p>When several holidays share a date, which of them is "the replaced one" is ordered deterministically (the type
 * order MANDATORY, SELECTED_SIX, ADDITIONAL_FEDERAL, OPTIONAL_COMPANY_PAID, then the id, so a rename never changes it). The order changes only which origin a replacement is
 * linked to, never the set of replacement dates; D-61 and the reviewed fixtures do not settle that link, so it is a
 * documented tie-break and not a legal finding.
 */
public final class HolidayReplacementRules {
    private HolidayReplacementRules() {}

    public enum Reason { SUNDAY_REST_DAY, OVERLAP }

    /** One non-derived paid holiday (any type with {@link HolidayType#isPaidOrigin()}). */
    public record Origin(UUID id, LocalDate date, String name, HolidayType type) {}

    /** A required replacement: the origin it replaces, the replacement date and why. */
    public record Replacement(UUID originId, LocalDate date, Reason reason) {}

    private static final Comparator<Origin> PRIORITY = Comparator
            .comparingInt((Origin o) -> o.type().ordinal())
            .thenComparing(Origin::id);

    /** The replacements the calendar needs, ordered by replacement date then origin id. */
    public static List<Replacement> derive(List<Origin> origins) {
        Set<LocalDate> occupied = new HashSet<>();
        Map<LocalDate, List<Origin>> byDate = new TreeMap<>();
        for (Origin o : origins) {
            if (!o.type().isPaidOrigin()) {
                continue;
            }
            occupied.add(o.date());
            byDate.computeIfAbsent(o.date(), d -> new ArrayList<>()).add(o);
        }
        List<Replacement> result = new ArrayList<>();
        for (var entry : byDate.entrySet()) {
            LocalDate date = entry.getKey();
            List<Origin> sameDate = new ArrayList<>(entry.getValue());
            sameDate.sort(PRIORITY);
            boolean sunday = date.getDayOfWeek() == DayOfWeek.SUNDAY;
            // On a Sunday every holiday moves; on any other date the first keeps the date and the others move (overlap).
            int firstMoving = sunday ? 0 : 1;
            for (int i = firstMoving; i < sameDate.size(); i++) {
                Reason reason = sunday ? Reason.SUNDAY_REST_DAY : Reason.OVERLAP;
                LocalDate target = nextWorkingDay(date, occupied);
                occupied.add(target);
                result.add(new Replacement(sameDate.get(i).id(), target, reason));
            }
        }
        result.sort(Comparator.comparing(Replacement::date).thenComparing(Replacement::originId));
        return result;
    }

    /** The first Monday to Friday date after {@code from} that is not in {@code occupied}. */
    static LocalDate nextWorkingDay(LocalDate from, Set<LocalDate> occupied) {
        LocalDate d = from.plusDays(1);
        while (!LeaveCalendar.isWeekday(d) || occupied.contains(d)) {
            d = d.plusDays(1);
        }
        return d;
    }
}
