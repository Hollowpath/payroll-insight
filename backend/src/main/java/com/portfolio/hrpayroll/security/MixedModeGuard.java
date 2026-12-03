package com.portfolio.hrpayroll.security;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * Refuses a deployment whose configuration asks for a different mode than its profile. The mode is a bean ({@link AuthMode}) chosen by
 * the profile, so a stray {@code app.auth.mode} setting would otherwise be silently ignored, which hides a mistake; a mixed
 * configuration must fail loudly instead. In 'local' only "local" is tolerated, in 'hosted' only "hosted".
 */
@Component
@Profile({"local", "hosted"})
class MixedModeGuard implements BeanFactoryPostProcessor, EnvironmentAware {
    private Environment environment;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
        String requested = environment.getProperty("app.auth.mode");
        String own = environment.acceptsProfiles(Profiles.of("hosted")) ? "hosted" : "local";
        if (requested != null && !requested.isBlank() && !own.equals(requested.trim())) {
            throw new IllegalStateException("Refusing to start: a mixed local/hosted configuration is not supported. "
                    + "The '" + own + "' profile cannot be combined with another authentication mode.");
        }
    }
}
