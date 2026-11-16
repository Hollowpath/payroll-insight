package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.hrpayroll.payroll.calc.ContributionHistory;
import com.portfolio.hrpayroll.payroll.calc.PcbCalculator;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthCalculator;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.LeaveKind;
import com.portfolio.hrpayroll.payroll.source.EmployeeMonthInputs.YearToDate;
import com.portfolio.hrpayroll.payroll.source.PayrollSourceReader;
import com.portfolio.hrpayroll.payroll.statutory.StatutoryRuleCatalog;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.NoSuchElementException;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Step 8 source reader against PostgreSQL: it maps stored facts to typed inputs, reads only the approved/scheduled rows
 * the payroll may use, never writes, and leaves missing declarations missing. The orchestrator is then run on what was
 * read to show that unsupported source facts are preserved end to end.
 */
class PayrollSourceReaderIT extends IntegrationTestBase {
    static final YearMonth AUG = YearMonth.of(2026, 8);

    @Autowired PayrollSourceReader reader;
    @Autowired StatutoryRuleCatalog catalog;

    UUID employee, admin;

    @BeforeEach
    void arrange() {
        Accounts acc = seedAccounts();
        employee = acc.employeeAId();
        admin = OWNER_JDBC.queryForObject("SELECT id FROM user_identity WHERE email = 'admin@example.invalid'", UUID.class);
    }

    void holiday(String date, String type, String kind, String name) {
        OWNER_JDBC.update("INSERT INTO holiday (id, holiday_date, name, holiday_type, mandatory_kind, version, created_at, updated_at) "
                + "VALUES (gen_random_uuid(), ?::date, ?, ?, ?, 0, now(), now())", date, name, type, kind);
    }

    UUID leave(String type, String status, String start, String end, int counted) {
        UUID id = UUID.randomUUID();
        boolean decided = status.equals("APPROVED");
        boolean cancelled = status.equals("CANCELLED");
        OWNER_JDBC.update("INSERT INTO leave_request (id, employee_id, leave_type, start_date, end_date, counted_days, reason, "
                        + "status, submitted_by, submitted_at, decided_by, decided_at, cancelled_at, version) "
                        + "VALUES (?, ?, ?, ?::date, ?::date, ?, 'r', ?, ?, now(), ?, ?, ?, 0)",
                id, employee, type, start, end, counted, status, admin, decided ? admin : null,
                decided ? java.sql.Timestamp.from(java.time.Instant.now()) : null,
                cancelled ? java.sql.Timestamp.from(java.time.Instant.now()) : null);
        return id;
    }

    void overtime(String date, int minutes, String status) {
        boolean approved = status.equals("APPROVED");
        OWNER_JDBC.update("INSERT INTO overtime_entry (id, employee_id, work_date, minutes, reason, status, month_start, "
                        + "submitted_by, submitted_at, decided_by, decided_at, version) "
                        + "VALUES (gen_random_uuid(), ?, ?::date, ?, 'r', ?, date_trunc('month', ?::date)::date, ?, now(), ?, ?, 0)",
                employee, date, minutes, status, date, admin, approved ? admin : null,
                approved ? java.sql.Timestamp.from(java.time.Instant.now()) : null);
    }

    @Test
    void readsOnlyWhatPayrollMayUseAndLeavesMissingDeclarationsMissing() {
        // Calendar: one typed holiday and one legacy unclassified row in August; one holiday in another month.
        holiday("2026-08-31", "MANDATORY", "NATIONAL_DAY", "National Day");
        holiday("2026-08-20", "UNCLASSIFIED", null, "Legacy");
        holiday("2026-09-16", "MANDATORY", "MALAYSIA_DAY", "Malaysia Day");
        // Leave: approved unpaid across the month end, a pending and a cancelled request (not read), approved annual in July.
        leave("UNPAID", "APPROVED", "2026-08-27", "2026-09-02", 4);
        leave("ANNUAL", "PENDING", "2026-08-03", "2026-08-04", 2);
        leave("ANNUAL", "CANCELLED", "2026-08-05", "2026-08-06", 2);
        leave("ANNUAL", "APPROVED", "2026-07-06", "2026-07-07", 2);
        // Overtime: an approved line and a pending one (only the approved is read).
        OWNER_JDBC.update("DELETE FROM salary_version WHERE employee_id = ?", employee);
        OWNER_JDBC.update("INSERT INTO salary_version (id, employee_id, effective_from, monthly_basic_salary, reason, created_at) "
                + "VALUES (gen_random_uuid(), ?, '2025-03-01', 2600.00, 'start', now())", employee);
        OWNER_JDBC.update("INSERT INTO salary_version (id, employee_id, effective_from, monthly_basic_salary, reason, created_at) "
                + "VALUES (gen_random_uuid(), ?, '2026-10-01', 3000.00, 'later', now())", employee);
        overtime("2026-08-10", 120, "APPROVED");
        overtime("2026-08-11", 60, "PENDING");

        EmployeeMonthInputs in = reader.read(employee, AUG, YearToDate.NONE);
        assertThat(in.month()).isEqualTo(AUG);
        assertThat(in.joinDate()).isEqualTo(LocalDate.of(2025, 3, 3));
        assertThat(in.dateOfBirth()).isEqualTo(LocalDate.of(1992, 4, 20));
        assertThat(in.lastWorkingDay()).isNull();
        assertThat(in.companyHolidays()).containsExactly(LocalDate.of(2026, 8, 31));
        assertThat(in.unclassifiedHolidayDates()).containsExactly(LocalDate.of(2026, 8, 20));
        assertThat(in.substituteDates()).isEmpty();
        assertThat(in.approvedLeave()).singleElement().satisfies(l -> {
            assertThat(l.kind()).isEqualTo(LeaveKind.UNPAID);
            assertThat(l.start()).isEqualTo(LocalDate.of(2026, 8, 27));
            assertThat(l.end()).isEqualTo(LocalDate.of(2026, 9, 2));
        });
        // The salary that starts after the month is not read.
        assertThat(in.salaries()).hasSize(1);
        assertThat(in.salaries().get(0).monthlyBasic()).isEqualByComparingTo("2600.00");
        assertThat(in.overtimeLines()).singleElement().satisfies(l -> {
            assertThat(l.workDate()).isEqualTo(LocalDate.of(2026, 8, 10));
            assertThat(l.minutes()).isEqualTo(120);
        });
        // No declarations were made: contribution history is unknown and the tax profile is undeclared (never defaulted).
        assertThat(in.act4History()).isEqualTo(ContributionHistory.unknown());
        assertThat(in.act800History()).isEqualTo(ContributionHistory.unknown());
        assertThat(in.taxProfile().residency()).isEqualTo(PcbCalculator.Residency.NOT_DECLARED);
        assertThat(in.taxProfile().outOfProfileItemsDeclaredNone()).isFalse();

        // The orchestrator preserves the unsupported facts: the unclassified holiday and the undeclared profile.
        EmployeeMonthCalculator.Result r = EmployeeMonthCalculator.calculate(catalog.rules(), in);
        assertThat(r).isInstanceOf(EmployeeMonthCalculator.Unsupported.class);
        assertThat(((EmployeeMonthCalculator.Unsupported) r).reasons()).extracting(EmployeeMonthCalculator.Reason::component)
                .contains(EmployeeMonthCalculator.Component.SOURCE, EmployeeMonthCalculator.Component.PCB);
    }

    @Test
    void declarationsAreReadAsOfTheEndOfTheWageMonthAndTheLatestWins() {
        OWNER_JDBC.update("INSERT INTO employee_contribution_history (id, employee_id, act, effective_from, first_contribution_date, "
                + "no_prior_contribution, reason, created_at) VALUES (gen_random_uuid(), ?, 'ACT_4', '2025-03-03', '2020-01-01', false, 'a', now())", employee);
        OWNER_JDBC.update("INSERT INTO employee_contribution_history (id, employee_id, act, effective_from, first_contribution_date, "
                + "no_prior_contribution, reason, created_at) VALUES (gen_random_uuid(), ?, 'ACT_4', '2026-09-01', NULL, true, 'b', now())", employee);
        OWNER_JDBC.update("INSERT INTO employee_contribution_history (id, employee_id, act, effective_from, first_contribution_date, "
                + "no_prior_contribution, reason, created_at) VALUES (gen_random_uuid(), ?, 'ACT_800', '2025-03-03', NULL, true, 'c', now())", employee);
        OWNER_JDBC.update("INSERT INTO employee_tax_declaration (id, employee_id, effective_from, tax_residency, category_1, "
                + "prior_employer_income, tp1_optional_claims, zakat, disability, dependants, benefits_in_kind, living_accommodation, "
                + "additional_remuneration, special_tax_regime, reason, created_at) VALUES (gen_random_uuid(), ?, '2025-03-03', 'RESIDENT', 'YES', "
                + "'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'NO', 'r', now())", employee);

        EmployeeMonthInputs aug = reader.read(employee, AUG, YearToDate.NONE);
        assertThat(aug.act4History()).isEqualTo(ContributionHistory.firstOn(LocalDate.of(2020, 1, 1)));
        assertThat(aug.act800History()).isEqualTo(ContributionHistory.noPrior());
        assertThat(aug.taxProfile()).isEqualTo(PcbCalculator.Profile.supported());
        // A declaration effective inside a later month replaces the earlier one from that month only.
        EmployeeMonthInputs sep = reader.read(employee, YearMonth.of(2026, 9), YearToDate.NONE);
        assertThat(sep.act4History()).isEqualTo(ContributionHistory.noPrior());

        // With a clean calendar and declarations the month is supported end to end (no leave, overtime or substitute rows).
        EmployeeMonthCalculator.Result r = EmployeeMonthCalculator.calculate(catalog.rules(), aug);
        assertThat(r).isInstanceOf(EmployeeMonthCalculator.Supported.class);
        EmployeeMonthCalculator.Supported s = (EmployeeMonthCalculator.Supported) r;
        assertThat(s.basicPay().basicPayable()).isEqualByComparingTo("4000.00");
    }

    @Test
    void scheduledSubstituteDaysAreReadAndEntitledOnesAreNot() {
        UUID origin = UUID.randomUUID();
        OWNER_JDBC.update("INSERT INTO holiday (id, holiday_date, name, holiday_type, mandatory_kind, version, created_at, updated_at) "
                + "VALUES (?, '2026-08-31', 'National Day', 'MANDATORY', 'NATIONAL_DAY', 0, now(), now())", origin);
        UUID leaveId = leave("ANNUAL", "APPROVED", "2026-08-31", "2026-09-04", 4);
        OWNER_JDBC.update("INSERT INTO employee_substitute_holiday (id, employee_id, leave_request_id, origin_holiday_id, origin_date, "
                        + "origin_holiday_type, origin_month_start, status, scheduled_date, scheduled_by, scheduled_at, created_at, version) "
                        + "VALUES (gen_random_uuid(), ?, ?, ?, '2026-08-31', 'MANDATORY', '2026-08-01', 'SCHEDULED', '2026-08-12', ?, now(), now(), 0)",
                employee, leaveId, origin, admin);
        EmployeeMonthInputs in = reader.read(employee, AUG, YearToDate.NONE);
        assertThat(in.substituteDates()).containsExactly(LocalDate.of(2026, 8, 12));
        assertThat(reader.read(employee, YearMonth.of(2026, 9), YearToDate.NONE).substituteDates()).isEmpty();
    }

    @Test
    void anUnknownEmployeeIsRefusedAndReadingWritesNothing() {
        assertThatThrownBy(() -> reader.read(UUID.randomUUID(), AUG, YearToDate.NONE)).isInstanceOf(NoSuchElementException.class);
        long before = OWNER_JDBC.queryForObject("SELECT (SELECT count(*) FROM audit_event) + (SELECT count(*) FROM salary_version)", Long.class);
        reader.read(employee, AUG, YearToDate.NONE);
        assertThat(OWNER_JDBC.queryForObject("SELECT (SELECT count(*) FROM audit_event) + (SELECT count(*) FROM salary_version)", Long.class))
                .isEqualTo(before);
        // The reader needs only SELECT: the runtime role's own privileges are unchanged (no write path was added).
        assertThat(OWNER_JDBC.queryForObject("SELECT has_table_privilege('hrpayroll_app', 'leave_request', 'DELETE')", Boolean.class)).isFalse();
    }
}
