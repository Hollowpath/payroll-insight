package com.portfolio.hrpayroll.payroll.web;

import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.GetQueueAttributesRequest;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

/**
 * The real queue: one standard SQS queue, credentials from the AWS SDK default provider chain (never from settings). No SDK retries: the relay
 * retries a failed send itself with a bounded backoff, and the consumer simply polls again. Message bodies are never logged.
 */
public class SqsExplanationQueue implements ExplanationQueue, AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(SqsExplanationQueue.class);
    /** Longer than the longest long poll (20 s), so a healthy receive is never cut short. */
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(30);

    private final SqsClient client;
    private final String queueUrl;

    public SqsExplanationQueue(String region, String queueUrl) {
        this(SqsClient.builder().region(Region.of(region))
                .overrideConfiguration(c -> c.apiCallTimeout(CALL_TIMEOUT).apiCallAttemptTimeout(CALL_TIMEOUT).retryStrategy(AwsRetryStrategy.doNotRetry()))
                .build(), queueUrl);
    }

    SqsExplanationQueue(SqsClient client, String queueUrl) {
        this.client = client;
        this.queueUrl = queueUrl;
    }

    @Override
    public String send(String body) {
        return client.sendMessage(SendMessageRequest.builder().queueUrl(queueUrl).messageBody(body).build()).messageId();
    }

    @Override
    public List<Message> receive(int max, int waitSeconds) {
        return client.receiveMessage(ReceiveMessageRequest.builder().queueUrl(queueUrl).maxNumberOfMessages(max).waitTimeSeconds(waitSeconds).build())
                .messages().stream().map(m -> new Message(m.messageId(), m.receiptHandle(), m.body())).toList();
    }

    @Override
    public void delete(String receiptHandle) {
        client.deleteMessage(DeleteMessageRequest.builder().queueUrl(queueUrl).receiptHandle(receiptHandle).build());
    }

    @Override
    public void verify() {
        String visibility = client.getQueueAttributes(GetQueueAttributesRequest.builder().queueUrl(queueUrl)
                .attributeNames(QueueAttributeName.VISIBILITY_TIMEOUT).build()).attributes().get(QueueAttributeName.VISIBILITY_TIMEOUT);
        long seconds = visibility == null ? 0 : Long.parseLong(visibility);
        if (seconds < PayslipExplanationWorker.LEASE.toSeconds()) {
            log.warn("The explanation queue's visibility timeout ({} s) is shorter than the worker lease ({} s); set it to at least {} s.",
                    seconds, PayslipExplanationWorker.LEASE.toSeconds(), PayslipExplanationWorker.LEASE.toSeconds() + 30);
        }
    }

    @Override
    public void close() {
        client.close();
    }
}
