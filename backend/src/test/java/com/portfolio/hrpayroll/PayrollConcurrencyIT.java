package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.payroll.run.PayrollRunService;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * Payroll lifecycle races against PostgreSQL (plan section 10, "Concurrency" and "Locks and guard"): submit, send-back,
 * approve and payment contending for one run, a source edit racing a submit, and the lock order itself. Each race starts its
 * threads together behind a latch and checks an invariant that must hold whichever side wins.
 */
class PayrollConcurrencyIT extends PayrollLifecycleTestBase {
    @Autowired PayrollRunService runs;

    /** Runs the tasks at the same moment and returns each one's result in order. */
    <T> List<T> race(List<Callable<T>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        try {
            CountDownLatch ready = new CountDownLatch(tasks.size());
            CountDownLatch go = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return task.call();
                }));
            }
            ready.await();
            go.countDown();
            List<T> out = new ArrayList<>();
            for (Future<T> f : futures) out.add(f.get(60, TimeUnit.SECONDS));
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    int submitStatus(String key) throws Exception {
        return status(MockMvcRequestBuilders.post(path("2026-01", "/submit")), officer, null, key);
    }

    int approveStatus(String key) throws Exception {
        return status(MockMvcRequestBuilders.post(path("2026-01", "/approve")), admin, Map.of("reviewedRevisionNo", 1), key);
    }

    int sendBackStatus(String key) throws Exception {
        return status(MockMvcRequestBuilders.post(path("2026-01", "/send-back")), admin, Map.of("reason", "race"), key);
    }

    int payStatus(String key) throws Exception {
        return status(MockMvcRequestBuilders.post(path("2026-01", "/record-payment")), admin, Map.of("actualPaymentDate", "2026-01-30"), key);
    }

    @Test
    void twoSubmitsWithDifferentKeysExecuteOnce() throws Exception {
        januaryReadyToSubmit();
        List<Integer> r = race(List.of(() -> submitStatus("a"), () -> submitStatus("b")));
        assertThat(r).containsExactlyInAnyOrder(200, 409);
        assertThat(runStatus("2026-01")).isEqualTo("SUBMITTED");
        assertThat(events("2026-01", "SUBMITTED")).isEqualTo(1);
        assertThat(auditCount("PAYROLL_SUBMITTED")).isEqualTo(1);
    }

    @Test
    void concurrentDuplicatesWithTheSameKeyExecuteOnceAndBothSucceed() throws Exception {
        januaryReadyToSubmit();
        List<Integer> r = race(List.of(() -> submitStatus("same"), () -> submitStatus("same"), () -> submitStatus("same")));
        assertThat(r).containsOnly(200);
        assertThat(events("2026-01", "SUBMITTED")).isEqualTo(1);
        assertThat(count("select count(*) from idempotency_record where idempotency_key = 'same'")).isEqualTo(1);
    }

    @RepeatedTest(3)
    void approveAndSendBackRaceLeavesOneConsistentOutcome() throws Exception {
        januaryReadyToSubmit();
        submit("2026-01", "pre", 200);
        clock.set(JAN_30_1830);
        List<Integer> r = race(List.of(() -> approveStatus("ap"), () -> sendBackStatus("sb")));
        assertThat(r).containsExactlyInAnyOrder(200, 409);
        String status = runStatus("2026-01");
        if (status.equals("APPROVED")) {
            assertThat(count("select count(*) from wage_register_record where superseded_at is null")).isEqualTo(1);
            assertThat(events("2026-01", "SENT_BACK")).isZero();
        } else {
            assertThat(status).isEqualTo("DRAFT");
            assertThat(count("select count(*) from wage_register_record")).isZero();
            assertThat(events("2026-01", "APPROVED")).isZero();
            assertThat(events("2026-01", "SENT_BACK")).isEqualTo(1);
        }
    }

    @Test
    void twoPaymentsRaceToOne() throws Exception {
        januaryReadyToSubmit();
        submit("2026-01", "pre1", 200);
        clock.set(JAN_30_1830);
        approve("2026-01", 1, "pre2", 200);
        List<Integer> r = race(List.of(() -> payStatus("p1"), () -> payStatus("p2")));
        assertThat(r).containsExactlyInAnyOrder(200, 409);
        assertThat(count("select count(*) from payment_record")).isEqualTo(1);
        assertThat(events("2026-01", "PAID")).isEqualTo(1);
        assertThat(runStatus("2026-01")).isEqualTo("PAID");
    }

    @RepeatedTest(5)
    void aSourceEditDuringSubmitNeverLeavesAStaleSubmittedRevision() throws Exception {
        januaryReadyToSubmit();
        String salaryBody = json.writeValueAsString(Map.of("reason", "raise", "monthlyBasicSalary", "4500.00", "effectiveFrom", "2026-01-01"));
        List<Integer> r = race(List.of(
                () -> submitStatus("race-" + UUID.randomUUID()),
                () -> status(MockMvcRequestBuilders.post("/api/employees/" + acc.employeeAId() + "/salary-versions")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(salaryBody), admin, null, null)));
        int submit = r.get(0), edit = r.get(1);
        String status = runStatus("2026-01");
        long salaryRows = count("select count(*) from salary_version where employee_id = ? and effective_from = '2026-01-01'", acc.employeeAId());
        if (status.equals("SUBMITTED")) {
            // The submit won: the month is frozen, so the edit was refused and nothing changed.
            assertThat(submit).isEqualTo(200);
            assertThat(edit).isEqualTo(409);
            assertThat(salaryRows).isZero();
            assertThat(runs.currentSourceFingerprint("2026-01"))
                    .isEqualTo(OWNER_JDBC.queryForObject("select source_fingerprint from payroll_revision where revision_no = 1", String.class));
        } else {
            // The edit won: it committed first, so the revision was stale and the submit was refused.
            assertThat(status).isEqualTo("DRAFT");
            assertThat(edit).isEqualTo(200);
            assertThat(submit).isEqualTo(409);
            assertThat(salaryRows).isEqualTo(1);
            assertThat(events("2026-01", "SUBMITTED")).isZero();
        }
    }

    @Test
    void lifecycleAndSourceWritersInTheCanonicalOrderNeverDeadlock() throws Exception {
        prepare("2026-01", "2026-01-30", 201);
        calculate("2026-01", 201);
        AtomicInteger bad = new AtomicInteger();
        List<Callable<Integer>> tasks = new ArrayList<>();
        // Recalculations (employees, then the month lock, then the run row) against salary writers for later months
        // (employee row, then the guard's month locks): the same order, so no deadlock and every call succeeds.
        for (int i = 0; i < 4; i++) {
            tasks.add(() -> {
                int s = status(MockMvcRequestBuilders.post(path("2026-01", "/calculate")), officer, null, null);
                if (s != 201) bad.incrementAndGet();
                return s;
            });
        }
        for (int m = 3; m <= 6; m++) {
            String body = json.writeValueAsString(Map.of("reason", "raise", "monthlyBasicSalary", "4" + m + "00.00", "effectiveFrom", "2026-0" + m + "-01"));
            tasks.add(() -> {
                int s = status(MockMvcRequestBuilders.post("/api/employees/" + acc.employeeAId() + "/salary-versions")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(body), admin, null, null);
                if (s != 200) bad.incrementAndGet();
                return s;
            });
        }
        race(tasks);
        assertThat(bad.get()).isZero();
        assertThat(count("select count(*) from payroll_revision")).isEqualTo(5);
    }

    /** The plan's opposing-order proof at the database level: the canonical order is safe, the reverse order deadlocks. */
    @Test
    void theCanonicalLockOrderIsSafeAndTheReverseOrderIsTheDeadlockTheOrderPrevents() throws Exception {
        UUID employee = acc.employeeAId();
        long monthKey = 7_201_300_000L + 202601;
        // Canonical order in both sessions: employee row, then the month lock. They serialize; neither fails.
        assertThat(lockPair(employee, monthKey, true, true)).containsOnly("ok");
        // Opposing orders: session 1 month lock then employee row, session 2 employee row then month lock: a deadlock the
        // database breaks by failing one of them (SQLSTATE 40P01). This is the hazard the fixed order removes.
        List<String> outcome = lockPair(employee, monthKey, false, true);
        assertThat(outcome).contains("40P01");
    }

    private List<String> lockPair(UUID employee, long monthKey, boolean firstEmployeeThenMonth, boolean secondEmployeeThenMonth) throws Exception {
        CountDownLatch bothHoldFirst = new CountDownLatch(2);
        List<Callable<String>> tasks = new ArrayList<>();
        for (boolean employeeFirst : new boolean[] {firstEmployeeThenMonth, secondEmployeeThenMonth}) {
            tasks.add(() -> {
                try (Connection c = OWNER_JDBC.getDataSource().getConnection()) {
                    c.setAutoCommit(false);
                    try {
                        if (employeeFirst) lockEmployee(c, employee); else lockMonth(c, monthKey);
                        bothHoldFirst.countDown();
                        bothHoldFirst.await(5, TimeUnit.SECONDS);
                        if (employeeFirst) lockMonth(c, monthKey); else lockEmployee(c, employee);
                        c.commit();
                        return "ok";
                    } catch (SQLException e) {
                        c.rollback();
                        return e.getSQLState();
                    }
                }
            });
        }
        return race(tasks);
    }

    private static void lockEmployee(Connection c, UUID employee) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("select id from employee where id = ? for update")) {
            ps.setObject(1, employee);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
            }
        }
    }

    private static void lockMonth(Connection c, long key) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("select pg_advisory_xact_lock(?)")) {
            ps.setLong(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
            }
        }
    }
}
