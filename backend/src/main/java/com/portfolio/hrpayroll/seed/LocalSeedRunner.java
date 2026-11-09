package com.portfolio.hrpayroll.seed;

import java.io.IOException;
import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Runs {@link LocalSeeder} at startup when APP_SEED_ENABLED=true (local profile only). A failure stops startup with a
 * message that says how to recover; passwords are never logged. See the README for the recovery procedure.
 */
@Component
@Profile("local")
@ConditionalOnProperty(name = "app.seed.enabled", havingValue = "true")
class LocalSeedRunner implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(LocalSeedRunner.class);

    private final LocalSeeder seeder;
    private final Path credentialsFile;
    private final boolean resetPasswords;

    LocalSeedRunner(LocalSeeder seeder, @Value("${app.seed.credentials-file}") String credentialsFile,
                    @Value("${app.seed.reset-passwords:false}") boolean resetPasswords) {
        this.seeder = seeder;
        this.credentialsFile = Path.of(credentialsFile);
        this.resetPasswords = resetPasswords;
    }

    @Override
    public void run(ApplicationArguments args) throws IOException {
        LocalSeeder.Outcome o = seeder.seed(credentialsFile, resetPasswords);
        log.info("Local seed: {} created, {} already present, {} passwords reset (explicit), credentials file {} "
                        + "({}). Passwords are not logged.",
                o.created(), o.alreadyPresent(), o.passwordsReset(), credentialsFile.toAbsolutePath(),
                o.wroteCredentialsFile() ? "written" : "left unchanged");
    }
}
