package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.portfolio.hrpayroll.identity.PasswordGenerator;
import com.portfolio.hrpayroll.identity.Role;
import com.portfolio.hrpayroll.seed.LocalSeeder;
import com.portfolio.hrpayroll.seed.LocalSeeder.Outcome;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;

/** Interrupted setup must be recoverable without deleting the database, rotating passwords or losing access. */
class LocalSeederIT extends IntegrationTestBase {

    @Autowired LocalSeeder seeder;
    @TempDir Path dir;

    private static final List<String> EMAILS = LocalSeeder.PLAN.stream().map(LocalSeeder.Account::email).toList();

    private Path file() {
        return dir.resolve("creds").resolve("seed-credentials.txt");
    }

    private Map<String, String> credentials(Path f) throws IOException {
        Map<String, String> m = new LinkedHashMap<>();
        for (String line : Files.readAllLines(f)) {
            if (line.startsWith("#") || line.isBlank()) continue;
            String[] p = line.split(" \\| ");
            m.put(p[1], p[2]);
        }
        return m;
    }

    private String hash(String email) {
        return jdbc.queryForObject("SELECT password_hash FROM user_identity WHERE email = ?", String.class, email);
    }

    private long identities() {
        return jdbc.queryForObject("SELECT count(*) FROM user_identity", Long.class);
    }

    private void assertAllCanSignIn(Map<String, String> creds) throws Exception {
        for (String email : EMAILS) {
            assertThat(login(email, creds.get(email))).as("sign-in for %s", email).isNotBlank();
        }
    }

    // ---- normal paths -------------------------------------------------------------------------------------

    @Test
    void freshSetupCreatesEverythingAndRecordsCredentialsOnce() throws Exception {
        Outcome first = seeder.seed(file(), false);
        assertThat(first).isEqualTo(new Outcome(5, 0, 0, true));
        Map<String, String> creds = credentials(file());
        assertThat(creds.keySet()).containsExactlyElementsOf(EMAILS);
        assertAllCanSignIn(creds);

        // Retry after a successful setup changes nothing: no new accounts, no rotation, file untouched.
        byte[] bytes = Files.readAllBytes(file());
        Map<String, String> hashes = new LinkedHashMap<>();
        EMAILS.forEach(e -> hashes.put(e, hash(e)));
        Outcome second = seeder.seed(file(), false);
        assertThat(second).isEqualTo(new Outcome(0, 5, 0, false));
        assertThat(Files.readAllBytes(file())).isEqualTo(bytes);
        EMAILS.forEach(e -> assertThat(hash(e)).isEqualTo(hashes.get(e)));
        assertThat(identities()).isEqualTo(5);
    }

    @Test
    void seedingDeclaresTheSyntheticEmployeesAsStandardNonManualOnceAndAudited() throws Exception {
        seeder.seed(file(), false);
        String joined = "SELECT count(*) FROM employee_classification c JOIN employee e ON e.id = c.employee_id "
                + "WHERE c.classification = 'STANDARD_NON_MANUAL' AND c.effective_from = e.join_date";
        // Four employees (Officer and three Employees); the Admin has no employee record.
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM employee_classification", Long.class)).isEqualTo(4);
        assertThat(OWNER_JDBC.queryForObject(joined, Long.class)).isEqualTo(4);
        String declared = "SELECT count(*) FROM audit_event WHERE action = 'EMPLOYEE_CLASSIFICATION_DECLARED'";
        assertThat(OWNER_JDBC.queryForObject(declared, Long.class)).isEqualTo(4);

        // A second run adds nothing.
        seeder.seed(file(), false);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM employee_classification", Long.class)).isEqualTo(4);
        assertThat(OWNER_JDBC.queryForObject(declared, Long.class)).isEqualTo(4);

        // An employee seeded before classifications existed (no row) is declared on the next run; others are untouched.
        OWNER_JDBC.execute("DELETE FROM employee_classification WHERE employee_id = "
                + "(SELECT employee_id FROM user_identity WHERE email = 'employee.a@example.invalid')");
        seeder.seed(file(), false);
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM employee_classification", Long.class)).isEqualTo(4);
        assertThat(OWNER_JDBC.queryForObject(declared, Long.class)).isEqualTo(5);
    }

    @Test
    void emptyDatabaseWithAnExistingValidFileReusesTheRecordedPasswords() throws Exception {
        seeder.seed(file(), false);
        byte[] bytes = Files.readAllBytes(file());
        Map<String, String> creds = credentials(file());
        resetDatabase(); // e.g. docker compose down -v followed by migrate

        Outcome o = seeder.seed(file(), false);
        assertThat(o).isEqualTo(new Outcome(5, 0, 0, false));
        assertThat(Files.readAllBytes(file())).isEqualTo(bytes);
        assertAllCanSignIn(creds);
    }

    // ---- partial creation ---------------------------------------------------------------------------------

    @Test
    void interruptedAfterSomeAccountsIsResumedWithTheSamePasswords() throws Exception {
        // A conflicting record makes creation of "Employee B" fail after the Admin, Officer and Employee A committed.
        createEmployee("Blocker", "000000000003", "blocker@example.invalid", Role.EMPLOYEE, null);

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> seeder.seed(file(), false));
        assertThat(failure.getMessage()).contains("employee.b@example.invalid").contains("run the seed again")
                .doesNotContain(credentials(file()).get("admin@example.invalid"));
        assertThat(identities()).isEqualTo(3 + 1); // admin, officer, employee A + blocker
        byte[] bytes = Files.readAllBytes(file()); // credentials were recorded BEFORE any account was committed
        Map<String, String> creds = credentials(file());
        assertThat(creds.keySet()).containsExactlyElementsOf(EMAILS);
        Map<String, String> before = new LinkedHashMap<>();
        EMAILS.subList(0, 3).forEach(e -> before.put(e, hash(e)));

        // Remove the conflict (as the owner) and retry.
        OWNER_JDBC.update("DELETE FROM salary_version WHERE employee_id IN (SELECT id FROM employee WHERE identity_number = '000000000003')");
        OWNER_JDBC.update("DELETE FROM user_identity WHERE email = 'blocker@example.invalid'");
        OWNER_JDBC.update("DELETE FROM employee WHERE identity_number = '000000000003'");

        Outcome retry = seeder.seed(file(), false);
        assertThat(retry).isEqualTo(new Outcome(2, 3, 0, false));
        assertThat(Files.readAllBytes(file())).isEqualTo(bytes);
        before.forEach((email, h) -> assertThat(hash(email)).as("%s not rotated", email).isEqualTo(h));
        assertAllCanSignIn(creds);
    }

    // ---- credential file failure --------------------------------------------------------------------------

    @Test
    void credentialFileFailureCreatesNothingAndALaterRetrySucceeds() throws Exception {
        Path notADirectory = Files.writeString(dir.resolve("occupied"), "i am a file");
        Path unwritable = notADirectory.resolve("seed-credentials.txt"); // parent is a regular file

        assertThrows(IOException.class, () -> seeder.seed(unwritable, false));
        assertThat(identities()).isZero(); // accounts are only created after the file is safely recorded
        assertThat(Files.exists(unwritable)).isFalse();

        Outcome ok = seeder.seed(file(), false);
        assertThat(ok.created()).isEqualTo(5);
        assertAllCanSignIn(credentials(file()));
    }

    @Test
    void noTemporaryFileIsLeftBehind() throws Exception {
        seeder.seed(file(), false);
        try (var stream = Files.list(file().getParent())) {
            assertThat(stream.map(p -> p.getFileName().toString()).toList()).containsExactly("seed-credentials.txt");
        }
    }

    // ---- lost, mismatched or damaged credentials: refuse, never guess ----------------------------------------

    @Test
    void lostFileIsNotSilentlyRegeneratedButExplicitResetRecoversAccess() throws Exception {
        seeder.seed(file(), false);
        Map<String, String> oldCreds = credentials(file());
        Map<String, String> hashes = new LinkedHashMap<>();
        EMAILS.forEach(e -> hashes.put(e, hash(e)));
        Files.delete(file());

        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> seeder.seed(file(), false));
        assertThat(refused.getMessage()).contains("APP_SEED_RESET_PASSWORDS=true").contains("missing");
        assertThat(Files.exists(file())).isFalse(); // not recreated implicitly
        EMAILS.forEach(e -> assertThat(hash(e)).as("%s untouched", e).isEqualTo(hashes.get(e)));
        assertAllCanSignIn(oldCreds); // the old passwords still work: nothing was rotated

        Outcome reset = seeder.seed(file(), true);
        assertThat(reset).isEqualTo(new Outcome(0, 0, 5, true));
        Map<String, String> newCreds = credentials(file());
        assertAllCanSignIn(newCreds);
        EMAILS.forEach(e -> assertThat(newCreds.get(e)).isNotEqualTo(oldCreds.get(e)));
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM audit_event WHERE action = 'PASSWORD_RESET'", Long.class))
                .isEqualTo(5); // the explicit rotation is audited (the passwords are not)
    }

    @Test
    void aFileThatDoesNotMatchTheAccountsIsNeverUsedOrOverwritten() throws Exception {
        seeder.seed(file(), false);
        Map<String, String> hashes = new LinkedHashMap<>();
        EMAILS.forEach(e -> hashes.put(e, hash(e)));
        List<String> other = new java.util.ArrayList<>(List.of("# replaced"));
        EMAILS.forEach(e -> other.add("EMPLOYEE | " + e + " | " + PasswordGenerator.generate()));
        Files.write(file(), other, StandardCharsets.UTF_8);
        byte[] bytes = Files.readAllBytes(file());

        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> seeder.seed(file(), false));
        assertThat(refused.getMessage()).contains("does not match");
        assertThat(Files.readAllBytes(file())).isEqualTo(bytes);
        EMAILS.forEach(e -> assertThat(hash(e)).isEqualTo(hashes.get(e)));
    }

    @Test
    void explicitResetRecoversFromAMalformedFileWhileOrdinarySeedingStillRefusesIt() throws Exception {
        seeder.seed(file(), false);
        Map<String, String> oldCreds = credentials(file());
        Map<String, String> hashes = new LinkedHashMap<>();
        EMAILS.forEach(e -> hashes.put(e, hash(e)));
        Files.writeString(file(), "this is not a credentials file\n");
        byte[] malformed = Files.readAllBytes(file());
        long audits = OWNER_JDBC.queryForObject("SELECT count(*) FROM audit_event", Long.class);

        // Ordinary seeding refuses: file, accounts and audit records are unchanged.
        assertThat(assertThrows(IllegalStateException.class, () -> seeder.seed(file(), false)).getMessage())
                .contains("malformed");
        assertThat(Files.readAllBytes(file())).isEqualTo(malformed);
        EMAILS.forEach(e -> assertThat(hash(e)).isEqualTo(hashes.get(e)));
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM audit_event", Long.class)).isEqualTo(audits);

        // Explicit reset does not parse the damaged file and recovers.
        assertThat(seeder.seed(file(), true)).isEqualTo(new Outcome(0, 0, 5, true));
        Map<String, String> newCreds = credentials(file());
        assertThat(newCreds.keySet()).containsExactlyElementsOf(EMAILS);
        assertAllCanSignIn(newCreds);
        for (String email : EMAILS) {
            assertThat(newCreds.get(email)).isNotEqualTo(oldCreds.get(email));
            assertThat(identityService.passwordMatches(email, oldCreds.get(email))).as("old password for %s", email).isFalse();
        }
        assertThat(OWNER_JDBC.queryForObject("SELECT count(*) FROM audit_event WHERE action = 'PASSWORD_RESET'", Long.class))
                .isEqualTo(5);
        // No audit row (or the new file's passwords) leaks any password, old or new.
        String allAudit = String.join("\n", OWNER_JDBC.queryForList("SELECT summary::text FROM audit_event", String.class));
        for (String email : EMAILS) {
            assertThat(allAudit).doesNotContain(oldCreds.get(email)).doesNotContain(newCreds.get(email));
        }
    }

    @Test
    void malformedOrIncompleteFilesAreLeftAloneAndCreateNothing() throws Exception {
        Files.createDirectories(file().getParent());
        Files.writeString(file(), "this is not a credentials file\n");
        byte[] garbage = Files.readAllBytes(file());
        IllegalStateException malformed = assertThrows(IllegalStateException.class, () -> seeder.seed(file(), false));
        assertThat(malformed.getMessage()).contains("malformed");
        assertThat(Files.readAllBytes(file())).isEqualTo(garbage);
        assertThat(identities()).isZero();

        Files.writeString(file(), "ADMIN | admin@example.invalid | " + PasswordGenerator.generate() + "\n");
        byte[] partial = Files.readAllBytes(file());
        IllegalStateException incomplete = assertThrows(IllegalStateException.class, () -> seeder.seed(file(), false));
        assertThat(incomplete.getMessage()).contains("incomplete");
        assertThat(Files.readAllBytes(file())).isEqualTo(partial);
        assertThat(identities()).isZero();
    }
}
