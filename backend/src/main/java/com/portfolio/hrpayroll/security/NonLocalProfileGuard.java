package com.portfolio.hrpayroll.security;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * Exactly one authentication mode, decided before any other bean is created. The 'local' profile is the local-development mode
 * (synthetic users, bearer token); the 'hosted' profile is the cookie-session mode with an external provider. Neither, or both, is
 * refused: the application never falls back from one mode to the other, and a half-configured mix never starts.
 *
 * <p>The 'operator' profile selects the one-shot operator command and only exists on top of 'hosted'. It is refused with 'local' or
 * on its own. (The hosted-only readiness checks, settings validation and database checks run later, in the hosted configuration.)
 */
@Component
class NonLocalProfileGuard implements BeanFactoryPostProcessor, EnvironmentAware {
    private Environment environment;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
        boolean local = environment.acceptsProfiles(Profiles.of("local"));
        boolean hosted = environment.acceptsProfiles(Profiles.of("hosted"));
        boolean operator = environment.acceptsProfiles(Profiles.of("operator"));
        boolean maintenance = environment.acceptsProfiles(Profiles.of("maintenance"));
        if (local && hosted) {
            throw new IllegalStateException("Refusing to start: the 'local' and 'hosted' profiles cannot be combined. "
                    + "Exactly one authentication mode must be active.");
        }
        if (!local && !hosted) {
            throw new IllegalStateException("Refusing to start: exactly one authentication mode must be active. Activate the 'local' profile "
                    + "for local development (SPRING_PROFILES_ACTIVE=local) or the 'hosted' profile with its provider settings. "
                    + "There is no default mode.");
        }
        if (operator && !hosted) {
            throw new IllegalStateException("Refusing to start: the 'operator' profile is only valid together with 'hosted', and never with 'local'.");
        }
        if (maintenance && !hosted) {
            throw new IllegalStateException("Refusing to start: the 'maintenance' profile is only valid together with 'hosted', and never with 'local'.");
        }
        boolean rehearsal = environment.acceptsProfiles(Profiles.of("rehearsal"));
        if (rehearsal && (!hosted || operator || maintenance)) {
            throw new IllegalStateException("Refusing to start: the 'rehearsal' profile is only valid together with 'hosted' on the running server, never with 'local' "
                    + "or with a one-shot 'operator' or 'maintenance' command.");
        }
        if (operator && maintenance) {
            throw new IllegalStateException("Refusing to start: the 'operator' and 'maintenance' profiles cannot be combined; each is its own one-shot command.");
        }
    }
}
