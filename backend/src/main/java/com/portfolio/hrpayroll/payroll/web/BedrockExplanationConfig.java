package com.portfolio.hrpayroll.payroll.web;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers the Bedrock explanation provider only when {@code hrpayroll.explanation.bedrock.enabled=true}. With the default (disabled) no
 * bean of this kind exists, so "Explain my pay" stays in sample mode and no AWS client is ever built. Enabling it requires an explicit region
 * and model id; a missing one stops startup rather than guessing.
 */
@Configuration
@ConditionalOnProperty(name = "hrpayroll.explanation.bedrock.enabled", havingValue = "true")
class BedrockExplanationConfig {
    @Bean
    @ConditionalOnMissingBean(BedrockExplanationClient.class)
    BedrockExplanationClient bedrockExplanationClient(BedrockExplanationProperties p) {
        require(p);
        if ("mantle".equals(p.api())) return new MantleExplanationClient(p.region(), p.modelId(), p.timeout(), p.maxResponseBytes());
        return new AwsSdkBedrockExplanationClient(p.region(), p.modelId(), p.timeout());
    }

    @Bean(destroyMethod = "shutdown")
    BedrockExplanationProvider bedrockExplanationProvider(BedrockExplanationClient client, BedrockExplanationProperties p) {
        require(p);
        return new BedrockExplanationProvider(client, p);
    }

    private static void require(BedrockExplanationProperties p) {
        if (p.region() == null || p.region().isBlank() || p.modelId() == null || p.modelId().isBlank()) {
            throw new IllegalStateException("hrpayroll.explanation.bedrock.region and .model-id must both be set when the Bedrock explanation provider is enabled.");
        }
        if (!"converse".equals(p.api()) && !"mantle".equals(p.api())) {
            throw new IllegalStateException("hrpayroll.explanation.bedrock.api must be 'converse' or 'mantle'.");
        }
        if (p.timeout().isNegative() || p.timeout().isZero() || p.maxResponseBytes() < 256 || p.maxOutputTokens() < 16) {
            throw new IllegalStateException("hrpayroll.explanation.bedrock bounds are invalid.");
        }
    }
}
