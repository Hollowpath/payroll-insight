package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.common.OperationalClock;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider;
import com.portfolio.hrpayroll.payroll.web.PayslipExplanationWorker;
import com.portfolio.hrpayroll.payroll.web.PayslipExplanationWorker.Found;
import com.portfolio.hrpayroll.payroll.web.PayslipExplanationWorker.Outcome;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * The shared daily cap on provider attempts, against PostgreSQL with an in-process fake provider and no AWS call. The cap is 1 here so that three
 * records (the run has three payslips) always contend for it. The operational clock is replaced by a settable one to cross the UTC day boundary.
 */
@TestPropertySource(properties = {"hrpayroll.explanation.worker.enabled=true", "hrpayroll.explanation.worker.initial-delay-ms=3600000",
        "hrpayroll.explanation.worker.interval-ms=3600000", "hrpayroll.explanation.bedrock.daily-attempt-cap=1"})
class ExplanationBudgetIT extends ExplanationTestBase {
    static final AtomicReference<Instant> NOW = new AtomicReference<>();

    static final Clock SETTABLE = new Clock() {
        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return NOW.get() == null ? Instant.now() : NOW.get(); }
    };

    @TestConfiguration
    static class Config {
        @Bean
        Fake fakeExplanationProvider() {
            return new Fake();
        }

        @Bean
        @Primary
        OperationalClock settableOperationalClock() {
            return new OperationalClock(SETTABLE);
        }
    }

    @Autowired Fake fake;
    @Autowired PayslipExplanationWorker worker;

    @BeforeEach
    void reset() {
        fake.reset();
        NOW.set(null);
    }

    /** Queues one record per payslip in the Paid run, all due now. */
    UUID queueAllThree() throws Exception {
        paidJanuary();
        UUID runId = onlyRun();
        OWNER_JDBC.update("insert into payslip_explanation (id, run_id, employee_id, approved_revision_id, status, attempts, next_attempt_at, created_at) "
                + "select gen_random_uuid(), r.id, e.employee_id, r.approved_revision_id, 'QUEUED', 0, now() - interval '1 minute', now() "
                + "from payroll_run r join payroll_employee_result e on e.revision_id = r.approved_revision_id where r.id = ?", runId);
        assertThat(explanationRows()).isEqualTo(3);
        fake.answer = pick(new ExplanationProvider.Choice("CONTRIBUTION_BASIS", List.of("wage.epf")));
        return runId;
    }

    long budgetUsed(String day) {
        Long n = OWNER_JDBC.queryForList("select attempts from explanation_provider_budget where usage_day = ?::date", Long.class, day).stream().findFirst().orElse(0L);
        return n;
    }

    long countWhere(String where) {
        return count("select count(*) from payslip_explanation where " + where);
    }

    @Test
    void theConfiguredCapIsReadAndTheShippedDefaultIsTen() throws Exception {
        assertThat(worker.dailyAttemptCap()).isEqualTo(1);
        assertThat(new org.springframework.core.io.ClassPathResource("application.yml").getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                .contains("daily-attempt-cap: 10");
    }

    @Test
    void concurrentWorkersAtTheCapCallTheProviderOnceAndTheRestSaveTheDailyLimitFallback() throws Exception {
        queueAllThree();
        int threads = 6;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Map<Outcome, Integer>>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            results.add(pool.submit(() -> {
                go.await();
                return worker.processDue(Instant.now(), 10);
            }));
        }
        go.countDown();
        for (Future<Map<Outcome, Integer>> f : results) f.get();
        pool.shutdown();

        assertThat(fake.calls).hasValue(1);                                                    // exactly the cap, never more
        assertThat(budgetUsed(java.time.LocalDate.now(ZoneOffset.UTC).toString())).isEqualTo(1);
        assertThat(countWhere("status = 'SUCCEEDED'")).isEqualTo(1);
        assertThat(countWhere("status = 'FALLBACK' and last_error_code = 'DAILY_LIMIT' and result_label = '" + PayslipExplanationWorker.DAILY_LIMIT_LABEL
                + "' and attempt_marked_at is null and result_choices is null")).isEqualTo(2);
        assertThat(countWhere("status = 'QUEUED'")).isZero();                                  // nothing is left to retry
        assertThat(worker.processDue(Instant.now(), 10)).isEmpty();
        assertThat(fake.calls).hasValue(1);
    }

    @Test
    void anExhaustedDayMakesNoProviderCallSchedulesNoRetryAndExistingResultsStayReadable() throws Exception {
        UUID runId = queueAllThree();
        // Record for employee A finishes first and is a normal provider-assisted result.
        UUID a = OWNER_JDBC.queryForObject("select id from payslip_explanation where run_id = ? order by id limit 1", UUID.class, runId);
        OWNER_JDBC.update("update payslip_explanation set next_attempt_at = now() - interval '2 minutes' where id <> ?", a);
        OWNER_JDBC.update("update payslip_explanation set next_attempt_at = now() - interval '9 minutes' where id = ?", a);
        assertThat(worker.processDue(Instant.now(), 1)).containsEntry(Outcome.SUCCEEDED, 1);
        assertThat(fake.calls).hasValue(1);
        String savedLabel = OWNER_JDBC.queryForObject("select result_label from payslip_explanation where id = ?", String.class, a);

        assertThat(worker.processDue(Instant.now(), 10)).containsEntry(Outcome.FALLBACK, 2).hasSize(1);
        assertThat(fake.calls).hasValue(1);                                                    // zero calls for the two budget fallbacks
        assertThat(countWhere("status = 'QUEUED'")).isZero();
        assertThat(OWNER_JDBC.queryForObject("select result_label from payslip_explanation where id = ?", String.class, a)).isEqualTo(savedLabel);

        // Readable through the API: the daily-limit fallback says so, and the earlier saved result is unchanged.
        String limited = OWNER_JDBC.queryForObject("select e.id::text from payslip_explanation e where status = 'FALLBACK' limit 1", String.class);
        assertThat(limited).isNotNull();
        JsonNode view = get(explanationPath(runId), employee, 200);
        assertThat(view.get("sample").asText()).isIn(PayslipExplanationWorker.DAILY_LIMIT_LABEL, savedLabel);
        assertThat(view.get("jobState").asText()).isIn("FALLBACK", "SUCCEEDED");
    }

    @Test
    void theSqsPathSharesTheSameBudgetAndAlsoCallsNothingWhenItIsGone() throws Exception {
        queueAllThree();
        Instant now = Instant.now();
        UUID first = OWNER_JDBC.queryForObject("select id from payslip_explanation order by id limit 1", UUID.class);
        UUID second = OWNER_JDBC.queryForObject("select id from payslip_explanation order by id offset 1 limit 1", UUID.class);
        var c1 = worker.claimById(first, now);
        assertThat(c1.found()).isEqualTo(Found.CLAIMED);
        assertThat(worker.attempt(c1.claim(), fake, PayslipExplanationWorker.VIA_SQS)).isEqualTo(Outcome.SUCCEEDED);   // takes the only unit
        var c2 = worker.claimById(second, now);
        assertThat(worker.attempt(c2.claim(), fake, PayslipExplanationWorker.VIA_SQS)).isEqualTo(Outcome.FALLBACK);
        assertThat(fake.calls).hasValue(1);
        assertThat(OWNER_JDBC.queryForObject("select last_error_code || '/' || processed_via from payslip_explanation where id = ?", String.class, second))
                .isEqualTo("DAILY_LIMIT/SQS");
        assertThat(worker.processDue(Instant.now(), 10)).containsEntry(Outcome.FALLBACK, 1);          // the poller meets the same exhausted budget
        assertThat(fake.calls).hasValue(1);
    }

    @Test
    void theBudgetFollowsTheUtcDayOfTheOperationalClock() throws Exception {
        queueAllThree();
        NOW.set(Instant.parse("2031-03-10T23:59:30Z"));
        OWNER_JDBC.update("update payslip_explanation set next_attempt_at = to_timestamp(0)");
        assertThat(worker.processDue(NOW.get(), 1)).containsEntry(Outcome.SUCCEEDED, 1);             // last seconds of 10 March: takes that day's only unit
        assertThat(worker.processDue(NOW.get(), 1)).containsEntry(Outcome.FALLBACK, 1);               // same UTC day: nothing left
        assertThat(fake.calls).hasValue(1);
        assertThat(budgetUsed("2031-03-10")).isEqualTo(1);

        NOW.set(Instant.parse("2031-03-11T00:00:05Z"));                                              // next UTC day: a fresh unit
        assertThat(worker.processDue(NOW.get(), 1)).containsEntry(Outcome.SUCCEEDED, 1);
        assertThat(fake.calls).hasValue(2);
        assertThat(budgetUsed("2031-03-11")).isEqualTo(1);
        assertThat(budgetUsed("2031-03-10")).isEqualTo(1);                                           // yesterday's count is untouched
        assertThat(countWhere("last_error_code = 'DAILY_LIMIT'")).isEqualTo(1);
    }

    /**
     * Claims one record at {@code start}, then runs its attempt while another connection holds the day's budget row, so the reservation waits.
     * While it waits the operational clock moves past the lease; the lock is then released. Returns the attempt's outcome.
     */
    Outcome attemptWhileBudgetRowIsHeld(Instant start, int usedBeforeHolding) throws Exception {
        NOW.set(start);
        OWNER_JDBC.update("update payslip_explanation set next_attempt_at = to_timestamp(0)");
        OWNER_JDBC.update("insert into explanation_provider_budget (usage_day, attempts) values (?::date, ?)", "2031-05-01", usedBeforeHolding);
        PayslipExplanationWorker.Claim claim = worker.claim(start).orElseThrow();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (java.sql.Connection holder = OWNER_JDBC.getDataSource().getConnection()) {
            holder.setAutoCommit(false);
            try (var st = holder.createStatement()) {
                st.execute("select attempts from explanation_provider_budget where usage_day = date '2031-05-01' for update");
            }
            Future<Outcome> attempt = pool.submit(() -> worker.attempt(claim, fake));
            long deadline = System.currentTimeMillis() + 20_000;
            while (OWNER_JDBC.queryForObject("select count(*) from pg_stat_activity where wait_event_type = 'Lock' "
                    + "and query like '%explanation_provider_budget%' and pid <> pg_backend_pid()", Long.class) == 0) {
                assertThat(System.currentTimeMillis()).as("the reservation is waiting on the budget row").isLessThan(deadline);
                Thread.sleep(25);
            }
            NOW.set(start.plusSeconds(180));                  // the lease expires while it waits
            holder.commit();
            return attempt.get(20, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aLeaseThatExpiresWhileWaitingForTheBudgetRowUndoesTheReservationAndCallsNothing() throws Exception {
        queueAllThree();
        Instant start = Instant.parse("2031-05-01T10:00:00Z");
        assertThat(attemptWhileBudgetRowIsHeld(start, 0)).isEqualTo(Outcome.LEASE_LOST);
        assertThat(fake.calls).hasValue(0);
        assertThat(budgetUsed("2031-05-01")).isZero();                                                // the reservation was rolled back
        assertThat(countWhere("attempt_marked_at is not null")).isZero();                            // and no marker was written
        assertThat(countWhere("status = 'QUEUED'")).isEqualTo(3);                                    // nothing finished or acknowledged
        // The record is still recoverable: once its lease is really over, a later worker takes a unit and asks once.
        assertThat(worker.processDue(NOW.get(), 1)).containsEntry(Outcome.SUCCEEDED, 1);
        assertThat(fake.calls).hasValue(1);
        assertThat(budgetUsed("2031-05-01")).isEqualTo(1);
    }

    @Test
    void aLeaseThatExpiresBeforeTheDailyLimitFallbackIsWrittenIsLeaseLostNotAFallback() throws Exception {
        queueAllThree();
        Instant start = Instant.parse("2031-05-01T10:00:00Z");
        assertThat(attemptWhileBudgetRowIsHeld(start, 1)).isEqualTo(Outcome.LEASE_LOST);              // the cap (1) is already used: the fallback write fails its lease check
        assertThat(fake.calls).hasValue(0);
        assertThat(budgetUsed("2031-05-01")).isEqualTo(1);
        assertThat(countWhere("status = 'QUEUED' and result_label is null and last_error_code is null")).isEqualTo(3);
        assertThat(countWhere("status = 'FALLBACK'")).isZero();
    }

    @Test
    void theRuntimeRoleCanOnlyReadCreateAndRaiseTheBudgetCounter() {
        String table = "explanation_provider_budget";
        assertThat(OWNER_JDBC.queryForList("select privilege_type from information_schema.role_table_grants where table_schema = 'public' "
                + "and table_name = ? and grantee = 'hrpayroll_app' order by 1", String.class, table)).containsExactly("INSERT", "SELECT");
        assertThat(OWNER_JDBC.queryForList("select column_name from information_schema.role_column_grants where table_schema = 'public' "
                + "and table_name = ? and grantee = 'hrpayroll_app' and privilege_type = 'UPDATE'", String.class, table)).containsExactly("attempts");
        for (String priv : List.of("UPDATE", "DELETE", "TRUNCATE")) {
            assertThat(OWNER_JDBC.queryForObject("select has_table_privilege('hrpayroll_app', ?, ?)", Boolean.class, table, priv)).as(priv).isFalse();
        }
    }
}
