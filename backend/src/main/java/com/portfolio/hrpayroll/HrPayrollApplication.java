package com.portfolio.hrpayroll;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Profiles;

@SpringBootApplication
@ConfigurationPropertiesScan
public class HrPayrollApplication {
    public static void main(String[] args) {
        ConfigurableApplicationContext context = SpringApplication.run(HrPayrollApplication.class, args);
        // The one-shot commands ('hosted' + 'operator' or 'maintenance') ends the process with its own exit code; a server keeps running.
        if (context.getEnvironment().acceptsProfiles(Profiles.of("operator", "maintenance"))) {
            System.exit(SpringApplication.exit(context));
        }
    }
}
