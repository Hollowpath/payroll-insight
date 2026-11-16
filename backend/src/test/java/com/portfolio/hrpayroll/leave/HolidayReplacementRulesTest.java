package com.portfolio.hrpayroll.leave;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.leave.HolidayReplacementRules.Origin;
import com.portfolio.hrpayroll.leave.HolidayReplacementRules.Reason;
import com.portfolio.hrpayroll.leave.HolidayReplacementRules.Replacement;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class HolidayReplacementRulesTest {
    static Origin o(String date, String name, HolidayType type) {
        return new Origin(UUID.nameUUIDFromBytes(name.getBytes()), LocalDate.parse(date), name, type);
    }

    static List<LocalDate> dates(List<Replacement> r) {
        return r.stream().map(Replacement::date).toList();
    }

    @Test
    void aSundayHolidayMovesToTheNextMonday() { // HX-2
        var r = HolidayReplacementRules.derive(List.of(o("2026-08-30", "Sunday one", HolidayType.MANDATORY)));
        assertThat(dates(r)).containsExactly(LocalDate.parse("2026-08-31"));
        assertThat(r.get(0).reason()).isEqualTo(Reason.SUNDAY_REST_DAY);
    }

    @Test
    void aSaturdayHolidayAloneHasNoSubstitute() { // HX-2b
        assertThat(HolidayReplacementRules.derive(List.of(o("2026-08-29", "Sat", HolidayType.MANDATORY)))).isEmpty();
    }

    @Test
    void aWeekdayHolidayHasNoSubstitute() {
        assertThat(HolidayReplacementRules.derive(List.of(o("2026-08-31", "Mon", HolidayType.SELECTED_SIX)))).isEmpty();
    }

    @Test
    void twoHolidaysOnSundayFirstFebruaryTakeMondayAndTuesday() { // HX-3
        var r = HolidayReplacementRules.derive(List.of(
                o("2026-02-01", "FT Day", HolidayType.MANDATORY), o("2026-02-01", "Thaipusam", HolidayType.SELECTED_SIX)));
        assertThat(dates(r)).containsExactly(LocalDate.parse("2026-02-02"), LocalDate.parse("2026-02-03"));
        assertThat(r).allMatch(x -> x.reason() == Reason.SUNDAY_REST_DAY);
    }

    @Test
    void aSundayHolidayBeforeAnExistingMondayHolidaySkipsToTuesday() { // HX-3b
        var r = HolidayReplacementRules.derive(List.of(
                o("2026-05-31", "Wesak", HolidayType.SELECTED_SIX), o("2026-06-01", "Agong", HolidayType.MANDATORY)));
        assertThat(dates(r)).containsExactly(LocalDate.parse("2026-06-02"));
    }

    @Test
    void anOverlapOnAWeekdayMovesTheSecondHoliday() {
        var r = HolidayReplacementRules.derive(List.of(o("2026-09-16", "Malaysia Day", HolidayType.MANDATORY),
                o("2026-09-16", "Extra", HolidayType.OPTIONAL_COMPANY_PAID)));
        assertThat(dates(r)).containsExactly(LocalDate.parse("2026-09-17"));
        assertThat(r.get(0).reason()).isEqualTo(Reason.OVERLAP);
    }

    @Test
    void aSubstituteAndUnclassifiedRowsAreNeverOrigins() {
        assertThat(HolidayReplacementRules.derive(List.of(o("2026-08-30", "Legacy", HolidayType.UNCLASSIFIED),
                o("2026-08-30", "Derived", HolidayType.STATUTORY_SUBSTITUTE)))).isEmpty();
    }

    @Test
    void theResultIsDeterministicWhateverTheInputOrder() {
        var a = o("2026-02-01", "FT Day", HolidayType.MANDATORY);
        var b = o("2026-02-01", "Thaipusam", HolidayType.SELECTED_SIX);
        assertThat(HolidayReplacementRules.derive(List.of(a, b))).isEqualTo(HolidayReplacementRules.derive(List.of(b, a)));
    }
}
