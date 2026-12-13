package com.portfolio.hrpayroll.hostedauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** The invitation settings: off by default, and when on, the pool must be the one behind the configured issuer. */
class InvitationSettingsTest {
    static final String ISSUER = "https://cognito-idp.ap-southeast-1.amazonaws.com/ap-southeast-1_Synthetic1";

    static MockEnvironment on() {
        return new MockEnvironment().withProperty("app.hosted.invitations.enabled", "true")
                .withProperty("app.hosted.invitations.user-pool-id", "ap-southeast-1_Synthetic1")
                .withProperty("app.hosted.invitations.region", "ap-southeast-1");
    }

    @Test
    void isOffByDefaultAndNeedsNoOtherSetting() {
        assertThat(InvitationSettings.from(new MockEnvironment(), ISSUER).enabled()).isFalse();
        assertThat(InvitationSettings.from(new MockEnvironment().withProperty("app.hosted.invitations.enabled", "false"), ISSUER).enabled()).isFalse();
    }

    @Test
    void whenOnItReadsThePoolAndDefaultsTheValidityToSevenDays() {
        InvitationSettings s = InvitationSettings.from(on(), ISSUER);
        assertThat(s.enabled()).isTrue();
        assertThat(s.userPoolId()).isEqualTo("ap-southeast-1_Synthetic1");
        assertThat(s.validity()).isEqualTo(Duration.ofDays(7));
        assertThat(InvitationSettings.from(on().withProperty("app.hosted.invitations.validity", "P2D"), ISSUER).validity()).isEqualTo(Duration.ofDays(2));
    }

    @Test
    void aPoolThatIsNotTheIssuersPoolIsRefusedBeforeAnythingIsSent() {
        assertThatThrownBy(() -> InvitationSettings.from(on(), "https://cognito-idp.ap-southeast-1.amazonaws.com/ap-southeast-1_Other")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("app.hosted.invitations.user-pool-id").hasMessageNotContaining("Synthetic1");
        assertThatThrownBy(() -> InvitationSettings.from(on(), "https://idp.example.invalid/pool-1")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> InvitationSettings.from(on().withProperty("app.hosted.invitations.region", "eu-west-2"), ISSUER)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void missingOrInvalidValuesAreRefusedByName() {
        assertThatThrownBy(() -> InvitationSettings.from(new MockEnvironment().withProperty("app.hosted.invitations.enabled", "true"), ISSUER))
                .hasMessageContaining("user-pool-id");
        assertThatThrownBy(() -> InvitationSettings.from(new MockEnvironment().withProperty("app.hosted.invitations.enabled", "yes"), ISSUER))
                .hasMessageContaining("enabled");
        assertThatThrownBy(() -> InvitationSettings.from(on().withProperty("app.hosted.invitations.validity", "PT10M"), ISSUER)).hasMessageContaining("validity");
        assertThatThrownBy(() -> InvitationSettings.from(on().withProperty("app.hosted.invitations.validity", "soon"), ISSUER)).hasMessageContaining("ISO-8601");
        assertThatThrownBy(() -> InvitationSettings.from(on().withProperty("app.hosted.invitations.timeout", "PT30S"), ISSUER)).hasMessageContaining("timeout");
    }
}
