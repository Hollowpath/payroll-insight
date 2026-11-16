package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;

/** Shared helpers for the payroll Step 1 integration tests (settings, policy and employee declarations). */
abstract class PayrollTestBase extends IntegrationTestBase {
    Accounts acc;
    String admin, officer, empA, empB;

    @BeforeEach
    void setUpAccounts() throws Exception {
        acc = seedAccounts();
        admin = bearer(login(acc.adminEmail(), acc.adminPassword()));
        officer = bearer(login(acc.officerEmail(), acc.officerPassword()));
        empA = bearer(login(acc.employeeAEmail(), acc.employeeAPassword()));
        empB = bearer(login(acc.employeeBEmail(), acc.employeeBPassword()));
    }

    @AfterEach
    void unblockAudit() {
        OWNER_JDBC.execute("ALTER TABLE audit_event DROP CONSTRAINT IF EXISTS ck_test_block");
    }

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

    String rawBody(MockHttpServletRequestBuilder b, String token, Object body) throws Exception {
        if (token != null) b.header("Authorization", token);
        if (body != null) b.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        return mvc.perform(b).andReturn().getResponse().getContentAsString();
    }

    long count(String sql, Object... args) {
        return OWNER_JDBC.queryForObject(sql, Long.class, args);
    }

    long auditCount(String action) {
        return count("SELECT count(*) FROM audit_event WHERE action = ?", action);
    }

    void blockAudit(String... actions) {
        OWNER_JDBC.execute("ALTER TABLE audit_event ADD CONSTRAINT ck_test_block CHECK (action NOT IN ('"
                + String.join("','", actions) + "')) NOT VALID");
    }

    JsonNode auditSummary(String action) throws Exception {
        String text = OWNER_JDBC.queryForObject("SELECT summary::text FROM audit_event WHERE action = ?",
                String.class, action);
        return json.readTree(text);
    }

    /** Runs {@code n} calls at the same instant and returns their results. */
    List<Integer> parallel(int n, java.util.function.IntFunction<Callable<Integer>> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                Callable<Integer> work = task.apply(i);
                futures.add(pool.submit(() -> {
                    go.await();
                    return work.call();
                }));
            }
            go.countDown();
            List<Integer> results = new ArrayList<>();
            for (Future<Integer> f : futures) {
                results.add(f.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
