package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.employee.Declarations.Dependants;
import com.portfolio.hrpayroll.employee.Declarations.MaritalStatus;
import com.portfolio.hrpayroll.employee.Declarations.TaxResidency;
import com.portfolio.hrpayroll.employee.EmployeeRequests.CreateEmployeeRequest;
import com.portfolio.hrpayroll.identity.Role;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider;
import com.portfolio.hrpayroll.payroll.web.PayslipExplanationWorker;
import com.portfolio.hrpayroll.payroll.web.PayslipExplanationWorker.Outcome;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

/**
 * The asynchronous "Explain my pay" workflow against PostgreSQL and the real endpoints, with an in-process fake provider and no AWS call. The
 * worker is enabled but its schedule is pushed an hour out, so every test drives {@link PayslipExplanationWorker} explicitly and deterministically.
 */
@TestPropertySource(properties = {"hrpayroll.explanation.worker.enabled=true", "hrpayroll.explanation.worker.initial-delay-ms=3600000",
        "hrpayroll.explanation.worker.interval-ms=3600000"})
class ExplanationProviderIT extends ExplanationTestBase {
    @TestConfiguration
    static class ProviderConfig {
        @Bean
        Fake fakeExplanationProvider() {
            return new Fake();
        }
    }

    @Autowired Fake fake;
    @Autowired PayslipExplanationWorker worker;
    @Autowired io.micrometer.core.instrument.MeterRegistry meters;

    io.micrometer.core.instrument.Timer completion(String delivery, String outcome) {
        return meters.get(com.portfolio.hrpayroll.payroll.web.ExplanationMetrics.COMPLETION).tag("delivery", delivery).tag("outcome", outcome).timer();
    }

    private void assertTimedOnce(String outcome, boolean provokeFailure) throws Exception {
        paidJanuary();
        UUID runId = onlyRun();
        post(explanationPath(runId), employee, 202);
        fake.answer = pick(new ExplanationProvider.Choice("CONTRIBUTION_BASIS", List.of("wage.epf")));
        fake.fail = provokeFailure;
        long before = completion("poll", outcome).count();
        double secondsBefore = completion("poll", outcome).totalTime(java.util.concurrent.TimeUnit.SECONDS);
        long sqsBefore = completion("sqs", outcome).count();
        clock.set(clock.instant().plusSeconds(45));                                                  // created_at is read and subtracted on the business clock
        drain();
        assertThat(col("status", runId)).isEqualTo(provokeFailure ? "FALLBACK" : "SUCCEEDED");
        assertThat(completion("poll", outcome).count() - before).isEqualTo(1);
        assertThat(completion("poll", outcome).totalTime(java.util.concurrent.TimeUnit.SECONDS) - secondsBefore).isEqualTo(45);
        assertThat(completion("sqs", outcome).count()).isEqualTo(sqsBefore);
        drain();                                                                                     // a finished record is never timed again
        assertThat(completion("poll", outcome).count() - before).isEqualTo(1);
    }

    @Test
    void aCommittedPollSuccessIsTimedFromQueueingOnce() throws Exception {
        assertTimedOnce("succeeded", false);
    }

    @Test
    void aCommittedPollFallbackIsTimedFromQueueingOnce() throws Exception {
        assertTimedOnce("fallback", true);
    }

    @BeforeEach
    void freshFake() {
        fake.reset();
    }

    Map<Outcome, Integer> drain() {
        return worker.processDue(Instant.now(), 10);
    }

    String col(String column, UUID runId) {
        return OWNER_JDBC.queryForObject("select (" + column + ")::text from payslip_explanation where run_id = ?", String.class, runId);
    }

    // ---- authorization

    @Test
    void neitherPostNorGetQueuesOrCallsAnythingForAMissingUnpaidOrAnotherCallersPayslip() throws Exception {
        januaryReadyToSubmit();
        UUID runId = onlyRun();
        fake.answer = pick(new ExplanationProvider.Choice("CONTRIBUTION_BASIS", List.of("wage.epf")));
        String path = explanationPath(runId);
        JsonNode draft = post(path, employee, 404);                                                  // Draft
        JsonNode unknown = post(explanationPath(UUID.randomUUID()), employee, 404);                  // unknown
        assertThat(unknown).isEqualTo(draft);                                                        // the one neutral 404
        get(path, employee, 404);
        submit("2026-01", "r1", 200);
        clock.set(JAN_30_1830);
        approve("2026-01", 1, "r2", 200);
        post(path, employee, 404);                                                                   // Approved, not Paid
        var c = employeeService.create(new CreateEmployeeRequest("Test Employee C", "000000444444", LocalDate.of(1992, 4, 20), "MALAYSIAN",
                "c@example.invalid", null, Role.EMPLOYEE, LocalDate.of(2026, 2, 2), new BigDecimal("3000.00"), TaxResidency.RESIDENT,
                MaritalStatus.SINGLE, Dependants.NONE), TEST_ACTOR);
        String empC = bearer(login("c@example.invalid", c.initialPassword()));
        pay("2026-01", "2026-01-30", "r3", 200);
        assertThat(post(path, empC, 404)).isEqualTo(draft);                                          // Paid, but not in this caller's results
        get(path, empC, 404);
        post(path, admin, 403);                                                                      // the Admin has no payslip
        post(path, null, 401);                                                                       // not signed in
        assertThat(explanationRows()).isZero();
        assertThat(fake.calls).hasValue(0);
        post(path, employee, 202);                                                                   // the caller's own Paid payslip: queued now, and only now
        assertThat(explanationRows()).isEqualTo(1);
        assertThat(fake.calls).hasValue(0);                                                          // queued is not asked
    }

    // ---- concurrent duplicate POSTs while the PDF is pending

    @Test
    void concurrentDuplicatePostsQueueOneRecordAndDoNotTouchThePdfQueue() throws Exception {
        paidJanuary();
        UUID runId = onlyRun();
        assertThat(count("select count(*) from payslip_document where status = 'PENDING'")).isEqualTo(3);    // the PDFs are still pending
        long jobs = count("select count(*) from document_job where status = 'PENDING'");
        String path = explanationPath(runId);
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            Callable<Integer> task = () -> {
                go.await();
                var res = mvc.perform(MockMvcRequestBuilders.post(path).header("Authorization", employee)).andReturn().getResponse();
                assertThat(json.readTree(res.getContentAsString()).get("jobState").asText()).isEqualTo("QUEUED");
                return res.getStatus();
            };
            results.add(pool.submit(task));
        }
        go.countDown();
        for (Future<Integer> f : results) assertThat(f.get()).isEqualTo(202);
        pool.shutdown();
        assertThat(explanationRows()).isEqualTo(1);
        assertThat(count("select count(*) from payslip_explanation where employee_id = ? and approved_revision_id = (select approved_revision_id from payroll_run)",
                acc.employeeAId())).isEqualTo(1);
        // The explanation is independent of the document and its queue.
        assertThat(count("select count(*) from payslip_document where status = 'PENDING'")).isEqualTo(3);
        assertThat(count("select count(*) from document_job where status = 'PENDING'")).isEqualTo(jobs);
        assertThat(count("select count(*) from document_job where lease_until is not null")).isZero();
        assertThat(fake.calls).hasValue(0);
        // The saved breakdown is there immediately and a GET only reads.
        JsonNode v = get(path, employee, 200);
        assertThat(v.get("jobState").asText()).isEqualTo("QUEUED");
        assertThat(v.has("statements")).isFalse();
        assertThat(v.get("explanation").asText()).contains("RM 4000.00").contains("RM 517.65").contains("RM 3482.35");
        assertThat(v.get("sample").asText()).isEqualTo("Sample explanation — no AI model called.");
        assertThat(fake.calls).hasValue(0);
    }

    // ---- success

    @Test
    void aQueuedExplanationIsProcessedOnceAndTheAcceptedChoicesAreRenderedFromTheSavedPayslip() throws Exception {
        paidJanuary();
        UUID runId = onlyRun();
        String path = explanationPath(runId);
        JsonNode slip = get("/api/me/payslips/" + runId, employee, 200);
        post(path, employee, 202);
        fake.answer = pick(new ExplanationProvider.Choice("PCB_CONTEXT", List.of("pcb.ytdPcb", "ded.pcb", "ded.pcb")),
                new ExplanationProvider.Choice("CONTRIBUTION_BASIS", List.of("wage.epf")));
        // While the provider is in flight the marker must already be committed and the lease held.
        fake.onSuggest = () -> {
            assertThat(col("attempt_marked_at is not null", runId)).isEqualTo("true");
            assertThat(col("lease_token is not null", runId)).isEqualTo("true");
            assertThat(col("status", runId)).isEqualTo("QUEUED");
        };
        assertThat(drain()).containsEntry(Outcome.SUCCEEDED, 1).hasSize(1);
        assertThat(fake.calls).hasValue(1);
        assertThat(col("status", runId)).isEqualTo("SUCCEEDED");
        assertThat(col("lease_token is null", runId)).isEqualTo("true");
        // Only validated choices are stored: approved types and ids, canonical (duplicates collapsed, approved order), no wording, amounts or links.
        JsonNode stored = json.readTree(col("result_choices", runId));
        assertThat(stored).hasSize(2);
        assertThat(stored.at("/0/type").asText()).isEqualTo("PCB_CONTEXT");
        assertThat(stored.at("/0/evidenceIds")).extracting(JsonNode::asText).containsExactly("ded.pcb", "pcb.ytdPcb");
        assertThat(stored.toString()).doesNotContain("3482.35").doesNotContain("RM").doesNotContain("/payslips").doesNotContain("50.00");

        for (String token : List.of(employee, bearer(login(acc.employeeAEmail(), acc.employeeAPassword())))) {      // later, and after signing in again
            JsonNode x = get(path, token, 200);
            assertThat(x.get("jobState").asText()).isEqualTo("SUCCEEDED");
            assertThat(x.has("statements")).isFalse();                                                     // the three legacy statements are only for results stored before
            JsonNode insights = x.get("insights");
            assertThat(insights.get(0).get("type").asText()).isEqualTo("PCB_CONTEXT");                      // what the provider prioritised comes first, in its order
            assertThat(insights.get(1).get("type").asText()).isEqualTo("CONTRIBUTION_BASIS");
            assertThat(insights.get(0).get("text").asText()).startsWith("PCB for 2026-01 is RM 50.00.");
            for (JsonNode s : insights) for (JsonNode e : s.get("evidence")) assertThat(e.get("link").asText()).isEqualTo("/payslips?payslip=" + runId);
            assertThat(x.get("explanation").asText()).contains("RM 4000.00").contains("RM 517.65").contains("RM 3482.35");   // the saved breakdown sentence is kept
            assertThat(x.get("sample").asText()).isEqualTo(fake.acceptedLabel());
            assertThat(x.get("netPay").asText()).isEqualTo(slip.get("netPay").asText());
        }
        JsonNode again = post(path, employee, 200);                                                  // idempotent: the finished result, nothing new
        assertThat(again.get("jobState").asText()).isEqualTo("SUCCEEDED");
        assertThat(explanationRows()).isEqualTo(1);
        assertThat(drain()).isEmpty();
        assertThat(fake.calls).hasValue(1);                                                          // GETs and POSTs never reach the provider

        // What the provider was given: the month, the types that apply and fixed evidence ids. No figure at all, and no name, identifier, contact or snapshot.
        String seen = json.writeValueAsString(fake.lastInput);
        assertThat(seen).contains("2026-01").contains("PCB_CONTEXT").contains("ded.pcb").contains("wage.epf");
        assertThat(fake.lastInput.evidence()).allMatch(e -> e.amount() == null);
        for (String forbidden : List.of(runId.toString(), acc.employeeAId().toString(), "Test Employee A", "2222", EMPLOYEE_A_IDENTITY, "@example.invalid",
                "Example Sdn Bhd", "employeeNo", "canonical", "snapshot", "3482.35", "4000.00", "440.00", "517.65", "50.00")) {
            assertThat(seen).as("provider input must not contain " + forbidden).doesNotContain(forbidden);
        }
        // A finished record is frozen, and nothing is ever deleted.
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.dao.DataAccessException.class,
                () -> OWNER_JDBC.update("update payslip_explanation set status = 'QUEUED', result_choices = null, result_label = null, completed_at = null"));
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.dao.DataAccessException.class, () -> OWNER_JDBC.update("delete from payslip_explanation"));
    }

    /** A result stored BEFORE the insights existed (the three composition types) still validates and renders exactly as it did, with the insights beside it. */
    @Test
    void aResultStoredBeforeTheInsightsStillRendersExactlyAsItDid() throws Exception {
        paidJanuary();
        UUID runId = onlyRun();
        String path = explanationPath(runId);
        post(path, employee, 202);
        OWNER_JDBC.update("update payslip_explanation set status = 'SUCCEEDED', result_label = ?, completed_at = now(), attempt_marked_at = now(), "
                + "result_choices = cast(? as jsonb)", "AI-assisted explanation — an Amazon Bedrock model chose which saved figures to show. The wording, amounts and links come from your saved payslip, not from the model.",
                "[{\"type\":\"DEDUCTIONS_COMPOSITION\",\"evidenceIds\":[\"ded.epf\",\"ded.pcb\",\"total.deductions\"]},{\"type\":\"NET_PAY_SUMMARY\",\"evidenceIds\":[\"total.net\"]}]");
        JsonNode x = get(path, employee, 200);
        assertThat(x.get("jobState").asText()).isEqualTo("SUCCEEDED");
        assertThat(x.get("statements")).hasSize(2);
        assertThat(x.at("/statements/0/text").asText()).isEqualTo("Deductions for 2026-01: EPF RM 440.00; PCB (monthly tax deduction) RM 50.00; Total deductions RM 517.65.");
        assertThat(x.at("/statements/1/text").asText()).isEqualTo("Net pay for 2026-01: Net pay RM 3482.35.");
        assertThat(x.get("sample").asText()).startsWith("AI-assisted explanation — an Amazon Bedrock model chose which saved figures to show.");   // its own stored label, untouched
        assertThat(x.get("insights")).isNotEmpty();
        assertThat(fake.calls).hasValue(0);
    }

    // ---- terminal fallback

    @Test
    void aProviderFailureOrAnyRejectedAnswerEndsAsTheSavedBreakdownWithTheFallbackLabel() throws Exception {
        paidJanuary();
        UUID runId = onlyRun();
        String path = explanationPath(runId);
        List<ExplanationProvider.Suggestion> rejected = java.util.Arrays.asList(
                null,
                pick(new ExplanationProvider.Choice("CONTRIBUTION_BASIS", List.of("wage.epf", "total.bonus"))),                     // unknown evidence id
                pick(new ExplanationProvider.Choice("CONTRIBUTION_BASIS", List.of("wage.epf")), new ExplanationProvider.Choice("WHY_IT_CHANGED", List.of("total.net"))),
                pick(new ExplanationProvider.Choice("PCB_CONTEXT", List.of("ded.pcb", "wage.epf"))),                              // id not approved for the type
                pick(new ExplanationProvider.Choice("CONTRIBUTION_BASIS", List.of("ded.epf"))),                                    // no headline figure
                pick(new ExplanationProvider.Choice("NET_PAY_SUMMARY", List.of("total.net"))),                                   // a legacy type is no longer offered
                pick(new ExplanationProvider.Choice("CONTRIBUTION_BASIS", List.of("wage.epf")),
                        new ExplanationProvider.Choice("PCB_CONTEXT", List.of("ded.epf"))));                                         // a valid statement and an invalid one
        for (int i = -1; i < rejected.size(); i++) {
            OWNER_JDBC.execute("TRUNCATE payslip_explanation");
            fake.reset();
            if (i < 0) fake.fail = true; else fake.answer = rejected.get(i);
            post(path, employee, 202);
            assertThat(drain()).containsEntry(Outcome.FALLBACK, 1);
            assertThat(fake.calls).as("case " + i).hasValue(1);
            JsonNode v = get(path, employee, 200);
            assertThat(v.get("jobState").asText()).isEqualTo("FALLBACK");
            assertThat(v.has("statements")).as("no partial output, case " + i).isFalse();
            assertThat(v.get("sample").asText()).isEqualTo(fake.fallbackLabel());
            assertThat(v.get("explanation").asText()).contains("RM 4000.00").contains("RM 517.65").contains("RM 3482.35");
            assertThat(col("result_choices is null", runId)).isEqualTo("true");
            assertThat(post(path, employee, 200).get("jobState").asText()).isEqualTo("FALLBACK");       // terminal: a repeat POST does not retry
            assertThat(drain()).isEmpty();
            assertThat(fake.calls).hasValue(1);
        }
    }

    // ---- expired-lease recovery without a second provider call

    @Test
    void aWorkerThatReclaimsAMarkedRecordWithNoResultFinishesWithTheFallbackAndNeverAsksTheProviderAgain() throws Exception {
        paidJanuary();
        UUID runId = onlyRun();
        String path = explanationPath(runId);
        post(path, employee, 202);
        fake.answer = pick(new ExplanationProvider.Choice("CONTRIBUTION_BASIS", List.of("wage.epf")));
        // Worker A has marked the attempt and is inside the provider call when its lease lapses and worker B reclaims the record.
        Map<Outcome, Integer>[] workerB = new Map[1];
        fake.onSuggest = () -> {
            OWNER_JDBC.update("update payslip_explanation set lease_until = now() - interval '1 minute' where run_id = ?", runId);
            workerB[0] = worker.processDue(Instant.now(), 10);
            fake.onSuggest = () -> {};
        };
        Map<Outcome, Integer> workerA = drain();
        assertThat(workerB[0]).containsEntry(Outcome.RECOVERED_FALLBACK, 1).hasSize(1);
        assertThat(workerA).containsEntry(Outcome.LEASE_LOST, 1).hasSize(1);          // A's late, valid answer is not applied
        assertThat(fake.calls).hasValue(1);                                           // one provider call for the record, ever
        assertThat(col("status", runId)).isEqualTo("FALLBACK");
        assertThat(col("last_error_code", runId)).isEqualTo("ATTEMPT_UNFINISHED");
        assertThat(col("result_choices is null", runId)).isEqualTo("true");
        JsonNode v = get(path, employee, 200);
        assertThat(v.get("jobState").asText()).isEqualTo("FALLBACK");
        assertThat(v.has("statements")).isFalse();
        assertThat(v.get("sample").asText()).isEqualTo(fake.fallbackLabel());
        assertThat(drain()).isEmpty();
        assertThat(fake.calls).hasValue(1);
    }

    @Test
    void aMarkedRecordWhoseLeaseExpiredBeforeAnyFinalizeIsRecoveredWithoutAProviderCall() throws Exception {
        paidJanuary();
        UUID runId = onlyRun();
        post(explanationPath(runId), employee, 202);
        // A crashed worker: marker persisted, lease held, then expired, no result.
        OWNER_JDBC.update("update payslip_explanation set attempt_marked_at = now() - interval '10 minutes', attempts = 1, lease_token = gen_random_uuid(), "
                + "lease_until = now() - interval '5 minutes' where run_id = ?", runId);
        fake.answer = pick(new ExplanationProvider.Choice("CONTRIBUTION_BASIS", List.of("wage.epf")));
        assertThat(drain()).containsEntry(Outcome.RECOVERED_FALLBACK, 1).hasSize(1);
        assertThat(fake.calls).hasValue(0);
        assertThat(col("status", runId)).isEqualTo("FALLBACK");
        // An unexpired lease is respected: a live worker's record is not claimed by another.
        OWNER_JDBC.execute("TRUNCATE payslip_explanation");
        post(explanationPath(runId), employee, 202);
        OWNER_JDBC.update("update payslip_explanation set attempt_marked_at = now(), attempts = 1, lease_token = gen_random_uuid(), "
                + "lease_until = now() + interval '5 minutes' where run_id = ?", runId);
        assertThat(drain()).isEmpty();
        assertThat(fake.calls).hasValue(0);
        assertThat(col("status", runId)).isEqualTo("QUEUED");
    }

    @Test
    void aRecordThatKeepsFailingBeforeAnyProviderWasAskedEventuallyFallsBackWithoutACall() throws Exception {
        paidJanuary();
        UUID runId = onlyRun();
        post(explanationPath(runId), employee, 202);
        OWNER_JDBC.update("update payslip_explanation set attempts = 5 where run_id = ?", runId);      // the claim counts the sixth
        fake.answer = pick(new ExplanationProvider.Choice("CONTRIBUTION_BASIS", List.of("wage.epf")));
        assertThat(drain()).containsEntry(Outcome.FALLBACK, 1);
        assertThat(fake.calls).hasValue(0);
        assertThat(col("last_error_code", runId)).isEqualTo("RETRIES_EXHAUSTED");
        assertThat(get(explanationPath(runId), employee, 200).get("jobState").asText()).isEqualTo("FALLBACK");
    }

    // ---- the stale worker's final write, one guard at a time

    @Test
    void aWorkerWhoseLeaseExpiredButWasNotReclaimedWritesNothingAndTheRecordIsRecoveredWithoutASecondCall() throws Exception {
        paidJanuary();
        UUID runId = onlyRun();
        post(explanationPath(runId), employee, 202);
        fake.answer = pick(new ExplanationProvider.Choice("CONTRIBUTION_BASIS", List.of("wage.epf")));
        // Only the expiry guard is in play: nobody else has claimed the record, the status is still QUEUED and the token is still A's.
        fake.onSuggest = () -> OWNER_JDBC.update("update payslip_explanation set lease_until = now() - interval '1 minute' where run_id = ?", runId);
        assertThat(worker.processDue(Instant.now(), 1)).containsEntry(Outcome.LEASE_LOST, 1).hasSize(1);   // one attempt only: a looping drain would reclaim it at once
        assertThat(col("status", runId)).isEqualTo("QUEUED");                          // A's valid answer was not applied
        assertThat(col("result_choices is null and result_label is null and completed_at is null", runId)).isEqualTo("true");
        assertThat(col("attempt_marked_at is not null", runId)).isEqualTo("true");     // the marker stays: it is what stops a second call
        fake.onSuggest = () -> {};
        assertThat(drain()).containsEntry(Outcome.RECOVERED_FALLBACK, 1).hasSize(1);
        assertThat(col("status", runId)).isEqualTo("FALLBACK");
        assertThat(col("last_error_code", runId)).isEqualTo("ATTEMPT_UNFINISHED");
        assertThat(fake.calls).hasValue(1);                                            // one provider call for the record's whole life
    }

    @Test
    void aWorkerThatLostTheRecordToALiveReclaimWritesNothingEvenWhileTheRecordIsStillQueued() throws Exception {
        paidJanuary();
        UUID runId = onlyRun();
        post(explanationPath(runId), employee, 202);
        fake.answer = pick(new ExplanationProvider.Choice("CONTRIBUTION_BASIS", List.of("wage.epf")));
        // Only the token guard is in play: B holds a live, unexpired lease on a still-QUEUED record but has not finished.
        PayslipExplanationWorker.Claim[] b = new PayslipExplanationWorker.Claim[1];
        fake.onSuggest = () -> {
            OWNER_JDBC.update("update payslip_explanation set lease_until = now() - interval '1 minute' where run_id = ?", runId);
            b[0] = worker.claim(Instant.now()).orElseThrow();
        };
        assertThat(drain()).containsEntry(Outcome.LEASE_LOST, 1).hasSize(1);          // A's lease check fails on the token although B's lease is live
        assertThat(col("status", runId)).isEqualTo("QUEUED");
        assertThat(col("lease_token::text = '" + b[0].leaseToken() + "'", runId)).isEqualTo("true");   // B's lease is intact
        assertThat(col("result_choices is null and result_label is null", runId)).isEqualTo("true");
        fake.onSuggest = () -> {};
        assertThat(worker.attempt(b[0], fake)).isEqualTo(Outcome.RECOVERED_FALLBACK);  // B sees A's marker and does not ask again
        assertThat(col("status", runId)).isEqualTo("FALLBACK");
        assertThat(col("last_error_code", runId)).isEqualTo("ATTEMPT_UNFINISHED");
        assertThat(col("result_choices is null", runId)).isEqualTo("true");
        assertThat(fake.calls).hasValue(1);
    }

    @Autowired org.springframework.context.ApplicationContext context;

    @Test
    void theDefaultDeliveryModeKeepsThePostgresPollerRecordsItsPathAndBuildsNothingForSqs() throws Exception {
        assertThat(context.containsBean("explanationWorkerJob")).isTrue();
        assertThat(context.getBeanNamesForType(com.portfolio.hrpayroll.payroll.web.ExplanationRelay.class)).isEmpty();
        assertThat(context.getBeanNamesForType(com.portfolio.hrpayroll.payroll.web.ExplanationQueue.class)).isEmpty();
        paidJanuary();
        UUID runId = onlyRun();
        post(explanationPath(runId), employee, 202);
        fake.answer = pick(new ExplanationProvider.Choice("CONTRIBUTION_BASIS", List.of("wage.epf")));
        assertThat(drain()).containsEntry(Outcome.SUCCEEDED, 1);
        assertThat(col("processed_via", runId)).isEqualTo("POLL");
        assertThat(col("next_publish_at is null and enqueued_at is null", runId)).isEqualTo("true");
    }

    // ---- the runtime role's exact privileges on the explanation table (the V18 migration test stops at V18)

    @Test
    void theRuntimeRoleHasExactlyTheExplanationGrantsAndNothingMore() {
        String table = "payslip_explanation";
        assertThat(OWNER_JDBC.queryForList("select privilege_type from information_schema.role_table_grants where table_schema = 'public' "
                + "and table_name = ? and grantee = 'hrpayroll_app' order by 1", String.class, table)).containsExactly("INSERT", "SELECT");
        assertThat(OWNER_JDBC.queryForList("select column_name from information_schema.role_column_grants where table_schema = 'public' "
                + "and table_name = ? and grantee = 'hrpayroll_app' and privilege_type = 'UPDATE' order by 1", String.class, table))
                .containsExactly("attempt_marked_at", "attempts", "completed_at", "enqueued_at", "last_error_code", "lease_token", "lease_until",
                        "next_attempt_at", "next_publish_at", "processed_via", "publish_attempts", "result_choices", "result_label", "sqs_message_id", "status");
        for (String priv : List.of("UPDATE", "DELETE", "TRUNCATE", "REFERENCES", "TRIGGER")) {                       // nothing at table level beyond SELECT and INSERT
            assertThat(OWNER_JDBC.queryForObject("select has_table_privilege('hrpayroll_app', ?, ?)", Boolean.class, table, priv)).as(priv).isFalse();
        }
        for (String identity : List.of("id", "run_id", "employee_id", "approved_revision_id", "created_at")) {         // identity and creation time are never updatable
            assertThat(OWNER_JDBC.queryForObject("select has_column_privilege('hrpayroll_app', ?, ?, 'UPDATE')", Boolean.class, table, identity)).as(identity).isFalse();
        }
        assertThat(OWNER_JDBC.queryForList("select distinct grantee from information_schema.table_privileges where table_schema = 'public' and table_name = ?",
                String.class, table)).doesNotContain("PUBLIC", "hrpayroll_maint");
        assertThat(OWNER_JDBC.queryForObject("select count(*) from information_schema.role_table_grants where table_name = ? and grantee = 'hrpayroll_maint'",
                Long.class, table)).isZero();
    }
}
