package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.portfolio.hrpayroll.audit.AuditService;
import com.portfolio.hrpayroll.common.OperationalClock;
import com.portfolio.hrpayroll.employee.MeService;
import com.portfolio.hrpayroll.hostedauth.Attestation;
import com.portfolio.hrpayroll.hostedauth.CsrfTokens;
import com.portfolio.hrpayroll.hostedauth.EmployeeIdentityLinks;
import com.portfolio.hrpayroll.hostedauth.HostedAuthSettings;
import com.portfolio.hrpayroll.hostedauth.HostedProvisioning;
import com.portfolio.hrpayroll.hostedauth.HostedProvisioning.Result;
import com.portfolio.hrpayroll.hostedauth.HostedSessionEndpoints;
import com.portfolio.hrpayroll.hostedauth.HostedSessionFilter;
import com.portfolio.hrpayroll.hostedauth.HostedSessions;
import com.portfolio.hrpayroll.hostedauth.IdentityLinkEndpoints;
import com.portfolio.hrpayroll.hostedauth.IdentityLinkStore;
import com.portfolio.hrpayroll.hostedauth.LoginTransactionStore;
import com.portfolio.hrpayroll.hostedauth.ProvisioningRefused;
import com.portfolio.hrpayroll.hostedauth.ProvisioningRefused.Reason;
import com.portfolio.hrpayroll.hostedauth.SessionStore;
import com.portfolio.hrpayroll.security.HostedSecurityChain;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.context.annotation.Primary;
import com.portfolio.hrpayroll.security.AuthMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;

/**
 * Hosted identity provisioning against PostgreSQL in a test-only context (the startup guard is untouched): the operator-only path
 * for the first Admin and the Officer's link, Admin link management limited to Employee accounts, atomic audit, concurrency,
 * evidence of local use, and passwordless account creation (the AuthMode bean is overridden to HOSTED for this test class only).
 */
@Import(HostedProvisioningIT.Wiring.class)
class HostedProvisioningIT extends IntegrationTestBase {
    static final String ISSUER = "https://idp.example.invalid/pool-1";
    static final String ORIGIN = "https://app.example.invalid";
    static final HostedAuthPersistenceIT.TestClock CLOCK = new HostedAuthPersistenceIT.TestClock();
    static final Set<String> EVIDENCE = Set.of("EVD_IN_PERSON", "EVD_VIDEO");
    static final String AUDIT_FAIL_FN = "CREATE FUNCTION test_fail_audit() RETURNS trigger AS $$ BEGIN RAISE EXCEPTION 'audit unavailable'; END $$ LANGUAGE plpgsql";
    static final String AUDIT_FAIL_TRIGGER = "CREATE TRIGGER test_fail_audit BEFORE INSERT ON audit_event FOR EACH ROW "
            + "WHEN (NEW.action LIKE 'HOSTED_%' OR NEW.action LIKE 'IDENTITY_LINK_%') EXECUTE FUNCTION test_fail_audit()";

    @TestConfiguration
    static class Wiring {
        /** The one mode bean: passwordless creation follows it (the local bean stays, this one is primary). */
        @Bean @Primary AuthMode hostedAuthMode() { return AuthMode.HOSTED; }
        @Bean HostedAuthSettings hostedSettings() {
            return new HostedAuthSettings(ISSUER, "synthetic-client-id", "synthetic-" + UUID.randomUUID(), URI.create(ORIGIN + "/api/auth/hosted/callback"),
                    URI.create("https://idp.example.invalid/oauth2/authorize"), URI.create("https://idp.example.invalid/oauth2/token"), new byte[32],
                    Duration.ofSeconds(2), Duration.ofSeconds(60), new byte[32], ORIGIN, URI.create("https://idp.example.invalid/logout"),
                    URI.create(ORIGIN + "/signed-out"));
        }
        @Bean IdentityLinkStore hostedLinks(JdbcTemplate jdbc) { return new IdentityLinkStore(jdbc, new OperationalClock(CLOCK)); }
        @Bean LoginTransactionStore hostedTransactions(JdbcTemplate jdbc) { return new LoginTransactionStore(jdbc, new OperationalClock(CLOCK)); }
        @Bean SessionStore hostedSessionStore(JdbcTemplate jdbc) { return new SessionStore(jdbc, new OperationalClock(CLOCK)); }
        @Bean HostedSessions hostedSessions(SessionStore store, AuditService audit, PlatformTransactionManager tm, HostedAuthSettings s) {
            return new HostedSessions(store, audit, new TransactionTemplate(tm), s.issuer());
        }
        @Bean TestSessionEndpoints hostedSessionEndpoints(HostedSessions sessions, MeService me, HostedAuthSettings s) { return new TestSessionEndpoints(sessions, me, s); }
        @Bean HostedProvisioning hostedProvisioning(JdbcTemplate jdbc, PlatformTransactionManager tm, AuditService audit, IdentityLinkStore links) {
            return new HostedProvisioning(jdbc, new TransactionTemplate(tm), audit, links, new OperationalClock(CLOCK), ISSUER, EVIDENCE);
        }
        @Bean EmployeeIdentityLinks employeeLinks(JdbcTemplate jdbc, PlatformTransactionManager tm, AuditService audit, IdentityLinkStore links) {
            return new EmployeeIdentityLinks(jdbc, new TransactionTemplate(tm), audit, links, ISSUER);
        }
        @Bean TestLinkEndpoints linkEndpoints(EmployeeIdentityLinks links) { return new TestLinkEndpoints(links); }
    }

    @RestController
    static class TestSessionEndpoints extends HostedSessionEndpoints {
        TestSessionEndpoints(HostedSessions sessions, MeService me, HostedAuthSettings settings) { super(sessions, me, settings); }
    }

    @RestController
    static class TestLinkEndpoints extends IdentityLinkEndpoints {
        TestLinkEndpoints(EmployeeIdentityLinks links) { super(links); }
    }

    @Autowired WebApplicationContext wac;
    @Autowired ObjectProvider<HttpSecurity> httpSecurity;
    @Autowired HostedAuthSettings settings;
    @Autowired LoginTransactionStore transactions;
    @Autowired SessionStore sessionStore;
    @Autowired HostedSessions hostedSessions;
    @Autowired HostedProvisioning provisioning;

    MockMvc hosted;
    ListAppender<ILoggingEvent> logs;
    Logger root;
    String adminSubject;
    String officerSubject;
    final List<String> everySubject = new ArrayList<>();
    Signed admin;
    Signed employeeSession;
    UUID officerId;
    UUID employeeAId;
    UUID employeeBId;

    record Signed(HostedTestSupport.Credential cookie, String csrf, UUID sessionId, UUID account) {}

    @BeforeEach
    void setUp() throws Exception {
        CLOCK.set(HostedAuthPersistenceIT.T0);
        HostedSessionFilter filter = new HostedSessionFilter(sessionStore, settings, json);
        var chain = HostedSecurityChain.build(httpSecurity.getObject(), filter, wac.getBean(AuthenticationEntryPoint.class), wac.getBean(AccessDeniedHandler.class));
        hosted = MockMvcBuilders.webAppContextSetup(wac).addFilters(new FilterChainProxy(chain)).build();
        adminSubject = subject();
        officerSubject = subject();
        root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        logs = new ListAppender<>();
        logs.start();
        root.addAppender(logs);
        ((Logger) LoggerFactory.getLogger("com.portfolio.hrpayroll.hostedauth")).setLevel(Level.TRACE);
    }

    @AfterEach
    void detach() {
        root.detachAppender(logs);
        ((Logger) LoggerFactory.getLogger("com.portfolio.hrpayroll.hostedauth")).setLevel(null);
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------

    String subject() {
        String s = "synthetic-subject-" + UUID.randomUUID();
        everySubject.add(s);
        return s;
    }

    static Attestation att() { return new Attestation("operator-1", "EVD_IN_PERSON", "CHK-2026-001", true); }

    Result provisionAdmin(String subject) { return provisioning.provisionAdmin(ISSUER, subject, "admin@example.invalid", "Hosted Admin", att()); }

    UUID idOf(String email) { return OWNER_JDBC.queryForObject("SELECT id FROM user_identity WHERE email = ?", UUID.class, email); }

    UUID activeLink(UUID account) { return OWNER_JDBC.queryForObject("SELECT id FROM identity_link WHERE user_identity_id = ? AND status = 'ACTIVE'", UUID.class, account); }

    Signed signInWithLink(UUID link) {
        HostedTestSupport.Credential cookie = HostedTestSupport.signIn(transactions, hostedSessions, settings.csrfKey(), link);
        UUID sessionId = OWNER_JDBC.queryForObject("SELECT id FROM auth_session WHERE login_transaction_id = ?", UUID.class,
                HostedTestSupport.transactionOf(cookie.proofName()));
        return new Signed(cookie, CsrfTokens.forSession(settings.csrfKey(), sessionId), sessionId,
                OWNER_JDBC.queryForObject("SELECT user_identity_id FROM identity_link WHERE id = ?", UUID.class, link));
    }

    MockHttpServletRequestBuilder withCookie(MockHttpServletRequestBuilder b, Signed s) { return b.cookie(s.cookie().cookies()).header(HostedSessionFilter.EXPECTED_ACCOUNT_HEADER, s.account().toString()); }

    MockHttpServletRequestBuilder unsafe(String path, Signed s, Object body) throws Exception {
        return withCookie(post(path), s).header(HttpHeaders.ORIGIN, ORIGIN).header(HostedSessionFilter.CSRF_HEADER, s.csrf())
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
    }

    MvcResult run(MockHttpServletRequestBuilder b) throws Exception { return hosted.perform(b).andReturn(); }

    int status(MockHttpServletRequestBuilder b) throws Exception { return run(b).getResponse().getStatus(); }

    int link(Signed caller, UUID account, String subject) throws Exception {
        return status(unsafe("/api/identity-links", caller, Map.of("userId", account, "subject", subject)));
    }

    int revoke(Signed caller, UUID account, String reason) throws Exception {
        return status(unsafe("/api/identity-links/" + account + "/revoke", caller, Map.of("reason", reason)));
    }

    void bootstrapAdminOnly() throws Exception {
        assertThat(provisionAdmin(adminSubject)).isEqualTo(Result.CREATED);
        admin = signInWithLink(activeLink(idOf("admin@example.invalid")));
    }

    UUID createViaApi(String name, String identity, String email, String role) throws Exception {
        MvcResult r = run(unsafe("/api/employees", admin, validCreateBody(name, identity, email, role)));
        assertThat(r.getResponse().getStatus()).isEqualTo(201);
        return idOf(email);
    }

    /** The real order: the operator provisions the Admin; the Admin creates the employees (no password); the operator links the Officer. */
    void bootstrap() throws Exception {
        bootstrapAdminOnly();
        officerId = createViaApi("Test Officer", OFFICER_IDENTITY, "officer@example.invalid", "PAYROLL_OFFICER");
        employeeAId = createViaApi("Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid", "EMPLOYEE");
        employeeBId = createViaApi("Test Employee B", EMPLOYEE_B_IDENTITY, "b@example.invalid", "EMPLOYEE");
        assertThat(provisioning.linkOfficer(ISSUER, officerSubject, att())).isEqualTo(Result.CREATED);
    }

    void linkEmployeeBAndSignIn() throws Exception {
        assertThat(link(admin, employeeBId, subject())).isEqualTo(201);
        employeeSession = signInWithLink(activeLink(employeeBId));
    }

    String state() {
        return OWNER_JDBC.queryForObject("SELECT (SELECT count(*) FROM user_identity) || '/' || (SELECT count(*) FROM identity_link) || '/' || (SELECT count(*) FROM audit_event)", String.class);
    }

    long auditCount(String action) { return OWNER_JDBC.queryForObject("SELECT count(*) FROM audit_event WHERE action = ?", Long.class, action); }

    ProvisioningRefused refusal(Runnable r) {
        Throwable t = org.assertj.core.api.Assertions.catchThrowable(r::run);
        assertThat(t).isInstanceOf(ProvisioningRefused.class);
        return (ProvisioningRefused) t;
    }

    String logText() {
        return String.join("\n", logs.list.stream().map(e -> e.getFormattedMessage() + (e.getThrowableProxy() == null ? "" : e.getThrowableProxy().getMessage())).toList());
    }

    void assertNoSubjectAnywhere(String... extra) {
        String audit = OWNER_JDBC.queryForObject("SELECT coalesce(string_agg(summary::text || actor_label || action, ' '), '') FROM audit_event", String.class);
        for (String s : everySubject) {
            assertThat(logText()).as("logs").doesNotContain(s);
            assertThat(audit).as("audit").doesNotContain(s);
        }
        for (String e : extra) {
            assertThat(logText()).doesNotContain(e);
            assertThat(audit).doesNotContain(e);
        }
    }

    private List<Object> concurrently(int n, Callable<Object> task) throws Exception {
        return HostedAuthPersistenceIT.runConcurrently(n, () -> {
            try { return task.call(); } catch (RuntimeException e) { return e; }
        });
    }

    // ---- bootstrap ---------------------------------------------------------------------------------------------------

    @Test
    void theOperatorBootstrapsTheAdminAndLinksTheOfficerWithAnAuditedAttestation() throws Exception {
        bootstrap();
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM user_identity WHERE password_hash IS NOT NULL", Long.class)).as("no account holds a password").isZero();
        assertThat(OWNER_JDBC.queryForObject("SELECT role || ':' || (employee_id IS NULL) FROM user_identity WHERE email = 'admin@example.invalid'", String.class)).isEqualTo("ADMIN:true");
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM identity_link WHERE status = 'ACTIVE' AND created_by IS NULL", Long.class)).isEqualTo(2);   // the operator's links

        for (String action : List.of("HOSTED_ADMIN_PROVISIONED", "HOSTED_OFFICER_LINKED")) {
            Map<String, Object> row = OWNER_JDBC.queryForMap("SELECT actor_label, summary::text AS s FROM audit_event WHERE action = ?", action);
            assertThat(row.get("actor_label")).isEqualTo("HOSTED_OPERATOR");
            JsonNode s = json.readTree((String) row.get("s"));
            assertThat(s.get("operator").asText()).isEqualTo("operator-1");
            assertThat(s.get("evidenceCode").asText()).isEqualTo("EVD_IN_PERSON");
            assertThat(s.get("attestationReference").asText()).isEqualTo("CHK-2026-001");
            assertThat(s.get("confirmed").asBoolean()).isTrue();
            assertThat(s.get("subjectFingerprint").asText()).matches("[0-9a-f]{12}");
        }
        assertThat(json.readTree(OWNER_JDBC.queryForObject("SELECT summary::text FROM audit_event WHERE action = 'HOSTED_OFFICER_LINKED'", String.class))
                .get("adminSubjectFingerprint").asText()).matches("[0-9a-f]{12}");
        Signed officer = signInWithLink(activeLink(officerId));
        assertThat(json.readTree(run(withCookie(get("/api/auth/me"), officer)).getResponse().getContentAsString()).get("role").asText()).isEqualTo("PAYROLL_OFFICER");
        assertNoSubjectAnywhere("admin@example.invalid", "officer@example.invalid");
    }

    @Test
    void creatingAnEmployeeInHostedModeIsPasswordlessAndReturnsNoPassword() throws Exception {
        bootstrapAdminOnly();
        MvcResult r = run(unsafe("/api/employees", admin, validCreateBody("Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid", "EMPLOYEE")));
        assertThat(r.getResponse().getStatus()).isEqualTo(201);
        JsonNode body = json.readTree(r.getResponse().getContentAsString());
        assertThat(body.has("initialPassword")).isTrue();
        assertThat(body.get("initialPassword").isNull()).isTrue();
        assertThat(OWNER_JDBC.queryForObject("SELECT password_hash IS NULL FROM user_identity WHERE email = 'a@example.invalid'", Boolean.class)).isTrue();
        assertThat(auditCount("EMPLOYEE_CREATED")).isEqualTo(1);
        // The local endpoint treats the passwordless account exactly like an unknown email.
        String attempt = json.writeValueAsString(Map.of("email", "a@example.invalid", "password", "anything-at-all-123"));
        String unknown = json.writeValueAsString(Map.of("email", "nobody@example.invalid", "password", "anything-at-all-123"));
        MvcResult login = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(attempt)).andReturn();
        MvcResult wrong = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(unknown)).andReturn();
        assertThat(login.getResponse().getStatus()).isEqualTo(401);
        assertThat(login.getResponse().getContentAsString()).isEqualTo(wrong.getResponse().getContentAsString());
        assertThat(identityService.passwordMatches("a@example.invalid", "anything-at-all-123")).isFalse();
    }

    @Test
    void anIncompleteAttestationRefusesAndWritesNothing() throws Exception {
        String before = state();
        List<Attestation> bad = List.of(
                new Attestation(null, "EVD_IN_PERSON", "CHK-1", true), new Attestation("", "EVD_IN_PERSON", "CHK-1", true),
                new Attestation("operator-1", null, "CHK-1", true), new Attestation("operator-1", "NOT_ON_THE_LIST", "CHK-1", true),
                new Attestation("operator-1", "EVD_IN_PERSON", null, true), new Attestation("operator-1", "EVD_IN_PERSON", "has spaces and a name", true),
                new Attestation("operator-1", "EVD_IN_PERSON", "CHK-1", false), new Attestation("x".repeat(65), "EVD_IN_PERSON", "CHK-1", true));
        for (Attestation a : bad) {
            assertThat(refusal(() -> provisioning.provisionAdmin(ISSUER, adminSubject, "admin@example.invalid", "Hosted Admin", a)).reason()).isEqualTo(Reason.ATTESTATION_INCOMPLETE);
        }
        assertThat(state()).isEqualTo(before);
        bootstrapAdminOnly();
        officerId = createViaApi("Test Officer", OFFICER_IDENTITY, "officer@example.invalid", "PAYROLL_OFFICER");
        String afterSetup = state();
        for (Attestation a : bad) {
            assertThat(refusal(() -> provisioning.linkOfficer(ISSUER, officerSubject, a)).reason()).isEqualTo(Reason.ATTESTATION_INCOMPLETE);
        }
        assertThat(state()).isEqualTo(afterSetup);
    }

    @Test
    void theAdminAndOfficerMustBeDifferentSignInsAndNeitherMayAlreadyBeLinked() throws Exception {
        bootstrapAdminOnly();
        officerId = createViaApi("Test Officer", OFFICER_IDENTITY, "officer@example.invalid", "PAYROLL_OFFICER");
        employeeAId = createViaApi("Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid", "EMPLOYEE");
        String before = state();
        assertThat(refusal(() -> provisioning.linkOfficer(ISSUER, adminSubject, att())).reason()).isEqualTo(Reason.SAME_SUBJECT);
        assertThat(refusal(() -> provisioning.linkOfficer(ISSUER, adminSubject.toUpperCase(), att())).reason()).isEqualTo(Reason.SAME_SUBJECT);   // case-folded too
        assertThat(state()).isEqualTo(before);

        String shared = subject();                                                       // already linked to an Employee
        assertThat(link(admin, employeeAId, shared)).isEqualTo(201);
        String withLink = state();
        assertThat(refusal(() -> provisioning.linkOfficer(ISSUER, shared, att())).reason()).isEqualTo(Reason.SUBJECT_IN_USE);
        assertThat(state()).isEqualTo(withLink);

        OWNER_JDBC.update("UPDATE user_identity SET active = false WHERE id = ?", officerId);     // the Officer account must be an existing, active employee account
        assertThat(refusal(() -> provisioning.linkOfficer(ISSUER, officerSubject, att())).reason()).isEqualTo(Reason.OFFICER_ACCOUNT_MISSING);
        OWNER_JDBC.update("UPDATE user_identity SET active = true WHERE id = ?", officerId);
        assertThat(provisioning.linkOfficer(ISSUER, officerSubject, att())).isEqualTo(Result.CREATED);
        assertNoSubjectAnywhere();
    }

    @Test
    void theOfficerCannotBeLinkedBeforeTheAdminAndTheInputsAreChecked() {
        assertThat(refusal(() -> provisioning.linkOfficer(ISSUER, officerSubject, att())).reason()).isEqualTo(Reason.ADMIN_NOT_PROVISIONED);
        assertThat(refusal(() -> provisioning.provisionAdmin("https://other.example.invalid/pool", adminSubject, "admin@example.invalid", "Hosted Admin", att())).reason())
                .isEqualTo(Reason.ISSUER_MISMATCH);
        assertThat(refusal(() -> provisioning.provisionAdmin(ISSUER, "has space", "admin@example.invalid", "Hosted Admin", att())).reason()).isEqualTo(Reason.INVALID_INPUT);
        assertThat(refusal(() -> provisioning.provisionAdmin(ISSUER, adminSubject, "not-an-email", "Hosted Admin", att())).reason()).isEqualTo(Reason.INVALID_INPUT);
        assertThat(state()).isEqualTo("0/0/0");
    }

    @Test
    void aRepeatRunIsANoOpAndReplacementIsRefusedPendingTheOwnersDecision() throws Exception {
        bootstrap();
        String before = state();
        assertThat(provisionAdmin(adminSubject)).isEqualTo(Result.NO_CHANGE);
        assertThat(provisioning.linkOfficer(ISSUER, officerSubject, att())).isEqualTo(Result.NO_CHANGE);
        assertThat(state()).isEqualTo(before);
        assertThat(refusal(() -> provisionAdmin(subject())).reason()).isEqualTo(Reason.ADMIN_EXISTS);                         // lost-Admin replacement: not available
        assertThat(refusal(() -> provisioning.linkOfficer(ISSUER, subject(), att())).reason()).isEqualTo(Reason.OFFICER_EXISTS);
        assertThat(state()).isEqualTo(before);
        assertThat(auditCount("HOSTED_ADMIN_PROVISIONED")).isEqualTo(1);
        assertThat(auditCount("HOSTED_OFFICER_LINKED")).isEqualTo(1);
    }

    // ---- evidence of local use -----------------------------------------------------------------------------------------

    @Test
    void aDatabaseWithEvidenceOfLocalUseIsRefusedForBothOperatorActions() throws Exception {
        OWNER_JDBC.update("INSERT INTO user_identity (id, email, password_hash, role, employee_id, display_name, active, created_at) "
                + "VALUES (?, 'old@example.invalid', 'not-a-real-hash', 'ADMIN', NULL, 'Old', false, now())", UUID.randomUUID());      // a password hash, even on an inactive account
        assertThat(refusal(() -> provisionAdmin(adminSubject)).reason()).isEqualTo(Reason.LOCAL_DATABASE);
        assertThat(state()).isEqualTo("1/0/0");
        OWNER_JDBC.update("DELETE FROM user_identity");

        for (String[] evidence : new String[][] {{"LOCAL_SEED", "X"}, {"PAYROLL_DEMO_PLAN", "X"}, {"PAYROLL_FIXTURE_SEED", "X"},
                {"TEST", "ADMIN_IDENTITY_CREATED"}, {"TEST", "PASSWORD_RESET"}}) {
            OWNER_JDBC.execute("TRUNCATE audit_event");
            OWNER_JDBC.update("INSERT INTO audit_event (id, occurred_at, actor_label, action, target_type, target_id, summary) VALUES (?, now(), ?, ?, 'X', ?, '{}')",
                    UUID.randomUUID(), evidence[0], evidence[1], UUID.randomUUID());
            assertThat(refusal(() -> provisionAdmin(adminSubject)).reason()).as(evidence[0] + "/" + evidence[1]).isEqualTo(Reason.LOCAL_DATABASE);
            assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM user_identity", Long.class)).isZero();
        }
        OWNER_JDBC.execute("TRUNCATE audit_event");

        bootstrapAdminOnly();                                                            // evidence that appears after a clean bootstrap blocks the Officer link
        officerId = createViaApi("Test Officer", OFFICER_IDENTITY, "officer@example.invalid", "PAYROLL_OFFICER");
        OWNER_JDBC.update("INSERT INTO audit_event (id, occurred_at, actor_label, action, target_type, target_id, summary) VALUES (?, now(), 'LOCAL_SEED', 'X', 'X', ?, '{}')",
                UUID.randomUUID(), UUID.randomUUID());
        String before = state();
        assertThat(refusal(() -> provisioning.linkOfficer(ISSUER, officerSubject, att())).reason()).isEqualTo(Reason.LOCAL_DATABASE);
        assertThat(state()).isEqualTo(before);
    }

    // ---- atomic with audit; concurrency ---------------------------------------------------------------------------------

    @Test
    void provisioningAndItsAuditAreOneTransaction() throws Exception {
        OWNER_JDBC.execute(AUDIT_FAIL_FN);
        OWNER_JDBC.execute(AUDIT_FAIL_TRIGGER);
        try {
            assertThatThrownBy(() -> provisionAdmin(adminSubject)).isInstanceOf(RuntimeException.class);
            assertThat(state()).as("no account, link or audit row remains").isEqualTo("0/0/0");
        } finally {
            OWNER_JDBC.execute("DROP TRIGGER test_fail_audit ON audit_event");
            OWNER_JDBC.execute("DROP FUNCTION test_fail_audit()");
        }
        bootstrapAdminOnly();
        officerId = createViaApi("Test Officer", OFFICER_IDENTITY, "officer@example.invalid", "PAYROLL_OFFICER");
        employeeAId = createViaApi("Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid", "EMPLOYEE");
        OWNER_JDBC.execute(AUDIT_FAIL_FN);
        OWNER_JDBC.execute(AUDIT_FAIL_TRIGGER);
        try {
            String before = state();
            assertThatThrownBy(() -> provisioning.linkOfficer(ISSUER, officerSubject, att())).isInstanceOf(RuntimeException.class);
            assertThat(link(admin, employeeAId, subject())).isEqualTo(500);
            assertThat(state()).as("the Officer link and the Employee link both rolled back").isEqualTo(before);
        } finally {
            OWNER_JDBC.execute("DROP TRIGGER test_fail_audit ON audit_event");
            OWNER_JDBC.execute("DROP FUNCTION test_fail_audit()");
        }
        assertThat(provisioning.linkOfficer(ISSUER, officerSubject, att())).isEqualTo(Result.CREATED);      // the retry simply works
    }


    @Test
    void concurrentAdminProvisioningCreatesOneAdminOneLinkOneAudit() throws Exception {
        List<Object> different = concurrently(8, () -> provisionAdmin(subject()));
        assertThat(different.stream().filter(o -> o == Result.CREATED)).hasSize(1);
        assertThat(different.stream().filter(o -> o instanceof ProvisioningRefused p && p.reason() == Reason.ADMIN_EXISTS)).hasSize(7);
        assertThat(state()).isEqualTo("1/1/1");

        OWNER_JDBC.execute("TRUNCATE audit_event, user_identity CASCADE");
        String same = subject();
        List<Object> sameSubject = concurrently(8, () -> provisionAdmin(same));
        // The contract: exactly one creation and seven idempotent repeats, whatever the interleaving (no refusal for the same subject).
        assertThat(sameSubject.stream().filter(o -> o == Result.CREATED)).as("outcomes: " + sameSubject).hasSize(1);
        assertThat(sameSubject.stream().filter(o -> o == Result.NO_CHANGE)).as("outcomes: " + sameSubject).hasSize(7);
        assertThat(state()).isEqualTo("1/1/1");
        assertNoSubjectAnywhere();
    }

    @Test
    void concurrentOfficerAndEmployeeLinkingLeaveOneActiveLinkEach() throws Exception {
        bootstrapAdminOnly();
        officerId = createViaApi("Test Officer", OFFICER_IDENTITY, "officer@example.invalid", "PAYROLL_OFFICER");
        employeeAId = createViaApi("Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid", "EMPLOYEE");
        employeeBId = createViaApi("Test Employee B", EMPLOYEE_B_IDENTITY, "b@example.invalid", "EMPLOYEE");
        List<Object> officer = concurrently(6, () -> provisioning.linkOfficer(ISSUER, subject(), att()));
        assertThat(officer.stream().filter(o -> o == Result.CREATED)).hasSize(1);
        assertThat(officer.stream().filter(o -> o instanceof ProvisioningRefused p && p.reason() == Reason.OFFICER_EXISTS)).hasSize(5);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM identity_link WHERE user_identity_id = ? AND status = 'ACTIVE'", Long.class, officerId)).isEqualTo(1);

        String shared = subject();                                                       // one subject offered for two employees at once
        List<Object> two = concurrently(6, () -> link(admin, employeeAId, shared) == 201 ? 201 : link(admin, employeeBId, shared));
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM identity_link WHERE subject = ? AND status = 'ACTIVE'", Long.class, shared)).isEqualTo(1);
        assertThat(two.stream().filter(o -> o.equals(201)).count()).as("exactly one request created it").isEqualTo(1);
        assertThat(two.stream().filter(o -> o.equals(409)).count()).isEqualTo(5);

        List<Object> many = concurrently(6, () -> link(admin, employeeBId, subject()));      // one employee with many subjects at once
        assertThat(many.stream().filter(o -> o.equals(201)).count() + OWNER_JDBC.queryForObject("SELECT count(*) FROM identity_link WHERE user_identity_id = ? AND subject = ?", Long.class, employeeBId, shared)).isLessThanOrEqualTo(1);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM identity_link WHERE user_identity_id = ? AND status = 'ACTIVE'", Long.class, employeeBId)).isLessThanOrEqualTo(1);
        assertThat(auditCount("IDENTITY_LINK_CREATED")).isEqualTo(OWNER_JDBC.queryForObject("SELECT count(*) FROM identity_link WHERE created_by IS NOT NULL", Long.class));
    }

    // ---- Admin link management, Employee accounts only ------------------------------------------------------------------

    @Test
    void theAdminLinksAnEmployeeWhoCanThenSignInAndDuplicatesAreRefused() throws Exception {
        bootstrap();
        String sub = subject();
        MvcResult linked = run(unsafe("/api/identity-links", admin, Map.of("userId", employeeAId, "subject", sub)));
        assertThat(linked.getResponse().getStatus()).isEqualTo(201);
        assertThat(linked.getResponse().getContentAsString()).doesNotContain(sub);
        Signed employee = signInWithLink(activeLink(employeeAId));
        assertThat(json.readTree(run(withCookie(get("/api/auth/me"), employee)).getResponse().getContentAsString()).get("role").asText()).isEqualTo("EMPLOYEE");

        assertThat(link(admin, employeeAId, subject())).as("the account already has a link").isEqualTo(409);
        assertThat(link(admin, employeeBId, sub)).as("the subject is already linked").isEqualTo(409);
        assertThat(link(admin, employeeBId, adminSubject)).as("the Admin's subject is linked too").isEqualTo(409);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM identity_link WHERE status = 'ACTIVE'", Long.class)).isEqualTo(3);   // Admin, Officer, Employee A
        assertThat(auditCount("IDENTITY_LINK_CREATED")).isEqualTo(1);
    }

    @Test
    void revokingALinkTakesEffectOnTheNextRequestAndNeedsAReason() throws Exception {
        bootstrap();
        String sub = subject();
        assertThat(link(admin, employeeAId, sub)).isEqualTo(201);
        UUID link = activeLink(employeeAId);
        Signed employee = signInWithLink(link);
        Signed second = signInWithLink(link);

        assertThat(revoke(admin, employeeAId, "   ")).isEqualTo(400);
        assertThat(status(withCookie(get("/api/auth/me"), employee))).as("a refused request changed nothing").isEqualTo(200);

        String reason = "left the company; ticket 12345 (synthetic)";
        assertThat(revoke(admin, employeeAId, "  " + reason + "  ")).isEqualTo(200);
        assertThat(status(withCookie(get("/api/auth/me"), employee))).as("effective on the next request").isEqualTo(401);
        assertThat(status(withCookie(get("/api/auth/me"), second))).isEqualTo(401);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_session WHERE identity_link_id = ? AND revoked_reason = 'LINK_REVOKED'", Long.class, link)).isEqualTo(2);
        assertThat(OWNER_JDBC.queryForObject("SELECT revoke_reason FROM identity_link WHERE id = ?", String.class, link)).isEqualTo(reason);   // trimmed, kept on the link only
        assertThat(revoke(admin, employeeAId, "again")).as("nothing active is left").isEqualTo(404);

        assertThat(link(admin, employeeBId, sub)).as("a revoked subject needs a new, explicit link").isEqualTo(201);
        assertThat(status(withCookie(get("/api/auth/me"), employee))).as("old sessions stay dead").isEqualTo(401);
        assertThat(auditCount("IDENTITY_LINK_CREATED")).isEqualTo(2);
        assertThat(auditCount("IDENTITY_LINK_REVOKED")).isEqualTo(1);
        for (String text : OWNER_JDBC.queryForList("SELECT summary::text FROM audit_event WHERE action LIKE 'IDENTITY_LINK_%'", String.class)) {
            assertThat(text).doesNotContain(sub).doesNotContain("ticket").contains("subjectFingerprint");
        }
        assertNoSubjectAnywhere("ticket 12345");
    }

    @Test
    void requestsTargetingTheAdminOrOfficerAreRefusedAndAuditedForEveryCaller() throws Exception {
        bootstrap();
        UUID adminId = idOf("admin@example.invalid");
        UUID officerLink = activeLink(officerId);
        Signed officer = signInWithLink(officerLink);
        linkEmployeeBAndSignIn();
        String linksBefore = OWNER_JDBC.queryForObject("SELECT string_agg(id || status, ',' ORDER BY id) FROM identity_link", String.class);
        for (UUID target : List.of(adminId, officerId)) {
            for (Signed caller : List.of(admin, officer, employeeSession)) {
                long audits = auditCount("IDENTITY_LINK_REFUSED");
                assertThat(link(caller, target, subject())).isEqualTo(403);
                assertThat(revoke(caller, target, "attempt")).isEqualTo(403);
                assertThat(auditCount("IDENTITY_LINK_REFUSED")).isEqualTo(audits + 2);
            }
        }
        assertThat(OWNER_JDBC.queryForObject("SELECT string_agg(id || status, ',' ORDER BY id) FROM identity_link", String.class)).as("no link changed").isEqualTo(linksBefore);
        assertThat(status(withCookie(get("/api/auth/me"), officer))).as("the Officer's session is intact").isEqualTo(200);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM audit_event WHERE action = 'IDENTITY_LINK_REFUSED' AND summary->>'reason' = 'TARGET_NOT_EMPLOYEE' AND actor_label = 'ADMIN'", Long.class)).isEqualTo(4);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM audit_event WHERE action = 'IDENTITY_LINK_REFUSED' AND summary->>'reason' = 'NOT_ADMIN'", Long.class)).isEqualTo(8);
        assertNoSubjectAnywhere();
    }

    @Test
    void officerAndEmployeeCallersCannotManageEmployeeLinksEither() throws Exception {
        bootstrap();
        Signed officer = signInWithLink(activeLink(officerId));
        linkEmployeeBAndSignIn();
        assertThat(link(officer, employeeAId, subject())).isEqualTo(403);
        assertThat(link(employeeSession, employeeAId, subject())).isEqualTo(403);
        assertThat(revoke(employeeSession, employeeBId, "x")).as("not even their own").isEqualTo(403);
        assertThat(revoke(officer, employeeBId, "x")).isEqualTo(403);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM identity_link WHERE user_identity_id = ?", Long.class, employeeAId)).isZero();
        assertThat(activeLink(employeeBId)).isNotNull();
        assertThat(link(officer, UUID.randomUUID(), subject())).as("no existence leak for non-Admins").isEqualTo(403);
        assertThat(link(admin, UUID.randomUUID(), subject())).isEqualTo(404);
        assertThat(status(post("/api/identity-links").header(HttpHeaders.ORIGIN, ORIGIN).contentType(MediaType.APPLICATION_JSON).content("{}"))).as("no cookie").isEqualTo(401);
        assertThat(status(withCookie(post("/api/identity-links"), admin).header(HttpHeaders.ORIGIN, ORIGIN).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("userId", employeeAId, "subject", subject()))))).as("no CSRF header").isEqualTo(403);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM identity_link WHERE user_identity_id = ?", Long.class, employeeAId)).isZero();
    }

    @Test
    void aMalformedSubjectOrAnInactiveAccountIsRejectedWithoutWritingAnything() throws Exception {
        bootstrap();
        String before = state();
        for (String bad : new String[] {"", "   ", "has space", "tab\there", "x".repeat(256)}) {
            assertThat(link(admin, employeeAId, bad)).as("length " + bad.length()).isEqualTo(400);
        }
        OWNER_JDBC.update("UPDATE user_identity SET active = false WHERE id = ?", employeeAId);
        assertThat(link(admin, employeeAId, subject())).isEqualTo(409);
        assertThat(state()).isEqualTo(before);
    }

    // ---- Administrator email consistency and owner-assisted recovery -----------------------------------------------------

    @Test
    void anExistingAdministratorWithADifferentEmailIsRefusedEvenForTheSameSubject() throws Exception {
        bootstrapAdminOnly();
        String before = state();
        assertThat(refusal(() -> provisioning.provisionAdmin(ISSUER, adminSubject, "someone.else@example.invalid", "Hosted Admin", att())).reason()).isEqualTo(Reason.ADMIN_EMAIL_MISMATCH);
        assertThat(state()).isEqualTo(before);
        assertThat(provisioning.provisionAdmin(ISSUER, adminSubject, "  ADMIN@Example.INVALID ", "Hosted Admin", att())).as("the same address in another case is the same Admin").isEqualTo(Result.NO_CHANGE);
        assertThat(refusal(() -> provisioning.provisionAdmin(ISSUER, subject(), "admin@example.invalid", "Hosted Admin", att())).reason()).isEqualTo(Reason.ADMIN_EXISTS);
    }

    String adminFingerprint() { return com.portfolio.hrpayroll.hostedauth.SubjectFingerprint.of(ISSUER, adminSubject); }

    @Test
    void ownerAssistedRecoveryReplacesTheAdministratorLinkInOneTransactionAndKeepsTheAccount() throws Exception {
        bootstrap();
        UUID adminAccount = idOf("admin@example.invalid");
        UUID oldLink = activeLink(adminAccount);
        OWNER_JDBC.update("INSERT INTO account_email_change (id, user_identity_id, new_email, initiated_by, state, created_at, expires_at) VALUES (?, ?, 'pending@example.invalid', ?, 'AWAITING_CODE', now(), now() + interval '1 day')",
                UUID.randomUUID(), adminAccount, adminAccount);
        String newSubject = subject();

        assertThat(provisioning.replaceAdminLink(ISSUER, newSubject, "Recovered@Example.invalid", adminFingerprint(), att())).isEqualTo(Result.REPLACED);

        assertThat(idOf("recovered@example.invalid")).as("same account, new login email").isEqualTo(adminAccount);
        assertThat(OWNER_JDBC.queryForObject("SELECT status FROM identity_link WHERE id = ?", String.class, oldLink)).isEqualTo("REVOKED");
        assertThat(OWNER_JDBC.queryForObject("SELECT subject FROM identity_link WHERE id = ?", String.class, activeLink(adminAccount))).isEqualTo(newSubject);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM auth_session WHERE user_identity_id = ? AND revoked_at IS NULL", Long.class, adminAccount)).as("the old sign-in's sessions ended").isZero();
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM account_email_change WHERE user_identity_id = ? AND state = 'CANCELLED'", Long.class, adminAccount)).isEqualTo(1);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM user_identity WHERE role = 'ADMIN'", Long.class)).isEqualTo(1);
        assertThat(auditCount("HOSTED_ADMIN_LINK_REPLACED")).isEqualTo(1);
        assertThat(OWNER_JDBC.queryForList("SELECT summary::text FROM audit_event WHERE action = 'HOSTED_ADMIN_LINK_REPLACED'", String.class))
                .allMatch(sm -> !sm.contains(adminSubject) && !sm.contains(newSubject) && !sm.contains("recovered@"));
        // The replaced identity can no longer sign in; the new one can.
        assertThat(new IdentityLinkStore(jdbc, new OperationalClock(CLOCK)).findActive(ISSUER, adminSubject)).isEmpty();
        assertThat(new IdentityLinkStore(jdbc, new OperationalClock(CLOCK)).findActive(ISSUER, newSubject)).isPresent();
    }

    @Test
    void recoveryRefusesAWrongTargetASameSubjectASubjectOrEmailInUseAndAnIncompleteAttestationAndChangesNothing() throws Exception {
        bootstrap();
        String before = state();
        String fresh = subject();
        assertThat(refusal(() -> provisioning.replaceAdminLink(ISSUER, fresh, "new@example.invalid", "000000000000", att())).reason()).isEqualTo(Reason.RECOVERY_TARGET_MISMATCH);
        assertThat(refusal(() -> provisioning.replaceAdminLink(ISSUER, fresh, "new@example.invalid", "not-a-fingerprint", att())).reason()).isEqualTo(Reason.INVALID_INPUT);
        assertThat(refusal(() -> provisioning.replaceAdminLink(ISSUER, adminSubject, "new@example.invalid", adminFingerprint(), att())).reason()).isEqualTo(Reason.SAME_SUBJECT);
        assertThat(refusal(() -> provisioning.replaceAdminLink(ISSUER, officerSubject, "new@example.invalid", adminFingerprint(), att())).reason()).isEqualTo(Reason.SUBJECT_IN_USE);
        assertThat(refusal(() -> provisioning.replaceAdminLink(ISSUER, fresh, "officer@example.invalid", adminFingerprint(), att())).reason()).isEqualTo(Reason.EMAIL_IN_USE);
        assertThat(refusal(() -> provisioning.replaceAdminLink(ISSUER, fresh, "new@example.invalid", adminFingerprint(), new Attestation("operator-1", "EVD_UNKNOWN", "CHK", true))).reason()).isEqualTo(Reason.ATTESTATION_INCOMPLETE);
        assertThat(refusal(() -> provisioning.replaceAdminLink(ISSUER, fresh, "new@example.invalid", adminFingerprint(), new Attestation("operator-1", "EVD_IN_PERSON", "CHK", false))).reason()).isEqualTo(Reason.ATTESTATION_INCOMPLETE);
        assertThat(refusal(() -> provisioning.replaceAdminLink("https://other.example.invalid/pool", fresh, "new@example.invalid", adminFingerprint(), att())).reason()).isEqualTo(Reason.ISSUER_MISMATCH);
        assertThat(state()).as("every refusal changes nothing").isEqualTo(before);
        assertThat(auditCount("HOSTED_ADMIN_LINK_REPLACED")).isZero();
    }

    @Test
    void recoveryNeedsAProvisionedAdministrator() {
        assertThat(refusal(() -> provisioning.replaceAdminLink(ISSUER, subject(), "new@example.invalid", "0123456789ab", att())).reason()).isEqualTo(Reason.ADMIN_NOT_PROVISIONED);
    }
}
