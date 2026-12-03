package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;

/** Exactly one authentication mode: neither, or local mixed with hosted, refuses to start (hosted alone is covered by HostedStartupTest). */
class NonLocalProfileTest {

    @Test
    void applicationRefusesToStartWithNoAuthenticationModeProfile() {
        Throwable failure = null;
        try {
            new SpringApplicationBuilder(HrPayrollApplication.class)
                    .web(WebApplicationType.NONE)
                    .profiles("test")
                    .run("--spring.datasource.url=" + IntegrationTestBase.POSTGRES.getJdbcUrl(),
                            "--spring.datasource.username=" + IntegrationTestBase.POSTGRES.getUsername(),
                            "--spring.datasource.password=" + IntegrationTestBase.POSTGRES.getPassword());
        } catch (Throwable t) {
            failure = t;
        }
        assertThat(failure).as("startup must fail").isNotNull();
        StringBuilder chain = new StringBuilder();
        for (Throwable t = failure; t != null; t = t.getCause()) {
            chain.append(t.getMessage()).append(' ');
        }
        assertThat(chain.toString()).contains("Refusing to start").contains("exactly one authentication mode");
    }

    private static String startupFailure(String[] profiles, String... extraArgs) {
        java.util.List<String> args = new java.util.ArrayList<>(java.util.List.of(
                "--spring.datasource.url=" + IntegrationTestBase.POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + IntegrationTestBase.POSTGRES.getUsername(),
                "--spring.datasource.password=" + IntegrationTestBase.POSTGRES.getPassword(),
                "--app.auth.local.jwt-secret=" + IntegrationTestBase.TEST_SECRET));
        args.addAll(java.util.List.of(extraArgs));
        Throwable failure = null;
        try {
            new SpringApplicationBuilder(HrPayrollApplication.class).web(WebApplicationType.NONE).profiles(profiles).run(args.toArray(new String[0]));
        } catch (Throwable t) {
            failure = t;
        }
        assertThat(failure).as("startup must fail").isNotNull();
        StringBuilder chain = new StringBuilder();
        for (Throwable t = failure; t != null; t = t.getCause()) chain.append(t.getMessage()).append(' ');
        return chain.toString();
    }

    @Test
    void localCombinedWithHostedRefusesToStart() {
        assertThat(startupFailure(new String[] {"local", "hosted"})).contains("Refusing to start").contains("cannot be combined");
    }

    @Test
    void aLocalDeploymentAskingForHostedModeThroughConfigurationRefusesToStart() {
        assertThat(startupFailure(new String[] {"local"}, "--app.auth.mode=hosted")).contains("Refusing to start").contains("mixed local/hosted");
    }
}
