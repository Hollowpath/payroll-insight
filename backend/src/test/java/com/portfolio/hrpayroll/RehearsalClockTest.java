package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.hrpayroll.common.RehearsalClock;
import com.portfolio.hrpayroll.common.RehearsalExpiredException;
import com.portfolio.hrpayroll.common.RehearsalTime;
import com.portfolio.hrpayroll.common.RehearsalTime.Marker;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** The pure rules of the isolated synthetic rehearsal clock: every gate, the wrong run, a missing marker, and expiry after startup. No database. */
class RehearsalClockTest {
    private static final String ORIGIN = "https://hr-demo.test";
    private static final String RUN = "d2612120244-f94b65";
    private static final Instant T0 = Instant.parse("2026-12-12T00:00:00Z");

    /** A real clock the test can move. */
    static final class Moving extends Clock {
        volatile Instant now;
        Moving(Instant now) { this.now = now; }
        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId z) { return this; }
        @Override public Instant instant() { return now; }
    }

    private static RehearsalTime.Settings ok() {
        return RehearsalTime.resolve(true, "-P320D", RUN, true, true, false, ORIGIN);
    }

    @Test
    void notConfiguredMeansNoRehearsalClock() {
        assertThat(RehearsalTime.resolve(false, null, null, true, false, false, ORIGIN)).isNull();
        assertThat(RehearsalTime.resolve(false, "", " ", true, false, false, null)).isNull();
    }

    @Test
    void aHalfConfiguredRehearsalIsRefused() {
        assertThatThrownBy(() -> RehearsalTime.resolve(false, null, null, true, true, false, ORIGIN)).hasMessageContaining("'rehearsal' profile is active");
        assertThatThrownBy(() -> RehearsalTime.resolve(false, "-P1D", null, true, false, false, ORIGIN)).hasMessageContaining("not true");
        assertThatThrownBy(() -> RehearsalTime.resolve(false, null, RUN, true, false, false, ORIGIN)).hasMessageContaining("not true");
    }

    @Test
    void itNeedsBothHostedAndRehearsalProfilesAndNeverLocal() {
        assertThatThrownBy(() -> RehearsalTime.resolve(true, "-P320D", RUN, false, true, false, ORIGIN)).hasMessageContaining("'hosted' and the 'rehearsal'");
        assertThatThrownBy(() -> RehearsalTime.resolve(true, "-P320D", RUN, true, false, false, ORIGIN)).hasMessageContaining("'hosted' and the 'rehearsal'");
        assertThatThrownBy(() -> RehearsalTime.resolve(true, "-P320D", RUN, true, true, true, ORIGIN)).hasMessageContaining("'local'");
    }

    @Test
    void onlyAReservedNameQualifiesAsTheDomainFreeRehearsalLaunch() {
        for (String bad : new String[] {null, "", "https://hr.example.org", "https://payroll.company.com", "https://hr-demo.local", "https://localhost", "http://[::1]", "not a url"}) {
            assertThatThrownBy(() -> RehearsalTime.resolve(true, "-P320D", RUN, true, true, false, bad)).hasMessageContaining("reserved name");
        }
        for (String good : new String[] {"https://hr-demo.test", "https://HR-DEMO.Test", "https://a.example", "https://svc.internal"}) {
            assertThat(RehearsalTime.resolve(true, "-P320D", RUN, true, true, false, good)).isNotNull();
        }
    }

    @Test
    void theRunIdAndTheOffsetAreValidated() {
        for (String bad : new String[] {null, "", "short", "has space in it", "x".repeat(41)}) {
            assertThatThrownBy(() -> RehearsalTime.resolve(true, "-P320D", bad, true, true, false, ORIGIN)).hasMessageContaining("run-id");
        }
        assertThatThrownBy(() -> RehearsalTime.resolve(true, null, RUN, true, true, false, ORIGIN)).hasMessageContaining("offset is missing");
        assertThatThrownBy(() -> RehearsalTime.resolve(true, "soon", RUN, true, true, false, ORIGIN)).hasMessageContaining("ISO-8601");
        assertThatThrownBy(() -> RehearsalTime.resolve(true, "-P401D", RUN, true, true, false, ORIGIN)).hasMessageContaining("safe bound");
        assertThat(ok().offset()).isEqualTo(Duration.ofDays(-320));
        assertThat(RehearsalTime.resolve(true, "-P400D", RUN, true, true, false, ORIGIN)).isNotNull();
    }

    @Test
    void theMarkerMustExistMatchTheRunBeShortLivedAndUnexpired() {
        Marker good = new Marker(RUN, T0, T0.plus(Duration.ofHours(24)));
        RehearsalTime.requireMarker(good, RUN, T0.plusSeconds(1));
        assertThatThrownBy(() -> RehearsalTime.requireMarker(null, RUN, T0)).hasMessageContaining("no rehearsal marker");
        assertThatThrownBy(() -> RehearsalTime.requireMarker(good, "another-run-id", T0)).hasMessageContaining("different run");
        assertThatThrownBy(() -> RehearsalTime.requireMarker(new Marker(RUN, T0, T0.plus(Duration.ofHours(25))), RUN, T0)).hasMessageContaining("lifetime");
        assertThatThrownBy(() -> RehearsalTime.requireMarker(good, RUN, T0.plus(Duration.ofHours(24)))).hasMessageContaining("expired");
    }

    @Test
    void theClockAppliesTheOffsetAndReadsTheMarkerOnce() {
        Moving real = new Moving(T0);
        AtomicInteger loads = new AtomicInteger();
        RehearsalClock clock = new RehearsalClock(real, Duration.ofDays(-320), RUN, () -> { loads.incrementAndGet(); return new Marker(RUN, T0, T0.plus(Duration.ofHours(12))); });
        assertThat(clock.instant()).isEqualTo(T0.minus(Duration.ofDays(320)));
        real.now = T0.plusSeconds(90);                         // advancing, not frozen
        assertThat(clock.instant()).isEqualTo(T0.plusSeconds(90).minus(Duration.ofDays(320)));
        assertThat(clock.millis()).isEqualTo(clock.instant().toEpochMilli());
        assertThat(clock.expiresAt()).isEqualTo(T0.plus(Duration.ofHours(12)));
        assertThat(loads.get()).isEqualTo(1);
        assertThat(clock.withZone(ZoneId.of("Asia/Kuala_Lumpur")).instant()).isEqualTo(clock.instant());
    }

    @Test
    void aMissingMarkerOrTheWrongRunStopsTheFirstUse() {
        Moving real = new Moving(T0);
        RehearsalClock missing = new RehearsalClock(real, Duration.ofDays(-1), RUN, () -> null);
        assertThatThrownBy(missing::instant).isInstanceOf(RehearsalTime.Refused.class).hasMessageContaining("no rehearsal marker");
        RehearsalClock foreign = new RehearsalClock(real, Duration.ofDays(-1), RUN, () -> new Marker("another-run-id", T0, T0.plus(Duration.ofHours(1))));
        assertThatThrownBy(foreign::instant).isInstanceOf(RehearsalTime.Refused.class).hasMessageContaining("different run");
    }

    @Test
    void aMarkerThatExpiresWhileRunningRefusesEveryLaterReadAndNeverFallsBackToRealTime() {
        Moving real = new Moving(T0);
        RehearsalClock clock = new RehearsalClock(real, Duration.ofDays(-320), RUN, () -> new Marker(RUN, T0, T0.plus(Duration.ofHours(2))));
        assertThat(clock.instant()).isNotNull();
        real.now = T0.plus(Duration.ofHours(2)).minusSeconds(1);
        assertThat(clock.instant()).isNotNull();               // still inside the window
        real.now = T0.plus(Duration.ofHours(2));               // the marker's real-time expiry
        assertThatThrownBy(clock::instant).isInstanceOf(RehearsalExpiredException.class);
        assertThatThrownBy(clock::millis).isInstanceOf(RehearsalExpiredException.class);
        assertThatThrownBy(clock::expiresAt).isInstanceOf(RehearsalExpiredException.class);
        real.now = T0.plus(Duration.ofDays(3));                // and it stays refused: no recovery without a restart
        assertThatThrownBy(clock::instant).isInstanceOf(RehearsalExpiredException.class);
    }
}
