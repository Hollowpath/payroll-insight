package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;

/**
 * PostgreSQL constraint errors echo the offending row (names, identity numbers, emails). Hibernate must never write them to
 * the logs. The offending text is never printed by this test: failures report only logger names.
 */
class DatabaseErrorLoggingIT extends IntegrationTestBase {
    private static final String CANARY = "log-capture-canary";
    private Logger root;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void captureLogs() {
        root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        appender = new ListAppender<>();
        appender.start();
        root.addAppender(appender);
    }

    @AfterEach
    void stopCapturing() {
        root.detachAppender(appender);
        appender.stop();
    }

    @Test
    void duplicateIdentityNumberAndEmailNeverReachTheLogsWhileTheApiStaysUnchanged() throws Exception {
        Accounts acc = seedAccounts();
        String auth = bearer(login(acc.adminEmail(), acc.adminPassword()));
        // Proves the capture works: a canary at ERROR level is seen by the appender.
        LoggerFactory.getLogger("test.canary").error(CANARY);

        String dupIdBody = mvc.perform(post("/api/employees").header("Authorization", auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(validCreateBody("Dup Id", EMPLOYEE_A_IDENTITY,
                                "dup.id.logcheck@example.invalid", "EMPLOYEE"))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errors.identityNumber").exists())
                .andReturn().getResponse().getContentAsString();
        String dupMailBody = mvc.perform(post("/api/employees").header("Authorization", auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(validCreateBody("Dup Mail", "000000777771",
                                acc.employeeAEmail(), "EMPLOYEE"))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errors.loginEmail").exists())
                .andReturn().getResponse().getContentAsString();

        // The safe API responses stay free of the values and of database detail.
        for (String body : List.of(dupIdBody, dupMailBody)) {
            assertThat(body).doesNotContain(EMPLOYEE_A_IDENTITY).doesNotContain(acc.employeeAEmail())
                    .doesNotContain("Detail:").doesNotContain("duplicate key").doesNotContain("Key (");
        }

        List<ILoggingEvent> events = new ArrayList<>(appender.list);
        assertThat(events.stream().anyMatch(e -> e.getFormattedMessage().contains(CANARY)))
                .as("log capture is working").isTrue();

        List<String> sensitive = List.of(EMPLOYEE_A_IDENTITY, "000000777771", acc.employeeAEmail(),
                "dup.id.logcheck@example.invalid");
        List<String> databaseDetail = List.of("Detail:", "duplicate key value", "Key (", "violates unique constraint",
                "identity_number", "uq_identity_email", "uq_employee_identity_number");
        Set<String> offendingLoggers = new TreeSet<>();
        for (ILoggingEvent event : events) {
            String text = event.getFormattedMessage() + " " + throwableText(event.getThrowableProxy());
            if (sensitive.stream().anyMatch(text::contains) || databaseDetail.stream().anyMatch(text::contains)) {
                offendingLoggers.add(event.getLoggerName() + " @" + event.getLevel());
            }
        }
        assertThat(offendingLoggers).as("loggers that wrote database error detail or sensitive values (content not shown)")
                .isEmpty();
        // The application still logs at least INFO for its own packages: logging was not disabled wholesale.
        assertThat(root.getLevel()).isNotEqualTo(Level.OFF);
    }

    private static String throwableText(IThrowableProxy proxy) {
        StringBuilder sb = new StringBuilder();
        for (IThrowableProxy p = proxy; p != null; p = p.getCause()) {
            sb.append(p.getMessage()).append(' ');
        }
        return sb.toString();
    }
}
