package com.portfolio.hrpayroll.payroll.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.FailureCategory;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.ProviderException;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.PayslipExplanationView;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The Mantle client and provider against a loopback HTTP server with synthetic credentials: nothing here calls AWS. */
class MantleExplanationClientTest {
    static final String VALID = BedrockExplanationProviderTest.VALID;
    static final JsonMapper MAPPER = new JsonMapper();

    record Seen(String method, String path, String authorization, String body) {}

    final List<Seen> seen = new CopyOnWriteArrayList<>();
    volatile int status = 200;
    volatile String reply;
    volatile boolean stallAfterHeaders;
    final CountDownLatch release = new CountDownLatch(1);
    HttpServer server;
    BedrockExplanationProvider provider;

    static String completion(String content, String finishReason) {
        return "{\"id\":\"chatcmpl-x\",\"object\":\"chat.completion\",\"choices\":[{\"index\":0,\"finish_reason\":\"" + finishReason
                + "\",\"message\":{\"role\":\"assistant\",\"reasoning\":\"thinking\",\"content\":" + MAPPER.writeValueAsString(content)
                + "}}],\"usage\":{\"total_tokens\":42}}";
    }

    @BeforeEach
    void start() throws Exception {
        reply = completion(VALID, "stop");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            seen.add(new Seen(ex.getRequestMethod(), ex.getRequestURI().getPath(), ex.getRequestHeaders().getFirst("Authorization"),
                    new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            byte[] out = reply.getBytes(StandardCharsets.UTF_8);
            if (stallAfterHeaders) {
                ex.sendResponseHeaders(status, 1000);                                   // promises a body, sends none
                ex.getResponseBody().flush();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                ex.close();
                return;
            }
            ex.sendResponseHeaders(status, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());      // a stalled handler must not block the next request
        server.start();
    }

    @AfterEach
    void stop() {
        release.countDown();
        server.stop(0);
        if (provider != null) provider.shutdown();
    }

    MantleExplanationClient client(int maxResponseBytes) {
        URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
        return new MantleExplanationClient(uri, "eu-west-2", "openai.gpt-oss-20b", Duration.ofSeconds(3), maxResponseBytes,
                StaticCredentialsProvider.create(AwsBasicCredentials.create("AKIDEXAMPLE", "synthetic-secret")));
    }

    PayslipExplanationView explain(int maxResponseBytes) {
        return explain(maxResponseBytes, Duration.ofSeconds(3));
    }

    PayslipExplanationView explain(int maxResponseBytes, Duration timeout) {
        BedrockExplanationProperties p = new BedrockExplanationProperties(true, "eu-west-2", "openai.gpt-oss-20b", timeout,
                maxResponseBytes, 300, 4, "mantle");
        provider = new BedrockExplanationProvider(client(maxResponseBytes), p);
        DefaultListableBeanFactory f = new DefaultListableBeanFactory();
        f.registerSingleton("provider", provider);
        PayrollManagementService management = mock(PayrollManagementService.class);
        when(management.ownPayslip(any(), any())).thenReturn(PayslipExplanationServiceTest.slip());
        return new PayslipExplanationService(management, f.getBeanProvider(ExplanationProvider.class))
                .explain(PayslipExplanationServiceTest.EMP, PayslipExplanationServiceTest.RUN);
    }

    void assertFallback(PayslipExplanationView v) {
        assertThat(v.sample()).isEqualTo(BedrockExplanationProvider.FALLBACK_LABEL);
        assertThat(v.statements()).isNull();
        assertThat(seen).hasSize(1);                                                                    // one attempt: no retries
    }

    @Test
    void anAcceptedResponseIsSignedForMantleAndRenderedByTheServer() throws Exception {
        PayslipExplanationView v = explain(4096);
        assertThat(v.sample()).isEqualTo(BedrockExplanationProvider.ACCEPTED_LABEL);
        assertThat(v.statements()).hasSize(2);
        assertThat(v.statements().get(1).text()).isEqualTo("Net pay for 2026-01: Net pay RM 3482.35.");   // server wording, not the model's
        assertThat(seen).hasSize(1);
        Seen s = seen.get(0);
        assertThat(s.method()).isEqualTo("POST");
        assertThat(s.path()).isEqualTo("/v1/chat/completions");
        assertThat(s.authorization()).startsWith("AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/").contains("/eu-west-2/bedrock-mantle/aws4_request")
                .doesNotContain("synthetic-secret");
        JsonNode body = MAPPER.readTree(s.body());
        assertThat(body.get("model").asString()).isEqualTo("openai.gpt-oss-20b");
        assertThat(body.get("max_completion_tokens").asInt()).isEqualTo(300);
        assertThat(body.get("reasoning_effort").asString()).isEqualTo("low");
        assertThat(body.has("max_tokens")).isFalse();
        assertThat(body.has("temperature")).isFalse();
        assertThat(body.get("stream").asBoolean()).isFalse();
        assertThat(body.get("messages").get(0).get("role").asString()).isEqualTo("system");
        assertThat(body.get("messages").get(1).get("role").asString()).isEqualTo("user");
    }

    @Test
    void invalidModelOutputFallsBackToTheSavedBreakdown() {
        reply = completion("here is your explanation, not JSON", "stop");
        assertFallback(explain(4096));
    }

    @Test
    void aTruncatedReplyFallsBackEvenIfItsContentLooksValid() {
        reply = completion(VALID, "length");
        assertFallback(explain(4096));
    }

    @Test
    void aProviderFailureFallsBackAndIsClassifiedWithoutTheBody() {
        status = 500;
        reply = "{\"error\":\"secret-looking-text\"}";
        assertFallback(explain(4096));
        assertThatThrownBy(() -> client(4096).complete("s", "u", 300)).isInstanceOfSatisfying(ProviderException.class, e -> {
            assertThat(e.category()).isEqualTo(FailureCategory.SERVICE_ERROR);
            assertThat(e.detail().httpStatus()).isEqualTo(500);
            assertThat(e.getMessage()).doesNotContain("secret-looking-text");
        });
    }

    @Test
    void refusedAndThrottledStatusesAreClassified() {
        status = 403;
        assertThatThrownBy(() -> client(4096).complete("s", "u", 300)).isInstanceOfSatisfying(ProviderException.class,
                e -> assertThat(e.category()).isEqualTo(FailureCategory.CREDENTIALS_OR_PERMISSION));
        status = 429;
        assertThatThrownBy(() -> client(4096).complete("s", "u", 300)).isInstanceOfSatisfying(ProviderException.class,
                e -> assertThat(e.category()).isEqualTo(FailureCategory.THROTTLING));
    }

    @Test
    void anOversizedResponseBodyIsRefused() {
        reply = completion("x".repeat(60_000), "stop");
        assertFallback(explain(256));
    }

    @Test
    void aBodyThatStallsAfterTheHeadersTimesOutFallsBackAndFreesTheSlot() throws Exception {
        stallAfterHeaders = true;
        long start = System.nanoTime();
        PayslipExplanationView v = explain(4096, Duration.ofMillis(600));
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
        assertFallback(v);
        for (int i = 0; i < 100 && provider.availableSlots() < 4; i++) Thread.sleep(50);              // the worker itself must give the slot back
        assertThat(provider.availableSlots()).isEqualTo(4);
    }

    @Test
    void a429WhoseBodyStallsIsClassifiedAtItsHeadersFallsBackAndFreesTheSlot() throws Exception {
        stallAfterHeaders = true;
        status = 429;
        long start = System.nanoTime();
        assertThatThrownBy(() -> client(4096).complete("s", "u", 300)).isInstanceOfSatisfying(ProviderException.class, e -> {
            assertThat(e.category()).isEqualTo(FailureCategory.THROTTLING);                           // not TIMEOUT: the headers were enough
            assertThat(e.detail().httpStatus()).isEqualTo(429);
        });
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));   // well inside the 3 s client deadline
        seen.clear();
        PayslipExplanationView v = explain(4096, Duration.ofSeconds(3));
        assertFallback(v);
        for (int i = 0; i < 100 && provider.availableSlots() < 4; i++) Thread.sleep(50);
        assertThat(provider.availableSlots()).isEqualTo(4);
    }
}
