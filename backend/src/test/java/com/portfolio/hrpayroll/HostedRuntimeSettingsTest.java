package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.hrpayroll.hostedauth.HostedEndpointPolicy;
import com.portfolio.hrpayroll.hostedauth.HostedRuntimeSettings;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** The hosted settings loader: everything explicit, https only (no loopback), refusals name the setting and never a value. */
class HostedRuntimeSettingsTest {

    private static MockEnvironment env(Map<String, String> properties) {
        MockEnvironment env = new MockEnvironment();
        properties.forEach(env::setProperty);
        return env;
    }

    private static Map<String, String> valid() {
        return HostedTestSupport.settings(null);
    }

    @Test
    void validSettingsLoadUnderTheStrictPolicy() {
        HostedRuntimeSettings s = HostedRuntimeSettings.from(env(valid()), HostedEndpointPolicy.STRICT);
        assertThat(s.auth().issuer()).isEqualTo(HostedTestSupport.ISSUER);
        assertThat(s.auth().tokenEndpoint().getScheme()).isEqualTo("https");
        assertThat(s.keys().jwksUri().getPath()).endsWith("/.well-known/jwks.json");
        assertThat(s.auth().toString()).doesNotContain(HostedTestSupport.CLIENT_SECRET);
    }

    @Test
    void everyRequiredSettingIsRequiredAndNamed() {
        for (String name : HostedRuntimeSettings.REQUIRED) {
            Map<String, String> m = new java.util.HashMap<>(valid());
            m.remove("app.hosted." + name);
            assertThatThrownBy(() -> HostedRuntimeSettings.from(env(m), HostedEndpointPolicy.STRICT))
                    .as("missing " + name).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Refusing to start").hasMessageContaining("app.hosted." + name);
        }
        Map<String, String> blank = new java.util.HashMap<>(valid());
        blank.put("app.hosted.client-secret", "   ");
        assertThatThrownBy(() -> HostedRuntimeSettings.from(env(blank), HostedEndpointPolicy.STRICT)).hasMessageContaining("app.hosted.client-secret");
        assertThatThrownBy(() -> HostedRuntimeSettings.from(env(Map.of()), HostedEndpointPolicy.STRICT))
                .hasMessageContaining("app.hosted.issuer").hasMessageContaining("app.hosted.pkce-key").hasMessageContaining("no defaults");
    }

    @Test
    void plainHttpAndLoopbackAreRefusedByTheRuntimePolicyEvenWhenTheClassesBelowWouldAllowThem() {
        // The classes underneath accept plain http to a loopback stub; the runtime policy must not.
        Map<String, String> withStub = new java.util.HashMap<>(valid());
        withStub.put("app.hosted.token-endpoint", "http://127.0.0.1:18999/token");
        withStub.put("app.hosted.revocation-endpoint", "http://127.0.0.1:18999/revoke");
        withStub.put("app.hosted.discovery-uri", "http://127.0.0.1:18999/.well-known/openid-configuration");
        withStub.put("app.hosted.jwks-uri", "http://127.0.0.1:18999/jwks");
        assertThatThrownBy(() -> HostedRuntimeSettings.from(env(withStub), HostedEndpointPolicy.STRICT))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("must be an absolute https address");
        for (String bad : new String[] {"https://localhost/oauth2/token", "https://127.0.0.1/oauth2/token", "https://app.localhost/oauth2/token", "http://auth.example.invalid/oauth2/token"}) {
            Map<String, String> m = new java.util.HashMap<>(valid());
            m.put("app.hosted.token-endpoint", bad);
            m.put("app.hosted.revocation-endpoint", bad.replace("token", "revoke"));
            assertThatThrownBy(() -> HostedRuntimeSettings.from(env(m), HostedEndpointPolicy.STRICT)).as(bad).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("app.hosted.token-endpoint").hasMessageNotContaining(bad);
        }
        Map<String, String> http = new java.util.HashMap<>(valid());
        http.put("app.hosted.app-origin", "http://app.example.invalid");
        assertThatThrownBy(() -> HostedRuntimeSettings.from(env(http), HostedEndpointPolicy.STRICT)).hasMessageContaining("app.hosted.app-origin");
    }

    @Test
    void keysMustBeStrongDistinctAndTheirTextIsNeverEchoed() {
        Map<String, String> weak = new java.util.HashMap<>(valid());
        weak.put("app.hosted.pkce-key", "c2hvcnQ=");
        assertThatThrownBy(() -> HostedRuntimeSettings.from(env(weak), HostedEndpointPolicy.STRICT)).hasMessageContaining("app.hosted.pkce-key").hasMessageContaining("32 bytes");
        Map<String, String> notBase64 = new java.util.HashMap<>(valid());
        notBase64.put("app.hosted.csrf-key", "not*base64*secret-text-that-must-not-leak");
        assertThatThrownBy(() -> HostedRuntimeSettings.from(env(notBase64), HostedEndpointPolicy.STRICT))
                .hasMessageContaining("app.hosted.csrf-key").hasMessageNotContaining("secret-text-that-must-not-leak");
        Map<String, String> same = new java.util.HashMap<>(valid());
        same.put("app.hosted.csrf-key", same.get("app.hosted.pkce-key"));
        assertThatThrownBy(() -> HostedRuntimeSettings.from(env(same), HostedEndpointPolicy.STRICT)).hasMessageContaining("must be different keys");
    }

    @Test
    void theCallbackSignedOutPageAndRevocationHostMustMatchTheDeployment() {
        Map<String, String> redirect = new java.util.HashMap<>(valid());
        redirect.put("app.hosted.redirect-uri", HostedTestSupport.ORIGIN + "/somewhere/else");
        assertThatThrownBy(() -> HostedRuntimeSettings.from(env(redirect), HostedEndpointPolicy.STRICT)).hasMessageContaining("app.hosted.redirect-uri");
        Map<String, String> signedOut = new java.util.HashMap<>(valid());
        signedOut.put("app.hosted.signed-out-uri", "https://elsewhere.example.invalid/login");
        assertThatThrownBy(() -> HostedRuntimeSettings.from(env(signedOut), HostedEndpointPolicy.STRICT)).hasMessageContaining("app.hosted.signed-out-uri");
        Map<String, String> revoke = new java.util.HashMap<>(valid());
        revoke.put("app.hosted.revocation-endpoint", "https://other.example.invalid/oauth2/revoke");
        assertThatThrownBy(() -> HostedRuntimeSettings.from(env(revoke), HostedEndpointPolicy.STRICT)).hasMessageContaining("same host");
        Map<String, String> keys = new java.util.HashMap<>(valid());
        keys.put("app.hosted.jwks-uri", "https://evil.example.invalid/jwks.json");
        assertThatThrownBy(() -> HostedRuntimeSettings.from(env(keys), HostedEndpointPolicy.STRICT)).isInstanceOf(IllegalStateException.class);
        Map<String, String> timeout = new java.util.HashMap<>(valid());
        timeout.put("app.hosted.exchange-timeout", "PT30S");
        assertThatThrownBy(() -> HostedRuntimeSettings.from(env(timeout), HostedEndpointPolicy.STRICT)).hasMessageContaining("exchange timeout");
    }
}
