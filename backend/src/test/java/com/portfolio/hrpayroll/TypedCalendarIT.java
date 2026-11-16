package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.portfolio.hrpayroll.OvertimeTestConfigs.TestClockConfig;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;

/** Step 3: typed holidays, D-60 completion prerequisites, D-61 derived replacements, classification and clock info. */
@Import(TestClockConfig.class)
class TypedCalendarIT extends OvertimeTestBase {
    static final int Y = 2031;

    static String cy(int year) {
        return "/api/leave/calendar-years/" + year;
    }

    JsonNode add(String date, String name, String type, String kind, int expected) throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("date", date, "name", name));
        if (type != null) body.put("type", type);
        if (kind != null) body.put("mandatoryKind", kind);
        return call(post("/api/leave/holidays"), admin, body, expected);
    }

    JsonNode complete(Object body, int expected) throws Exception {
        return call(post(cy(Y) + "/complete"), admin, body, expected);
    }

    @Test
    void completionNeedsTheNoticeConfirmation() throws Exception {
        prepareCompletable(Y);
        complete(null, 400);
        complete(Map.of("noticeConfirmed", false), 400);
        assertThat(count("SELECT count(*) FROM holiday_calendar_year WHERE calendar_year = ? AND status = 'COMPLETE'", Y)).isZero();
        JsonNode done = complete(NOTICE, 200);
        assertThat(done.get("status").asText()).isEqualTo("COMPLETE");
        assertThat(done.get("completionRulesVersion").asInt()).isEqualTo(1);
        assertThat(done.get("jurisdiction").asText()).isEqualTo("SELANGOR");
        assertThat(done.get("noticeDeclaredAt").isNull()).isFalse();
        assertThat(done.get("legacyComplete").asBoolean()).isFalse();
    }

    @Test
    void everyPrerequisiteBlocksCompletionWithAnExplanation() throws Exception {
        String detail = complete(NOTICE, 409).get("detail").asText();
        assertThat(detail).contains("jurisdiction").contains("NATIONAL_DAY").contains("six selected");
        assertThat(call(get(cy(Y)), admin, null, 200).get("completionBlockers").size()).isGreaterThan(2);

        prepareCompletable(Y);
        JsonNode extra = add("2031-12-30", "Seventh", "SELECTED_SIX", null, 201);
        assertThat(complete(NOTICE, 409).get("detail").asText()).contains("six selected");
        call(delete("/api/leave/holidays/" + extra.get("id").asText()), admin, null, 204);

        JsonNode dup = add("2031-12-31", "Second national", "MANDATORY", "NATIONAL_DAY", 201);
        assertThat(complete(NOTICE, 409).get("detail").asText()).contains("NATIONAL_DAY");
        call(delete("/api/leave/holidays/" + dup.get("id").asText()), admin, null, 204);

        OWNER_JDBC.update("INSERT INTO holiday (id, holiday_date, name, holiday_type, version, created_at, updated_at) "
                + "VALUES (?, '2031-12-29', 'Legacy', 'UNCLASSIFIED', 0, now(), now())", UUID.randomUUID());
        assertThat(complete(NOTICE, 409).get("detail").asText()).contains("unclassified");
        assertThat(call(get(cy(Y)), admin, null, 200).get("unclassifiedCount").asInt()).isEqualTo(1);
        OWNER_JDBC.update("DELETE FROM holiday WHERE name = 'Legacy'");
        complete(NOTICE, 200);
    }

    @Test
    void manualCreationRejectsUnclassifiedDerivedAndMismatchedKinds() throws Exception {
        add("2031-03-04", "x", null, null, 400);
        add("2031-03-04", "x", "UNCLASSIFIED", null, 400);
        add("2031-03-04", "x", "STATUTORY_SUBSTITUTE", null, 400);
        add("2031-03-04", "x", "MANDATORY", null, 400);
        add("2031-03-04", "x", "SELECTED_SIX", "NATIONAL_DAY", 400);
        add("2031-03-04", "x", "OPTIONAL_COMPANY_PAID", "NATIONAL_DAY", 400);
        assertThat(count("SELECT count(*) FROM holiday WHERE holiday_date = '2031-03-04'")).isZero();
        add("2031-03-04", "x", "ADDITIONAL_FEDERAL", null, 201);
    }

    @Test
    void duplicateDatesAreAllowedForDifferentNamesButNotTheSameName() throws Exception {
        add("2031-03-04", "One", "OPTIONAL_COMPANY_PAID", null, 201);
        add("2031-03-04", "Two", "OPTIONAL_COMPANY_PAID", null, 201);
        add("2031-03-04", "One", "OPTIONAL_COMPANY_PAID", null, 409);
    }

    @Test
    void aSundayHolidayGetsADerivedSubstituteInADraftYearAndItFollowsTheOrigin() throws Exception {
        JsonNode origin = add("2031-03-09", "Sunday event", "SELECTED_SIX", null, 201); // a Sunday
        var derived = OWNER_JDBC.queryForMap("SELECT id, holiday_date, replacement_reason, replaces_holiday_id FROM holiday "
                + "WHERE holiday_type = 'STATUTORY_SUBSTITUTE'");
        assertThat(derived.get("holiday_date").toString()).isEqualTo("2031-03-10");
        assertThat(derived.get("replacement_reason")).isEqualTo("SUNDAY_REST_DAY");
        assertThat(derived.get("replaces_holiday_id").toString()).isEqualTo(origin.get("id").asText());
        String derivedId = derived.get("id").toString();

        call(put("/api/leave/holidays/" + derivedId), admin,
                Map.of("date", "2031-03-11", "name", "x", "type", "OPTIONAL_COMPANY_PAID"), 409);
        call(delete("/api/leave/holidays/" + derivedId), admin, null, 409);

        call(put("/api/leave/holidays/" + origin.get("id").asText()), admin,
                Map.of("date", "2031-03-12", "name", "Sunday event", "version", origin.get("version").asLong(),
                        "type", "SELECTED_SIX"), 200);
        assertThat(count("SELECT count(*) FROM holiday WHERE holiday_type = 'STATUTORY_SUBSTITUTE'")).isZero();
    }

    @Test
    void classifyWorksOnlyOnUnclassifiedRowsInDraftYearsAndIsAudited() throws Exception {
        UUID id = UUID.randomUUID();
        OWNER_JDBC.update("INSERT INTO holiday (id, holiday_date, name, holiday_type, version, created_at, updated_at) "
                + "VALUES (?, '2031-03-04', 'Legacy', 'UNCLASSIFIED', 0, now(), now())", id);
        String url = "/api/leave/holidays/" + id + "/classify";
        call(post(url), officer, Map.of("type", "MANDATORY", "mandatoryKind", "NATIONAL_DAY"), 403);
        call(post(url), admin, Map.of("type", "UNCLASSIFIED"), 400);
        call(post(url), admin, Map.of("type", "STATUTORY_SUBSTITUTE"), 400);
        call(post(url), admin, Map.of("type", "MANDATORY"), 400);
        long audits = count("SELECT count(*) FROM audit_event");
        JsonNode ok = call(post(url), admin, Map.of("type", "MANDATORY", "mandatoryKind", "NATIONAL_DAY"), 200);
        assertThat(ok.get("type").asText()).isEqualTo("MANDATORY");
        assertThat(count("SELECT count(*) FROM audit_event")).isEqualTo(audits + 1);
        call(post(url), admin, Map.of("type", "SELECTED_SIX"), 409);

        UUID id2 = UUID.randomUUID();
        OWNER_JDBC.update("INSERT INTO holiday (id, holiday_date, name, holiday_type, version, created_at, updated_at) "
                + "VALUES (?, '2025-03-04', 'Legacy 2025', 'UNCLASSIFIED', 0, now(), now())", id2);
        call(post("/api/leave/holidays/" + id2 + "/classify"), admin, Map.of("type", "OPTIONAL_COMPANY_PAID"), 409);
    }

    @Test
    void reopeningClearsTheD60Record() throws Exception {
        prepareCompletable(Y);
        complete(NOTICE, 200);
        call(post(cy(Y) + "/reopen"), admin, Map.of("reason", "synthetic"), 200);
        var row = OWNER_JDBC.queryForMap("SELECT jurisdiction, notice_declared_by, completion_rules_version "
                + "FROM holiday_calendar_year WHERE calendar_year = ?", Y);
        assertThat(row.values()).containsOnlyNulls();
    }

    @Test
    void aLegacyCompleteYearBlocksOvertimeUntilItIsReopenedClassifiedAndCompletedAgain() throws Exception {
        // A year Completed before V7 (no D-60 record) with an unclassified holiday.
        OWNER_JDBC.update("DELETE FROM holiday_calendar_year WHERE calendar_year = 2026");
        OWNER_JDBC.update("INSERT INTO holiday_calendar_year (calendar_year, status, completed_by, completed_at, version, "
                + "updated_at) VALUES (2026, 'COMPLETE', ?, now(), 0, now())", UUID.randomUUID());
        OWNER_JDBC.update("INSERT INTO holiday (id, holiday_date, name, holiday_type, version, created_at, updated_at) "
                + "VALUES (?, '2026-12-25', 'Legacy', 'UNCLASSIFIED', 0, now(), now())", UUID.randomUUID());
        JsonNode view = call(get(cy(2026)), admin, null, 200);
        assertThat(view.get("legacyComplete").asBoolean()).isTrue();
        assertThat(view.get("unclassifiedCount").asInt()).isEqualTo(1);

        JsonNode blocked = submit(empA, MON, 60, 409);
        assertThat(blocked.get("detail").asText()).isNotBlank();
        assertThat(count("SELECT count(*) FROM overtime_entry")).isZero();

        // History is unchanged by merely being legacy-complete; reopening, classifying and completing again unblocks.
        call(post(cy(2026) + "/reopen"), admin, Map.of("reason", "synthetic"), 200);
        UUID legacy = OWNER_JDBC.queryForObject("SELECT id FROM holiday WHERE name = 'Legacy'", UUID.class);
        call(post("/api/leave/holidays/" + legacy + "/classify"), admin, Map.of("type", "OPTIONAL_COMPANY_PAID"), 200);
        completeOk(2026);
        submit(empA, MON, 60, 201);
    }

    @Test
    void settingsCannotChangeEmployerOrJurisdictionWhileAD60YearIsCompleteButCanAfterReopening() throws Exception {
        prepareCompletable(Y);
        complete(NOTICE, 200);
        JsonNode current = call(get("/api/payroll/settings"), admin, null, 200);
        long version = current.get("version").asLong();
        String settingsBefore = OWNER_JDBC.queryForMap("SELECT * FROM company_payroll_settings").toString();
        long audits = count("SELECT count(*) FROM audit_event");

        call(put("/api/payroll/settings"), admin, Map.of("employerName", "Renamed Sdn Bhd (synthetic)",
                "workJurisdiction", current.get("workJurisdiction").asText(), "version", version), 409);
        call(put("/api/payroll/settings"), admin, Map.of("employerName", current.get("employerName").asText(),
                "workJurisdiction", "JOHOR", "version", version), 409);
        assertThat(OWNER_JDBC.queryForMap("SELECT * FROM company_payroll_settings").toString()).isEqualTo(settingsBefore);
        assertThat(count("SELECT count(*) FROM audit_event")).isEqualTo(audits);

        // The shared arrangement also completed 2025 and 2026 under the D-60 rules: every such year blocks the change.
        call(post(cy(Y) + "/reopen"), admin, Map.of("reason", "synthetic"), 200);
        call(put("/api/payroll/settings"), admin, Map.of("employerName", "Renamed Sdn Bhd (synthetic)",
                "workJurisdiction", "JOHOR", "version", version), 409);
        call(post(cy(2025) + "/reopen"), admin, Map.of("reason", "synthetic"), 200);
        call(post(cy(2026) + "/reopen"), admin, Map.of("reason", "synthetic"), 200);
        call(put("/api/payroll/settings"), admin, Map.of("employerName", "Renamed Sdn Bhd (synthetic)",
                "workJurisdiction", "JOHOR", "version", version), 200);
        assertThat(OWNER_JDBC.queryForObject("SELECT work_jurisdiction FROM company_payroll_settings", String.class))
                .isEqualTo("JOHOR");
    }
}
