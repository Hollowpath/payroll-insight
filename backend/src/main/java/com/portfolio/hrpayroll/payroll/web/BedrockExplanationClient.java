package com.portfolio.hrpayroll.payroll.web;

import com.portfolio.hrpayroll.payroll.web.ExplanationProvider.ProviderException;

/**
 * The narrow seam to Amazon Bedrock: send one system prompt and one user message, get the model's reply text. The production implementation
 * uses the AWS SDK; tests use an in-process fake, so no test needs AWS. Implementations must throw {@link ProviderException} with a fixed,
 * body-free message for any failure: request and response text must never appear in an exception, a log line or a metric.
 */
public interface BedrockExplanationClient {
    String complete(String system, String user, int maxOutputTokens) throws ProviderException;
}
