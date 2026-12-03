package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.portfolio.hrpayroll.security.AuthMode;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;

/** The local deployment, driven by its one AuthMode bean: mode endpoint, local login and ordinary (password) account creation. */
class LocalModeIT extends IntegrationTestBase {
    @Autowired AuthMode mode;
    @Autowired @org.springframework.beans.factory.annotation.Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings;

    @Test
    void theLocalModeIsReportedByExactlyOnePublicMapping() throws Exception {
        assertThat(mode).isEqualTo(AuthMode.LOCAL);
        assertThat(mappings.getHandlerMethods().keySet().stream().filter(i -> i.getPathPatternsCondition().getPatternValues().contains("/api/auth/mode"))).hasSize(1);
        MvcResult r = mvc.perform(get("/api/auth/mode")).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        assertThat(json.readTree(r.getResponse().getContentAsString()).get("mode").asText()).isEqualTo("local");
    }

    @Test
    void localLoginAndNormalAccountCreationStillWorkAndCreatedAccountsHoldAPassword() throws Exception {
        Accounts acc = seedAccounts();
        String adminToken = login(acc.adminEmail(), acc.adminPassword());
        assertThat(adminToken).isNotBlank();
        MvcResult created = mvc.perform(post("/api/employees").header("Authorization", bearer(adminToken)).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(validCreateBody("Local Person", "000000666666", "local@example.invalid", "EMPLOYEE")))).andReturn();
        assertThat(created.getResponse().getStatus()).isEqualTo(201);
        JsonNode body = json.readTree(created.getResponse().getContentAsString());
        String password = body.get("initialPassword").asText();
        assertThat(password).isNotBlank();
        assertThat(OWNER_JDBC.queryForObject("SELECT password_hash IS NOT NULL FROM user_identity WHERE email = 'local@example.invalid'", Boolean.class)).isTrue();
        assertThat(login("local@example.invalid", password)).isNotBlank();                 // the new account can sign in with its generated password
        // The hosted entry points do not exist for a local deployment: no session cookie is ever consulted.
        assertThat(mvc.perform(get("/api/auth/hosted/login")).andReturn().getResponse().getStatus()).isIn(401, 404);
        assertThat(mvc.perform(get("/api/auth/me")).andReturn().getResponse().getStatus()).isIn(401, 404);
    }
}
