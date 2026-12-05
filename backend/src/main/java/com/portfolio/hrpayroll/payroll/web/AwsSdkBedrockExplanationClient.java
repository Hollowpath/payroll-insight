package com.portfolio.hrpayroll.payroll.web;

import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.FailureCategory;
import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.ProviderException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.identity.spi.AwsCredentialsIdentity;
import software.amazon.awssdk.identity.spi.ResolveIdentityRequest;
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClientBuilder;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ConversationRole;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseRequest;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseResponse;
import software.amazon.awssdk.services.bedrockruntime.model.InferenceConfiguration;
import software.amazon.awssdk.services.bedrockruntime.model.Message;
import software.amazon.awssdk.services.bedrockruntime.model.StopReason;
import software.amazon.awssdk.services.bedrockruntime.model.SystemContentBlock;

/**
 * The production Bedrock client: one Converse call with the output capped in tokens, a hard call timeout and exactly ONE attempt (the SDK's
 * retries are off, so one request is one billable invocation and the configured timeout is the whole wait). Credentials come from the SDK's
 * default provider chain, never from this application's configuration. Built only when the provider is enabled. Any SDK failure becomes a
 * fixed, body-free {@link ProviderException}; the SDK exception (which can carry service text) is not kept or logged.
 *
 * <p>A reply is accepted only if the model ended its turn normally ({@code end_turn}) and the message holds exactly one text block: a
 * truncated, filtered, tool-calling or multi-block reply is refused, never trimmed to its first block.
 */
public class AwsSdkBedrockExplanationClient implements BedrockExplanationClient, AutoCloseable {
    private final BedrockRuntimeClient client;
    private final String modelId;

    public AwsSdkBedrockExplanationClient(String region, String modelId, Duration timeout) {
        this(build(region, timeout, null, null), modelId);
    }

    /** For tests: an already-built (or mocked) SDK client, so the request and error handling can be checked without any AWS call. */
    AwsSdkBedrockExplanationClient(BedrockRuntimeClient client, String modelId) {
        this.client = client;
        this.modelId = modelId;
    }

    /**
     * The one place the SDK client is configured: a single attempt, call and attempt timeouts both equal to {@code timeout}. The HTTP client and
     * credentials may be supplied by a test; production passes null and the SDK defaults (and its default credential chain) apply.
     */
    static BedrockRuntimeClient build(String region, Duration timeout, SdkHttpClient http, AwsCredentialsProvider credentials) {
        BedrockRuntimeClientBuilder b = BedrockRuntimeClient.builder()
                .region(Region.of(region))
                .overrideConfiguration(c -> c.apiCallTimeout(timeout).apiCallAttemptTimeout(timeout).retryStrategy(AwsRetryStrategy.doNotRetry()));
        if (http != null) b.httpClient(http);
        // The default chain is unchanged; it is only wrapped so a LOCAL failure to resolve credentials is told apart from an AWS refusal.
        b.credentialsProvider(new LocalFailureMarking(credentials != null ? credentials : DefaultCredentialsProvider.create()));
        return b.build();
    }

    /** Delegates to the real provider and turns any failure into the fixed, message-free {@link BedrockFailureClassifier.LocalCredentialFailure}. */
    private record LocalFailureMarking(AwsCredentialsProvider delegate) implements AwsCredentialsProvider {
        @Override
        public AwsCredentials resolveCredentials() {
            try {
                return delegate.resolveCredentials();
            } catch (RuntimeException e) {
                throw new BedrockFailureClassifier.LocalCredentialFailure();
            }
        }

        @Override
        public CompletableFuture<AwsCredentialsIdentity> resolveIdentity(ResolveIdentityRequest request) {
            try {
                return delegate.resolveIdentity(request).<AwsCredentialsIdentity>handle((identity, error) -> {
                    if (error != null) throw new BedrockFailureClassifier.LocalCredentialFailure();
                    return identity;
                });
            } catch (RuntimeException e) {
                throw new BedrockFailureClassifier.LocalCredentialFailure();
            }
        }
    }

    @Override
    public String complete(String system, String user, int maxOutputTokens) throws ProviderException {
        ConverseResponse r;
        try {
            r = client.converse(ConverseRequest.builder()
                    .modelId(modelId)
                    .system(SystemContentBlock.fromText(system))
                    .messages(Message.builder().role(ConversationRole.USER).content(ContentBlock.fromText(user)).build())
                    .inferenceConfig(InferenceConfiguration.builder().maxTokens(maxOutputTokens).temperature(0f).build())
                    .build());
        } catch (RuntimeException e) {
            throw BedrockFailureClassifier.toException(e);
        }
        if (r == null || r.stopReason() != StopReason.END_TURN) throw new ProviderException(FailureCategory.INCOMPLETE_RESPONSE);
        if (r.output() == null || r.output().message() == null || r.output().message().content() == null) throw new ProviderException(FailureCategory.INCOMPLETE_RESPONSE);
        var blocks = r.output().message().content();
        if (blocks.size() != 1) throw new ProviderException(FailureCategory.INCOMPLETE_RESPONSE);
        ContentBlock only = blocks.get(0);
        if (only.type() != ContentBlock.Type.TEXT || only.text() == null) throw new ProviderException(FailureCategory.INCOMPLETE_RESPONSE);
        return only.text();
    }

    /** Releases the SDK client's HTTP connections. */
    @Override
    public void close() {
        client.close();
    }
}
