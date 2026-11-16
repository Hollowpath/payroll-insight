package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.portfolio.hrpayroll.seed.DemoCalendarReconciler;
import com.portfolio.hrpayroll.seed.DemoDatabaseGuard;
import com.portfolio.hrpayroll.seed.PayrollDemoPlan;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;

/** The demo plan fails closed on any database that is not exactly hrpayroll_demo, before it reads or writes anything. */
class PayrollDemoPlanGuardIT extends IntegrationTestBase {
    @Autowired PayrollDemoPlan plan;
    @Autowired DemoDatabaseGuard guard;
    @Autowired DemoCalendarReconciler reconciler;
    @TempDir Path dir;

    @Test
    void refusesAnyOtherDatabaseAndChangesNothing() {
        Path creds = dir.resolve("demo-plan-credentials.txt");
        String connected = OWNER_JDBC.queryForObject("select current_database()", String.class);
        assertThat(connected).isNotEqualTo("hrpayroll_demo");                      // this context is the ordinary test database
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> plan.apply(creds));
        assertThat(e.getMessage()).contains("hrpayroll_demo").contains("'" + connected + "'").contains("Nothing was read or changed");
        assertThrows(IllegalStateException.class, guard::requireDemoDatabase);
        assertThat(creds).doesNotExist();                                           // no credentials file was written
        for (String table : new String[] {"employee", "user_identity", "company_payroll_settings", "company_forfeiture_policy", "holiday",
                "employee_tax_declaration", "audit_event", "leave_request", "overtime_entry"}) {
            assertThat(OWNER_JDBC.queryForObject("select count(*) from " + table, Long.class)).as(table).isZero();
        }
    }

    @Test
    void theCalendarReconcilerRefusesAnyOtherDatabaseBeforeReadingARow() {
        IllegalStateException e = assertThrows(IllegalStateException.class, reconciler::plan);
        assertThat(e.getMessage()).contains("hrpayroll_demo").contains("Nothing was read or changed");
    }

    @Test
    void theRequiredNameIsFixedInCodeNotConfiguration() {
        assertThat(DemoDatabaseGuard.REQUIRED).isEqualTo("hrpayroll_demo");
    }
}
