package com.portfolio.hrpayroll.security;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Phase 1 ships only local, synthetic-user authentication. Starting without the 'local' profile must fail
 * loudly, before any other bean is created, rather than run with missing or default security. A hosted identity
 * adapter is a later, separate phase.
 */
@Component
@Profile("!local")
class NonLocalProfileGuard implements BeanFactoryPostProcessor {
    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
        throw new IllegalStateException(
                "Refusing to start: Phase 1 supports only local development authentication. "
                        + "Activate the 'local' profile (SPRING_PROFILES_ACTIVE=local). No hosted identity adapter exists yet.");
    }
}
