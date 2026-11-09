package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;

/** Local authentication must exist only in the 'local' profile: any other profile refuses to start. */
class NonLocalProfileTest {

    @Test
    void applicationRefusesToStartWithoutTheLocalProfile() {
        Throwable failure = null;
        try {
            new SpringApplicationBuilder(HrPayrollApplication.class)
                    .web(WebApplicationType.NONE)
                    .profiles("hosted")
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
        assertThat(chain.toString()).contains("Refusing to start").contains("local");
    }
}
