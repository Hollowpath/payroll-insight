package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.portfolio.hrpayroll.employee.Declarations.Dependants;
import com.portfolio.hrpayroll.employee.Declarations.MaritalStatus;
import com.portfolio.hrpayroll.employee.Declarations.TaxResidency;
import com.portfolio.hrpayroll.employee.EmployeeRequests.CreateEmployeeRequest;
import com.portfolio.hrpayroll.identity.Role;
import com.portfolio.hrpayroll.payroll.document.DocumentStore;
import com.portfolio.hrpayroll.payroll.document.LocalDocumentStore;
import com.portfolio.hrpayroll.payroll.document.PayslipDocumentService;
import com.portfolio.hrpayroll.payroll.document.PayslipDocumentService.Claim;
import com.portfolio.hrpayroll.payroll.document.PayslipDocumentService.Outcome;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

/**
 * Payroll Step 12 against PostgreSQL: the document and job schema, atomic enqueue at payment, the reviewed-glossary gate,
 * the crash-safe attempt sequence, retries, overlapping and expired-lease workers, the janitor, the Paid-only authenticated
 * download, and the finalization notification. The glossary fixtures are test resources labelled TEST-MS / TEST-EN: they are
 * not translations and no reviewer is designated; production generation stays blocked without an owner-released glossary.
 */
class PayslipDocumentIT extends PayrollLifecycleTestBase {
    @TestConfiguration
    static class StoreConfig {
        @Bean
        @Primary
        ControllableStore controllableStore() throws IOException {
            return new ControllableStore(Files.createTempDirectory("payslip-store-test"));
        }
    }

    /** A real local store with injectable faults and a hook that runs at the start of a write (to interleave another worker). */
    static class ControllableStore implements DocumentStore {
        final Path root;
        final LocalDocumentStore delegate;
        final AtomicInteger writes = new AtomicInteger();
        volatile int failBeforeOnCall = -1;
        volatile int failAfterOnCall = -1;
        volatile boolean corruptReads;
        volatile Runnable hook;

        ControllableStore(Path root) {
            this.root = root;
            this.delegate = new LocalDocumentStore(root.toString());
        }

        void reset() throws IOException {
            writes.set(0);
            failBeforeOnCall = -1;
            failAfterOnCall = -1;
            corruptReads = false;
            hook = null;
            for (StoredFile f : delegate.list()) delegate.delete(f.key());
        }

        @Override
        public void write(String key, byte[] bytes) throws IOException {
            int n = writes.incrementAndGet();
            Runnable h = hook;
            if (h != null) {
                hook = null;
                h.run();
            }
            if (n == failBeforeOnCall) throw new IOException("injected failure before publish");
            delegate.write(key, bytes);
            if (n == failAfterOnCall) throw new IOException("injected failure after publish");
        }

        @Override
        public byte[] read(String key) throws IOException {
            byte[] b = delegate.read(key);
            if (corruptReads) {
                b = b.clone();
                b[b.length / 2] ^= 1;
            }
            return b;
        }

        @Override
        public boolean exists(String key) {
            return delegate.exists(key);
        }

        @Override
        public List<StoredFile> list() throws IOException {
            return delegate.list();
        }

        @Override
        public void delete(String key) throws IOException {
            delegate.delete(key);
        }
    }

    @Autowired ControllableStore store;
    @Autowired PayslipDocumentService service;

    @BeforeEach
    void freshStore() throws IOException {
        store.reset();
    }

    @AfterEach
    void unblock() {
        OWNER_JDBC.execute("ALTER TABLE notification DROP CONSTRAINT IF EXISTS ck_test_block");
        OWNER_JDBC.execute("ALTER TABLE document_job DROP CONSTRAINT IF EXISTS ck_test_block");
    }

    // ---- helpers

    JsonNode get(String path, String token, int expected) throws Exception {
        return call(MockMvcRequestBuilders.get(path), token, null, null, expected);
    }

    void release(String version, Instant reviewedAt, boolean released) throws IOException {
        byte[] bytes;
        try (var in = PayslipDocumentIT.class.getResourceAsStream("/payslip-glossary/" + version + ".json")) {
            bytes = in.readAllBytes();
        }
        OWNER_JDBC.update("insert into payslip_glossary_version (version_id, resource_path, resource_checksum, reviewer_identity, reviewed_at, released) "
                + "values (?, ?, ?, 'TEST FIXTURE (no real reviewer)', ?, ?)", version, "payslip-glossary/" + version + ".json", sha(bytes),
                java.sql.Timestamp.from(reviewedAt), released);
    }

    static String sha(byte[] b) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    void paidJanuary() throws Exception {
        januaryReadyToSubmit();
        submit("2026-01", "d1", 200);
        clock.set(JAN_30_1830);
        approve("2026-01", 1, "d2", 200);
        pay("2026-01", "2026-01-30", "d3", 200);
    }

    UUID runId() {
        return OWNER_JDBC.queryForObject("select id from payroll_run", UUID.class);
    }

    long documents(String status) {
        return count("select count(*) from payslip_document where status = ?", status);
    }

    String docField(String column, UUID employeeId) {
        return OWNER_JDBC.queryForObject("select " + column + "::text from payslip_document where employee_id = ?", String.class, employeeId);
    }

    Instant now() {
        return Instant.now();
    }

    int storedFiles() throws IOException {
        return store.list().size();
    }

    // ---- enqueue

    @Test
    void paymentQueuesOneDocumentAndJobPerIncludedEmployeeInTheSameTransaction() throws Exception {
        paidJanuary();
        assertThat(documents("PENDING")).isEqualTo(3);
        assertThat(count("select count(*) from document_job where status = 'PENDING' and attempts = 0")).isEqualTo(3);
        assertThat(count("select count(distinct employee_id) from payslip_document")).isEqualTo(3);
        // Nothing is queued before payment.
        assertThat(count("select count(*) from payslip_document d join payroll_run r on r.id = d.run_id where r.status <> 'PAID'")).isZero();
    }

    @Test
    void ifQueueingFailsThePaymentRollsBackCompletely() throws Exception {
        januaryReadyToSubmit();
        submit("2026-01", "q1", 200);
        clock.set(JAN_30_1830);
        approve("2026-01", 1, "q2", 200);
        OWNER_JDBC.execute("ALTER TABLE document_job ADD CONSTRAINT ck_test_block CHECK (false)");
        assertThat(status(MockMvcRequestBuilders.post(path("2026-01", "/record-payment")), admin, Map.of("actualPaymentDate", "2026-01-30"), "q3"))
                .isGreaterThanOrEqualTo(400);
        assertThat(runStatus("2026-01")).isEqualTo("APPROVED");
        assertThat(count("select count(*) from payment_record")).isZero();
        assertThat(count("select count(*) from payslip_document")).isZero();
        assertThat(auditCount("PAYROLL_PAID")).isZero();
        assertThat(events("2026-01", "PAID")).isZero();
        OWNER_JDBC.execute("ALTER TABLE document_job DROP CONSTRAINT ck_test_block");
        pay("2026-01", "2026-01-30", "q4", 200);
        assertThat(documents("PENDING")).isEqualTo(3);
    }

    // ---- the reviewed-glossary gate

    @Test
    void withoutAReleasedAndVerifiedGlossaryNothingIsGeneratedAndTheJobsWait() throws Exception {
        paidJanuary();
        // No glossary at all, an unreleased row, and a released row whose resource fails its checksum or its both-language rule.
        assertThat(service.processDue(now(), 10)).containsOnlyKeys(Outcome.BLOCKED_NO_GLOSSARY).containsEntry(Outcome.BLOCKED_NO_GLOSSARY, 3);
        release("PSG-TEST-1", Instant.parse("2026-01-01T00:00:00Z"), false);
        assertThat(service.processDue(now().plus(Duration.ofHours(2)), 10)).containsOnlyKeys(Outcome.BLOCKED_NO_GLOSSARY);
        // The newest release is the one in force and it never silently falls back to an older one: a checksum mismatch blocks...
        OWNER_JDBC.update("insert into payslip_glossary_version (version_id, resource_path, resource_checksum, reviewer_identity, reviewed_at, released) "
                + "values ('PSG-TEST-2', 'payslip-glossary/PSG-TEST-2.json', ?, 'TEST FIXTURE (no real reviewer)', '2026-03-01T00:00:00Z', true)", "0".repeat(64));
        assertThat(service.processDue(now().plus(Duration.ofHours(4)), 10)).containsOnlyKeys(Outcome.BLOCKED_NO_GLOSSARY);
        // ...and so does a released resource that lacks a label in one language.
        release("PSG-TEST-BAD", Instant.parse("2026-04-01T00:00:00Z"), true);
        assertThat(service.processDue(now().plus(Duration.ofHours(6)), 10)).containsOnlyKeys(Outcome.BLOCKED_NO_GLOSSARY);
        assertThat(documents("PENDING")).isEqualTo(3);
        assertThat(storedFiles()).isZero();
        assertThat(count("select count(*) from payslip_document where candidate_attempt_token is not null")).isZero();
        assertThat(count("select count(*) from document_job where status = 'PENDING' and last_error_code = 'GLOSSARY_NOT_RELEASED'")).isEqualTo(3);
        assertThat(count("select count(*) from notification where event_type = 'PAYSLIP_AVAILABLE'")).isZero();
        get("/api/me/payslips/" + runId() + "/document", employee, 409);                   // still being prepared
        // The released glossary PSG-2026-01 (resource plus the V14 release migration) ships with the repository; this test starts from a
        // truncated registry (see IntegrationTestBase), which is why generation is blocked here. GlossaryReleaseIT covers the release itself.
        assertThat(Path.of("src/main/resources/payslip-glossary/PSG-2026-01.json")).exists();
        try (var files = Files.list(Path.of("src/main/resources/db/migration"))) {
            assertThat(files.map(p -> p.getFileName().toString())).filteredOn(n -> n.startsWith("V14__")).hasSize(1);
        }
    }

    @Test
    void theNewestReleasedVerifiedVersionIsPinnedOnTheDocument() throws Exception {
        release("PSG-TEST-1", Instant.parse("2026-01-01T00:00:00Z"), true);
        release("PSG-TEST-2", Instant.parse("2026-02-01T00:00:00Z"), true);
        paidJanuary();
        assertThat(service.processDue(now(), 10)).containsEntry(Outcome.READY, 3);
        assertThat(count("select count(*) from payslip_document where glossary_version_id = 'PSG-TEST-2' and candidate_glossary_version_id = 'PSG-TEST-2'")).isEqualTo(3);
        String checksum = OWNER_JDBC.queryForObject("select resource_checksum from payslip_glossary_version where version_id = 'PSG-TEST-2'", String.class);
        assertThat(count("select count(*) from payslip_document where glossary_checksum = ?", checksum)).isEqualTo(3);
    }

    // ---- the happy path, the stored document and the download

    @Test
    void generatesAnImmutableBilingualPdfAndNotifiesTheEmployeeInTheFinalizationTransaction() throws Exception {
        release("PSG-TEST-1", Instant.parse("2026-01-01T00:00:00Z"), true);
        paidJanuary();
        assertThat(service.processDue(now(), 10)).containsOnlyKeys(Outcome.READY).containsEntry(Outcome.READY, 3);
        assertThat(documents("READY")).isEqualTo(3);
        assertThat(count("select count(*) from document_job where status = 'DONE' and lease_until is null")).isEqualTo(3);
        assertThat(storedFiles()).isEqualTo(3);

        UUID a = acc.employeeAId();
        String key = docField("storage_key", a);
        byte[] stored = store.read(key);
        assertThat(sha(stored)).isEqualTo(docField("checksum", a));
        assertThat(Long.parseLong(docField("size_bytes", a))).isEqualTo(stored.length);
        // The issue time is the business clock at the attempt, and retention is six years from it.
        assertThat(OWNER_JDBC.queryForObject("select issued_at from payslip_document where employee_id = ?", java.sql.Timestamp.class, a).toInstant()).isEqualTo(JAN_30_1830);
        assertThat(OWNER_JDBC.queryForObject("select retention_until = issued_at + interval '6 years' from payslip_document where employee_id = ?", Boolean.class, a)).isTrue();
        assertThat(key).isEqualTo(docField("candidate_storage_key", a)).startsWith(docField("id", a) + "/");

        // The document says what the snapshot says, in both languages, and not the full identity number.
        try (PDDocument pdf = Loader.loadPDF(stored)) {
            String text = new PDFTextStripper().getText(pdf);
            assertThat(text).contains("TEST-MS title / TEST-EN title").contains("TEST-MS netPay / TEST-EN netPay")
                    .contains("Test Employee A").contains("3482.35").contains("517.65").contains("********2222").contains("Example Sdn Bhd (synthetic)")
                    .doesNotContain(EMPLOYEE_A_IDENTITY);
            assertThat(pdf.getDocumentInformation().getProducer()).isEqualTo("hrpayroll-payslip-renderer");
            for (var fontName : pdf.getPage(0).getResources().getFontNames()) {
                assertThat(pdf.getPage(0).getResources().getFont(fontName).isEmbedded()).isTrue();     // embedded in the stored document
            }
        }

        // An availability notification for the employee, once; no payroll lifecycle notification to an Employee.
        assertThat(count("select count(*) from notification where event_type = 'PAYSLIP_AVAILABLE' and link_path = '/payslips'")).isEqualTo(3);
        assertThat(count("select count(*) from notification n join user_identity u on u.id = n.recipient_user_id where n.event_type = 'PAYSLIP_AVAILABLE' and u.employee_id = ?", a)).isEqualTo(1);
        assertThat(count("select count(*) from notification where audience_role = 'EMPLOYEE' and event_type like 'PAYROLL%'")).isZero();
        assertThat(OWNER_JDBC.queryForObject("select params::text from notification where event_type = 'PAYSLIP_AVAILABLE' limit 1", String.class))
                .contains("2026-01").doesNotContain("3482").doesNotContain("Test Employee");
        assertThat(auditCount("PAYSLIP_ISSUED")).isEqualTo(3);
        assertThat(get("/api/notifications", employee, 200).toString()).contains("PAYSLIP_AVAILABLE");

        // The authenticated download.
        var res = mvc.perform(MockMvcRequestBuilders.get("/api/me/payslips/" + runId() + "/document").header("Authorization", employee)).andReturn().getResponse();
        assertThat(res.getStatus()).isEqualTo(200);
        assertThat(res.getContentType()).isEqualTo(MediaType.APPLICATION_PDF_VALUE);
        assertThat(res.getHeader("Cache-Control")).contains("no-store");
        assertThat(res.getHeader("Content-Disposition")).contains("attachment").contains("payslip-2026-01.pdf");
        assertThat(res.getContentAsByteArray()).isEqualTo(stored);
        assertThat(OWNER_JDBC.queryForObject("select first_viewed_at is not null from payslip_document where employee_id = ?", Boolean.class, a)).isTrue();
        var again = mvc.perform(MockMvcRequestBuilders.get("/api/me/payslips/" + runId() + "/document").header("Authorization", employee)).andReturn().getResponse();
        assertThat(again.getContentAsByteArray()).isEqualTo(stored);
        assertThat(auditCount("PAYSLIP_FIRST_VIEWED")).isEqualTo(1);                       // delivery evidence is recorded once
        assertThat(get("/api/me/payslips", employee, 200).at("/payslips/0/documentStatus").asText()).isEqualTo("READY");

        // Authorization and neutrality.
        get("/api/me/payslips/" + runId() + "/document", admin, 403);
        call(MockMvcRequestBuilders.get("/api/me/payslips/" + runId() + "/document"), null, null, null, 401);
        get("/api/me/payslips/" + UUID.randomUUID() + "/document", employee, 404);
        var c = employeeService.create(new CreateEmployeeRequest("Test Employee C", "000000444444", LocalDate.of(1992, 4, 20), "MALAYSIAN",
                "c@example.invalid", null, Role.EMPLOYEE, LocalDate.of(2026, 2, 2), new BigDecimal("3000.00"), TaxResidency.RESIDENT,
                MaritalStatus.SINGLE, Dependants.NONE), TEST_ACTOR);
        String empC = bearer(login("c@example.invalid", c.initialPassword()));
        assertThat(get("/api/me/payslips/" + runId() + "/document", empC, 404).get("detail").asText()).isEqualTo("This payslip is not available.");

        // A retry never re-renders or changes the issue: nothing is due, the row and the file are untouched.
        assertThat(service.processDue(now().plus(Duration.ofDays(1)), 10)).isEmpty();
        assertThat(docField("issued_at", a)).isNotNull();
        assertThat(store.read(key)).isEqualTo(stored);
    }

    @Test
    void anIssuedDocumentIsImmutableAndNothingIsDeleted() throws Exception {
        release("PSG-TEST-1", Instant.parse("2026-01-01T00:00:00Z"), true);
        paidJanuary();
        service.processDue(now(), 10);
        UUID a = acc.employeeAId();
        assertThrows(org.springframework.dao.DataAccessException.class, () -> OWNER_JDBC.update("update payslip_document set checksum = ? where employee_id = ?", "1".repeat(64), a));
        assertThrows(org.springframework.dao.DataAccessException.class, () -> OWNER_JDBC.update("update payslip_document set issued_at = now() where employee_id = ?", a));
        assertThrows(org.springframework.dao.DataAccessException.class, () -> OWNER_JDBC.update("delete from payslip_document where employee_id = ?", a));
        assertThrows(org.springframework.dao.DataAccessException.class, () -> OWNER_JDBC.update("delete from document_job"));
        assertThrows(org.springframework.dao.DataAccessException.class, () -> OWNER_JDBC.update("update document_job set status = 'PENDING'"));
        // The runtime role cannot delete a document or write the glossary registry at all.
        assertThrows(org.springframework.dao.DataAccessException.class, () -> jdbc.update("delete from payslip_document"));
        assertThrows(org.springframework.dao.DataAccessException.class, () -> jdbc.update("insert into payslip_glossary_version (version_id, resource_path, resource_checksum, "
                + "reviewer_identity, reviewed_at, released) values ('PSG-X', 'payslip-glossary/PSG-X.json', ?, 'x', now(), true)", "0".repeat(64)));
        assertThrows(org.springframework.dao.DataAccessException.class, () -> jdbc.update("update payslip_glossary_version set released = false"));
        // first_viewed_at is set once even by the owner connection.
        OWNER_JDBC.update("update payslip_document set first_viewed_at = now() where employee_id = ?", a);
        assertThrows(org.springframework.dao.DataAccessException.class, () -> OWNER_JDBC.update("update payslip_document set first_viewed_at = now() + interval '1 day' where employee_id = ?", a));
    }

    // ---- retries

    @Test
    void aFailureBeforePublishLeavesNothingAndIsRetriedWithBackoffUnderANewToken() throws Exception {
        release("PSG-TEST-1", Instant.parse("2026-01-01T00:00:00Z"), true);
        paidJanuary();
        store.failBeforeOnCall = 1;
        Instant t0 = now();
        Claim claim = service.claim(t0).orElseThrow();
        assertThat(service.attempt(claim, t0)).isEqualTo(Outcome.FAILED);
        UUID doc = claim.documentId();
        assertThat(OWNER_JDBC.queryForObject("select status from payslip_document where id = ?", String.class, doc)).isEqualTo("PENDING");
        String firstToken = OWNER_JDBC.queryForObject("select candidate_attempt_token::text from payslip_document where id = ?", String.class, doc);
        assertThat(storedFiles()).isZero();
        assertThat(OWNER_JDBC.queryForObject("select attempts || ',' || last_error_code || ',' || (lease_until is null) from document_job where subject_id = ?", String.class, doc))
                .isEqualTo("1,STORE_WRITE,true");
        // The failed job is not due again until its backoff has passed; the other two are processed meanwhile.
        assertThat(service.processDue(t0, 10)).containsOnlyKeys(Outcome.READY).containsEntry(Outcome.READY, 2);
        assertThat(documents("READY")).isEqualTo(2);
        Instant due = latestRetryDue();
        assertThat(due).isAfterOrEqualTo(t0.plusSeconds(30));                       // the first backoff
        assertThat(service.processDue(due.minusMillis(1), 10)).isEmpty();
        assertThat(service.processDue(due, 10)).containsEntry(Outcome.READY, 1);
        assertThat(documents("READY")).isEqualTo(3);
        assertThat(OWNER_JDBC.queryForObject("select candidate_attempt_token::text from payslip_document where id = ?", String.class, doc)).isNotEqualTo(firstToken);
        assertThat(count("select count(*) from notification where event_type = 'PAYSLIP_AVAILABLE'")).isEqualTo(3);
    }

    @Test
    void aFailureAfterPublishLeavesAnOrphanThatOnlyTheJanitorRemovesAndOnlyWhenOldEnough() throws Exception {
        release("PSG-TEST-1", Instant.parse("2026-01-01T00:00:00Z"), true);
        paidJanuary();
        store.failAfterOnCall = 1;
        Instant t0 = now();
        Claim claim = service.claim(t0).orElseThrow();
        assertThat(service.attempt(claim, t0)).isEqualTo(Outcome.FAILED);
        assertThat(storedFiles()).isEqualTo(1);                                      // published but never made READY
        assertThat(documents("READY")).isZero();
        // Just before the failed job's persisted deadline only the two that never failed are taken; at it, the third.
        Instant due = latestRetryDue();
        assertThat(due).isAfterOrEqualTo(t0.plusSeconds(30));
        assertThat(service.processDue(due.minusMillis(1), 10)).containsOnlyKeys(Outcome.READY).containsEntry(Outcome.READY, 2);
        assertThat(service.processDue(due, 10)).containsOnlyKeys(Outcome.READY).containsEntry(Outcome.READY, 1);
        assertThat(documents("READY")).isEqualTo(3);
        assertThat(storedFiles()).isEqualTo(4);                                      // three READY files and one orphan
        // Too young: nothing is deleted. Old enough: only the orphan goes, never a READY key.
        assertThat(service.sweepOrphans(t0.plusSeconds(60), Duration.ofHours(24))).isZero();
        assertThat(service.sweepOrphans(t0.plus(Duration.ofHours(25)), Duration.ofHours(24))).isEqualTo(1);
        assertThat(storedFiles()).isEqualTo(3);
        for (String k : OWNER_JDBC.queryForList("select storage_key from payslip_document", String.class)) {
            assertThat(store.exists(k)).isTrue();
        }
        assertThat(service.sweepOrphans(t0.plus(Duration.ofHours(48)), Duration.ofHours(24))).isZero();
    }

    /**
     * When the last of the failed jobs becomes due again. The worker schedules each retry from the moment its own attempt failed, so the
     * persisted value, not a fixed offset from the test's start, says when polling can succeed for all of them.
     */
    private Instant latestRetryDue() {
        return OWNER_JDBC.queryForObject("select max(next_attempt_at) from document_job where status <> 'DONE'", java.time.OffsetDateTime.class).toInstant();
    }

    @Test
    void aReadBackMismatchIsNeverFinalizedAndIsRetried() throws Exception {
        release("PSG-TEST-1", Instant.parse("2026-01-01T00:00:00Z"), true);
        paidJanuary();
        store.corruptReads = true;
        Instant t0 = now();
        assertThat(service.processDue(t0, 10)).containsOnlyKeys(Outcome.FAILED).containsEntry(Outcome.FAILED, 3);
        assertThat(documents("READY")).isZero();
        assertThat(count("select count(*) from document_job where last_error_code = 'VERIFY'")).isEqualTo(3);
        store.corruptReads = false;
        Instant due = latestRetryDue();
        assertThat(service.processDue(due, 10)).containsEntry(Outcome.READY, 3);
        assertThat(documents("READY")).isEqualTo(3);
    }

    @Test
    void aNotificationFailureAtFinalizationKeepsTheDocumentPendingAndRetriesCleanly() throws Exception {
        release("PSG-TEST-1", Instant.parse("2026-01-01T00:00:00Z"), true);
        paidJanuary();
        OWNER_JDBC.execute("ALTER TABLE notification ADD CONSTRAINT ck_test_block CHECK (event_type <> 'PAYSLIP_AVAILABLE')");
        Instant t0 = now();
        assertThat(service.processDue(t0, 10)).containsOnlyKeys(Outcome.FAILED).containsEntry(Outcome.FAILED, 3);
        assertThat(documents("READY")).isZero();
        assertThat(count("select count(*) from document_job where status = 'DONE'")).isZero();
        assertThat(auditCount("PAYSLIP_ISSUED")).isZero();
        assertThat(count("select count(*) from document_job where last_error_code = 'FINALIZE'")).isEqualTo(3);
        OWNER_JDBC.execute("ALTER TABLE notification DROP CONSTRAINT ck_test_block");
        assertThat(service.processDue(latestRetryDue(), 10)).containsEntry(Outcome.READY, 3);
        assertThat(count("select count(*) from notification where event_type = 'PAYSLIP_AVAILABLE'")).isEqualTo(3);
        assertThat(auditCount("PAYSLIP_ISSUED")).isEqualTo(3);
        assertThat(storedFiles()).isEqualTo(6);                                      // the first attempts' files are orphans
    }

    // ---- overlapping workers and expired leases

    @Test
    void anExpiredLeaseWorkerFinishingLateCannotFinalizeOrDuplicateAnything() throws Exception {
        release("PSG-TEST-1", Instant.parse("2026-01-01T00:00:00Z"), true);
        paidJanuary();
        Instant t0 = now();
        Claim slow = service.claim(t0).orElseThrow();
        Instant later = t0.plus(PayslipDocumentService.LEASE).plusSeconds(1);
        // While the first worker is mid-write its lease expires and a second worker completes every job, that one included.
        store.hook = () -> assertThat(service.processDue(later, 10)).containsEntry(Outcome.READY, 3);
        assertThat(service.attempt(slow, t0)).isEqualTo(Outcome.LEASE_LOST);
        assertThat(documents("READY")).isEqualTo(3);
        assertThat(count("select count(*) from document_job where status = 'DONE'")).isEqualTo(3);
        assertThat(count("select count(*) from notification where event_type = 'PAYSLIP_AVAILABLE'")).isEqualTo(3);
        assertThat(auditCount("PAYSLIP_ISSUED")).isEqualTo(3);
        assertThat(storedFiles()).isEqualTo(4);                                      // the slow worker's file is an orphan
        String winner = OWNER_JDBC.queryForObject("select storage_key from payslip_document where id = ?", String.class, slow.documentId());
        assertThat(store.exists(winner)).isTrue();
        // The orphan is removed by the janitor; the winner is kept.
        assertThat(service.sweepOrphans(later.plus(Duration.ofHours(25)), Duration.ofHours(24))).isEqualTo(1);
        assertThat(store.exists(winner)).isTrue();
        assertThat(storedFiles()).isEqualTo(3);
    }

    @Test
    void aLaterAttemptReplacingTheCandidateInvalidatesTheEarlierWorker() throws Exception {
        release("PSG-TEST-1", Instant.parse("2026-01-01T00:00:00Z"), true);
        paidJanuary();
        Instant t0 = now();
        Claim slow = service.claim(t0).orElseThrow();
        Instant later = t0.plus(PayslipDocumentService.LEASE).plusSeconds(1);
        // The second worker takes over the expired lease and stores its own candidate, but then fails; the first must still lose.
        store.failBeforeOnCall = 2;
        store.hook = () -> {
            Claim fast = service.claim(later).orElseThrow();
            assertThat(fast.documentId()).isEqualTo(slow.documentId());
            assertThat(service.attempt(fast, later)).isEqualTo(Outcome.FAILED);
        };
        assertThat(service.attempt(slow, t0)).isEqualTo(Outcome.LEASE_LOST);
        assertThat(OWNER_JDBC.queryForObject("select status from payslip_document where id = ?", String.class, slow.documentId())).isEqualTo("PENDING");
        assertThat(OWNER_JDBC.queryForObject("select storage_key is null from payslip_document where id = ?", Boolean.class, slow.documentId())).isTrue();
        assertThat(count("select count(*) from notification where event_type = 'PAYSLIP_AVAILABLE'")).isZero();
        // A later attempt completes it exactly once.
        assertThat(service.processDue(later.plusSeconds(3600), 10)).containsEntry(Outcome.READY, 3);
        assertThat(count("select count(*) from notification where event_type = 'PAYSLIP_AVAILABLE'")).isEqualTo(3);
    }

    @Test
    void theJanitorNeverDeletesAFileOfALeasedJobOrAnUnexpiredCandidate() throws Exception {
        release("PSG-TEST-1", Instant.parse("2026-01-01T00:00:00Z"), true);
        paidJanuary();
        Instant t0 = now();
        Claim claim = service.claim(t0).orElseThrow();                              // leased, no file yet
        String stray = claim.documentId() + "/" + UUID.randomUUID() + ".pdf";
        store.delegate.write(stray, new byte[] {1, 2, 3});
        String leftoverTemp = claim.documentId() + "/" + UUID.randomUUID() + ".pdf." + UUID.randomUUID() + ".tmp";
        Files.write(store.root.resolve(leftoverTemp), new byte[] {9});
        // The job is leased: even old files of its document are kept. A different document's stray file would not be.
        assertThat(service.sweepOrphans(t0.plus(Duration.ofMinutes(2)), Duration.ofMinutes(1))).isZero();
        assertThat(store.exists(stray)).isTrue();
        // After the lease has expired and no candidate is current, the stray file and the leftover temp file are collected.
        assertThat(service.sweepOrphans(t0.plus(PayslipDocumentService.LEASE).plusSeconds(120), Duration.ofMinutes(1))).isEqualTo(2);
        assertThat(store.exists(stray)).isFalse();
        assertThat(Files.exists(store.root.resolve(leftoverTemp))).isFalse();
        // A document that is not READY with an unexpired candidate keeps its candidate file.
        Instant t1 = now();
        Claim c2 = service.claim(t1.plus(Duration.ofHours(2))).orElseThrow();
        store.failAfterOnCall = 1;
        assertThat(service.attempt(c2, t1.plus(Duration.ofHours(2)))).isEqualTo(Outcome.FAILED);
        String candidateKey = OWNER_JDBC.queryForObject("select candidate_storage_key from payslip_document where id = ?", String.class, c2.documentId());
        assertThat(store.exists(candidateKey)).isTrue();
        assertThat(service.sweepOrphans(t1.plus(Duration.ofHours(2)).plus(Duration.ofMinutes(10)), Duration.ofSeconds(1))).isZero();   // within the candidate window
        assertThat(store.exists(candidateKey)).isTrue();
        assertThat(service.sweepOrphans(t1.plus(Duration.ofHours(3)), Duration.ofSeconds(1))).isEqualTo(1);                           // window over
        assertThat(store.exists(candidateKey)).isFalse();
    }

    // ---- lease ownership: a stale worker never clears, reschedules or completes a newer worker's claim

    String jobField(String expr, UUID jobId) {
        return OWNER_JDBC.queryForObject("select " + expr + " from document_job where id = ?", String.class, jobId);
    }

    @Test
    void aStaleFailureAfterAnotherWorkerReclaimedTheJobChangesNothing() throws Exception {
        release("PSG-TEST-1", Instant.parse("2026-01-01T00:00:00Z"), true);
        paidJanuary();
        Instant t0 = now();
        Instant later = t0.plus(PayslipDocumentService.LEASE).plusSeconds(1);
        Claim stale = service.claim(t0).orElseThrow();
        Claim[] fresh = new Claim[1];
        store.failBeforeOnCall = 1;                                   // the stale worker's own write fails after the reclaim
        store.hook = () -> fresh[0] = service.claim(later).orElseThrow();
        assertThat(service.attempt(stale, t0)).isEqualTo(Outcome.LEASE_LOST);
        assertThat(fresh[0].jobId()).isEqualTo(stale.jobId());
        assertThat(jobField("lease_token::text", stale.jobId())).isEqualTo(fresh[0].leaseToken().toString());   // the newer claim is intact
        assertThat(jobField("(lease_until is not null)::text", stale.jobId())).isEqualTo("true");
        assertThat(jobField("coalesce(last_error_code, 'none')", stale.jobId())).isEqualTo("none");          // no failure was recorded against it
        assertThat(jobField("status", stale.jobId())).isEqualTo("PENDING");
        assertThat(service.attempt(fresh[0], later)).isEqualTo(Outcome.READY);                                // and the new owner completes normally
        assertThat(jobField("status", stale.jobId())).isEqualTo("DONE");
    }

    @Test
    void aStaleReleaseAfterReclaimChangesNothing() throws Exception {
        paidJanuary();                                                // no glossary: the attempt would release the lease with a backoff
        Instant t0 = now();
        Instant later = t0.plus(PayslipDocumentService.LEASE).plusSeconds(1);
        Claim stale = service.claim(t0).orElseThrow();
        Claim fresh = service.claim(later).orElseThrow();
        assertThat(fresh.jobId()).isEqualTo(stale.jobId());
        String nextBefore = jobField("next_attempt_at::text", stale.jobId());
        assertThat(service.attempt(stale, t0)).isEqualTo(Outcome.LEASE_LOST);
        assertThat(jobField("lease_token::text", stale.jobId())).isEqualTo(fresh.leaseToken().toString());
        assertThat(jobField("next_attempt_at::text", stale.jobId())).isEqualTo(nextBefore);
        assertThat(jobField("coalesce(last_error_code, 'none')", stale.jobId())).isEqualTo("none");
        // The rightful owner may release it.
        assertThat(service.attempt(fresh, later)).isEqualTo(Outcome.BLOCKED_NO_GLOSSARY);
        assertThat(jobField("(lease_token is null and lease_until is null)::text", stale.jobId())).isEqualTo("true");
    }

    @Test
    void aStaleFinalizationAfterReclaimButBeforeTheCandidateIsReplacedCannotCompleteAnything() throws Exception {
        release("PSG-TEST-1", Instant.parse("2026-01-01T00:00:00Z"), true);
        paidJanuary();
        Instant t0 = now();
        Instant later = t0.plus(PayslipDocumentService.LEASE).plusSeconds(1);
        Claim stale = service.claim(t0).orElseThrow();
        Claim[] fresh = new Claim[1];
        store.hook = () -> fresh[0] = service.claim(later).orElseThrow();       // reclaimed, but the new worker has not touched the candidate
        assertThat(service.attempt(stale, t0)).isEqualTo(Outcome.LEASE_LOST);
        assertThat(OWNER_JDBC.queryForObject("select status from payslip_document where id = ?", String.class, stale.documentId())).isEqualTo("PENDING");
        assertThat(OWNER_JDBC.queryForObject("select candidate_attempt_token is not null from payslip_document where id = ?", Boolean.class, stale.documentId())).isTrue();
        assertThat(count("select count(*) from notification where event_type = 'PAYSLIP_AVAILABLE'")).isZero();
        assertThat(auditCount("PAYSLIP_ISSUED")).isZero();
        assertThat(jobField("lease_token::text", stale.jobId())).isEqualTo(fresh[0].leaseToken().toString());
        assertThat(jobField("status", stale.jobId())).isEqualTo("PENDING");
        assertThat(service.attempt(fresh[0], later)).isEqualTo(Outcome.READY);
        assertThat(count("select count(*) from notification where event_type = 'PAYSLIP_AVAILABLE'")).isEqualTo(1);
    }

    @Test
    void aWorkerFinishingAfterItsLeaseExpiredCannotFinalizeEvenIfNobodyReplacedTheCandidate() throws Exception {
        release("PSG-TEST-1", Instant.parse("2026-01-01T00:00:00Z"), true);
        paidJanuary();
        Instant t0 = now();
        Claim slow = service.claim(t0).orElseThrow();
        // The lease runs out while the worker is writing (judged by the operational clock at finalization, not the claim time).
        store.hook = () -> OWNER_JDBC.update("update document_job set lease_until = now() - interval '1 second' where id = ?", slow.jobId());
        assertThat(service.attempt(slow, t0)).isEqualTo(Outcome.LEASE_LOST);
        assertThat(OWNER_JDBC.queryForObject("select status from payslip_document where id = ?", String.class, slow.documentId())).isEqualTo("PENDING");
        assertThat(count("select count(*) from notification where event_type = 'PAYSLIP_AVAILABLE'")).isZero();
        assertThat(jobField("status", slow.jobId())).isEqualTo("PENDING");
        assertThat(jobField("lease_token::text", slow.jobId())).isEqualTo(slow.leaseToken().toString());       // untouched: it is simply reclaimable
        assertThat(service.processDue(now().plusSeconds(1), 10)).containsEntry(Outcome.READY, 3);
    }

    // ---- fail closed: no lossy rendering

    @Test
    void aNameTheBundledFontCannotPrintIsNeverIssuedAsACorruptedPdf() throws Exception {
        release("PSG-TEST-1", Instant.parse("2026-01-01T00:00:00Z"), true);
        OWNER_JDBC.update("update employee set full_name = ? where id = ?", "\u674e\u5c0f\u660e", acc.employeeBId());
        OWNER_JDBC.update("update employee set full_name = ? where id = ?", "\u0141ukasz \u0110or\u0111evi\u0107 Jos\u00e9", acc.employeeAId());
        paidJanuary();
        Instant t0 = now();
        assertThat(service.processDue(t0, 10)).containsEntry(Outcome.READY, 2).containsEntry(Outcome.FAILED, 1);
        UUID b = acc.employeeBId();
        assertThat(docField("status", b)).isEqualTo("PENDING");
        assertThat(docField("storage_key", b)).isNull();
        assertThat(storedFiles()).isEqualTo(2);                                       // nothing was written for the unprintable name
        assertThat(OWNER_JDBC.queryForObject("select j.last_error_code from document_job j join payslip_document d on d.id = j.subject_id where d.employee_id = ?", String.class, b)).isEqualTo("RENDER");
        assertThat(count("select count(*) from notification n join user_identity u on u.id = n.recipient_user_id where n.event_type = 'PAYSLIP_AVAILABLE' and u.employee_id = ?", b)).isZero();
        // Latin text beyond Latin-1 (the bundled Noto Sans covers it) is issued and prints exactly; only the CJK name fails closed.
        try (PDDocument pdf = Loader.loadPDF(store.read(docField("storage_key", acc.employeeAId())))) {
            assertThat(new PDFTextStripper().getText(pdf)).contains("\u0141ukasz \u0110or\u0111evi\u0107 Jos\u00e9").doesNotContain("?");
        }
        // It stays pending and retryable, and keeps failing closed (never a placeholder) until a font is approved.
        assertThat(service.processDue(latestRetryDue(), 10)).containsOnlyKeys(Outcome.FAILED);
        assertThat(documents("READY")).isEqualTo(2);
        assertThat(documents("PENDING")).isEqualTo(1);
    }

    @Test
    void aGlossaryLabelTheBundledFontCannotPrintBlocksEveryDocument() throws Exception {
        release("PSG-TEST-UNI", Instant.parse("2026-01-01T00:00:00Z"), true);
        paidJanuary();
        assertThat(service.processDue(now(), 10)).containsOnlyKeys(Outcome.FAILED).containsEntry(Outcome.FAILED, 3);
        assertThat(documents("READY")).isZero();
        assertThat(storedFiles()).isZero();
        assertThat(count("select count(*) from document_job where status = 'PENDING' and last_error_code = 'RENDER'")).isEqualTo(3);
        assertThat(count("select count(*) from notification where event_type = 'PAYSLIP_AVAILABLE'")).isZero();
    }

    @Test
    void anExceptionAfterTheLeaseExpiredWithoutReclaimRecordsNothingAndReportsLeaseLost() throws Exception {
        release("PSG-TEST-1", Instant.parse("2026-01-01T00:00:00Z"), true);
        paidJanuary();
        Instant t0 = now();
        Claim worker = service.claim(t0).orElseThrow();
        String[] snapshot = new String[1];
        store.failBeforeOnCall = 1;
        store.hook = () -> {
            OWNER_JDBC.update("update document_job set lease_until = now() - interval '1 second' where id = ?", worker.jobId());
            snapshot[0] = jobField("status || '|' || attempts || '|' || coalesce(lease_token::text, 'null') || '|' || coalesce(lease_until::text, 'null') || '|' "
                    + "|| next_attempt_at::text || '|' || coalesce(last_error_code, 'none')", worker.jobId());
        };
        assertThat(service.attempt(worker, t0)).isEqualTo(Outcome.LEASE_LOST);      // the exception happened, but nothing was recorded
        assertThat(jobField("status || '|' || attempts || '|' || coalesce(lease_token::text, 'null') || '|' || coalesce(lease_until::text, 'null') || '|' "
                + "|| next_attempt_at::text || '|' || coalesce(last_error_code, 'none')", worker.jobId())).isEqualTo(snapshot[0]);
        assertThat(snapshot[0]).contains(worker.leaseToken().toString());
        assertThat(documents("READY")).isZero();
        // The job is simply reclaimable.
        assertThat(service.processDue(now().plusSeconds(1), 10)).containsEntry(Outcome.READY, 3);
    }

    @Test
    void theAdminCanSeeTheGlossaryStatusReadOnlyAndNobodyElseCan() throws Exception {
        JsonNode none = get("/api/payroll/glossary-status", admin, 200);
        assertThat(none.get("released").asBoolean()).isFalse();
        assertThat(none.get("verified").asBoolean()).isFalse();
        get("/api/payroll/glossary-status", officer, 403);
        get("/api/payroll/glossary-status", employee, 403);
        release("PSG-TEST-1", Instant.parse("2026-01-01T00:00:00Z"), true);
        JsonNode ok = get("/api/payroll/glossary-status", admin, 200);
        assertThat(ok.get("released").asBoolean()).isTrue();
        assertThat(ok.get("verified").asBoolean()).isTrue();
        assertThat(ok.get("versionId").asText()).isEqualTo("PSG-TEST-1");
        assertThat(ok.toString()).doesNotContain("reviewer").doesNotContain("checksum").doesNotContain("TEST FIXTURE");
        OWNER_JDBC.update("insert into payslip_glossary_version (version_id, resource_path, resource_checksum, reviewer_identity, reviewed_at, released) "
                + "values ('PSG-TEST-2', 'payslip-glossary/PSG-TEST-2.json', ?, 'TEST FIXTURE (no real reviewer)', '2026-03-01T00:00:00Z', true)", "0".repeat(64));
        JsonNode bad = get("/api/payroll/glossary-status", admin, 200);
        assertThat(bad.get("released").asBoolean()).isTrue();
        assertThat(bad.get("verified").asBoolean()).isFalse();
        assertThat(bad.get("versionId").asText()).isEqualTo("PSG-TEST-2");
    }
}
