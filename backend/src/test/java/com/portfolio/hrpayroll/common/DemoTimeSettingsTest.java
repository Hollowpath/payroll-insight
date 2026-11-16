package com.portfolio.hrpayroll.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class DemoTimeSettingsTest {
    @Test
    void disabledMeansRealTime() {
        assertThat(DemoTimeSettings.resolve(false, null, true)).isNull();
        assertThat(DemoTimeSettings.resolve(false, "  ", false)).isNull();
    }

    @Test
    void anOffsetWithoutEnablingIsRejected() {
        assertThatThrownBy(() -> DemoTimeSettings.resolve(false, "-P10D", true)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void enablingOffTheLocalProfileIsRejected() {
        assertThatThrownBy(() -> DemoTimeSettings.resolve(true, "-P10D", false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("local");
    }

    @Test
    void aMissingOrMalformedOffsetIsRejected() {
        assertThatThrownBy(() -> DemoTimeSettings.resolve(true, null, true)).hasMessageContaining("missing");
        assertThatThrownBy(() -> DemoTimeSettings.resolve(true, "ten days", true)).hasMessageContaining("ISO-8601");
    }

    @Test
    void theBoundIsFourHundredDaysEitherWay() {
        assertThat(DemoTimeSettings.resolve(true, "-P400D", true)).isEqualTo(Duration.ofDays(-400));
        assertThat(DemoTimeSettings.resolve(true, "P400D", true)).isEqualTo(Duration.ofDays(400));
        assertThatThrownBy(() -> DemoTimeSettings.resolve(true, "-P401D", true)).hasMessageContaining("safe bound");
        assertThatThrownBy(() -> DemoTimeSettings.resolve(true, "P401D", true)).hasMessageContaining("safe bound");
    }

    @Test
    void companyTimeUsesKualaLumpurAcrossTheUtcDayBoundary() {
        // 2026-08-31 17:00 UTC is already 2026-09-01 01:00 in Kuala Lumpur.
        var at = new CompanyTime(Clock.fixed(Instant.parse("2026-08-31T17:00:00Z"), ZoneOffset.UTC));
        assertThat(at.today()).isEqualTo(LocalDate.parse("2026-09-01"));
        var before = new CompanyTime(Clock.fixed(Instant.parse("2026-08-31T15:59:59Z"), ZoneOffset.UTC));
        assertThat(before.today()).isEqualTo(LocalDate.parse("2026-08-31"));
        assertThat(at.zone().getId()).isEqualTo("Asia/Kuala_Lumpur");
    }
}
