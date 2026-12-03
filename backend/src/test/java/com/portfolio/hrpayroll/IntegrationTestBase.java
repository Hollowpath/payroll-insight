package com.portfolio.hrpayroll;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.employee.Declarations.Dependants;
import com.portfolio.hrpayroll.employee.Declarations.MaritalStatus;
import com.portfolio.hrpayroll.employee.Declarations.TaxResidency;
import com.portfolio.hrpayroll.employee.EmployeeRequests.CreateEmployeeRequest;
import com.portfolio.hrpayroll.employee.EmployeeService;
import com.portfolio.hrpayroll.employee.EmployeeViews.CreatedEmployeeView;
import com.portfolio.hrpayroll.identity.IdentityService;
import com.portfolio.hrpayroll.identity.PasswordGenerator;
import com.portfolio.hrpayroll.identity.Role;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Real PostgreSQL through Testcontainers (no H2). Each test starts from an empty schema and builds its own
 * synthetic accounts; all passwords are generated at runtime and never written anywhere.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
public abstract class IntegrationTestBase {
    /**
     * Spring's test context cache keeps up to 32 application contexts alive for the whole run, and each one owns its own connection
     * pool. The server default (100 connections) is therefore too tight for a suite with many distinct contexts, so the test server
     * gets explicit headroom. This is a test-container setting only; the application's own pool settings are untouched.
     */
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withCommand("postgres", "-c", "max_connections=300");
    static final String TEST_SECRET = UUID.randomUUID() + "-" + UUID.randomUUID();
    static final String RUNTIME_ROLE = "hrpayroll_app";
    static final String RUNTIME_PASSWORD = PasswordGenerator.generate();
    static final String MAINT_ROLE = "hrpayroll_maint";
    static final String MAINT_PASSWORD = PasswordGenerator.generate();
    /** Privileged (container superuser / schema owner) connection: provisioning, migrations, test cleanup only. */
    protected static final JdbcTemplate OWNER_JDBC;

    static {
        POSTGRES.start();
        DriverManagerDataSource owner = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
        OWNER_JDBC = new JdbcTemplate(owner);
        provisionRuntimeRole(OWNER_JDBC, RUNTIME_PASSWORD);
        // Same migrations the real setup applies, run as the owner. The application below never migrates.
        Flyway.configure().dataSource(owner).locations("classpath:db/migration").load().migrate();
        // The cleanup role is created NOLOGIN by V18; this owner step (same as the runbook) gives it its login and password.
        OWNER_JDBC.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) con -> {
            try (var in = IntegrationTestBase.class.getResourceAsStream("/db/provisioning/maintenance_role.sql");
                 var set = con.prepareStatement("SELECT set_config('app.maintenance_role_password', ?, false)");
                 var st = con.createStatement()) {
                set.setString(1, MAINT_PASSWORD);
                set.execute();
                st.execute(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
            return null;
        });
    }

    /** Runs the same provisioning SQL as the README setup steps, with the password supplied as a session setting. */
    static void provisionRuntimeRole(JdbcTemplate owner, String password) {
        try (var in = IntegrationTestBase.class.getResourceAsStream("/db/provisioning/runtime_role.sql")) {
            String sql = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            owner.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) con -> {
                try (var set = con.prepareStatement("SELECT set_config('app.runtime_role_password', ?, false)")) {
                    set.setString(1, password);
                    set.execute();
                }
                try (var st = con.createStatement()) {
                    st.execute(sql);
                }
                return null;
            });
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        // The application connects as the restricted runtime role, never as the owner.
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> RUNTIME_ROLE);
        registry.add("spring.datasource.password", () -> RUNTIME_PASSWORD);
        // Test contexts are cached and mostly idle: keep one warm connection each and let extra ones retire after the shortest idle
        // time Hikari allows (the maximum pool size stays at its default, so concurrency tests behave as before).
        registry.add("spring.datasource.hikari.minimum-idle", () -> "1");
        registry.add("spring.datasource.hikari.idle-timeout", () -> "10000");
        registry.add("app.auth.local.jwt-secret", () -> TEST_SECRET);
    }

    @Autowired protected MockMvc mvc;
    @Autowired protected ObjectMapper json;
    /** The application's own (restricted) connection. Use OWNER_JDBC for privileged setup or cleanup. */
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected EmployeeService employeeService;
    @Autowired protected IdentityService identityService;

    protected static final Actor TEST_ACTOR = Actor.system("TEST");

    /** The synthetic accounts for one test, with their runtime-generated passwords. */
    protected record Accounts(String adminEmail, String adminPassword,
                              UUID officerId, String officerEmail, String officerPassword,
                              UUID employeeAId, String employeeAEmail, String employeeAPassword,
                              UUID employeeBId, String employeeBEmail, String employeeBPassword) {}

    protected static final String OFFICER_IDENTITY = "000000111111";
    protected static final String EMPLOYEE_A_IDENTITY = "000000222222";
    protected static final String EMPLOYEE_B_IDENTITY = "000000333333";

    @BeforeEach
    void resetDatabase() {
        // employee CASCADE also clears every table that references it (classifications, overtime, leave); the calendar
        // year status has no employee reference, so it is listed explicitly.
        // company_payroll_settings and company_forfeiture_policy have no employee reference either (payroll Step 1).
        OWNER_JDBC.execute("TRUNCATE payslip_glossary_version, audit_event, salary_version, user_identity, employee, holiday, "
                + "holiday_calendar_year, company_payroll_settings, company_forfeiture_policy, payroll_run, idempotency_record "
                + "RESTART IDENTITY CASCADE");
        OWNER_JDBC.execute("ALTER SEQUENCE employee_no_seq RESTART WITH 1");
    }

    protected Accounts seedAccounts() {
        String adminPassword = PasswordGenerator.generate();
        identityService.createAdmin("admin@example.invalid", "Test Admin", adminPassword, TEST_ACTOR);
        CreatedEmployeeView officer = createEmployee("Test Officer", OFFICER_IDENTITY, "officer@example.invalid",
                Role.PAYROLL_OFFICER, "+60 12-345 6789");
        CreatedEmployeeView a = createEmployee("Test Employee A", EMPLOYEE_A_IDENTITY, "a@example.invalid",
                Role.EMPLOYEE, "+60 13-222 3333");
        CreatedEmployeeView b = createEmployee("Test Employee B", EMPLOYEE_B_IDENTITY, "b@example.invalid",
                Role.EMPLOYEE, null);
        return new Accounts("admin@example.invalid", adminPassword,
                officer.employee().id(), "officer@example.invalid", officer.initialPassword(),
                a.employee().id(), "a@example.invalid", a.initialPassword(),
                b.employee().id(), "b@example.invalid", b.initialPassword());
    }

    protected CreatedEmployeeView createEmployee(String name, String identity, String email, Role role, String phone) {
        return employeeService.create(new CreateEmployeeRequest(name, identity, LocalDate.of(1992, 4, 20),
                "MALAYSIAN", email, phone, role, LocalDate.of(2025, 3, 3), new BigDecimal("4000.00"),
                TaxResidency.RESIDENT, MaritalStatus.SINGLE, Dependants.NONE), TEST_ACTOR);
    }

    protected String login(String email, String password) throws Exception {
        String body = json.writeValueAsString(java.util.Map.of("email", email, "password", password));
        String response = mvc.perform(MockMvcRequestBuilders.post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn().getResponse().getContentAsString();
        JsonNode node = json.readTree(response);
        return node.path("accessToken").asText();
    }

    protected static String bearer(String token) {
        return "Bearer " + token;
    }

    protected java.util.Map<String, Object> validCreateBody(String name, String identity, String email, String role) {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("fullName", name);
        m.put("identityNumber", identity);
        m.put("dateOfBirth", "1994-06-15");
        m.put("citizenship", "MALAYSIAN");
        m.put("loginEmail", email);
        m.put("phone", "+60 11-000 1111");
        m.put("role", role);
        m.put("joinDate", "2025-04-01");
        m.put("monthlyBasicSalary", "3500.00");
        m.put("taxResidency", "RESIDENT");
        m.put("maritalStatus", "SINGLE");
        m.put("dependants", "NONE");
        return m;
    }
}
