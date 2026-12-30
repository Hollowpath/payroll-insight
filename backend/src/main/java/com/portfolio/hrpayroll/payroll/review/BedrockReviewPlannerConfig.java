package com.portfolio.hrpayroll.payroll.review;

import com.portfolio.hrpayroll.payroll.web.BedrockExplanationClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The Bedrock planner exists only when BOTH the review planner and the Bedrock adapter (which builds the client) are
 * enabled. With the defaults there is no planner bean and the review answers with the built-in rules.
 */
@Configuration
@ConditionalOnProperty(name = {"hrpayroll.review.planner.enabled", "hrpayroll.explanation.bedrock.enabled"}, havingValue = "true")
class BedrockReviewPlannerConfig {
    private static final int MAX_OUTPUT_TOKENS = 300;

    @Bean
    @ConditionalOnMissingBean(ReviewPlanner.class)
    ReviewPlanner bedrockReviewPlanner(BedrockExplanationClient client) {
        return (system, user) -> client.complete(system, user, MAX_OUTPUT_TOKENS);
    }
}
