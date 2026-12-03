package com.portfolio.hrpayroll.hostedauth;

import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Hosted startup refuses leftover local configuration (design H-6): the local token secret, any seeding switch, and the demonstration
 * clock. These are not just ignored, because a deployment that sets them has been configured by mistake (or copied from a local
 * setup) and the mistake should be visible at the first start. The local beans themselves are profile-gated and cannot start in
 * hosted mode regardless; this guard is about configuration the person supplied. A refusal names the setting, never a value.
 */
@Component
@Profile("hosted")
class HostedIsolationGuard implements BeanFactoryPostProcessor, EnvironmentAware {
    private Environment environment;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
        // local + hosted together is refused, with its own message, by the mode guard; do not pre-empt it.
        if (environment.acceptsProfiles(org.springframework.core.env.Profiles.of("local"))) return;
        List<String> found = new ArrayList<>();
        if (present("app.auth.local.jwt-secret")) found.add("app.auth.local.jwt-secret");
        for (String flag : List.of("app.seed.enabled", "app.seed.payroll-demo", "app.seed.payroll-fixtures", "app.seed.reset-passwords", "app.demo.time.enabled")) {
            if (truthy(flag)) found.add(flag);
        }
        if (present("app.demo.time.offset")) found.add("app.demo.time.offset");
        if (!found.isEmpty()) {
            throw new IllegalStateException("Refusing to start: local-only settings are present in hosted mode: " + String.join(", ", found)
                    + ". Remove them; hosted mode has no local sign-in, seeding or demonstration tooling.");
        }
    }

    private boolean present(String name) {
        String v = environment.getProperty(name);
        return v != null && !v.isBlank();
    }

    private boolean truthy(String name) {
        return Boolean.parseBoolean(environment.getProperty(name, "false").trim());
    }
}
