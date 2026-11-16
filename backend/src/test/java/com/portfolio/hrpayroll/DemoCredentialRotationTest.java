package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.identity.IdentityService;
import com.portfolio.hrpayroll.identity.PasswordGenerator;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * ONE-OFF, opt-in operation (test scope only; never part of the application): rotates every password in the two git-ignored demo
 * credentials files for the separate demonstration database through the existing audited {@link IdentityService#resetPassword}.
 * It is skipped unless {@code -DdemoRotate.confirm=hrpayroll_demo}, refuses to do anything unless the live {@code current_database()}
 * is exactly {@code hrpayroll_demo}, does not extend the Testcontainers base (nothing is truncated), and never prints, logs or
 * asserts on a password. The runtime connection comes from the usual DB_URL / DB_USERNAME / DB_PASSWORD environment variables.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
@EnabledIfSystemProperty(named = "demoRotate.confirm", matches = "hrpayroll_demo")
class DemoCredentialRotationTest {
    static final String DEMO_DB = "hrpayroll_demo";
    static final Set<String> BASE = Set.of("admin@example.invalid", "officer@example.invalid", "employee.a@example.invalid",
            "employee.b@example.invalid", "employee.c@example.invalid");
    static final Set<String> PLAN = Set.of("demo.full2600@example.invalid", "demo.full5500@example.invalid", "demo.joiner3100@example.invalid",
            "demo.unpaid3100@example.invalid", "demo.overtime2600@example.invalid", "demo.leaver3100@example.invalid");

    @Autowired JdbcTemplate jdbc;
    @Autowired IdentityService identity;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired PlatformTransactionManager txManager;

    /** The credentials file as lines (comments kept) plus email -> password; passwords are never printed. */
    record Creds(List<String> lines, Map<String, String> passwords, Map<String, String> roles) {}

    static Creds read(Path file) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        Map<String, String> pw = new LinkedHashMap<>();
        Map<String, String> roles = new LinkedHashMap<>();
        for (String l : lines) {
            String t = l.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            String[] p = t.split(" \\| ", 3);
            assertThat(p.length).as("well-formed credentials line").isEqualTo(3);
            pw.put(p[1].trim().toLowerCase(java.util.Locale.ROOT), p[2].trim());
            roles.put(p[1].trim().toLowerCase(java.util.Locale.ROOT), p[0].trim());
        }
        return new Creds(lines, pw, roles);
    }

    static String sha(Path f) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(f)));
    }

    /** The accounts (email, role, employee link): never any hash or password. */
    List<String> accounts() {
        return jdbc.queryForList("select email || '|' || role || '|' || coalesce(employee_id::text, '-') from user_identity order by email", String.class);
    }

    /** The state that must not change: runs, issued payslips with their first-view state, notifications and every audit event except password resets. */
    String protectedState() {
        List<String> parts = new ArrayList<>();
        parts.addAll(jdbc.queryForList("select id || '|' || status || '|' || version from payroll_run order by id", String.class));
        parts.addAll(jdbc.queryForList("select id || '|' || status || '|' || coalesce(checksum, '-') || '|' || coalesce(first_viewed_at::text, '-') || '|' || coalesce(issued_at::text, '-') "
                + "from payslip_document order by id", String.class));
        parts.addAll(jdbc.queryForList("select id || '|' || event_type || '|' || coalesce(read_at::text, '-') from notification order by id", String.class));
        parts.addAll(jdbc.queryForList("select id || '|' || action from audit_event where action <> 'PASSWORD_RESET' order by id", String.class));
        parts.add("employees=" + jdbc.queryForObject("select count(*) from employee", Integer.class));
        parts.add("salaries=" + jdbc.queryForObject("select count(*) from salary_version", Integer.class));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(String.join("\n", parts).getBytes(StandardCharsets.UTF_8))) + " (" + parts.size() + " rows)";
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    int login(String email, String password) throws Exception {
        String body = json.writeValueAsString(Map.of("email", email, "password", password));
        return mvc.perform(MockMvcRequestBuilders.post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn().getResponse().getStatus();
    }

    @Test
    void rotatesEveryDemoCredentialAndInvalidatesTheOldOnes() throws Exception {
        // ---- guard: fail closed before reading or writing anything
        assertThat(jdbc.queryForObject("select current_database()", String.class)).as("live database").isEqualTo(DEMO_DB);
        Path dir = Path.of(System.getProperty("demoRotate.dir"));
        Path baseFile = dir.resolve("demo-credentials.txt");
        Path planFile = dir.resolve("demo-plan-credentials.txt");
        assertThat(baseFile).exists();
        assertThat(planFile).exists();
        assertThat(baseFile.getFileName().toString()).isNotEqualTo("seed-credentials.txt");

        Creds oldBase = read(baseFile);
        Creds oldPlan = read(planFile);
        assertThat(oldBase.passwords().keySet()).isEqualTo(BASE);
        assertThat(oldPlan.passwords().keySet()).isEqualTo(PLAN);
        List<String> accountsBefore = accounts();
        assertThat(accountsBefore).hasSize(11);
        for (String email : oldBase.passwords().keySet()) assertThat(accountsBefore.stream().anyMatch((a) -> a.startsWith(email + "|"))).isTrue();
        for (String email : oldPlan.passwords().keySet()) assertThat(accountsBefore.stream().anyMatch((a) -> a.startsWith(email + "|" + "EMPLOYEE|"))).isTrue();
        // the files really are the current credentials of the accounts (otherwise nothing is touched)
        for (var e : oldBase.passwords().entrySet()) assertThat(identity.passwordMatches(e.getKey(), e.getValue())).as("old base credential current").isTrue();
        for (var e : oldPlan.passwords().entrySet()) assertThat(identity.passwordMatches(e.getKey(), e.getValue())).as("old plan credential current").isTrue();
        String protectedBefore = protectedState();
        int resetsBefore = jdbc.queryForObject("select count(*) from audit_event where action = 'PASSWORD_RESET'", Integer.class);
        String oldBaseSha = sha(baseFile);
        String oldPlanSha = sha(planFile);

        // ---- new credentials, written to sibling temporary files first (never printed)
        Map<String, String> fresh = new LinkedHashMap<>();
        for (String email : oldBase.passwords().keySet()) fresh.put(email, PasswordGenerator.generate());
        for (String email : oldPlan.passwords().keySet()) fresh.put(email, PasswordGenerator.generate());
        for (String email : fresh.keySet()) {
            String old = oldBase.passwords().getOrDefault(email, oldPlan.passwords().get(email));
            assertThat(fresh.get(email).equals(old)).as("a new password differs from the old one").isFalse();
        }
        Path baseTmp = baseFile.resolveSibling(baseFile.getFileName() + ".rotating");
        Path planTmp = planFile.resolveSibling(planFile.getFileName() + ".rotating");
        Files.deleteIfExists(baseTmp);
        Files.deleteIfExists(planTmp);
        boolean moved = false;
        try {
            Files.write(baseTmp, rewrite(oldBase, fresh), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            Files.write(planTmp, rewrite(oldPlan, fresh), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);

            // ---- all eleven accounts in one transaction through the existing audited service: all or none
            new TransactionTemplate(txManager).executeWithoutResult((status) -> {
                for (var e : fresh.entrySet()) {
                    identity.resetPassword(e.getKey(), e.getValue(), Actor.system("DEMO_CREDENTIAL_ROTATION"),
                            "Rotation after accidental exposure of the synthetic demo credentials");
                }
            });
            // ---- replace both files atomically; the accounts already hold the new passwords
            Files.move(baseTmp, baseFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            Files.move(planTmp, planFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            moved = true;
        } finally {
            if (!moved) {
                // Keep the temporary files if the accounts were already changed (they hold the only copy of the new passwords).
                boolean changed = false;
                for (var e : fresh.entrySet()) changed |= identity.passwordMatches(e.getKey(), e.getValue());
                if (!changed) {
                    Files.deleteIfExists(baseTmp);
                    Files.deleteIfExists(planTmp);
                }
            }
        }

        // ---- verification
        List<String> evidence = new ArrayList<>();
        evidence.add("database: " + jdbc.queryForObject("select current_database()", String.class));
        Creds newBase = read(baseFile);
        Creds newPlan = read(planFile);
        assertThat(newBase.passwords().keySet()).isEqualTo(BASE);
        assertThat(newPlan.passwords().keySet()).isEqualTo(PLAN);
        assertThat(newBase.roles()).isEqualTo(oldBase.roles());             // the files keep their role column
        assertThat(accounts()).as("accounts, roles and employee links unchanged").isEqualTo(accountsBefore);
        int rejectedOld = 0;
        int acceptedNew = 0;
        for (var all : List.of(oldBase.passwords(), oldPlan.passwords())) {
            for (String email : all.keySet()) {
                String fresher = fresh.get(email);
                assertThat(identity.passwordMatches(email, fresher)).as("new password accepted").isTrue();
                acceptedNew++;
                assertThat(identity.passwordMatches(email, all.get(email))).as("old password rejected").isFalse();
                rejectedOld++;
            }
        }
        // both files hold exactly the rotated passwords
        for (String email : fresh.keySet()) {
            String inFile = newBase.passwords().getOrDefault(email, newPlan.passwords().get(email));
            assertThat(inFile.equals(fresh.get(email))).as("file corresponds to the rotated account").isTrue();
            assertThat(identity.passwordMatches(email, inFile)).isTrue();
        }
        // representative real logins: Admin, Officer, a base Employee and a plan Employee (new accepted, old rejected)
        Map<String, int[]> outcomes = new LinkedHashMap<>();
        for (String email : List.of("admin@example.invalid", "officer@example.invalid", "employee.a@example.invalid", "demo.full2600@example.invalid")) {
            String old = oldBase.passwords().getOrDefault(email, oldPlan.passwords().get(email));
            int newStatus = login(email, fresh.get(email));
            int oldStatus = login(email, old);
            outcomes.put(email, new int[] {newStatus, oldStatus});
            assertThat(newStatus).as("login with the new password").isEqualTo(200);
            assertThat(oldStatus).as("login with the old password").isEqualTo(401);
        }
        assertThat(protectedState()).as("run, payslips, first-view state, notifications and audits unchanged").isEqualTo(protectedBefore);
        int resetsAfter = jdbc.queryForObject("select count(*) from audit_event where action = 'PASSWORD_RESET'", Integer.class);
        assertThat(resetsAfter - resetsBefore).isEqualTo(11);
        assertThat(sha(baseFile)).isNotEqualTo(oldBaseSha);
        assertThat(sha(planFile)).isNotEqualTo(oldPlanSha);
        assertThat(Files.exists(baseTmp) || Files.exists(planTmp)).isFalse();

        evidence.add("accounts: " + accountsBefore.size() + " (base seed " + BASE.size() + ", demo plan " + PLAN.size() + "); roles, employee links and emails unchanged: yes");
        evidence.add("passwords rotated: " + fresh.size() + "; new accepted: " + acceptedNew + "; old rejected: " + rejectedOld);
        outcomes.forEach((email, s) -> evidence.add("login " + email.substring(0, email.indexOf('@')) + ": new password HTTP " + s[0] + ", old password HTTP " + s[1]));
        evidence.add("audit PASSWORD_RESET events added: " + (resetsAfter - resetsBefore) + " (the audit record holds the reason, never a password)");
        evidence.add("protected state (runs, payslip documents with first-view state, notifications, all other audit events, employees, salaries) identical before and after: " + protectedState());
        evidence.add("demo-credentials.txt sha256 after rotation: " + sha(baseFile));
        evidence.add("demo-plan-credentials.txt sha256 after rotation: " + sha(planFile));
        evidence.add("temporary files removed: yes");
        Files.write(Path.of(System.getProperty("demoRotate.evidence")), evidence, StandardCharsets.UTF_8);
    }

    /** The original file's comment lines and line order, with the new passwords substituted (the old password text is never kept). */
    static List<String> rewrite(Creds old, Map<String, String> fresh) {
        List<String> out = new ArrayList<>();
        for (String l : old.lines()) {
            String t = l.trim();
            if (t.isEmpty() || t.startsWith("#")) {
                out.add(l);
                continue;
            }
            String[] p = t.split(" \\| ", 3);
            String email = p[1].trim().toLowerCase(java.util.Locale.ROOT);
            out.add(p[0].trim() + " | " + p[1].trim() + " | " + fresh.get(email));
        }
        return out;
    }
}
