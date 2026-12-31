package com.portfolio.hrpayroll.hostedauth;

import com.portfolio.hrpayroll.security.AuthMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.stereotype.Component;

/**
 * The hosted readiness checks (design H-6, H-8, AH-14), run once the whole context exists and before the application serves or runs
 * anything. Any failed check stops startup; the message lists fixed reason codes, never a value. The gathered facts are plain data
 * ({@link Facts}) so every rule can be tested on its own, including "removing any one of them makes startup refuse".
 *
 * <ul>
 *   <li>{@code HOSTED_TABLES_MISSING}: the three hosted tables are not there (migration V15 not applied to this database).</li>
 *   <li>{@code HOSTED_SCHEMA_OUTDATED}: the tables are there but lack a column this version needs (migration V28 not applied).</li>
 *   <li>{@code LOCAL_USE_EVIDENCE}: the database has run local mode ({@link LocalUseEvidence}); a hosted deployment needs a dedicated one.</li>
 *   <li>{@code AUTH_MODE}: there is not exactly one {@link AuthMode} bean, or it is not HOSTED.</li>
 *   <li>{@code LOCAL_COMPONENT_PRESENT}: a local sign-in, token or seeding component exists in the context.</li>
 *   <li>{@code LINK_MAPPING_MISSING}: the identity-link store is not wired.</li>
 *   <li>Server mode only: {@code SECURITY_CHAIN} (not exactly one chain) and {@code CSRF_FILTER_MISSING} (the chain lacks the hosted
 *       session filter, which enforces origin and CSRF).</li>
 * </ul>
 */
@Component
@Profile("hosted & !maintenance")
class HostedStartupChecks implements SmartInitializingSingleton {
    static final List<String> TABLES = List.of("identity_link", "auth_login_transaction", "auth_session");
    private static final Set<String> LOCAL_CLASSES = Set.of("com.portfolio.hrpayroll.security.AuthController", "com.portfolio.hrpayroll.security.LocalJwtConfig",
            "com.portfolio.hrpayroll.security.SecurityConfig");

    /** What was found in the running context and database. */
    record Facts(boolean serverMode, boolean tablesPresent, boolean schemaCurrent, boolean localUseEvidence, int authModeBeans, AuthMode authMode, boolean localComponentPresent,
                 boolean linkMappingPresent, int securityChains, boolean chainHasSessionFilter) {}

    static List<String> failures(Facts f) {
        List<String> out = new ArrayList<>();
        if (!f.tablesPresent()) out.add("HOSTED_TABLES_MISSING");
        else if (!f.schemaCurrent()) out.add("HOSTED_SCHEMA_OUTDATED");
        if (f.localUseEvidence()) out.add("LOCAL_USE_EVIDENCE");
        if (f.authModeBeans() != 1 || f.authMode() != AuthMode.HOSTED) out.add("AUTH_MODE");
        if (f.localComponentPresent()) out.add("LOCAL_COMPONENT_PRESENT");
        if (!f.linkMappingPresent()) out.add("LINK_MAPPING_MISSING");
        if (f.serverMode()) {
            if (f.securityChains() != 1) out.add("SECURITY_CHAIN");
            else if (!f.chainHasSessionFilter()) out.add("CSRF_FILTER_MISSING");
        }
        return out;
    }

    private final ApplicationContext context;
    private final JdbcTemplate jdbc;
    private final Environment environment;

    HostedStartupChecks(ApplicationContext context, JdbcTemplate jdbc, Environment environment) {
        this.context = context;
        this.jdbc = jdbc;
        this.environment = environment;
    }

    @Override
    public void afterSingletonsInstantiated() {
        List<String> failed = failures(gather());
        if (!failed.isEmpty()) {
            throw new IllegalStateException("Refusing to start: hosted readiness check failed: " + String.join(", ", failed) + ".");
        }
    }

    private Facts gather() {
        boolean server = !environment.acceptsProfiles(Profiles.of("operator"));
        boolean tables = TABLES.stream().allMatch(t -> Boolean.TRUE.equals(jdbc.queryForObject("SELECT to_regclass(?) IS NOT NULL", Boolean.class, t)));
        boolean current = tables && Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM information_schema.columns "
                + "WHERE table_schema = current_schema() AND table_name = 'auth_login_transaction' AND column_name = 'cancelled_at')", Boolean.class));
        // The local-use query reads user_identity and audit_event, which exist in every schema; run it only when the hosted tables are
        // there so a missing migration is reported as that, not as a database error.
        boolean evidence = tables && LocalUseEvidence.present(jdbc);
        Map<String, AuthMode> modes = context.getBeansOfType(AuthMode.class);
        AuthMode mode = modes.size() == 1 ? modes.values().iterator().next() : null;
        boolean linkMapping = context.getBeanNamesForType(IdentityLinkStore.class).length == 1
                && (!server || context.getBeanNamesForType(EmployeeIdentityLinks.class).length == 1);
        Map<String, SecurityFilterChain> chains = server ? context.getBeansOfType(SecurityFilterChain.class) : Map.of();
        boolean sessionFilter = chains.size() == 1 && chains.values().iterator().next().getFilters().stream().anyMatch(HostedSessionFilter.class::isInstance);
        return new Facts(server, tables, current, evidence, modes.size(), mode, localComponentPresent(), linkMapping, chains.size(), sessionFilter);
    }

    private boolean localComponentPresent() {
        if (context.getBeanNamesForType(JwtDecoder.class).length > 0 || context.getBeanNamesForType(JwtEncoder.class).length > 0) return true;
        for (String name : context.getBeanDefinitionNames()) {
            Class<?> type = context.getType(name);
            if (type != null && (LOCAL_CLASSES.contains(type.getName()) || type.getName().startsWith("com.portfolio.hrpayroll.seed."))) return true;
        }
        return false;
    }
}
