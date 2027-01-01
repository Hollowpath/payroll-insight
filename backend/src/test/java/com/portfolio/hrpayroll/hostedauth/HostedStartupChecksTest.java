package com.portfolio.hrpayroll.hostedauth;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.security.AuthMode;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Each readiness rule on its own: removing any one component makes the hosted startup check refuse, and a complete set passes. */
class HostedStartupChecksTest {
    private static HostedStartupChecks.Facts ok() {
        return new HostedStartupChecks.Facts(true, true, true, false, 1, AuthMode.HOSTED, false, true, 1, true);
    }

    @Test
    void aCompleteHostedServerPasses() {
        assertThat(HostedStartupChecks.failures(ok())).isEmpty();
        assertThat(HostedStartupChecks.failures(new HostedStartupChecks.Facts(false, true, true, false, 1, AuthMode.HOSTED, false, true, 0, false)))
                .as("the operator run has no chain and needs none").isEmpty();
    }

    @Test
    void eachMissingOrWrongComponentIsRefusedWithItsOwnCode() {
        assertThat(HostedStartupChecks.failures(new HostedStartupChecks.Facts(true, false, true, false, 1, AuthMode.HOSTED, false, true, 1, true))).containsExactly("HOSTED_TABLES_MISSING");
        assertThat(HostedStartupChecks.failures(new HostedStartupChecks.Facts(true, true, false, false, 1, AuthMode.HOSTED, false, true, 1, true))).containsExactly("HOSTED_SCHEMA_OUTDATED");
        assertThat(HostedStartupChecks.failures(new HostedStartupChecks.Facts(true, true, true, true, 1, AuthMode.HOSTED, false, true, 1, true))).containsExactly("LOCAL_USE_EVIDENCE");
        assertThat(HostedStartupChecks.failures(new HostedStartupChecks.Facts(true, true, true, false, 1, AuthMode.LOCAL, false, true, 1, true))).containsExactly("AUTH_MODE");
        assertThat(HostedStartupChecks.failures(new HostedStartupChecks.Facts(true, true, true, false, 2, AuthMode.HOSTED, false, true, 1, true))).containsExactly("AUTH_MODE");
        assertThat(HostedStartupChecks.failures(new HostedStartupChecks.Facts(true, true, true, false, 0, null, false, true, 1, true))).containsExactly("AUTH_MODE");
        assertThat(HostedStartupChecks.failures(new HostedStartupChecks.Facts(true, true, true, false, 1, AuthMode.HOSTED, true, true, 1, true))).containsExactly("LOCAL_COMPONENT_PRESENT");
        assertThat(HostedStartupChecks.failures(new HostedStartupChecks.Facts(true, true, true, false, 1, AuthMode.HOSTED, false, false, 1, true))).containsExactly("LINK_MAPPING_MISSING");
        assertThat(HostedStartupChecks.failures(new HostedStartupChecks.Facts(true, true, true, false, 1, AuthMode.HOSTED, false, true, 0, false))).containsExactly("SECURITY_CHAIN");
        assertThat(HostedStartupChecks.failures(new HostedStartupChecks.Facts(true, true, true, false, 1, AuthMode.HOSTED, false, true, 2, true))).containsExactly("SECURITY_CHAIN");
        assertThat(HostedStartupChecks.failures(new HostedStartupChecks.Facts(true, true, true, false, 1, AuthMode.HOSTED, false, true, 1, false))).containsExactly("CSRF_FILTER_MISSING");
    }

    @Test
    void severalProblemsAreAllReported() {
        List<String> all = HostedStartupChecks.failures(new HostedStartupChecks.Facts(true, false, true, true, 2, AuthMode.LOCAL, true, false, 0, false));
        assertThat(all).containsExactly("HOSTED_TABLES_MISSING", "LOCAL_USE_EVIDENCE", "AUTH_MODE", "LOCAL_COMPONENT_PRESENT", "LINK_MAPPING_MISSING", "SECURITY_CHAIN");
    }
}
