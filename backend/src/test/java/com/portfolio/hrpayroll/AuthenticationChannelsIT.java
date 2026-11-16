package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Why CSRF protection can stay disabled (CodeQL-style finding): only an explicit {@code Authorization: Bearer} header
 * authenticates a request, and a browser never attaches that by itself. These tests pin that down with the real
 * security filter chain, PostgreSQL and synthetic accounts: a valid token in a cookie, HTTP Basic (including the real
 * synthetic credentials), or a token in the query string or a form body must not authenticate a mutation; a bearer
 * header must; logging in sets no cookie and starts no session; and every rejected attempt leaves business state
 * unchanged. Tokens and passwords are never printed. If one of these tests ever has to change because a cookie,
 * Basic, form login, a session or another token source was added, the CSRF decision must be reviewed first
 * (see docs/engineering-readiness.md).
 */
class AuthenticationChannelsIT extends IntegrationTestBase {

    private Accounts acc;
    private String adminToken;
    private String officerToken;
    private String employeeToken;
    private String pendingRequestId;

    @BeforeEach
    void signedInAccountsAndAPendingRequest() throws Exception {
        acc = seedAccounts();
        adminToken = login(acc.adminEmail(), acc.adminPassword());
        officerToken = login(acc.officerEmail(), acc.officerPassword());
        employeeToken = login(acc.employeeAEmail(), acc.employeeAPassword());
        String created = mvc.perform(post("/api/leave/requests").header(HttpHeaders.AUTHORIZATION, bearer(employeeToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("leaveType", "UNPAID", "startDate", "2026-03-02",
                                "endDate", "2026-03-03"))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        pendingRequestId = json.readTree(created).get("id").asText();
    }

    // ---- the representative mutations ---------------------------------------------------------------------------

    /** Admin mutation 1: add a company holiday. */
    private MockHttpServletRequestBuilder addHoliday(String path) {
        return post(path).contentType(MediaType.APPLICATION_JSON)
                .content("{\"date\":\"2026-09-01\",\"name\":\"Channel Probe\",\"type\":\"OPTIONAL_COMPANY_PAID\"}");
    }

    private MockHttpServletRequestBuilder addHoliday() {
        return addHoliday("/api/leave/holidays");
    }

    /** Admin mutation 2: assign an annual entitlement (a PUT). */
    private MockHttpServletRequestBuilder assign() {
        return put("/api/leave/allocations/" + acc.employeeAId() + "/2026").contentType(MediaType.APPLICATION_JSON)
                .content("{\"entitlementDays\":10,\"reason\":\"channel probe\"}");
    }

    /** Payroll Officer mutation: approve the employee's pending leave. */
    private MockHttpServletRequestBuilder approve() {
        return post("/api/approvals/" + pendingRequestId + "/approve");
    }

    private long holidays() {
        return jdbc.queryForObject("SELECT count(*) FROM holiday", Long.class);
    }

    private long allocations() {
        return jdbc.queryForObject("SELECT count(*) FROM annual_leave_allocation", Long.class);
    }

    private String leaveStatus() {
        return jdbc.queryForObject("SELECT status FROM leave_request WHERE id = ?::uuid", String.class, pendingRequestId);
    }

    private long audits() {
        return jdbc.queryForObject("SELECT count(*) FROM audit_event", Long.class);
    }

    /** Every observable business fact the mutations above could change. */
    private record State(long holidays, long allocations, String leaveStatus, long audits) {}

    private State state() {
        return new State(holidays(), allocations(), leaveStatus(), audits());
    }

    private void assertRejectedAndUnchanged(MockHttpServletRequestBuilder request, State before) throws Exception {
        mvc.perform(request).andExpect(status().isUnauthorized());
        assertThat(state()).as("a rejected request changed business state").isEqualTo(before);
    }

    // ---- cookies alone ------------------------------------------------------------------------------------------

    private Cookie[] cookiesCarrying(String token) {
        // Every name a framework, a convention or a developer might plausibly read a credential from.
        return new Cookie[] {new Cookie("Authorization", "Bearer " + token), new Cookie("Authorization", token),
                new Cookie("token", token), new Cookie("access_token", token), new Cookie("jwt", token),
                new Cookie("bearer", token), new Cookie("JSESSIONID", token), new Cookie("SESSION", token),
                new Cookie("XSRF-TOKEN", token)};
    }

    @Test
    void validTokensInCookiesAloneCannotAuthenticateAdminOrOfficerMutations() throws Exception {
        State before = state();
        assertRejectedAndUnchanged(addHoliday().cookie(cookiesCarrying(adminToken)), before);
        assertRejectedAndUnchanged(assign().cookie(cookiesCarrying(adminToken)), before);
        assertRejectedAndUnchanged(approve().cookie(cookiesCarrying(officerToken)), before);
        // Mixed: a cookie token cannot lend authority to a request that carries a different role's bearer header.
        mvc.perform(addHoliday().header(HttpHeaders.AUTHORIZATION, bearer(employeeToken))
                .cookie(cookiesCarrying(adminToken))).andExpect(status().isForbidden());
        assertThat(state()).isEqualTo(before);
    }

    // ---- no other credential channel replaces the bearer header ----------------------------------------------------

    private static String basic(String user, String secret) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + secret).getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void httpBasicCannotReplaceTheBearerHeader() throws Exception {
        State before = state();
        // The real synthetic credentials in Basic form, and a token used as a Basic username or password.
        for (String header : new String[] {basic(acc.adminEmail(), acc.adminPassword()), basic(adminToken, ""),
                basic("user", adminToken)}) {
            assertRejectedAndUnchanged(addHoliday().header(HttpHeaders.AUTHORIZATION, header), before);
            assertRejectedAndUnchanged(assign().header(HttpHeaders.AUTHORIZATION, header), before);
        }
        for (String header : new String[] {basic(acc.officerEmail(), acc.officerPassword()), basic("user", officerToken)}) {
            assertRejectedAndUnchanged(approve().header(HttpHeaders.AUTHORIZATION, header), before);
        }
    }

    @Test
    void queryStringAndFormBodyTokensCannotReplaceTheBearerHeader() throws Exception {
        State before = state();
        for (String name : new String[] {"access_token", "token", "jwt", "bearer"}) {
            assertRejectedAndUnchanged(addHoliday("/api/leave/holidays?" + name + "=" + adminToken), before);
        }
        assertRejectedAndUnchanged(approve().param("access_token", officerToken), before);
        assertRejectedAndUnchanged(post("/api/approvals/" + pendingRequestId + "/approve?access_token=" + officerToken),
                before);
        // The OAuth 2.0 form-body method, on a POST and on a PUT.
        assertRejectedAndUnchanged(post("/api/leave/holidays").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .content("access_token=" + adminToken + "&date=2026-09-01&name=Channel+Probe"), before);
        assertRejectedAndUnchanged(post("/api/approvals/" + pendingRequestId + "/approve")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).content("access_token=" + officerToken), before);
        assertRejectedAndUnchanged(put("/api/leave/allocations/" + acc.employeeAId() + "/2026")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .content("access_token=" + adminToken + "&entitlementDays=10&reason=x"), before);
        // A read, where a URI query token would otherwise be most plausible.
        mvc.perform(get("/api/leave/allocations?access_token=" + adminToken)).andExpect(status().isUnauthorized());
    }

    // ---- the same requests with a bearer header succeed --------------------------------------------------------------

    @Test
    void equivalentRequestsWithBearerHeadersSucceed() throws Exception {
        State before = state();
        mvc.perform(addHoliday().header(HttpHeaders.AUTHORIZATION, bearer(adminToken))).andExpect(status().isCreated());
        mvc.perform(assign().header(HttpHeaders.AUTHORIZATION, bearer(adminToken))).andExpect(status().isOk());
        mvc.perform(approve().header(HttpHeaders.AUTHORIZATION, bearer(officerToken))).andExpect(status().isOk());
        State after = state();
        assertThat(after.holidays()).isEqualTo(before.holidays() + 1);
        assertThat(after.allocations()).isEqualTo(before.allocations() + 1);
        assertThat(after.leaveStatus()).isEqualTo("APPROVED");
        assertThat(after.audits()).isGreaterThan(before.audits());
    }

    // ---- logging in sets no cookie and starts no session -------------------------------------------------------------

    private void assertNoCookieAndNoSession(MvcResult result, String what) {
        assertThat(result.getResponse().getCookies()).as(what + ": no cookie issued").isEmpty();
        assertThat(result.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).as(what + ": no Set-Cookie header").isEmpty();
        assertThat(result.getRequest().getSession(false)).as(what + ": no server-side session created").isNull();
    }

    @Test
    void loginAndAuthenticatedRequestsIssueNoCookieAndCreateNoServerSideSession() throws Exception {
        String body = json.writeValueAsString(Map.of("email", acc.adminEmail(), "password", acc.adminPassword()));
        assertNoCookieAndNoSession(mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn(), "login");
        String wrong = json.writeValueAsString(Map.of("email", acc.adminEmail(), "password", "not-" + UUID.randomUUID()));
        assertNoCookieAndNoSession(mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(wrong))
                .andExpect(status().isUnauthorized()).andReturn(), "failed login");
        assertNoCookieAndNoSession(mvc.perform(get("/api/me").header(HttpHeaders.AUTHORIZATION, bearer(adminToken)))
                .andExpect(status().isOk()).andReturn(), "an authenticated read");
        assertNoCookieAndNoSession(mvc.perform(addHoliday().header(HttpHeaders.AUTHORIZATION, bearer(adminToken)))
                .andExpect(status().isCreated()).andReturn(), "an authenticated mutation");
        assertNoCookieAndNoSession(mvc.perform(addHoliday("/api/leave/holidays").cookie(new Cookie("JSESSIONID", "x")))
                .andExpect(status().isUnauthorized()).andReturn(), "a rejected request");
        // The token is the only thing carrying identity: without it the same call is anonymous.
        mvc.perform(get("/api/me")).andExpect(status().isUnauthorized());
    }
}
