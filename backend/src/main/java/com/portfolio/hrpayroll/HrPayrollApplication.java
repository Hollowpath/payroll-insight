package com.portfolio.hrpayroll;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class HrPayrollApplication {
    public static void main(String[] args) {
        SpringApplication.run(HrPayrollApplication.class, args);
    }
}
