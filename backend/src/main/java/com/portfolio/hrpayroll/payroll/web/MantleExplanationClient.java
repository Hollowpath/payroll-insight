package com.portfolio.hrpayroll.payroll.web;

import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.FailureCategory;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.FailureDetail;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.ProviderException;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.http.ContentStreamProvider;
import software.amazon.awssdk.http.SdkHttpMethod;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.http.auth.aws.signer.AwsV4HttpSigner;
import software.amazon.awssdk.http.auth.spi.signer.SignedRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Bedrock Mantle client: one SigV4-signed POST (service {@code bedrock-mantle}) of an OpenAI-style chat completion to
 * {@code https://bedrock-mantle.<region>.api.aws/v1/chat/completions}. Credentials come from the SDK default provider chain, never from
 * application settings. Exactly ONE attempt (no retries, no redirects), the output is capped with {@code max_completion_tokens} (reasoning effort
 * "low"), one deadline covers headers AND body (a stalled body is cancelled, so the worker ends and the provider slot is released) and the raw
 * response body is read only up to a fixed cap. Nothing from the request or response is logged or placed in an exception; every
 * failure is a fixed-message {@link ProviderException}.
 *
 * <p>A reply is accepted only if there is exactly one choice that finished normally ({@code finish_reason=stop}) and its final
 * {@code message.content} is a non-blank string. Any separate reasoning field is ignored, never parsed or used.
 */
public class MantleExplanationClient implements BedrockExplanationClient {
    static final String SIGNING_NAME = "bedrock-mantle";
    private static final JsonMapper MAPPER = new JsonMapper();

    private final HttpClient http;
    private final URI endpoint;
    private final String region;
    private final String modelId;
    private final Duration timeout;
    private final long maxBodyBytes;
    private final AwsCredentialsProvider credentials;

    public MantleExplanationClient(String region, String modelId, Duration timeout, int maxResponseBytes) {
        this(URI.create("https://bedrock-mantle." + region + ".api.aws/v1/chat/completions"), region, modelId, timeout, maxResponseBytes,
                new AwsSdkBedrockExplanationClient.LocalFailureMarking(DefaultCredentialsProvider.create()));
    }

    /** For tests: any endpoint and credentials, so signing and parsing can be checked against a loopback server without AWS. */
    MantleExplanationClient(URI endpoint, String region, String modelId, Duration timeout, int maxResponseBytes, AwsCredentialsProvider credentials) {
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(timeout).build();
        this.endpoint = endpoint;
        this.region = region;
        this.modelId = modelId;
        this.timeout = timeout;
        // The envelope (ids, usage, a short reasoning field) is larger than the content the provider will accept, so the raw cap is generous but fixed.
        this.maxBodyBytes = 4L * maxResponseBytes + 8192;
        this.credentials = credentials;
    }

    @Override
    public String complete(String system, String user, int maxOutputTokens) throws ProviderException {
        byte[] body = requestBody(system, user, maxOutputTokens);
        HttpRequest request = signedRequest(body);
        // One future covers the headers AND the body, so this deadline also bounds a response that sends headers and then stalls. The caller's
        // own deadline cancels this worker by interrupt: the wait ends at once, the exchange is cancelled and the provider slot is released.
        CompletableFuture<HttpResponse<byte[]>> call = http.sendAsync(request, info -> info.statusCode() == 200
                ? new CappedBody(maxBodyBytes) : new RefusedBody());     // an error answer is complete at its headers: its body is cancelled unread
        HttpResponse<byte[]> response;
        try {
            response = call.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            call.cancel(true);
            throw new ProviderException(FailureCategory.TIMEOUT);
        } catch (InterruptedException e) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            throw new ProviderException("provider interrupted");
        } catch (ExecutionException e) {
            for (Throwable t = e.getCause(); t != null; t = t.getCause()) {
                if (t instanceof BodyTooLarge) throw new ProviderException(FailureCategory.INCOMPLETE_RESPONSE);
            }
            throw BedrockFailureClassifier.toException(e.getCause());              // type-only classification; the message is never read
        } catch (RuntimeException e) {
            call.cancel(true);
            throw BedrockFailureClassifier.toException(e);
        }
        if (response.statusCode() != 200) throw failure(response.statusCode(), response);
        return content(response.body());
    }

    /** For a non-200 answer: the status and headers are all that is used, so the body is cancelled at once and a stalled one cannot hold the call. */
    private static final class RefusedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();

        @Override
        public void onSubscribe(Flow.Subscription s) {
            s.cancel();
            result.complete(new byte[0]);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {}

        @Override
        public void onError(Throwable t) {}

        @Override
        public void onComplete() {}

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }
    }

    private static final class BodyTooLarge extends RuntimeException {
        BodyTooLarge() {
            super("response too large", null, false, false);
        }
    }

    /** Collects the body up to a fixed cap, requesting one chunk at a time; beyond the cap the exchange is cancelled and nothing is kept. */
    private static final class CappedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final long cap;
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Flow.Subscription subscription;
        private long total;

        CappedBody(long cap) {
            this.cap = cap;
        }

        @Override
        public void onSubscribe(Flow.Subscription s) {
            subscription = s;
            s.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            for (ByteBuffer b : items) {
                total += b.remaining();
                if (total > cap) {
                    subscription.cancel();
                    result.completeExceptionally(new BodyTooLarge());
                    return;
                }
                byte[] chunk = new byte[b.remaining()];
                b.get(chunk);
                out.write(chunk, 0, chunk.length);
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable t) {
            result.completeExceptionally(t);
        }

        @Override
        public void onComplete() {
            result.complete(out.toByteArray());
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }
    }

    private byte[] requestBody(String system, String user, int maxOutputTokens) throws ProviderException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("model", modelId);
        m.put("messages", List.of(Map.of("role", "system", "content", system), Map.of("role", "user", "content", user)));
        m.put("max_completion_tokens", maxOutputTokens);
        m.put("reasoning_effort", "low");
        m.put("stream", false);
        try {
            return MAPPER.writeValueAsBytes(m);
        } catch (RuntimeException e) {
            throw new ProviderException("request could not be built");
        }
    }

    private HttpRequest signedRequest(byte[] body) throws ProviderException {
        try {
            SdkHttpRequest unsigned = SdkHttpRequest.builder().method(SdkHttpMethod.POST).uri(endpoint)
                    .putHeader("Content-Type", "application/json").build();
            SignedRequest signed = AwsV4HttpSigner.create().sign(r -> r
                    .identity(credentials.resolveCredentials())
                    .request(unsigned)
                    .payload(ContentStreamProvider.fromByteArray(body))
                    .putProperty(AwsV4HttpSigner.SERVICE_SIGNING_NAME, SIGNING_NAME)
                    .putProperty(AwsV4HttpSigner.REGION_NAME, region));
            HttpRequest.Builder b = HttpRequest.newBuilder(endpoint).timeout(timeout)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body));
            signed.request().headers().forEach((name, values) -> {
                String n = name.toLowerCase(Locale.ROOT);
                if (n.equals("host") || n.equals("content-length")) return;     // the HTTP client sets these itself, from the same URI and body
                values.forEach(v -> b.header(name, v));
            });
            return b.build();
        } catch (RuntimeException e) {
            throw BedrockFailureClassifier.toException(e);                         // includes LocalCredentialFailure
        }
    }

    /** A non-200 answer: category from the status only; only the validated status, error-type and request id are kept. The body is never read. */
    private static ProviderException failure(int status, HttpResponse<?> r) {
        FailureCategory category = status == 401 || status == 403 ? FailureCategory.CREDENTIALS_OR_PERMISSION
                : status == 429 ? FailureCategory.THROTTLING
                : status == 408 || status == 504 ? FailureCategory.TIMEOUT
                : FailureCategory.SERVICE_ERROR;
        String type = r.headers().firstValue("x-amzn-errortype").orElse(null);
        if (type != null) type = type.split("[:;]", 2)[0].trim();
        return new ProviderException(category, new FailureDetail(status, type, r.headers().firstValue("x-amzn-requestid").orElse(null)));
    }

    private static String content(byte[] raw) throws ProviderException {
        JsonNode root;
        try {
            root = MAPPER.readTree(new String(raw, StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            throw new ProviderException(FailureCategory.INVALID_JSON);              // the parser's message can quote the reply: never forwarded
        }
        JsonNode choices = root == null ? null : root.get("choices");
        if (choices == null || !choices.isArray() || choices.size() != 1) throw new ProviderException(FailureCategory.INCOMPLETE_RESPONSE);
        JsonNode choice = choices.get(0);
        JsonNode finish = choice.get("finish_reason");
        if (finish == null || !finish.isString() || !"stop".equals(finish.asString())) throw new ProviderException(FailureCategory.INCOMPLETE_RESPONSE);
        JsonNode message = choice.get("message");
        JsonNode content = message == null ? null : message.get("content");
        if (content == null || !content.isString() || content.asString().isBlank()) throw new ProviderException(FailureCategory.INCOMPLETE_RESPONSE);
        return content.asString();
    }
}
