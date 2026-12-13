package com.portfolio.hrpayroll.payroll.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.portfolio.hrpayroll.common.ApiExceptions.NotFoundException;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.ProviderException;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.PayslipExplanationView;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import java.io.IOException;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.FailureCategory;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.FailureDetail;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.http.SdkHttpResponse;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.bedrockruntime.model.AccessDeniedException;
import software.amazon.awssdk.services.bedrockruntime.model.BedrockRuntimeException;
import software.amazon.awssdk.services.bedrockruntime.model.ModelTimeoutException;
import software.amazon.awssdk.services.bedrockruntime.model.ServiceQuotaExceededException;
import software.amazon.awssdk.services.bedrockruntime.model.ThrottlingException;
import software.amazon.awssdk.services.bedrockruntime.model.ValidationException;
import software.amazon.awssdk.http.ExecutableHttpRequest;
import software.amazon.awssdk.http.HttpExecuteRequest;
import software.amazon.awssdk.http.HttpExecuteResponse;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.services.bedrockruntime.model.StopReason;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ConversationRole;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseOutput;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseRequest;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseResponse;
import software.amazon.awssdk.services.bedrockruntime.model.Message;

/** The Bedrock provider with a fake Bedrock client: nothing here calls AWS. Covers success, timeout, malformed and oversized output, errors, labels, logging and default-off. */
class BedrockExplanationProviderTest {
    static final String VALID = "{\"choices\":[{\"type\":\"GROSS_PAY_COMPOSITION\",\"evidenceIds\":[\"total.gross\",\"earn.basicPayable\"]},"
            + "{\"type\":\"NET_PAY_SUMMARY\",\"evidenceIds\":[\"total.net\"]}]}";
    static final String SAMPLE = "Sample explanation — no AI model called.";

    /** An in-process stand-in for Bedrock: a canned reply, an optional delay or failure, and a record of what was sent. */
    static class FakeBedrock implements BedrockExplanationClient {
        final AtomicInteger calls = new AtomicInteger();
        volatile String reply = VALID;
        volatile long delayMillis;
        volatile RuntimeException failure;
        volatile ProviderException providerFailure;
        volatile CountDownLatch hold;
        volatile String lastSystem, lastUser;
        volatile int lastMaxTokens;

        @Override
        public String complete(String system, String user, int maxOutputTokens) throws ProviderException {
            calls.incrementAndGet();
            lastSystem = system;
            lastUser = user;
            lastMaxTokens = maxOutputTokens;
            try {
                if (hold != null) hold.await(5, TimeUnit.SECONDS);
                if (delayMillis > 0) Thread.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ProviderException("interrupted");
            }
            if (providerFailure != null) throw providerFailure;
            if (failure != null) throw failure;
            return reply;
        }
    }

    final FakeBedrock bedrock = new FakeBedrock();
    final PayrollManagementService management = mock(PayrollManagementService.class);
    BedrockExplanationProvider provider;
    /** Log capture that worker threads may append to while the test thread reads: iteration is always over a stable snapshot. */
    static final class ThreadSafeLogs extends ListAppender<ILoggingEvent> {
        ThreadSafeLogs() { list = new java.util.concurrent.CopyOnWriteArrayList<>(); }
    }

    final ListAppender<ILoggingEvent> logs = new ThreadSafeLogs();
    /** Every worker thread the providers built by {@link #service} have started, so a case can wait for them to end. */
    final List<Thread> workers = new java.util.concurrent.CopyOnWriteArrayList<>();
    final List<BedrockExplanationProvider> providers = new java.util.concurrent.CopyOnWriteArrayList<>();
    final Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);

    static BedrockExplanationProperties props(long timeoutMillis, int maxBytes, int concurrent) {
        return new BedrockExplanationProperties(true, "region-x", "model-x", Duration.ofMillis(timeoutMillis), maxBytes, 300, concurrent, "converse");
    }

    SyncExplainer service(BedrockExplanationProperties p) {
        provider = new BedrockExplanationProvider(bedrock, p, java.util.concurrent.Executors.newCachedThreadPool(r -> {      // as production, but recorded
            Thread t = new Thread(r, "explanation-bedrock");
            t.setDaemon(true);
            workers.add(t);
            return t;
        }));
        providers.add(provider);
        DefaultListableBeanFactory f = new DefaultListableBeanFactory();
        f.registerSingleton("provider", provider);
        when(management.ownPayslip(any(), any())).thenReturn(PayslipExplanationServiceTest.slip());
        return new SyncExplainer(management, f.getBeanProvider(ExplanationProvider.class));
    }

    SyncExplainer noProvider() {
        when(management.ownPayslip(any(), any())).thenReturn(PayslipExplanationServiceTest.slip());
        return new SyncExplainer(management, new DefaultListableBeanFactory().getBeanProvider(ExplanationProvider.class));
    }

    PayslipExplanationView explain(SyncExplainer s) {
        return s.explain(PayslipExplanationServiceTest.EMP, PayslipExplanationServiceTest.RUN);
    }

    @BeforeEach
    void captureLogs() {
        logs.start();
        root.addAppender(logs);
        root.setLevel(Level.DEBUG);
    }

    @AfterEach
    void cleanUp() {
        root.detachAppender(logs);
        if (provider != null) provider.shutdown();
    }

    PayslipExplanationView saved() {
        return explain(noProvider());
    }

    void assertFallback(PayslipExplanationView v) {
        assertThat(v.sample()).isEqualTo(BedrockExplanationProvider.FALLBACK_LABEL).doesNotContain("no AI model called");
        assertThat(v.statements()).isNull();                                                              // no partial provider output
        assertThat(PayslipExplanationServiceTest.withLabel(v, SAMPLE)).isEqualTo(saved());                // exactly the saved breakdown otherwise
    }

    // ---- success

    @Test
    void aValidChoiceIsRenderedByTheServerAndLabelledAsAiAssisted() {
        SyncExplainer s = service(props(2000, 4096, 4));
        PayslipExplanationView v = explain(s);
        assertThat(bedrock.calls).hasValue(1);
        assertThat(v.sample()).isEqualTo(BedrockExplanationProvider.ACCEPTED_LABEL).contains("Amazon Bedrock").doesNotContain("no AI model called");
        assertThat(v.statements()).hasSize(2);
        assertThat(v.statements().get(0).text()).isEqualTo("Gross pay for 2026-01: Basic pay payable RM 4000.00; Gross pay RM 4000.00.");   // server wording and amounts
        assertThat(v.statements().get(1).text()).isEqualTo("Net pay for 2026-01: Net pay RM 3482.35.");
        assertThat(v.statements().stream().flatMap(x -> x.evidence().stream())).allMatch(e -> e.link().equals("/payslips?payslip=" + PayslipExplanationServiceTest.RUN));
        assertThat(v.netPay()).isEqualTo("3482.35");
    }

    @Test
    void theRequestCarriesOnlyTheMinimalProjectionAndIsBounded() {
        explain(service(props(2000, 4096, 4)));
        String sent = bedrock.lastSystem + bedrock.lastUser;
        assertThat(bedrock.lastUser).contains("2026-01").contains("earn.basicPayable").contains("3482.35").contains("NET_PAY_SUMMARY");
        for (String forbidden : List.of("Synthetic Person Name", "EMP-7777", "4321", PayslipExplanationServiceTest.RUN.toString(), PayslipExplanationServiceTest.EMP.toString(),
                "Employer Sdn Bhd", "employerContributions", "520.00")) {
            assertThat(sent).as("request must not contain " + forbidden).doesNotContain(forbidden);
        }
        assertThat(bedrock.lastMaxTokens).isEqualTo(300);
        assertThat(bedrock.lastSystem).contains("Reply with JSON only");
    }

    @Test
    void theServerStillRejectsChoicesTheModelMadeUp() {
        for (String reply : List.of(
                "{\"choices\":[{\"type\":\"NET_PAY_SUMMARY\",\"evidenceIds\":[\"total.net\",\"total.bonus\"]}]}",       // unknown evidence id
                "{\"choices\":[{\"type\":\"NET_PAY_SUMMARY\",\"evidenceIds\":[\"total.gross\"]}]}",                      // headline missing
                "{\"choices\":[{\"type\":\"WHY_IT_CHANGED\",\"evidenceIds\":[\"total.net\"]}]}")) {                      // unsupported claim
            bedrock.reply = reply;
            assertFallback(explain(service(props(2000, 4096, 4))));
        }
    }

    // ---- timeout, service error, malformed and oversized output

    @Test
    void aSlowModelTimesOutAtTheDeadlineAndTheSavedBreakdownIsUsed() {
        bedrock.delayMillis = 3000;
        SyncExplainer s = service(props(200, 4096, 4));
        long start = System.nanoTime();
        PayslipExplanationView v = explain(s);
        long millis = (System.nanoTime() - start) / 1_000_000;
        assertThat(millis).isLessThan(1500);                                                              // the deadline held although the client was still sleeping
        assertFallback(v);
        assertThat(bedrock.calls).hasValue(1);
    }

    @Test
    void serviceErrorsOfEveryKindFallBack() {
        bedrock.failure = new IllegalStateException("SECRET-EXC-MARKER");
        assertFallback(explain(service(props(2000, 4096, 4))));
        bedrock.failure = null;
        bedrock.providerFailure = new ProviderException("Bedrock service error");
        assertFallback(explain(service(props(2000, 4096, 4))));
    }

    @Test
    void malformedOrOversizedReplyShapesAllFallBack() {
        String big = "{\"choices\":[{\"type\":\"NET_PAY_SUMMARY\",\"evidenceIds\":[\"total.net\"]}],\"pad\":\"" + "x".repeat(5000) + "\"}";
        String one = "{\"type\":\"NET_PAY_SUMMARY\",\"evidenceIds\":[\"total.net\"]}";
        for (String reply : List.of(
                "not json at all", "", "   ", "```json\n" + VALID + "\n```", "Sure! " + VALID, VALID + " trailing words",
                "{}", "[]", "{\"choices\":{}}", "{\"choices\":[]}", "{\"choices\":null}",
                "{\"choices\":[" + one + "],\"explanation\":\"model wrote its own text\"}",                                      // extra key
                "{\"choices\":[{\"type\":\"NET_PAY_SUMMARY\",\"evidenceIds\":[\"total.net\"],\"text\":\"RM 999999\"}]}",        // extra key in a choice
                "{\"choices\":[{\"type\":7,\"evidenceIds\":[\"total.net\"]}]}", "{\"choices\":[{\"type\":\"NET_PAY_SUMMARY\",\"evidenceIds\":\"total.net\"}]}",
                "{\"choices\":[{\"type\":\"NET_PAY_SUMMARY\",\"evidenceIds\":[1]}]}", "{\"choices\":[{\"type\":\"NET_PAY_SUMMARY\",\"evidenceIds\":[]}]}",
                "{\"choices\":[{\"type\":\"NET_PAY_SUMMARY\"}]}",
                "{\"choices\":[{\"type\":\"NET_PAY_SUMMARY\",\"evidenceIds\":[\"" + "a".repeat(65) + "\"]}]}",
                "{\"choices\":[" + one + "," + one + "," + one + "," + one + "]}",                                              // too many choices
                big)) {                                                                                      // last: valid JSON shape plus padding, over the size cap
            bedrock.reply = reply;
            assertFallback(explain(service(props(2000, 1024, 4))));
        }
    }

    @Test
    void aReplyOverTheSizeCapIsDiscardedEvenWhenItsShapeIsValid() {
        bedrock.reply = VALID + " ".repeat(2000);                                                         // valid JSON, only too large
        assertFallback(explain(service(props(2000, 1024, 4))));
        PayslipExplanationView control = explain(service(props(2000, 4096, 4)));                          // the same reply under a larger cap is accepted
        assertThat(control.statements()).hasSize(2);
        assertThat(control.sample()).isEqualTo(BedrockExplanationProvider.ACCEPTED_LABEL);
    }

    @Test
    void whenTheProviderIsBusyTheSavedBreakdownIsUsedImmediately() throws Exception {
        bedrock.hold = new CountDownLatch(1);
        SyncExplainer s = service(props(4000, 4096, 1));
        Thread first = new Thread(() -> explain(s));
        first.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (bedrock.calls.get() == 0 && System.nanoTime() < deadline) Thread.sleep(10);
        long start = System.nanoTime();
        assertFallback(explain(s));                                                                       // the only slot is in use
        assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(1000);
        assertThat(bedrock.calls).hasValue(1);                                                            // the second request never reached the client
        bedrock.hold.countDown();
        first.join(5000);
    }

    // ---- labels in all three cases

    @Test
    void theLabelIsTruthfulInSampleAcceptedAndFallbackMode() {
        assertThat(explain(noProvider()).sample()).isEqualTo(SAMPLE);                                       // no provider: nothing was asked
        SyncExplainer s = service(props(2000, 4096, 4));
        assertThat(explain(s).sample()).isEqualTo(BedrockExplanationProvider.ACCEPTED_LABEL);               // accepted Bedrock output
        bedrock.reply = "garbage";
        assertThat(explain(s).sample()).isEqualTo(BedrockExplanationProvider.FALLBACK_LABEL);               // fallback after an attempt
        assertThat(BedrockExplanationProvider.ACCEPTED_LABEL).isNotEqualTo(SAMPLE).isNotEqualTo(BedrockExplanationProvider.FALLBACK_LABEL);
    }

    // ---- authorization still comes first

    @Test
    void anUnauthorizedPayslipNeverReachesBedrock() {
        SyncExplainer s = service(props(2000, 4096, 4));
        when(management.ownPayslip(any(), any())).thenThrow(new NotFoundException("This payslip is not available."));
        assertThatThrownBy(() -> explain(s)).isInstanceOf(NotFoundException.class);
        assertThat(bedrock.calls).hasValue(0);
    }

    // ---- no request or response bodies in logs

    @Test
    void noRequestOrResponseTextEverReachesTheLogs() throws Exception {
        bedrock.reply = "SECRET-REPLY-MARKER {not json}";
        explain(service(props(2000, 4096, 4)));
        bedrock.reply = VALID.replace("total.net", "SECRET-ID-MARKER");
        explain(service(props(2000, 4096, 4)));
        bedrock.failure = new IllegalStateException("SECRET-EXC-MARKER 3482.35 Synthetic Person Name");
        explain(service(props(2000, 4096, 4)));
        bedrock.failure = null;
        bedrock.delayMillis = 2000;
        explain(service(props(100, 4096, 4)));                                                            // a timeout too
        quiesceWorkers();                                                                                 // its worker may still be logging
        assertThat(logs.list).isNotEmpty();                                                               // the fallbacks were logged (as fixed text)...
        for (ILoggingEvent e : logs.list) {
            String all = e.getFormattedMessage() + " " + e.getThrowableProxy();
            assertThat(all).doesNotContain("SECRET").doesNotContain("3482.35").doesNotContain("4000.00").doesNotContain("evidenceIds")
                    .doesNotContain("Synthetic Person Name").doesNotContain("choices").doesNotContain("EMP-7777");
        }
    }

    // ---- the production client, with a mocked SDK client: no AWS call

    @Test
    void theSdkClientSendsOneBoundedConverseRequestAndReturnsOnlyTheReplyText() throws Exception {
        BedrockRuntimeClient sdk = mock(BedrockRuntimeClient.class);
        when(sdk.converse(any(ConverseRequest.class))).thenReturn(response(StopReason.END_TURN, ContentBlock.fromText("the reply")));
        String reply = new AwsSdkBedrockExplanationClient(sdk, "model-x").complete("sys", "usr", 123);
        assertThat(reply).isEqualTo("the reply");
        var captor = org.mockito.ArgumentCaptor.forClass(ConverseRequest.class);
        org.mockito.Mockito.verify(sdk).converse(captor.capture());
        ConverseRequest sent = captor.getValue();
        assertThat(sent.modelId()).isEqualTo("model-x");
        assertThat(sent.inferenceConfig().maxTokens()).isEqualTo(123);
        assertThat(sent.inferenceConfig().temperature()).isEqualTo(0f);
        assertThat(sent.system().get(0).text()).isEqualTo("sys");
        assertThat(sent.messages()).hasSize(1);
        assertThat(sent.messages().get(0).content().get(0).text()).isEqualTo("usr");
    }

    @Test
    void anSdkFailureBecomesAFixedMessageWithNoServiceText() {
        BedrockRuntimeClient sdk = mock(BedrockRuntimeClient.class);
        when(sdk.converse(any(ConverseRequest.class))).thenThrow(SdkClientException.create("SECRET-SDK-MESSAGE with request text"));
        assertThatThrownBy(() -> new AwsSdkBedrockExplanationClient(sdk, "model-x").complete("sys", "usr", 100))
                .isInstanceOf(ProviderException.class).hasMessage("Bedrock service error").hasNoCause();
        when(sdk.converse(any(ConverseRequest.class))).thenReturn(ConverseResponse.builder().build());
        assertThatThrownBy(() -> new AwsSdkBedrockExplanationClient(sdk, "model-x").complete("sys", "usr", 100)).isInstanceOf(ProviderException.class);
    }

    // ---- the SDK client: one attempt, and only a normal single-text reply

    static ConverseResponse response(StopReason stop, ContentBlock... blocks) {
        var b = ConverseResponse.builder().output(ConverseOutput.builder()
                .message(Message.builder().role(ConversationRole.ASSISTANT).content(blocks).build()).build());
        return (stop == null ? b : b.stopReason(stop)).build();
    }

    /** A transport that always fails with a retryable I/O error and counts how many times the SDK tried it. Nothing leaves the process. */
    static class FailingTransport implements SdkHttpClient {
        final AtomicInteger attempts = new AtomicInteger();

        @Override
        public ExecutableHttpRequest prepareRequest(HttpExecuteRequest request) {
            return new ExecutableHttpRequest() {
                @Override
                public HttpExecuteResponse call() throws IOException {
                    attempts.incrementAndGet();
                    throw new IOException("SECRET-TRANSPORT-MESSAGE connection reset");
                }

                @Override
                public void abort() {}
            };
        }

        @Override
        public void close() {}

        @Override
        public String clientName() {
            return "failing-test-transport";
        }
    }

    static final StaticCredentialsProvider TEST_CREDENTIALS = StaticCredentialsProvider.create(AwsBasicCredentials.create("AKIDTESTONLY0000", "synthetic-test-secret-not-real"));

    @Test
    void aRetryableTransportFailureIsAttemptedExactlyOnce() {
        FailingTransport transport = new FailingTransport();
        BedrockRuntimeClient sdk = AwsSdkBedrockExplanationClient.build("us-east-1", Duration.ofSeconds(5), transport, TEST_CREDENTIALS);
        assertThatThrownBy(() -> new AwsSdkBedrockExplanationClient(sdk, "model-x").complete("sys", "usr", 100))
                .isInstanceOf(ProviderException.class).hasMessage("Bedrock service error").hasNoCause();
        assertThat(transport.attempts).hasValue(1);                                                        // the SDK did not retry
        sdk.close();

        // Control: the same failure through an SDK client left on its default retry behaviour is attempted more than once,
        // so the single attempt above is the setting at work, not a property of the fake.
        FailingTransport control = new FailingTransport();
        BedrockRuntimeClient defaults = BedrockRuntimeClient.builder().region(software.amazon.awssdk.regions.Region.US_EAST_1)
                .httpClient(control).credentialsProvider(TEST_CREDENTIALS).build();
        assertThatThrownBy(() -> new AwsSdkBedrockExplanationClient(defaults, "model-x").complete("sys", "usr", 100)).isInstanceOf(ProviderException.class);
        assertThat(control.attempts.get()).isGreaterThan(1);
        defaults.close();
    }

    @Test
    void onlyANormalEndOfTurnWithExactlyOneTextBlockIsAccepted() throws Exception {
        BedrockRuntimeClient sdk = mock(BedrockRuntimeClient.class);
        AwsSdkBedrockExplanationClient client = new AwsSdkBedrockExplanationClient(sdk, "model-x");
        ContentBlock text = ContentBlock.fromText(VALID), other = ContentBlock.fromText("second block");
        when(sdk.converse(any(ConverseRequest.class))).thenReturn(response(StopReason.END_TURN, text));
        assertThat(client.complete("s", "u", 100)).isEqualTo(VALID);                                       // the one accepted shape

        List<ConverseResponse> refused = List.of(
                response(StopReason.END_TURN, text, other),                                                // extra content: never trimmed to the first block
                response(StopReason.END_TURN, other, text),
                response(StopReason.END_TURN),                                                             // no content
                response(StopReason.END_TURN, ContentBlock.builder().build()),                             // a block that is not text
                response(StopReason.MAX_TOKENS, text),                                                     // incomplete: cut off at the token cap
                response(StopReason.CONTENT_FILTERED, text),
                response(StopReason.GUARDRAIL_INTERVENED, text),
                response(StopReason.TOOL_USE, text),
                response(StopReason.STOP_SEQUENCE, text),
                response(null, text),                                                                      // no stop reason at all
                ConverseResponse.builder().stopReason(StopReason.END_TURN).build(),                        // no output
                ConverseResponse.builder().build());
        for (ConverseResponse bad : refused) {
            when(sdk.converse(any(ConverseRequest.class))).thenReturn(bad);
            assertThatThrownBy(() -> client.complete("s", "u", 100)).isInstanceOf(ProviderException.class);
        }
        // Through the whole provider: a refused reply is the saved breakdown, never the first block's text.
        when(sdk.converse(any(ConverseRequest.class))).thenReturn(response(StopReason.END_TURN, text, other));
        BedrockExplanationClient viaSdk = client;
        BedrockExplanationProvider p = new BedrockExplanationProvider(viaSdk, props(2000, 4096, 4));
        provider = p;
        DefaultListableBeanFactory f = new DefaultListableBeanFactory();
        f.registerSingleton("provider", p);
        when(management.ownPayslip(any(), any())).thenReturn(PayslipExplanationServiceTest.slip());
        assertFallback(explain(new SyncExplainer(management, f.getBeanProvider(ExplanationProvider.class))));
    }

    @Test
    void theRealSynchronousSdkClientCanBeConstructedAndClosedOffline() {
        // Uses the production constructor with the resolved dependencies (default HTTP client from the classpath, default credential chain,
        // which is resolved lazily, so nothing is looked up and nothing leaves the process).
        AwsSdkBedrockExplanationClient client = new AwsSdkBedrockExplanationClient("us-east-1", "model-x", Duration.ofSeconds(2));
        org.assertj.core.api.Assertions.assertThatCode(client::close).doesNotThrowAnyException();
    }

    // ---- slot release on cancellation

    /** Holds the next task unstarted (as a saturated pool would), then runs later ones on real threads. */
    static class HeldExecutor extends AbstractExecutorService {
        final List<Runnable> held = new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile boolean holdNext;

        @Override
        public void execute(Runnable r) {
            if (holdNext) {
                holdNext = false;
                held.add(r);
                return;
            }
            Thread t = new Thread(r, "held-executor-test");
            t.setDaemon(true);
            t.start();
        }

        @Override
        public void shutdown() {}

        @Override
        public List<Runnable> shutdownNow() {
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return false;
        }

        @Override
        public boolean isTerminated() {
            return false;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }
    }

    static ExplanationProvider.Input input() {
        return new ExplanationProvider.Input("2026-01", Set.of("NET_PAY_SUMMARY"), List.of(new ExplanationProvider.Evidence("total.net", "netPay", "3482.35")));
    }

    @Test
    void aCallCancelledBeforeAnyWorkerStartsItReleasesItsSlotOnceAndNeverRunsTheClient() throws Exception {
        HeldExecutor pool = new HeldExecutor();
        pool.holdNext = true;
        provider = new BedrockExplanationProvider(bedrock, props(100, 4096, 1), pool);
        assertThat(provider.availableSlots()).isEqualTo(1);
        assertThatThrownBy(() -> provider.suggest(input())).isInstanceOf(ProviderException.class).hasMessage("provider timed out");
        assertThat(pool.held).hasSize(1);                                                                   // it really never started
        assertThat(provider.availableSlots()).isEqualTo(1);                                                 // the slot came back at cancellation
        pool.held.forEach(Runnable::run);                                                                   // the pool finally reaches the dead task
        assertThat(bedrock.calls).hasValue(0);                                                              // it does nothing...
        assertThat(provider.availableSlots()).isEqualTo(1);                                                 // ...and does not release a second time
        assertThat(provider.suggest(input()).choices()).isNotEmpty();                                       // the provider is fully usable again
        assertThat(bedrock.calls).hasValue(1);
        assertThat(provider.availableSlots()).isEqualTo(1);
    }

    @Test
    void aCancelledCallThatIsStillRunningKeepsItsSlotUntilTheClientActuallyExits() throws Exception {
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicBoolean exited = new AtomicBoolean();
        BedrockExplanationClient stubborn = (system, user, max) -> {                                        // a client that ignores interruption
            started.countDown();
            while (true) {
                try {
                    release.await();
                    break;
                } catch (InterruptedException ignored) {
                    // keeps going: cancellation cannot stop it
                }
            }
            exited.set(true);
            return VALID;
        };
        provider = new BedrockExplanationProvider(stubborn, props(100, 4096, 1));
        assertThatThrownBy(() -> provider.suggest(input())).isInstanceOf(ProviderException.class).hasMessage("provider timed out");
        assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(exited).isFalse();
        assertThat(provider.availableSlots()).isZero();                                                     // still occupied: the client has not exited
        long t0 = System.nanoTime();
        assertThatThrownBy(() -> provider.suggest(input())).isInstanceOf(ProviderException.class).hasMessage("provider busy");
        assertThat((System.nanoTime() - t0) / 1_000_000).isLessThan(1000);
        release.countDown();                                                                                // now the client returns
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (provider.availableSlots() == 0 && System.nanoTime() < deadline) Thread.sleep(10);
        assertThat(exited).isTrue();
        assertThat(provider.availableSlots()).isEqualTo(1);                                                 // released once, after the exit
    }

    // ---- failure categories: fixed, type-derived, and the only thing that crosses the worker boundary and reaches the log

    static final String MARK = "SECRET-SDK-MARKER 3482.35 Synthetic Person Name EMP-7777 AKIDTESTONLY0000";

    static BedrockRuntimeException status(int code) {
        return (BedrockRuntimeException) BedrockRuntimeException.builder().message(MARK).statusCode(code).build();
    }

    @Test
    void theSdkAdapterDerivesACategoryFromTheExceptionTypeOrStatusNeverTheMessage() {
        java.util.LinkedHashMap<RuntimeException, FailureCategory> cases = new java.util.LinkedHashMap<>();
        cases.put(AccessDeniedException.builder().message(MARK).build(), FailureCategory.CREDENTIALS_OR_PERMISSION);
        cases.put(status(403), FailureCategory.CREDENTIALS_OR_PERMISSION);
        cases.put(status(401), FailureCategory.CREDENTIALS_OR_PERMISSION);
        cases.put(ThrottlingException.builder().message(MARK).build(), FailureCategory.THROTTLING);
        cases.put(ServiceQuotaExceededException.builder().message(MARK).build(), FailureCategory.THROTTLING);
        cases.put(status(429), FailureCategory.THROTTLING);
        cases.put(ModelTimeoutException.builder().message(MARK).build(), FailureCategory.TIMEOUT);
        cases.put(ApiCallTimeoutException.create(1000L), FailureCategory.TIMEOUT);
        cases.put(SdkClientException.builder().message(MARK).cause(new java.net.SocketTimeoutException(MARK)).build(), FailureCategory.TIMEOUT);
        cases.put(status(504), FailureCategory.TIMEOUT);
        cases.put(status(500), FailureCategory.SERVICE_ERROR);
        cases.put(status(503), FailureCategory.SERVICE_ERROR);
        cases.put(ValidationException.builder().message(MARK).build(), FailureCategory.SERVICE_ERROR);
        cases.put(SdkClientException.create(MARK), FailureCategory.SERVICE_ERROR);
        cases.put(new IllegalStateException(MARK), FailureCategory.SERVICE_ERROR);              // an unknown failure inside the SDK call
        BedrockRuntimeClient sdk = mock(BedrockRuntimeClient.class);
        AwsSdkBedrockExplanationClient client = new AwsSdkBedrockExplanationClient(sdk, "model-x");
        cases.forEach((thrown, expected) -> {
            when(sdk.converse(any(ConverseRequest.class))).thenThrow(thrown);
            assertThatThrownBy(() -> client.complete("s", "u", 100)).as(thrown.getClass().getSimpleName())
                    .isInstanceOfSatisfying(ProviderException.class, e -> assertThat(e.category()).isEqualTo(expected))
                    .hasNoCause().hasMessage(expected.message()).message().doesNotContain("SECRET");
        });
    }

    @Test
    void incompleteResponsesGetTheirOwnCategory() {
        BedrockRuntimeClient sdk = mock(BedrockRuntimeClient.class);
        AwsSdkBedrockExplanationClient client = new AwsSdkBedrockExplanationClient(sdk, "model-x");
        ContentBlock text = ContentBlock.fromText(VALID);
        for (ConverseResponse bad : List.of(response(StopReason.MAX_TOKENS, text), response(StopReason.END_TURN, text, text),
                response(StopReason.END_TURN), response(StopReason.CONTENT_FILTERED, text), ConverseResponse.builder().build())) {
            when(sdk.converse(any(ConverseRequest.class))).thenReturn(bad);
            assertThatThrownBy(() -> client.complete("s", "u", 100))
                    .isInstanceOfSatisfying(ProviderException.class, e -> assertThat(e.category()).isEqualTo(FailureCategory.INCOMPLETE_RESPONSE));
        }
    }

    @Test
    void everyCategorySurvivesTheWorkerBoundaryWithFixedTextAndNoCause() {
        for (FailureCategory c : FailureCategory.values()) {
            bedrock.providerFailure = new ProviderException(c);
            bedrock.failure = null;
            BedrockExplanationProvider p = new BedrockExplanationProvider(bedrock, props(2000, 4096, 4));
            assertThatThrownBy(() -> p.suggest(input())).isInstanceOfSatisfying(ProviderException.class, e -> assertThat(e.category()).isEqualTo(c))
                    .hasNoCause().hasMessage(c.message());
            p.shutdown();
        }
        // A client that throws a raw SDK exception on the worker thread is classified by type, and its message is dropped.
        bedrock.providerFailure = null;
        bedrock.failure = ThrottlingException.builder().message(MARK).build();
        provider = new BedrockExplanationProvider(bedrock, props(2000, 4096, 4));
        assertThatThrownBy(() -> provider.suggest(input())).isInstanceOfSatisfying(ProviderException.class, e -> assertThat(e.category()).isEqualTo(FailureCategory.THROTTLING))
                .hasNoCause().message().doesNotContain("SECRET");
        bedrock.failure = new IllegalStateException(MARK);
        assertThatThrownBy(() -> provider.suggest(input())).isInstanceOfSatisfying(ProviderException.class, e -> assertThat(e.category()).isEqualTo(FailureCategory.SERVICE_ERROR));
        // The provider's own failures: timeout at the deadline, invalid JSON and an oversized reply.
        bedrock.failure = null;
        bedrock.delayMillis = 2000;
        BedrockExplanationProvider slow = new BedrockExplanationProvider(bedrock, props(100, 4096, 4));
        assertThatThrownBy(() -> slow.suggest(input())).isInstanceOfSatisfying(ProviderException.class, e -> assertThat(e.category()).isEqualTo(FailureCategory.TIMEOUT));
        slow.shutdown();
        bedrock.delayMillis = 0;
        for (String reply : List.of("not json", "{\"choices\":[]}", "[]")) {
            bedrock.reply = reply;
            assertThatThrownBy(() -> provider.suggest(input())).isInstanceOfSatisfying(ProviderException.class, e -> assertThat(e.category()).isEqualTo(FailureCategory.INVALID_JSON));
        }
        bedrock.reply = "";
        assertThatThrownBy(() -> provider.suggest(input())).isInstanceOfSatisfying(ProviderException.class, e -> assertThat(e.category()).isEqualTo(FailureCategory.INCOMPLETE_RESPONSE));
        bedrock.reply = VALID + " ".repeat(5000);
        assertThatThrownBy(() -> provider.suggest(input())).isInstanceOfSatisfying(ProviderException.class, e -> assertThat(e.category()).isEqualTo(FailureCategory.INCOMPLETE_RESPONSE));
    }

    /**
     * Ends every worker a case started (a timed-out call is still sleeping in one) and waits until none can append another event, so the
     * log can be read as a stable snapshot and nothing late can be lost or land in the next case.
     */
    void quiesceWorkers() throws InterruptedException {
        for (BedrockExplanationProvider p : providers) p.shutdown();
        providers.clear();
        for (Thread t : workers) {
            t.join(10_000);
            assertThat(t.isAlive()).as("worker thread ended").isFalse();
        }
        workers.clear();
    }

    /** The one service log line per fallback, as the formatted text. */
    List<String> fallbackLines() {
        return logs.list.stream().map(ILoggingEvent::getFormattedMessage).filter(m -> m.startsWith("Explanation provider failed")).toList();
    }

    @Test
    void theServiceLogCarriesOnlyTheFixedCategoryAndNeverAnyMarker() throws Exception {
        java.util.List<Runnable> runs = new java.util.ArrayList<>();
        java.util.List<FailureCategory> expected = new java.util.ArrayList<>();
        java.util.function.BiConsumer<Runnable, FailureCategory> add = (r, c) -> { runs.add(r); expected.add(c); };
        add.accept(() -> { bedrock.failure = AccessDeniedException.builder().message(MARK).build(); explain(service(props(2000, 4096, 4))); }, FailureCategory.CREDENTIALS_OR_PERMISSION);
        add.accept(() -> { bedrock.failure = ThrottlingException.builder().message(MARK).build(); explain(service(props(2000, 4096, 4))); }, FailureCategory.THROTTLING);
        add.accept(() -> { bedrock.failure = status(500); explain(service(props(2000, 4096, 4))); }, FailureCategory.SERVICE_ERROR);
        add.accept(() -> { bedrock.failure = null; bedrock.delayMillis = 2000; explain(service(props(100, 4096, 4))); bedrock.delayMillis = 0; }, FailureCategory.TIMEOUT);
        add.accept(() -> { bedrock.failure = null; bedrock.reply = MARK + " {not json"; explain(service(props(2000, 4096, 4))); }, FailureCategory.INVALID_JSON);
        add.accept(() -> { bedrock.reply = ""; explain(service(props(2000, 4096, 4))); }, FailureCategory.INCOMPLETE_RESPONSE);
        add.accept(() -> { bedrock.reply = VALID.replace("total.net", "SECRET-ID-MARKER"); explain(service(props(2000, 4096, 4))); }, FailureCategory.REJECTED_EVIDENCE);
        for (int i = 0; i < runs.size(); i++) {
            logs.list.clear();
            runs.get(i).run();
            quiesceWorkers();                                         // the timeout case's worker is still running until now
            List<ILoggingEvent> events = List.copyOf(logs.list);      // a stable snapshot of this case only
            List<String> lines = events.stream().map(ILoggingEvent::getFormattedMessage).filter(m -> m.startsWith("Explanation provider failed")).toList();
            assertThat(lines).as(expected.get(i).name()).hasSize(1);
            String metadata = expected.get(i) == FailureCategory.SERVICE_ERROR ? ", httpStatus=500" : "";       // the one case built with a status
            assertThat(lines.get(0)).isEqualTo("Explanation provider failed (category=" + expected.get(i) + metadata + "); using the saved breakdown.");
            for (ILoggingEvent e : events) {
                assertThat(e.getThrowableProxy()).as("no exception attached to a log event").isNull();
                assertThat(e.getFormattedMessage() + " " + e.getArgumentArray() + " " + e.getMDCPropertyMap() + " " + e.getKeyValuePairs())
                        .doesNotContain("SECRET").doesNotContain("3482.35").doesNotContain("Synthetic Person Name").doesNotContain("EMP-7777")
                        .doesNotContain("AKIDTESTONLY").doesNotContain("evidenceIds").doesNotContain("choices");
            }
            bedrock.reply = VALID;
            bedrock.failure = null;
        }
        // Labels are unchanged by categories: every one of these fell back with the same user-facing label.
        bedrock.failure = ThrottlingException.builder().message(MARK).build();
        assertThat(explain(service(props(2000, 4096, 4))).sample()).isEqualTo(BedrockExplanationProvider.FALLBACK_LABEL);
    }

    // ---- local credential failure vs service response, and the safe metadata kept from a response

    static final String REQUEST_ID = "7c9d1e52-3b0a-4f66-9a1e-5d2c8f0b6a11";

    /** A transport that answers every request with a fixed HTTP status, headers and a body full of markers. Nothing leaves the process. */
    static class StatusTransport extends FailingTransport {
        final int status;
        final String errorType, requestId;

        StatusTransport(int status, String errorType, String requestId) {
            this.status = status;
            this.errorType = errorType;
            this.requestId = requestId;
        }

        @Override
        public ExecutableHttpRequest prepareRequest(HttpExecuteRequest request) {
            return new ExecutableHttpRequest() {
                @Override
                public HttpExecuteResponse call() {
                    attempts.incrementAndGet();
                    byte[] body = ("{\"message\":\"" + MARK + "\"}").getBytes(StandardCharsets.UTF_8);
                    SdkHttpResponse.Builder r = SdkHttpResponse.builder().statusCode(status).putHeader("Content-Type", "application/json")
                            .putHeader("Content-Length", String.valueOf(body.length)).putHeader("x-amzn-ErrorMessage", MARK);
                    if (errorType != null) r.putHeader("x-amzn-ErrorType", errorType);
                    if (requestId != null) r.putHeader("x-amzn-RequestId", requestId);
                    return HttpExecuteResponse.builder().response(r.build()).responseBody(AbortableInputStream.create(new ByteArrayInputStream(body))).build();
                }

                @Override
                public void abort() {}
            };
        }
    }

    ProviderException realSdkFailure(SdkHttpClient transport, software.amazon.awssdk.auth.credentials.AwsCredentialsProvider credentials) {
        BedrockRuntimeClient sdk = AwsSdkBedrockExplanationClient.build("us-east-1", Duration.ofSeconds(5), transport, credentials);
        try {
            new AwsSdkBedrockExplanationClient(sdk, "model-x").complete("sys", "usr", 100);
            throw new AssertionError("expected a failure");
        } catch (ProviderException e) {
            return e;
        } finally {
            sdk.close();
        }
    }

    @Test
    void aLocalCredentialResolutionFailureIsNotAServiceResponse() {
        StatusTransport transport = new StatusTransport(200, null, null);
        ProviderException e = realSdkFailure(transport, () -> { throw SdkClientException.create(MARK + " could not load credentials"); });
        assertThat(e.category()).isEqualTo(FailureCategory.CREDENTIALS_UNRESOLVED);
        assertThat(e.detail()).isNull();                                                                    // there is no response to describe
        assertThat(e).hasNoCause().hasMessage(FailureCategory.CREDENTIALS_UNRESOLVED.message());
        assertThat(transport.attempts).hasValue(0);                                                         // nothing was sent
        // An AWS refusal, by contrast, is a service response with its own category.
        assertThat(FailureCategory.CREDENTIALS_UNRESOLVED).isNotEqualTo(FailureCategory.CREDENTIALS_OR_PERMISSION);
    }

    @Test
    void aServiceDenialKeepsOnlyTheStatusAnAllowlistedCodeAndAValidRequestId() {
        StatusTransport transport = new StatusTransport(403, "AccessDeniedException", REQUEST_ID);
        ProviderException e = realSdkFailure(transport, TEST_CREDENTIALS);
        assertThat(e.category()).isEqualTo(FailureCategory.CREDENTIALS_OR_PERMISSION);
        assertThat(e.detail()).isEqualTo(new FailureDetail(403, "AccessDeniedException", REQUEST_ID));
        assertThat(e).hasNoCause().message().doesNotContain("SECRET");
        assertThat(transport.attempts).hasValue(1);

        // An unrecognized error code and an unvalidated request id are dropped; the numeric status stays.
        for (String badId : new String[] {"SECRET id with spaces", "x".repeat(65), "short", "id;DROP", "a\tb-12345678"}) {
            ProviderException odd = realSdkFailure(new StatusTransport(403, "SECRET-ERROR-CODE", badId), TEST_CREDENTIALS);
            assertThat(odd.detail()).isEqualTo(new FailureDetail(403, null, null));
        }
        ProviderException throttled = realSdkFailure(new StatusTransport(429, "ThrottlingException", REQUEST_ID), TEST_CREDENTIALS);
        assertThat(throttled.category()).isEqualTo(FailureCategory.THROTTLING);
        assertThat(throttled.detail()).isEqualTo(new FailureDetail(429, "ThrottlingException", REQUEST_ID));
    }

    @Test
    void detailValuesAreValidatedWhateverTheirSource() {
        assertThat(new FailureDetail(99, "AccessDeniedException", REQUEST_ID)).isEqualTo(new FailureDetail(null, "AccessDeniedException", REQUEST_ID));
        assertThat(new FailureDetail(600, null, null).isEmpty()).isTrue();
        assertThat(new FailureDetail(null, "NotAwsCode " + MARK, MARK).isEmpty()).isTrue();
        assertThat(new FailureDetail(500, null, "A".repeat(64)).requestId()).hasSize(64);
        assertThat(new ProviderException(FailureCategory.SERVICE_ERROR, new FailureDetail(null, null, null)).detail()).isNull();
        for (String code : FailureDetail.KNOWN_CODES) assertThat(new FailureDetail(null, code, null).errorCode()).isEqualTo(code);
    }

    @Test
    void theSafeMetadataSurvivesTheWorkerBoundaryButNothingElseDoes() {
        FailureDetail detail = new FailureDetail(403, "AccessDeniedException", REQUEST_ID);
        bedrock.providerFailure = new ProviderException(FailureCategory.CREDENTIALS_OR_PERMISSION, detail);
        provider = new BedrockExplanationProvider(bedrock, props(2000, 4096, 4));
        assertThatThrownBy(() -> provider.suggest(input())).isInstanceOfSatisfying(ProviderException.class, e -> {
            assertThat(e.category()).isEqualTo(FailureCategory.CREDENTIALS_OR_PERMISSION);
            assertThat(e.detail()).isEqualTo(detail);
        }).hasNoCause();
        // A raw service exception thrown on the worker is reduced to the same safe facts, with its message and other details dropped.
        bedrock.providerFailure = null;
        bedrock.failure = AccessDeniedException.builder().message(MARK).statusCode(403).requestId(REQUEST_ID)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode("AccessDeniedException").errorMessage(MARK).serviceName(MARK).build()).build();
        assertThatThrownBy(() -> provider.suggest(input())).isInstanceOfSatisfying(ProviderException.class, e -> assertThat(e.detail()).isEqualTo(detail))
                .hasNoCause().message().doesNotContain("SECRET");
        // A local failure that crosses the worker has no detail.
        bedrock.failure = null;
        bedrock.providerFailure = new ProviderException(FailureCategory.CREDENTIALS_UNRESOLVED);
        assertThatThrownBy(() -> provider.suggest(input())).isInstanceOfSatisfying(ProviderException.class, e -> {
            assertThat(e.category()).isEqualTo(FailureCategory.CREDENTIALS_UNRESOLVED);
            assertThat(e.detail()).isNull();
        });
    }

    @Test
    void theServiceLogShowsLocalVersusServiceDenialsAndNeverAMarker() {
        root.setLevel(Level.INFO);                                                                           // production's level: the SDK's own DEBUG output is off (and documented as never to be enabled)
        FailureDetail detail = new FailureDetail(403, "AccessDeniedException", REQUEST_ID);
        String expectedService = "Explanation provider failed (category=CREDENTIALS_OR_PERMISSION, httpStatus=403, errorCode=AccessDeniedException, requestId="
                + REQUEST_ID + "); using the saved breakdown.";
        String expectedLocal = "Explanation provider failed (category=CREDENTIALS_UNRESOLVED); using the saved breakdown.";
        // The whole path with a real SDK client: service denial, then a local credential failure, each ending in the saved breakdown.
        for (boolean local : new boolean[] {false, true}) {
            logs.list.clear();
            BedrockRuntimeClient sdk = AwsSdkBedrockExplanationClient.build("us-east-1", Duration.ofSeconds(5),
                    new StatusTransport(403, "AccessDeniedException", REQUEST_ID), local ? () -> { throw new IllegalStateException(MARK); } : TEST_CREDENTIALS);
            BedrockExplanationProvider p = new BedrockExplanationProvider(new AwsSdkBedrockExplanationClient(sdk, "model-x"), props(3000, 4096, 4));
            provider = p;
            DefaultListableBeanFactory f = new DefaultListableBeanFactory();
            f.registerSingleton("provider", p);
            when(management.ownPayslip(any(), any())).thenReturn(PayslipExplanationServiceTest.slip());
            PayslipExplanationView v = explain(new SyncExplainer(management, f.getBeanProvider(ExplanationProvider.class)));
            sdk.close();
            assertThat(v.sample()).isEqualTo(BedrockExplanationProvider.FALLBACK_LABEL);                    // user-facing label unchanged
            assertThat(fallbackLines()).containsExactly(local ? expectedLocal : expectedService);
            for (ILoggingEvent e : logs.list) {
                assertThat(e.getThrowableProxy()).isNull();
                assertThat(e.getFormattedMessage() + " " + e.getMDCPropertyMap() + " " + e.getKeyValuePairs()).doesNotContain("SECRET")
                        .doesNotContain("3482.35").doesNotContain("Synthetic Person Name").doesNotContain("EMP-7777").doesNotContain("AKIDTESTONLY")
                        .doesNotContain("synthetic-test-secret").doesNotContain("evidenceIds");
            }
            // The application's own events (the SDK's debug lines at this test's forced DEBUG level list header NAMES only, and are off in production).
            assertThat(logs.list.stream().filter(e -> e.getLoggerName().startsWith("com.portfolio")).map(ILoggingEvent::getFormattedMessage))
                    .allSatisfy(m -> assertThat(m).doesNotContain("x-amzn").doesNotContain("Content-Type").doesNotContain("Authorization"));
        }
        // A fake that throws a hostile detail still logs only validated parts.
        logs.list.clear();
        bedrock.providerFailure = new ProviderException(FailureCategory.SERVICE_ERROR, new FailureDetail(503, "SECRET-CODE", "SECRET request id"));
        explain(service(props(2000, 4096, 4)));
        assertThat(fallbackLines()).containsExactly("Explanation provider failed (category=SERVICE_ERROR, httpStatus=503); using the saved breakdown.");
        assertThat(detail.describe()).doesNotContain("SECRET");
    }

    // ---- disabled by default

    @Configuration
    @EnableConfigurationProperties(BedrockExplanationProperties.class)
    static class Props {}

    final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(Props.class, BedrockExplanationConfig.class);

    @Test
    void nothingIsRegisteredAndNoClientIsBuiltUnlessExplicitlyEnabled() {
        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).doesNotHaveBean(ExplanationProvider.class).doesNotHaveBean(BedrockExplanationClient.class);
        });
        runner.withPropertyValues("hrpayroll.explanation.bedrock.enabled=false", "hrpayroll.explanation.bedrock.region=r", "hrpayroll.explanation.bedrock.model-id=m")
                .run(ctx -> assertThat(ctx).doesNotHaveBean(ExplanationProvider.class).doesNotHaveBean(BedrockExplanationClient.class));
        new ApplicationContextRunner().withUserConfiguration(Props.class).run(ctx ->
                assertThat(ctx.getBean(BedrockExplanationProperties.class).enabled()).isFalse());          // the default itself is off
    }

    @Test
    void enablingItNeedsAnExplicitRegionAndModelAndThenRegistersTheProvider() {
        runner.withPropertyValues("hrpayroll.explanation.bedrock.enabled=true").withBean(BedrockExplanationClient.class, () -> bedrock)
                .run(ctx -> assertThat(ctx).hasFailed());                                                    // no region/model: startup fails closed
        runner.withPropertyValues("hrpayroll.explanation.bedrock.enabled=true", "hrpayroll.explanation.bedrock.region=r")
                .withBean(BedrockExplanationClient.class, () -> bedrock).run(ctx -> assertThat(ctx).hasFailed());
        runner.withPropertyValues("hrpayroll.explanation.bedrock.enabled=true", "hrpayroll.explanation.bedrock.region=r", "hrpayroll.explanation.bedrock.model-id=m")
                .withBean(BedrockExplanationClient.class, () -> bedrock).run(ctx -> {
                    assertThat(ctx).hasNotFailed().hasSingleBean(ExplanationProvider.class);
                    assertThat(ctx.getBean(ExplanationProvider.class)).isInstanceOf(BedrockExplanationProvider.class);
                    BedrockExplanationProperties p = ctx.getBean(BedrockExplanationProperties.class);
                    assertThat(p.timeout()).isEqualTo(Duration.ofSeconds(8));
                    assertThat(p.maxResponseBytes()).isEqualTo(4096);
                    assertThat(p.maxOutputTokens()).isEqualTo(300);
                });
    }
}
