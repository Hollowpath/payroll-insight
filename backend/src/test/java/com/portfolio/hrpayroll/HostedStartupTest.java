package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.security.AuthMode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

/**
 * The application's own startup, for real (a full Spring Boot start against the disposable PostgreSQL as the restricted runtime role):
 * valid hosted start, exactly one mode, every missing or invalid hosted setting, leftover local settings, a database that has run local
 * mode, and a normal local start. Nothing here uses the test-only loopback policy: these starts run on the strict, https-only runtime
 * configuration, with inert synthetic provider addresses (no request is made to them at startup).
 */
class HostedStartupTest {
    private static final List<String> HOSTED = List.of("hosted");

    @BeforeEach @AfterEach
    void cleanDatabase() {
        HostedTestSupport.cleanDatabase();
    }

    private static String refusal(List<String> profiles, Map<String, String> properties) {
        Throwable failure = HostedTestSupport.startFailure(profiles, properties);
        assertThat(failure).as("startup must fail for " + profiles).isNotNull();
        return HostedTestSupport.failureText(failure);
    }

    private static Map<String, String> with(String key, String value) {
        Map<String, String> m = new HashMap<>(HostedTestSupport.settings(null));
        m.put(key, value);
        return m;
    }

    // ---- valid start ----------------------------------------------------------------------------------------------------

    @Test
    void validHostedConfigurationStartsWithOnlyTheHostedChainAndNothingLocal() {
        try (ConfigurableApplicationContext context = HostedTestSupport.startServer(HOSTED, HostedTestSupport.settings(null))) {
            assertThat(context.getBeansOfType(AuthMode.class).values()).containsExactly(AuthMode.HOSTED);
            assertThat(context.getBeansOfType(SecurityFilterChain.class)).as("the hosted chain is the only chain").hasSize(1);
            assertThat(context.getBeanNamesForType(JwtDecoder.class)).isEmpty();
            assertThat(context.getBeanNamesForType(JwtEncoder.class)).isEmpty();
            // No local sign-in, token, or seeding component exists in the context at all.
            for (String name : context.getBeanDefinitionNames()) {
                Class<?> type = context.getType(name);
                String type_ = type == null ? "" : type.getName();
                assertThat(type_).as(name).doesNotStartWith("com.portfolio.hrpayroll.seed.")
                        .isNotIn("com.portfolio.hrpayroll.security.AuthController", "com.portfolio.hrpayroll.security.LocalJwtConfig", "com.portfolio.hrpayroll.security.SecurityConfig");
            }
            // No default user with a generated password, and a password encoder that can neither hash nor match.
            UserDetailsService users = context.getBean(UserDetailsService.class);
            assertThat(users).isInstanceOf(InMemoryUserDetailsManager.class);
            assertThat(((InMemoryUserDetailsManager) users).userExists("user")).isFalse();
            PasswordEncoder encoder = context.getBean(PasswordEncoder.class);
            assertThat(encoder.matches("anything", "$2a$10$anything")).isFalse();
            org.junit.jupiter.api.Assertions.assertThrows(UnsupportedOperationException.class, () -> encoder.encode("anything"));
        }
    }

    // ---- exactly one authentication mode ---------------------------------------------------------------------------------

    @Test
    void exactlyOneModeIsRequired() {
        assertThat(refusal(List.of("test"), HostedTestSupport.settings(null))).contains("Refusing to start").contains("exactly one authentication mode");
        assertThat(refusal(List.of("local", "hosted"), withLocalSecret(HostedTestSupport.settings(null)))).contains("Refusing to start").contains("cannot be combined");
        assertThat(refusal(List.of("operator"), HostedTestSupport.settings(null))).contains("Refusing to start");
        assertThat(refusal(List.of("local", "operator"), withLocalSecret(Map.of()))).contains("Refusing to start").contains("operator");
        assertThat(refusal(HOSTED, with("app.auth.mode", "local"))).contains("mixed local/hosted");
    }

    private static Map<String, String> withLocalSecret(Map<String, String> m) {
        Map<String, String> all = new HashMap<>(m);
        all.put("app.auth.local.jwt-secret", IntegrationTestBase.TEST_SECRET);
        return all;
    }

    // ---- hosted settings ----------------------------------------------------------------------------------------------------

    @Test
    void missingHostedSettingsFailStartupAndAreNamedWithoutValues() {
        String all = refusal(HOSTED, Map.of());
        assertThat(all).contains("Refusing to start").contains("app.hosted.issuer").contains("app.hosted.client-secret").contains("app.hosted.pkce-key").contains("app.hosted.csrf-key");

        Map<String, String> noSecret = new HashMap<>(HostedTestSupport.settings(null));
        noSecret.remove("app.hosted.client-secret");
        String one = refusal(HOSTED, noSecret);
        assertThat(one).contains("app.hosted.client-secret").doesNotContain("app.hosted.issuer,").doesNotContain(HostedTestSupport.PKCE_KEY);
    }

    @Test
    void invalidHostedSettingsFailStartupAndNeverEchoASecret() {
        String http = refusal(HOSTED, with("app.hosted.token-endpoint", "http://auth.example.invalid/oauth2/token"));
        assertThat(http).contains("app.hosted.token-endpoint").doesNotContain("auth.example.invalid/oauth2/token");
        assertThat(refusal(HOSTED, with("app.hosted.authorize-endpoint", "https://localhost/oauth2/authorize"))).contains("app.hosted.authorize-endpoint").contains("loopback");
        String weak = refusal(HOSTED, with("app.hosted.csrf-key", "bm90LWxvbmctZW5vdWdo"));
        assertThat(weak).contains("app.hosted.csrf-key").doesNotContain("bm90LWxvbmctZW5vdWdo");
        assertThat(refusal(HOSTED, with("app.hosted.redirect-uri", HostedTestSupport.ORIGIN + "/elsewhere"))).contains("app.hosted.redirect-uri");
    }

    // ---- no local or demonstration tooling in hosted mode ---------------------------------------------------------------------

    @Test
    void leftoverLocalSettingsRefuseHostedStartup() {
        assertThat(refusal(HOSTED, with("app.auth.local.jwt-secret", IntegrationTestBase.TEST_SECRET))).contains("local-only settings").contains("app.auth.local.jwt-secret")
                .doesNotContain(IntegrationTestBase.TEST_SECRET);
        assertThat(refusal(HOSTED, with("app.seed.enabled", "true"))).contains("app.seed.enabled");
        assertThat(refusal(HOSTED, with("app.seed.payroll-demo", "true"))).contains("app.seed.payroll-demo");
        assertThat(refusal(HOSTED, with("app.seed.payroll-fixtures", "true"))).contains("app.seed.payroll-fixtures");
        assertThat(refusal(HOSTED, with("app.seed.reset-passwords", "true"))).contains("app.seed.reset-passwords");
        Map<String, String> demo = with("app.demo.time.enabled", "true");
        demo.put("app.demo.time.offset", "-P30D");
        assertThat(refusal(HOSTED, demo)).contains("app.demo.time.enabled").contains("app.demo.time.offset");
    }

    // ---- a dedicated database ---------------------------------------------------------------------------------------------------

    @Test
    void aDatabaseThatHasRunLocalModeIsRefused() {
        IntegrationTestBase.OWNER_JDBC.update("INSERT INTO user_identity (id, email, password_hash, role, employee_id, display_name, active, created_at) "
                + "VALUES (?, 'old@example.invalid', 'not-a-real-hash', 'ADMIN', NULL, 'Old', false, now())", UUID.randomUUID());      // a password hash, even inactive
        assertThat(refusal(HOSTED, HostedTestSupport.settings(null))).contains("Refusing to start").contains("LOCAL_USE_EVIDENCE");
        IntegrationTestBase.OWNER_JDBC.update("DELETE FROM user_identity");

        for (String[] evidence : new String[][] {{"LOCAL_SEED", "X"}, {"PAYROLL_DEMO_PLAN", "X"}, {"PAYROLL_FIXTURE_SEED", "X"}, {"TEST", "ADMIN_IDENTITY_CREATED"}, {"TEST", "PASSWORD_RESET"}}) {
            IntegrationTestBase.OWNER_JDBC.execute("TRUNCATE audit_event");
            IntegrationTestBase.OWNER_JDBC.update("INSERT INTO audit_event (id, occurred_at, actor_label, action, target_type, target_id, summary) VALUES (?, now(), ?, ?, 'X', ?, '{}')",
                    UUID.randomUUID(), evidence[0], evidence[1], UUID.randomUUID());
            assertThat(refusal(HOSTED, HostedTestSupport.settings(null))).as(evidence[0] + "/" + evidence[1]).contains("LOCAL_USE_EVIDENCE");
        }
    }

    // ---- normal local startup ----------------------------------------------------------------------------------------------------

    @Test
    void normalLocalStartupIsUnchangedAndHasNoHostedComponents() {
        try (ConfigurableApplicationContext context = HostedTestSupport.startServer(List.of("local"), withLocalSecret(Map.of()))) {
            assertThat(context.getBeansOfType(AuthMode.class).values()).containsExactly(AuthMode.LOCAL);
            assertThat(context.getBeansOfType(SecurityFilterChain.class)).hasSize(1);
            assertThat(context.getBeanNamesForType(JwtDecoder.class)).isNotEmpty();
            for (String name : context.getBeanDefinitionNames()) {
                Class<?> type = context.getType(name);
                String type_ = type == null ? "" : type.getName();
                assertThat(type_).as(name).doesNotContain("Hosted").doesNotContain("RuntimeAuthEndpoints");
            }
            assertThat(context.getBeanNamesForType(PasswordEncoder.class)).hasSize(1);
        }
    }
}
