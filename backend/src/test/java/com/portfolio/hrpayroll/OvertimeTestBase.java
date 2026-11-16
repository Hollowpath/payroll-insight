package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.OvertimeTestConfigs.TestClock;
import com.portfolio.hrpayroll.identity.Role;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;

/**
 * Shared arrangement for the overtime tests. Every employee starts eligible (standard non-manual from the join date,
 * salary RM4,000.00, calendar years 2025 and 2026 Complete) so each test breaks exactly one rule. "Today" is the
 * controllable clock: Tuesday 2026-08-18. Entries that the submission service would not create (decided ones) are
 * seeded directly as the database owner.
 */
abstract class OvertimeTestBase extends IntegrationTestBase {
    @Autowired TestClock clock;

    Accounts acc;
    String admin, officer, empA, empB;

    static final LocalDate JOIN = LocalDate.of(2025, 3, 3);       // Monday
    static final LocalDate TODAY = LocalDate.of(2026, 8, 18);     // Tuesday
    static final LocalDate MON = LocalDate.of(2026, 8, 10), TUE = MON.plusDays(1), WED = MON.plusDays(2),
            THU = MON.plusDays(3), FRI = MON.plusDays(4);

    @BeforeEach
    void arrange() throws Exception {
        clock.set(TestClock.DEFAULT);
        acc = seedAccounts();
        admin = bearer(login(acc.adminEmail(), acc.adminPassword()));
        officer = bearer(login(acc.officerEmail(), acc.officerPassword()));
        empA = bearer(login(acc.employeeAEmail(), acc.employeeAPassword()));
        empB = bearer(login(acc.employeeBEmail(), acc.employeeBPassword()));
        for (UUID e : List.of(acc.officerId(), acc.employeeAId(), acc.employeeBId())) {
            standard(e);
        }
        completeYear(2025);
        completeYear(2026);
    }

    @AfterEach
    void unblockAudit() {
        OWNER_JDBC.execute("ALTER TABLE audit_event DROP CONSTRAINT IF EXISTS ck_test_block");
    }

    // ---- HTTP helpers --------------------------------------------------------------------------------------

    JsonNode call(MockHttpServletRequestBuilder b, String token, Object body, int expected) throws Exception {
        if (token != null) b.header("Authorization", token);
        if (body != null) b.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        var res = mvc.perform(b).andReturn().getResponse();
        assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(expected);
        String text = res.getContentAsString();
        return text.isBlank() ? json.nullNode() : json.readTree(text);
    }

    int status(MockHttpServletRequestBuilder b, String token, Object body) throws Exception {
        if (token != null) b.header("Authorization", token);
        if (body != null) b.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        return mvc.perform(b).andReturn().getResponse().getStatus();
    }

    static Map<String, Object> body(LocalDate date, Object minutes, String reason) {
        Map<String, Object> m = new HashMap<>();
        m.put("workDate", date == null ? null : date.toString());
        m.put("minutes", minutes);
        m.put("reason", reason);
        return m;
    }

    JsonNode submit(String token, LocalDate date, Object minutes, int expected) throws Exception {
        return call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/overtime/requests"),
                token, body(date, minutes, "synthetic reason"), expected);
    }

    int submitStatus(String token, LocalDate date, int minutes) throws Exception {
        return status(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/overtime/requests"),
                token, body(date, minutes, "synthetic reason"));
    }

    // ---- arrangement (as the database owner) ---------------------------------------------------------------

    void standard(UUID employee) {
        classify(employee, JOIN, "STANDARD_NON_MANUAL");
    }

    void classify(UUID employee, LocalDate from, String classification) {
        OWNER_JDBC.update("INSERT INTO employee_classification (id, employee_id, effective_from, classification, reason, "
                + "created_at) VALUES (?, ?, ?, ?, 'arranged', now())", UUID.randomUUID(), employee, from, classification);
    }

    void salary(UUID employee, LocalDate from, String amount) {
        OWNER_JDBC.update("INSERT INTO salary_version (id, employee_id, effective_from, monthly_basic_salary, reason, "
                + "created_at) VALUES (?, ?, ?, ?::numeric, 'arranged', now())", UUID.randomUUID(), employee, from, amount);
    }

    void completeYear(int year) {
        OWNER_JDBC.update("DELETE FROM holiday_calendar_year WHERE calendar_year = ?", year);
        // Completed under the D-60 rules (version 1, jurisdiction and notice recorded), as the Admin's flow would store it.
        UUID who = UUID.randomUUID();
        OWNER_JDBC.update("INSERT INTO holiday_calendar_year (calendar_year, status, completed_by, completed_at, "
                + "jurisdiction, notice_declared_by, notice_declared_at, completion_rules_version, version, updated_at) "
                + "VALUES (?, 'COMPLETE', ?, now(), 'SELANGOR', ?, now(), 1, 0, now())", year, who, who);
    }

    void draftYear(int year) {
        OWNER_JDBC.update("DELETE FROM holiday_calendar_year WHERE calendar_year = ?", year);
        OWNER_JDBC.update("INSERT INTO holiday_calendar_year (calendar_year, status, version, updated_at) "
                + "VALUES (?, 'DRAFT', 0, now())", year);
    }

    void holiday(LocalDate date) {
        OWNER_JDBC.update("INSERT INTO holiday (id, holiday_date, name, holiday_type, version, created_at, updated_at) "
                + "VALUES (?, ?, 'Synthetic holiday', 'OPTIONAL_COMPANY_PAID', 0, now(), now())", UUID.randomUUID(), date);
    }

    static final Map<String, Object> NOTICE = Map.of("noticeConfirmed", true);

    /**
     * Arranges everything D-60 needs to complete a year: the company settings and, in the first two weeks of December,
     * the five mandatory holidays and six selected ones on distinct weekdays (so no replacement is needed). Idempotent.
     */
    void prepareCompletable(int year) {
        OWNER_JDBC.update("INSERT INTO company_payroll_settings (id, employer_name, work_jurisdiction, payroll_year, "
                + "version, created_at, updated_at) VALUES (1, 'Example Sdn Bhd (synthetic)', 'SELANGOR', 2026, 0, now(), now()) "
                + "ON CONFLICT (id) DO NOTHING");
        if (count("SELECT count(*) FROM holiday WHERE holiday_type IN ('MANDATORY','SELECTED_SIX') "
                + "AND extract(year FROM holiday_date) = ?", year) > 0) {
            return;
        }
        String[] kinds = {"NATIONAL_DAY", "AGONG_BIRTHDAY", "RULER_OR_FT_DAY", "WORKERS_DAY", "MALAYSIA_DAY"};
        LocalDate d = LocalDate.of(year, 12, 1);
        for (int i = 0; i < 11; i++) {
            while (d.getDayOfWeek().getValue() > 5 || count("SELECT count(*) FROM holiday WHERE holiday_date = ?", d) > 0) {
                d = d.plusDays(1);
            }
            OWNER_JDBC.update("INSERT INTO holiday (id, holiday_date, name, holiday_type, mandatory_kind, version, "
                            + "created_at, updated_at) VALUES (?, ?, ?, ?, ?, 0, now(), now())", UUID.randomUUID(), d,
                    "Arranged " + year + " #" + i, i < 5 ? "MANDATORY" : "SELECTED_SIX", i < 5 ? kinds[i] : null);
            d = d.plusDays(1);
        }
    }

    /** Completes a year through the Admin API under the D-60 rules, arranging the prerequisites first. */
    JsonNode completeOk(int year) throws Exception {
        prepareCompletable(year);
        return call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .post("/api/leave/calendar-years/" + year + "/complete"), admin, NOTICE, 200);
    }

    /** A decided or pending entry the submission service would not create itself. */
    UUID seed(UUID employee, LocalDate date, int minutes, String status) {
        UUID id = UUID.randomUUID();
        UUID decider = "PENDING".equals(status) ? null : UUID.randomUUID();
        OWNER_JDBC.update("INSERT INTO overtime_entry (id, employee_id, work_date, minutes, reason, status, month_start, "
                        + "submitted_by, submitted_at, decided_by, decided_at, decision_reason, version) "
                        + "VALUES (?, ?, ?, ?, 'seeded', ?, ?, ?, now(), ?, ?, ?, 0)",
                id, employee, date, minutes, status, date.withDayOfMonth(1), UUID.randomUUID(), decider,
                decider == null ? null : OffsetDateTime.now(), "REJECTED".equals(status) ? "coverage gap" : null);
        return id;
    }

    void blockAudit(String... actions) {
        OWNER_JDBC.execute("ALTER TABLE audit_event ADD CONSTRAINT ck_test_block CHECK (action NOT IN ('"
                + String.join("','", actions) + "')) NOT VALID");
    }

    long count(String sql, Object... args) {
        return OWNER_JDBC.queryForObject(sql, Long.class, args);
    }

    long entries() {
        return count("SELECT count(*) FROM overtime_entry");
    }

    long liveMinutes(UUID employee, LocalDate month) {
        return count("SELECT coalesce(sum(minutes), 0) FROM overtime_entry WHERE employee_id = ? AND month_start = ? "
                + "AND status IN ('PENDING','APPROVED')", employee, month);
    }

    long audits(String action) {
        return count("SELECT count(*) FROM audit_event WHERE action = ?", action);
    }

    // ---- concurrency ---------------------------------------------------------------------------------------

    interface Call {
        int run(int i) throws Exception;
    }

    List<Integer> concurrently(int n, Call c) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            final int idx = i;
            futures.add(pool.submit(() -> {
                go.await();
                return c.run(idx);
            }));
        }
        go.countDown();
        List<Integer> out = new ArrayList<>();
        for (Future<Integer> f : futures) out.add(f.get());
        pool.shutdown();
        return out;
    }

    CreatedLogin newEmployee(int n) throws Exception {
        var created = createEmployee("Race Employee " + n, String.format("0000009%05d", n), "race" + n + "@example.invalid",
                Role.EMPLOYEE, null);
        UUID id = created.employee().id();
        standard(id);
        String token = bearer(login("race" + n + "@example.invalid", created.initialPassword()));
        return new CreatedLogin(id, token);
    }

    record CreatedLogin(UUID id, String token) {}
}
