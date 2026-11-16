package com.portfolio.hrpayroll.overtime;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class OvertimeConfig {
    /** Always the production constants; nothing in application configuration can change them. */
    @Bean
    OvertimePolicy overtimePolicy() {
        return OvertimePolicy.PRODUCTION;
    }
}
