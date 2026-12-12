package com.portfolio.hrpayroll.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.env.MockEnvironment;

/**
 * The real {@code ClockConfig.clock(...)} wiring from profiles and properties (no Spring context, no database): the ordinary clocks are unchanged,
 * and the rehearsal clock appears only when every gate holds. The marker itself is only read on first use, so no database is needed here.
 */
class ClockConfigTest {
    private static final ObjectProvider<JdbcClient> NO_DATABASE = new ObjectProvider<>() {
        @Override public JdbcClient getObject(Object... args) { throw new IllegalStateException("no database in this test"); }
        @Override public JdbcClient getObject() { throw new IllegalStateException("no database in this test"); }
        @Override public JdbcClient getIfAvailable() { return null; }
        @Override public JdbcClient getIfUnique() { return null; }
    };

    private static MockEnvironment rehearsal() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("hosted", "rehearsal");
        env.setProperty("app.rehearsal.time.enabled", "true");
        env.setProperty("app.rehearsal.time.offset", "-P320D");
        env.setProperty("app.rehearsal.run-id", "rehearsal-it-001");
        env.setProperty("app.hosted.app-origin", "https://hr-demo.test");
        return env;
    }

    private static Clock clock(MockEnvironment env) {
        return new ClockConfig().clock(env, NO_DATABASE);
    }

    @Test
    void ordinaryModesKeepTheirOwnClocks() {
        MockEnvironment hosted = new MockEnvironment();
        hosted.setActiveProfiles("hosted");
        assertThat(clock(hosted)).isNotInstanceOf(RehearsalClock.class);
        MockEnvironment local = new MockEnvironment();
        local.setActiveProfiles("local");
        assertThat(clock(local)).isNotInstanceOf(RehearsalClock.class);
        // Hosted mode with empty rehearsal values (what the compose file passes when it is not a rehearsal) is an ordinary hosted clock.
        hosted.setProperty("app.rehearsal.time.enabled", "");
        hosted.setProperty("app.rehearsal.time.offset", "");
        hosted.setProperty("app.rehearsal.run-id", "");
        assertThat(clock(hosted)).isNotInstanceOf(RehearsalClock.class);
    }

    @Test
    void theRehearsalClockAppearsOnlyWhenEveryGateHolds() {
        Clock c = clock(rehearsal());
        assertThat(c).isInstanceOf(RehearsalClock.class);
        assertThat(((RehearsalClock) c).runId()).isEqualTo("rehearsal-it-001");
    }

    @Test
    void anyMissingGateRefusesAtStartup() {
        MockEnvironment noProfile = rehearsal();
        noProfile.setActiveProfiles("hosted");
        assertThatThrownBy(() -> clock(noProfile)).isInstanceOf(RehearsalTime.Refused.class).hasMessageContaining("'hosted' and the 'rehearsal'");

        MockEnvironment local = rehearsal();
        local.setActiveProfiles("local", "hosted", "rehearsal");
        assertThatThrownBy(() -> clock(local)).hasMessageContaining("'local'");

        MockEnvironment publicName = rehearsal();
        publicName.setProperty("app.hosted.app-origin", "https://payroll.example.org");
        assertThatThrownBy(() -> clock(publicName)).hasMessageContaining("reserved name");

        MockEnvironment noOrigin = rehearsal();
        noOrigin.setProperty("app.hosted.app-origin", "");
        assertThatThrownBy(() -> clock(noOrigin)).hasMessageContaining("reserved name");

        MockEnvironment noRun = rehearsal();
        noRun.setProperty("app.rehearsal.run-id", "");
        assertThatThrownBy(() -> clock(noRun)).hasMessageContaining("run-id");

        MockEnvironment profileOnly = new MockEnvironment();
        profileOnly.setActiveProfiles("hosted", "rehearsal");
        assertThatThrownBy(() -> clock(profileOnly)).hasMessageContaining("not true");

        MockEnvironment settingsOnly = new MockEnvironment();
        settingsOnly.setActiveProfiles("hosted");
        settingsOnly.setProperty("app.rehearsal.time.offset", "-P1D");
        assertThatThrownBy(() -> clock(settingsOnly)).hasMessageContaining("not true");
    }

    @Test
    void theRehearsalAndTheDemonstrationClocksCannotBothBeOn() {
        MockEnvironment both = rehearsal();
        both.setProperty("app.demo.time.enabled", "true");
        both.setProperty("app.demo.time.offset", "-P1D");
        // The demonstration clock is itself refused outside the local profile, before the rehearsal is considered.
        assertThatThrownBy(() -> clock(both)).isInstanceOf(IllegalStateException.class).hasMessageContaining("'local' profile");
    }
}
