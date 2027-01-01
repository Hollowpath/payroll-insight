package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.portfolio.hrpayroll.hostedauth.HostedOperatorCommand;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The enabled application, started through its normal path in the 'hosted' profile (real HTTP listener, real security chain) against
 * PostgreSQL as the restricted runtime role and the local provider stub: operator-provisioned Admin signs in through the callback,
 * works, and signs out; the copied cookie is dead. The Admin → passwordless Officer → operator link sequence runs end to end, and the
 * one-shot operator command is shown to have no listener and to print nothing sensitive. The stub is reachable only because this
 * test adds the loopback test policy; the application has no such switch.
 */
class HostedStartupIT {
    static final StubProvider STUB;
    static final RSAKey KEY;
    static final ObjectMapper JSON = new ObjectMapper();
    static final HttpClient HTTP = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    static {
        try {
            STUB = new StubProvider(HostedTestSupport.ISSUER, HostedTestSupport.CLIENT_ID, HostedTestSupport.CLIENT_SECRET);
            KEY = new RSAKeyGenerator(2048).keyID("k1").generate();
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @AfterAll static void stopStub() { STUB.close(); }

    @BeforeEach @AfterEach void clean() { HostedTestSupport.cleanDatabase(); }

    record Browser(String cookie, String csrf, String account) {}

    // ---- the operator command -----------------------------------------------------------------------------------------------

    private Map<String, String> operator(String command, String subject, Map<String, String> more) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("app.hosted.issuer", HostedTestSupport.ISSUER);
        m.put("app.hosted.operator.evidence-codes", "EVD_IN_PERSON,EVD_VIDEO");
        m.put("app.hosted.operator.command", command);
        m.put("app.hosted.operator.issuer", HostedTestSupport.ISSUER);
        m.put("app.hosted.operator.subject", subject);
        m.put("app.hosted.operator.operator-label", "operator-1");
        m.put("app.hosted.operator.evidence-code", "EVD_IN_PERSON");
        m.put("app.hosted.operator.attestation-reference", "CHK-2026-001");
        m.put("app.hosted.operator.confirmed", "true");
        m.putAll(more);
        return m;
    }

    /** Runs the operator command once; returns {exit code, outcome line}. Also asserts the run was web-less and secret-free. */
    private String[] runOperator(Map<String, String> props) {
        try (ConfigurableApplicationContext ctx = HostedTestSupport.startOperator(props)) {
            assertThat(ctx).as("no web server of any kind").isNotInstanceOf(WebApplicationContext.class);
            assertThat(ctx.getBeanNamesForType(org.springframework.security.web.SecurityFilterChain.class)).isEmpty();
            assertThat(ctx.getBeanNamesForType(com.portfolio.hrpayroll.hostedauth.HostedLoginService.class)).isEmpty();
            for (String n : ctx.getBeanDefinitionNames()) {
                assertThat(String.valueOf(ctx.getType(n))).as(n).doesNotContain("RestController").doesNotContain("Endpoints");
            }
            HostedOperatorCommand cmd = ctx.getBean(HostedOperatorCommand.class);
            return new String[] {String.valueOf(cmd.getExitCode()), cmd.outcome()};
        }
    }

    @Test
    void theOperatorCommandIsOneShotWebLessAndPrintsNothingSensitive() {
        String adminSub = "synthetic-admin-" + UUID.randomUUID();
        Map<String, String> admin = operator("provision-admin", adminSub, Map.of("app.hosted.operator.admin-email", "admin@example.invalid", "app.hosted.operator.display-name", "Hosted Admin"));
        String[] first = runOperator(admin);
        assertThat(first).containsExactly("0", "command=provision-admin result=CREATED");
        assertThat(runOperator(admin)).as("repeating the same input changes nothing").containsExactly("0", "command=provision-admin result=NO_CHANGE");
        for (String line : first) assertThat(line).doesNotContain(adminSub).doesNotContain("admin@example.invalid");

        // A different subject for the Admin, an unlisted evidence code, a missing attestation, an unknown command: refused, nothing changes.
        assertThat(runOperator(operator("provision-admin", "someone-else", Map.of("app.hosted.operator.admin-email", "x@example.invalid", "app.hosted.operator.display-name", "X")))[0]).isEqualTo("2");
        assertThat(runOperator(operator("provision-admin", adminSub, Map.of("app.hosted.operator.evidence-code", "EVD_UNLISTED", "app.hosted.operator.admin-email", "admin@example.invalid", "app.hosted.operator.display-name", "Hosted Admin")))[1]).contains("ATTESTATION_INCOMPLETE");
        assertThat(runOperator(operator("provision-admin", adminSub, Map.of("app.hosted.operator.confirmed", "false", "app.hosted.operator.admin-email", "admin@example.invalid", "app.hosted.operator.display-name", "Hosted Admin")))[1]).contains("ATTESTATION_INCOMPLETE");
        assertThat(runOperator(operator("replace-admin", adminSub, Map.of()))).containsExactly("3", "command=unknown refused reason=UNKNOWN_COMMAND");
        assertThat(runOperator(operator("link-officer", "officer-sub", Map.of()))[1]).contains("OFFICER_ACCOUNT_MISSING");
        assertThat(IntegrationTestBase.OWNER_JDBC.queryForObject("SELECT count(*) FROM identity_link", Long.class)).isEqualTo(1);
        assertThat(IntegrationTestBase.OWNER_JDBC.queryForObject("SELECT count(*) FROM user_identity WHERE password_hash IS NOT NULL", Long.class)).isZero();

        // The same Administrator subject with a different email is a mismatch, not a silent no-op.
        assertThat(runOperator(operator("provision-admin", adminSub, Map.of("app.hosted.operator.admin-email", "other@example.invalid", "app.hosted.operator.display-name", "Hosted Admin")))).containsExactly("2", "command=provision-admin refused reason=ADMIN_EMAIL_MISMATCH");
        // Owner-assisted recovery: the wrong target is refused; the right fingerprint replaces the link, and the output shows neither subject nor email.
        String newSub = "synthetic-replacement-" + UUID.randomUUID();
        assertThat(runOperator(operator("replace-admin-link", newSub, Map.of("app.hosted.operator.admin-email", "admin@example.invalid", "app.hosted.operator.current-subject-fingerprint", "000000000000"))))
                .containsExactly("2", "command=replace-admin-link refused reason=RECOVERY_TARGET_MISMATCH");
        String[] replaced = runOperator(operator("replace-admin-link", newSub, Map.of("app.hosted.operator.admin-email", "admin@example.invalid",
                "app.hosted.operator.current-subject-fingerprint", com.portfolio.hrpayroll.hostedauth.SubjectFingerprint.of(HostedTestSupport.ISSUER, adminSub))));
        assertThat(replaced).containsExactly("0", "command=replace-admin-link result=REPLACED");
        assertThat(IntegrationTestBase.OWNER_JDBC.queryForObject("SELECT subject FROM identity_link WHERE status = 'ACTIVE'", String.class)).isEqualTo(newSub);
    }

    @Test
    void theOperatorCommandRequiresAnExplicitEvidenceAllowlistAndIssuer() {
        for (String drop : List.of("app.hosted.operator.evidence-codes", "app.hosted.issuer")) {
            Map<String, String> m = operator("provision-admin", "s", Map.of());
            m.remove(drop);
            Throwable failure = null;
            try (ConfigurableApplicationContext ignored = HostedTestSupport.startOperator(m)) {
                // started: must not
            } catch (Throwable t) {
                failure = t;
            }
            assertThat(failure).as(drop).isNotNull();
            assertThat(HostedTestSupport.failureText(failure)).contains("Refusing to start");
        }
    }

    // ---- sign-in and sign-out through the enabled application ---------------------------------------------------------------

    private HttpResponse<String> send(int port, String method, String path, Map<String, String> headers, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        headers.forEach(b::header);
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String cookie(HttpResponse<?> r, String name) {
        return r.headers().allValues("set-cookie").stream().filter(c -> c.startsWith(name + "=")).map(c -> c.substring(name.length() + 1, c.indexOf(';')))
                .filter(v -> !v.isEmpty()).findFirst().orElse(null);
    }

    private Browser signIn(int port, String subject) throws Exception {
        HttpResponse<String> start = send(port, "GET", "/api/auth/hosted/login?attempt=" + HostedTestSupport.ATTEMPT,
                Map.of("Sec-Fetch-Site", "same-origin", "Cookie", "__Host-hrp_attempt=" + HostedTestSupport.ATTEMPT), null);
        assertThat(start.statusCode()).isEqualTo(302);
        Map<String, String> q = new HashMap<>();
        for (String pair : URI.create(start.headers().firstValue("location").orElseThrow()).getRawQuery().split("&")) {
            String[] kv = pair.split("=", 2);
            q.put(kv[0], URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
        }
        assertThat(q.get("code_challenge_method")).isEqualTo("S256");
        Instant now = Instant.now();
        JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer(HostedTestSupport.ISSUER).audience(HostedTestSupport.CLIENT_ID).subject(subject).issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(300))).claim("nonce", q.get("nonce")).claim("token_use", "id")
                .claim("auth_time", now.getEpochSecond()).build();
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").type(JOSEObjectType.JWT).build(), claims);
        jwt.sign(new RSASSASigner(KEY));
        String idToken = jwt.serialize();
        STUB.idToken = () -> idToken;
        String code = "code-" + UUID.randomUUID();
        STUB.challengeByCode.put(code, q.get("code_challenge"));
        String binder = cookie(start, "__Host-hrp_tx");
        HttpResponse<String> done = send(port, "GET", "/api/auth/hosted/callback?code=" + code + "&state=" + java.net.URLEncoder.encode(q.get("state"), StandardCharsets.UTF_8),
                Map.of("Cookie", "__Host-hrp_tx=" + binder), null);
        assertThat(done.statusCode()).isEqualTo(302);
        String proof = done.headers().allValues("set-cookie").stream().filter(c -> c.startsWith("__Host-hrp_p_")).findFirst().orElse(null);
        assertThat(proof).as("a session was issued, redirect " + done.headers().firstValue("location").orElse("?")).isNotNull();
        String cookies = "__Host-hrp_session=" + cookie(start, "__Host-hrp_session") + "; " + proof.substring(0, proof.indexOf(';'))
                + "; __Host-hrp_attempt=" + HostedTestSupport.ATTEMPT;
        JsonNode me = JSON.readTree(send(port, "GET", "/api/auth/me", Map.of("Cookie", cookies), null).body());
        return new Browser(cookies, me.get("csrfToken").asText(), me.get("userId").asText());
    }

    private Map<String, String> as(Browser b, boolean unsafe) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Cookie", b.cookie());
        h.put("X-Expected-Account", b.account());
        if (unsafe) {
            h.put("Origin", HostedTestSupport.ORIGIN);
            h.put("X-XSRF-TOKEN", b.csrf());
            h.put("Content-Type", "application/json");
        }
        return h;
    }

    private static Map<String, Object> employee(String name, String identity, String email, String role) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("fullName", name); m.put("identityNumber", identity); m.put("dateOfBirth", "1994-06-15"); m.put("citizenship", "MALAYSIAN");
        m.put("loginEmail", email); m.put("phone", "+60 11-000 1111"); m.put("role", role); m.put("joinDate", "2025-04-01");
        m.put("monthlyBasicSalary", "3500.00"); m.put("taxResidency", "RESIDENT"); m.put("maritalStatus", "SINGLE"); m.put("dependants", "NONE");
        return m;
    }

    @Test
    void signInAndLogoutWorkThroughTheEnabledApplicationAndTheAdminOfficerOperatorSequenceHolds() throws Exception {
        // 1. Operator provisions the Admin (the hosted app is not even running).
        String adminSub = "synthetic-admin-" + UUID.randomUUID();
        assertThat(runOperator(operator("provision-admin", adminSub, Map.of("app.hosted.operator.admin-email", "admin@example.invalid", "app.hosted.operator.display-name", "Hosted Admin")))[0]).isEqualTo("0");

        STUB.reset();
        STUB.servedKeys = List.of(KEY);
        try (ConfigurableApplicationContext app = HostedTestSupport.startServer(List.of("hosted"), HostedTestSupport.settings(STUB), HostedTestSupport.LoopbackStubPolicy.class)) {
            int port = Integer.parseInt(app.getEnvironment().getProperty("local.server.port"));
            assertThat(JSON.readTree(send(port, "GET", "/api/auth/mode", Map.of(), null).body()).get("mode").asText()).isEqualTo("hosted");
            assertThat(send(port, "GET", "/api/auth/me", Map.of(), null).statusCode()).isEqualTo(401);
            assertThat(send(port, "GET", "/api/auth/me", Map.of("Authorization", "Bearer abc.def.ghi"), null).statusCode()).as("a bearer token is never accepted").isEqualTo(401);
            assertThat(send(port, "POST", "/api/auth/login", Map.of("Content-Type", "application/json"), "{\"email\":\"admin@example.invalid\",\"password\":\"x\"}").statusCode())
                    .as("no local password sign-in exists").isIn(401, 403, 404);

            Browser admin = signIn(port, adminSub);
            JsonNode me = JSON.readTree(send(port, "GET", "/api/auth/me", as(admin, false), null).body());
            assertThat(me.get("role").asText()).isEqualTo("ADMIN");

            // 2. Admin creates a passwordless Officer; 3. the operator links it (app stopped for that run, restarted after).
            HttpResponse<String> created = send(port, "POST", "/api/employees", as(admin, true), JSON.writeValueAsString(employee("Test Officer", "000000111111", "officer@example.invalid", "PAYROLL_OFFICER")));
            assertThat(created.statusCode()).isEqualTo(201);
            assertThat(JSON.readTree(created.body()).get("initialPassword").isNull()).isTrue();
            String officerSub = "synthetic-officer-" + UUID.randomUUID();
            assertThat(runOperator(operator("link-officer", officerSub, Map.of()))).containsExactly("0", "command=link-officer result=CREATED");
            Browser officer = signIn(port, officerSub);
            assertThat(JSON.readTree(send(port, "GET", "/api/auth/me", as(officer, false), null).body()).get("role").asText()).isEqualTo("PAYROLL_OFFICER");

            // Logout: CSRF protected, then the copied cookie is dead.
            Map<String, String> noCsrf = as(admin, true);
            noCsrf.remove("X-XSRF-TOKEN");
            assertThat(send(port, "POST", "/api/auth/logout", noCsrf, "{}").statusCode()).isEqualTo(403);
            HttpResponse<String> out = send(port, "POST", "/api/auth/logout", as(admin, true), "{}");
            assertThat(out.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(out.body()).get("logoutUrl").asText()).startsWith("https://idp.example.invalid/logout?client_id=");
            assertThat(send(port, "GET", "/api/auth/me", as(admin, false), null).statusCode()).as("the copied cookie").isEqualTo(401);
            assertThat(send(port, "GET", "/api/auth/me", as(officer, false), null).statusCode()).as("other sessions unaffected").isEqualTo(200);
        }
        String audit = IntegrationTestBase.OWNER_JDBC.queryForObject("SELECT string_agg(summary::text, ' ') FROM audit_event", String.class);
        assertThat(audit).doesNotContain(adminSub).doesNotContain("admin@example.invalid");
    }
}
