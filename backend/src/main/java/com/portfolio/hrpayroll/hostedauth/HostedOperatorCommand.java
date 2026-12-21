package com.portfolio.hrpayroll.hostedauth;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.core.env.Environment;

/**
 * The one-shot operator command (design section 4): the only way the first Admin and the Payroll Officer's link are ever created. It
 * wraps {@link HostedProvisioning} and nothing else. It runs in the 'hosted' + 'operator' profile, which has NO HTTP listener, no
 * security chain, no endpoints and no provider secrets (see {@code application-operator.yml} and {@link HostedOperatorConfiguration});
 * it runs once and the process ends.
 *
 * <p>Exactly three commands exist: {@code provision-admin}, {@code link-officer} and {@code replace-admin-link} (owner-assisted recovery of a lost
 * Administrator sign-in, guarded by the fingerprint of the link being replaced; see {@link HostedProvisioning#replaceAdminLink}). Replacing or
 * revoking the Officer's link is still NOT a command, and {@link HostedProvisioning} refuses a different subject for an existing Admin or Officer
 * outside that one recovery. Anything else is refused.
 *
 * <p>Input comes from {@code app.hosted.operator.*} (environment variables, e.g. {@code APP_HOSTED_OPERATOR_SUBJECT}, so a subject is
 * not on a command line). The evidence-code allowlist is explicit, required configuration. The output is one line with the command
 * name and a result or a fixed refusal code; the subject, email and every other input are never printed or logged. Exit code: 0
 * done (created or no change), 2 refused, 3 unknown command.
 */
public class HostedOperatorCommand implements ApplicationRunner, ExitCodeGenerator {
    private static final Logger log = LoggerFactory.getLogger(HostedOperatorCommand.class);
    static final String PREFIX = "app.hosted.operator.";
    static final Pattern CODE = Pattern.compile("[A-Za-z0-9._:-]{1,64}");
    static final List<String> COMMANDS = List.of("provision-admin", "link-officer", "replace-admin-link");

    private final HostedProvisioning provisioning;
    private final Environment env;
    private volatile int exitCode = 1;
    private volatile String outcome = "not-run";

    public HostedOperatorCommand(HostedProvisioning provisioning, Environment env) {
        this.provisioning = provisioning;
        this.env = env;
    }

    /** The evidence-code allowlist: required, explicit, every entry a plain token. Never defaulted. */
    public static Set<String> evidenceCodes(Environment env) {
        String raw = env.getProperty(PREFIX + "evidence-codes", "");
        Set<String> codes = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String code = part.trim();
            if (code.isEmpty()) continue;
            if (!CODE.matcher(code).matches()) {
                throw new IllegalStateException("Refusing to start: " + PREFIX + "evidence-codes contains an entry that is not a plain token.");
            }
            codes.add(code);
        }
        if (codes.isEmpty()) {
            throw new IllegalStateException("Refusing to start: " + PREFIX + "evidence-codes is required (the owner's explicit list of accepted evidence codes).");
        }
        return Set.copyOf(codes);
    }

    @Override
    public void run(ApplicationArguments args) {
        String command = value("command");
        String shown = COMMANDS.contains(command) ? command : "unknown";
        try {
            HostedProvisioning.Result result;
            switch (command) {
                case "provision-admin" -> result = provisioning.provisionAdmin(value("issuer"), value("subject"), value("admin-email"),
                        value("display-name"), attestation());
                case "replace-admin-link" -> result = provisioning.replaceAdminLink(value("issuer"), value("subject"), value("admin-email"),
                        value("current-subject-fingerprint"), attestation());
                case "link-officer" -> result = provisioning.linkOfficer(value("issuer"), value("subject"), attestation());
                default -> {
                    finish(shown, "refused reason=UNKNOWN_COMMAND", 3);
                    return;
                }
            }
            finish(shown, "result=" + result.name(), 0);
        } catch (ProvisioningRefused refused) {
            finish(shown, "refused reason=" + refused.reason(), 2);
        }
    }

    private void finish(String command, String text, int code) {
        this.outcome = "command=" + command + " " + text;
        this.exitCode = code;
        log.info("hosted operator command: {}", outcome);      // the command name and a fixed result only
    }

    private Attestation attestation() {
        return new Attestation(value("operator-label"), value("evidence-code"), value("attestation-reference"), Boolean.parseBoolean(value("confirmed")));
    }

    private String value(String name) {
        String v = env.getProperty(PREFIX + name);
        return v == null ? "" : v.trim();
    }

    /** The last line the command produced (no subject, no email); for tests and the process output. */
    public String outcome() {
        return outcome;
    }

    @Override
    public int getExitCode() {
        return exitCode;
    }
}
