package com.portfolio.hrpayroll.payroll.web;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings for the optional Bedrock explanation provider. Disabled by default: with {@code enabled=false} nothing here is used, no client is
 * built and no model is called. There is deliberately NO default region or model id: enabling it without choosing both fails startup, so a
 * model is only ever used after the owner has verified access, region and spending.
 *
 * @param timeout          hard bound on one provider call (the SDK call timeout and an independent in-process deadline)
 * @param maxResponseBytes largest model reply accepted, in UTF-8 bytes; a larger one is discarded
 * @param maxOutputTokens  the output-token cap sent with the request (the reply is a short JSON choice, not prose)
 * @param maxConcurrent    most provider calls in flight at once; beyond it the saved breakdown is used immediately
 * @param api              {@code converse} (default, Bedrock Runtime Converse / Nova) or {@code mantle} (Bedrock Mantle chat completions)
 */
@ConfigurationProperties(prefix = "hrpayroll.explanation.bedrock")
public record BedrockExplanationProperties(@DefaultValue("false") boolean enabled, String region, String modelId,
                                           @DefaultValue("8s") Duration timeout, @DefaultValue("4096") int maxResponseBytes,
                                           @DefaultValue("300") int maxOutputTokens, @DefaultValue("4") int maxConcurrent,
                                           @DefaultValue("converse") String api) {}
