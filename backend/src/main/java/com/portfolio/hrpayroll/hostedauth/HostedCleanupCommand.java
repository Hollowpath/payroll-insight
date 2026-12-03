package com.portfolio.hrpayroll.hostedauth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The one-shot hosted-auth cleanup command ('hosted' + 'maintenance' profiles; no HTTP listener, one run, the process ends). It wraps
 * {@link HostedAuthCleanup} and refuses to run unless the database session is the dedicated maintenance role ({@link #ROLE}), so it
 * can never be run by accident with the owner's or the web runtime's credentials. The output is one line of counts or a fixed code;
 * exit code 0 done (including "nothing to delete" and "more remains, run again"), 2 refused.
 */
public class HostedCleanupCommand implements ApplicationRunner, ExitCodeGenerator {
    public static final String ROLE = "hrpayroll_maint";
    private static final Logger log = LoggerFactory.getLogger(HostedCleanupCommand.class);

    private final HostedAuthCleanup cleanup;
    private final JdbcTemplate jdbc;
    private volatile int exitCode = 1;
    private volatile String outcome = "not-run";

    public HostedCleanupCommand(HostedAuthCleanup cleanup, JdbcTemplate jdbc) {
        this.cleanup = cleanup;
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        String user = jdbc.queryForObject("SELECT current_user", String.class);
        if (!ROLE.equals(user)) {
            finish("refused reason=NOT_MAINTENANCE_ROLE", 2);
            return;
        }
        HostedAuthCleanup.Result r = cleanup.run();
        finish("sessions=" + r.sessionsDeleted() + " transactions=" + r.transactionsDeleted() + " batches=" + r.batches()
                + " complete=" + r.complete(), 0);
    }

    private void finish(String text, int code) {
        this.outcome = "command=cleanup " + text;
        this.exitCode = code;
        log.info("hosted cleanup command: {}", outcome);
    }

    public String outcome() { return outcome; }

    @Override
    public int getExitCode() { return exitCode; }
}
