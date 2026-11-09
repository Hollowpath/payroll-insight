package com.portfolio.hrpayroll.seed;

import com.portfolio.hrpayroll.audit.Actor;
import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.employee.Declarations.Dependants;
import com.portfolio.hrpayroll.employee.Declarations.MaritalStatus;
import com.portfolio.hrpayroll.employee.Declarations.TaxResidency;
import com.portfolio.hrpayroll.employee.EmployeeRequests.CreateEmployeeRequest;
import com.portfolio.hrpayroll.employee.EmployeeService;
import com.portfolio.hrpayroll.identity.IdentityService;
import com.portfolio.hrpayroll.identity.PasswordGenerator;
import com.portfolio.hrpayroll.identity.Role;
import com.portfolio.hrpayroll.identity.UserIdentityRepository;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Creates the synthetic local accounts in a way that survives interruption.
 *
 * <p>Order matters: the passwords are generated and the credentials file is written (atomically) BEFORE any account
 * is committed. A crash or failure at any point therefore never leaves accounts whose passwords nobody has:
 * <ul>
 *   <li>file write fails: nothing was created, simply retry;</li>
 *   <li>account creation fails part-way: the file already holds every password, a retry creates only the missing
 *       accounts with those same passwords and leaves existing accounts untouched;</li>
 *   <li>already complete: a retry changes nothing and never rewrites the file;</li>
 *   <li>file lost or no longer matching existing accounts: refuses to guess; rotation happens only when explicitly
 *       requested (reset), which is audited.</li>
 * </ul>
 * Passwords are never logged. Existing passwords are never rotated and a valid file is never overwritten implicitly.
 */
@Component
@Profile("local")
public class LocalSeeder {
    static final Actor SEED = Actor.system("LOCAL_SEED");

    public record Account(Role role, String email, String name, String identityNumber, LocalDate dateOfBirth,
                          LocalDate joinDate, String salary, TaxResidency residency, MaritalStatus marital,
                          Dependants dependants) {}

    /** All values are fictitious: example.invalid addresses and 000000-prefixed identity numbers. */
    public static final List<Account> PLAN = List.of(
            new Account(Role.ADMIN, "admin@example.invalid", "Synthetic Admin", null, null, null, null, null, null, null),
            new Account(Role.PAYROLL_OFFICER, "officer@example.invalid", "Synthetic Payroll Officer", "000000000001",
                    LocalDate.of(1990, 3, 12), LocalDate.of(2025, 1, 6), "4500.00",
                    TaxResidency.RESIDENT, MaritalStatus.SINGLE, Dependants.NONE),
            new Account(Role.EMPLOYEE, "employee.a@example.invalid", "Synthetic Employee A", "000000000002",
                    LocalDate.of(1995, 5, 15), LocalDate.of(2025, 2, 3), "3800.00",
                    TaxResidency.RESIDENT, MaritalStatus.SINGLE, Dependants.NONE),
            // Deliberately incomplete and unsupported declarations, to demonstrate the explicit flags.
            new Account(Role.EMPLOYEE, "employee.b@example.invalid", "Synthetic Employee B", "000000000003",
                    LocalDate.of(1998, 9, 20), LocalDate.of(2026, 3, 2), "3200.00", null, null, null),
            new Account(Role.EMPLOYEE, "employee.c@example.invalid", "Synthetic Employee C", "000000000004",
                    LocalDate.of(1992, 12, 1), LocalDate.of(2026, 6, 1), "5200.00",
                    TaxResidency.RESIDENT, MaritalStatus.NOT_SINGLE, Dependants.ONE_OR_MORE));

    public record Outcome(int created, int alreadyPresent, int passwordsReset, boolean wroteCredentialsFile) {}

    private final UserIdentityRepository identities;
    private final IdentityService identityService;
    private final EmployeeService employeeService;

    public LocalSeeder(UserIdentityRepository identities, IdentityService identityService,
                       EmployeeService employeeService) {
        this.identities = identities;
        this.identityService = identityService;
        this.employeeService = employeeService;
    }

    public Outcome seed(Path credentialsFile, boolean resetPasswords) throws IOException {
        boolean fileExists = Files.exists(credentialsFile);
        // An explicit reset replaces the file, so the old (possibly damaged) file is not parsed at all.
        Map<String, String> recorded = fileExists && !resetPasswords ? readCredentials(credentialsFile) : Map.of();
        boolean fileComplete = fileExists && PLAN.stream().allMatch(a -> !blank(recorded.get(a.email())));
        List<Account> existing = PLAN.stream().filter(a -> identities.findByEmail(a.email()).isPresent()).toList();

        Map<String, String> passwords;
        boolean wroteFile = false;
        if (resetPasswords) {
            passwords = freshPasswords();
            writeAtomically(credentialsFile, passwords); // new file first, then change accounts
            wroteFile = true;
        } else if (fileComplete) {
            passwords = recorded;
            for (Account a : existing) {
                if (!identityService.passwordMatches(a.email(), passwords.get(a.email()))) {
                    throw new IllegalStateException("The credentials file " + credentialsFile.toAbsolutePath()
                            + " does not match the existing seed accounts. Nothing was changed. Restore the correct "
                            + "file, or rotate the seed passwords explicitly with APP_SEED_RESET_PASSWORDS=true "
                            + "(see the README).");
                }
            }
        } else if (fileExists) {
            throw new IllegalStateException("The credentials file " + credentialsFile.toAbsolutePath()
                    + " exists but is incomplete. It was not overwritten and nothing was changed. Restore it, or rotate "
                    + "explicitly with APP_SEED_RESET_PASSWORDS=true (-ResetSeedPasswords).");
        } else if (!existing.isEmpty()) {
            throw new IllegalStateException("Seed accounts already exist but the credentials file "
                    + credentialsFile.toAbsolutePath() + " is missing, so their passwords cannot be recovered. Nothing "
                    + "was changed. Restore the file, or rotate explicitly with APP_SEED_RESET_PASSWORDS=true "
                    + "(-ResetSeedPasswords).");
        } else {
            passwords = freshPasswords();
            writeAtomically(credentialsFile, passwords); // recorded BEFORE any account is committed
            wroteFile = true;
        }

        int created = 0, present = 0, reset = 0;
        for (Account a : PLAN) {
            boolean exists = identities.findByEmail(a.email()).isPresent();
            if (!exists) {
                create(a, passwords.get(a.email()));
                created++;
            } else if (resetPasswords) {
                identityService.resetPassword(a.email(), passwords.get(a.email()), SEED,
                        "Local seed recovery: explicit password reset");
                reset++;
            } else {
                present++;
            }
        }
        return new Outcome(created, present, reset, wroteFile);
    }

    private void create(Account a, String password) {
        try {
            if (a.role() == Role.ADMIN) {
                identityService.createAdmin(a.email(), a.name(), password, SEED);
            } else {
                employeeService.create(new CreateEmployeeRequest(a.name(), a.identityNumber(), a.dateOfBirth(),
                        "MALAYSIAN", a.email(), null, a.role(), a.joinDate(), new BigDecimal(a.salary()),
                        a.residency(), a.marital(), a.dependants()), SEED, password);
            }
        } catch (ConflictException e) {
            throw new IllegalStateException("Could not create seed account " + a.email() + " (" + e.getMessage()
                    + "). Accounts created so far are kept and their passwords are in the credentials file; fix the "
                    + "conflict and run the seed again to create the rest.", e);
        }
    }

    private static Map<String, String> freshPasswords() {
        Map<String, String> m = new LinkedHashMap<>();
        for (Account a : PLAN) {
            m.put(a.email(), PasswordGenerator.generate());
        }
        return m;
    }

    private static Map<String, String> readCredentials(Path file) throws IOException {
        Map<String, String> m = new LinkedHashMap<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            String[] parts = trimmed.split(" \\| ", 3);
            if (parts.length != 3 || blank(parts[1]) || blank(parts[2])) {
                throw new IllegalStateException("The credentials file " + file.toAbsolutePath()
                        + " is malformed. It was not overwritten and nothing was changed. Fix or restore it, or rotate "
                        + "explicitly with APP_SEED_RESET_PASSWORDS=true (-ResetSeedPasswords).");
            }
            m.put(parts[1].trim().toLowerCase(Locale.ROOT), parts[2].trim());
        }
        return m;
    }

    /** Writes to a temporary sibling and moves it into place, so the file is never left half-written. */
    private static void writeAtomically(Path file, Map<String, String> passwords) throws IOException {
        Path absolute = file.toAbsolutePath();
        Path parent = absolute.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        List<String> lines = new ArrayList<>();
        lines.add("# SYNTHETIC LOCAL CREDENTIALS - generated for local development only. Never commit or reuse.");
        lines.add("# role | email | password");
        for (Account a : PLAN) {
            lines.add(a.role().name() + " | " + a.email() + " | " + passwords.get(a.email()));
        }
        Path tmp = absolute.resolveSibling(absolute.getFileName() + ".tmp");
        try {
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, absolute, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, absolute, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
