package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.portfolio.hrpayroll.payroll.document.GlossaryService;
import com.portfolio.hrpayroll.payroll.document.GlossaryService.Glossary;
import com.portfolio.hrpayroll.payroll.document.PayslipFields;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * V14, the forward-only release of the bilingual payslip glossary PSG-2026-01 (owner self-review): the migration on a fresh
 * database, the released version, reviewer, time and checksum, both languages for all 31 fields, the registry's protections and
 * the runtime role's privileges, and that V1 to V13 are byte-for-byte unchanged.
 */
class GlossaryReleaseIT extends IntegrationTestBase {
    static final String VERSION = "PSG-2026-01";
    static final String FINAL_SHA256 = "b5f6093a0877e1edc3e054b2c31787bcd6c8d6adabfe41b20d39bdc398fba441";
    static final Instant REVIEWED_AT = Instant.parse("2026-11-16T14:25:44Z");          // 2026-11-16 22:25:44 Asia/Kuala_Lumpur
    static final String V14_FILE = "db/migration/V14__payslip_glossary_release_PSG_2026_01.sql";

    /**
     * SHA-256 of V1 to V13 as they were before V14 was added: they must never change. The hashes are of the CANONICAL content: line
     * endings normalised to LF before hashing, because the repository stores text with LF (.gitattributes: text=auto eol=lf) while a
     * Windows working tree may hold CRLF bytes. Nothing else is normalised: any other change to a migration changes its hash.
     */
    static final Map<String, String> V1_TO_V13 = new LinkedHashMap<>();
    static {
        V1_TO_V13.put("V1__foundation.sql", "4080cf5537e59eb4208e77748affbcdd354abcc1079df20f08b6b492c2ece85d");
        V1_TO_V13.put("V2__runtime_role_privileges.sql", "05b2deca66f1caf8fb6d5c8af620e3ebd03365284623cd32403287b98a3506ff");
        V1_TO_V13.put("V3__leave_and_calendar.sql", "8f7af6c6f765071e77c9609b6f7f1d0f06336a155def209c9e1fa9ae81d20170");
        V1_TO_V13.put("V4__overtime_foundation.sql", "17758dbc0fc06f0523ace70f2df8e8539f89c4397f5edd9bb97e48771919c2df");
        V1_TO_V13.put("V5__payroll_company_and_declarations.sql", "95b3d0d427c72a9cb7a8d2787969cf9bd6cafb623166e76de4f4e4b214a846b4");
        V1_TO_V13.put("V6__notifications.sql", "b898d9c6dbfa3b4a65b605fe2167a23dd0b96a93d664edb0205c74f481e59d08");
        V1_TO_V13.put("V7__typed_holidays_and_calendar_completion.sql", "c06c5df1c57ee0d3cae2e71f188c49e79aae640ed51d5d74b324785850cf0a57");
        V1_TO_V13.put("V8__substitute_holidays.sql", "848d1d4b9d6a82b0b9fea400222b63b22848e78d651843fa3ae67a3efaa5b75e");
        V1_TO_V13.put("V9__overtime_administrative_invalidation.sql", "5ceab96c49747c77489d5eaccf7627ed0da6a57132eaa446925cbb0c768af08a");
        V1_TO_V13.put("V10__statutory_rule_versions.sql", "6234399b1fcba9f1e70c0136ccdf375d21a2593f12e9f35a9f0af690f9e8ae73");
        V1_TO_V13.put("V11__payroll_runs_and_revisions.sql", "de0b1a2def0374dbc2712b8666ee53acd92cc390e50ef948ac94ff689b8a216e");
        V1_TO_V13.put("V12__payroll_lifecycle.sql", "c10e6d2af10a96ea894c61a8c80c0ea1bf5428d4c3dc1e3e57187ef95cbaf592");
        V1_TO_V13.put("V13__payslip_glossary_documents_jobs.sql", "5f0f2784047dab564942236ab58e4dae38f2b3e64d13b839c48815ccea8c2623");
    }

    /** The owner-approved wording, key by key: {ms, en}. Any change needs a new glossary version, never an edit of PSG-2026-01. */
    static final Map<String, String[]> APPROVED = new LinkedHashMap<>();
    static {
        String[][] t = {
            {"title", "Penyata Gaji", "Payslip"}, {"employer", "Majikan", "Employer"}, {"employeeName", "Nama Pekerja", "Employee name"},
            {"employeeNo", "No. Pekerja", "Employee no."}, {"identity", "No. Pengenalan (disamarkan)", "Identity no. (masked)"},
            {"wageMonth", "Bulan Gaji", "Wage month"}, {"paymentDate", "Tarikh Bayaran Direkodkan", "Recorded payment date"},
            {"dayCounts", "Kiraan Hari", "Day counts"}, {"scheduledNormalWorkingDays", "Hari Kerja Dijadualkan", "Scheduled working days"},
            {"paidNormalWorkingDays", "Hari Kerja Berbayar", "Paid working days"}, {"annualLeaveDays", "Hari Cuti Tahunan", "Annual leave days"},
            {"unpaidWorkingDays", "Hari Kerja Tanpa Gaji", "Unpaid working days"},
            {"prorationEligibleCalendarDays", "Hari Kalendar Layak (Pro Rata)", "Eligible calendar days (proration)"},
            {"prorationCalendarDaysInMonth", "Jumlah Hari Kalendar Bulan", "Calendar days in month"}, {"earnings", "Pendapatan", "Earnings"},
            {"contractualMonthlyRate", "Kadar Gaji Bulanan Kontrak", "Contractual monthly rate"},
            {"basicPayable", "Gaji Pokok Perlu Dibayar", "Basic pay payable"}, {"overtimeMinutes", "Kerja Lebih Masa (minit)", "Overtime (minutes)"},
            {"overtimePay", "Bayaran Kerja Lebih Masa", "Overtime pay"}, {"gross", "Gaji Kasar", "Gross pay"}, {"deductions", "Potongan", "Deductions"},
            {"epf", "KWSP", "EPF"}, {"socso", "PERKESO", "SOCSO"}, {"skbbk", "SKBBK (LINDUNG 24 Jam)", "SKBBK (LINDUNG 24/7)"},
            {"eis", "SIP", "EIS"}, {"pcb", "PCB (Potongan Cukai Bulanan)", "PCB (monthly tax deduction)"},
            {"totalDeductions", "Jumlah Potongan", "Total deductions"}, {"netPay", "Gaji Bersih", "Net pay"},
            {"employerContributions", "Caruman Majikan", "Employer contributions"}, {"employerTotal", "Jumlah Caruman Majikan", "Employer total"},
            {"employerNote", "Untuk makluman sahaja; tidak ditolak daripada gaji anda.", "For information only; not deducted from your pay."}};
        for (String[] r : t) APPROVED.put(r[0], new String[] {r[1], r[2]});
    }

    @Autowired GlossaryService glossaries;

    static byte[] resource(String path) throws Exception {
        try (var in = GlossaryReleaseIT.class.getClassLoader().getResourceAsStream(path)) {
            assertThat(in).as(path).isNotNull();
            return in.readAllBytes();
        }
    }

    /** SHA-256 of the content with CRLF line endings normalised to LF (and nothing else changed), identical on every platform. */
    static String canonicalSha(byte[] b) throws Exception {
        java.io.ByteArrayOutputStream lf = new java.io.ByteArrayOutputStream(b.length);
        for (int i = 0; i < b.length; i++) {
            if (b[i] == '\r' && i + 1 < b.length && b[i + 1] == '\n') continue;      // drop the CR of a CRLF pair
            lf.write(b[i]);
        }
        return sha(lf.toByteArray());
    }

    static String sha(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    @Test
    void versionsOneToThirteenAreUnchangedAndV14IsTheOnlyAddition() throws Exception {
        for (var e : V1_TO_V13.entrySet()) {
            assertThat(canonicalSha(resource("db/migration/" + e.getKey()))).as(e.getKey()).isEqualTo(e.getValue());
        }
        // V14 is present exactly once and is the highest version (nothing was slipped in beside it).
        var dir = java.nio.file.Path.of("src/main/resources/db/migration");
        try (var files = java.nio.file.Files.list(dir)) {
            List<String> names = files.map(p -> p.getFileName().toString()).filter((n) -> n.startsWith("V")).toList();
            // Later migrations (V15 and up, hosted authentication) are forward-only additions: only versions 1 to 14 are counted here.
            assertThat(names.stream().filter((n) -> Integer.parseInt(n.substring(1, n.indexOf("__"))) <= 14).toList()).hasSize(14);
            assertThat(names.stream().filter((n) -> n.startsWith("V14__")).toList()).containsExactly("V14__payslip_glossary_release_PSG_2026_01.sql");
        }
    }

    @Test
    void theShippedResourceIsExactlyTheApprovedGlossaryWithTheRecordedChecksum() throws Exception {
        byte[] bytes = resource("payslip-glossary/" + VERSION + ".json");
        assertThat(sha(bytes)).isEqualTo(FINAL_SHA256);
        String sql = new String(resource(V14_FILE), StandardCharsets.UTF_8);
        assertThat(sql).contains("'" + FINAL_SHA256 + "'").contains("'" + VERSION + "'").contains("'PROJECT_OWNER_SELF_REVIEW'")
                .contains("TIMESTAMPTZ '2026-11-16 22:25:44+08:00'").contains("'payslip-glossary/" + VERSION + ".json'");
        // Exactly 31 fields, the same as the keys the renderer requires, none extra, labels exactly as approved.
        var root = new tools.jackson.databind.json.JsonMapper().readTree(new String(bytes, StandardCharsets.UTF_8));
        assertThat(root.path("version").asText()).isEqualTo(VERSION);
        assertThat(root.path("fields").size()).isEqualTo(31).isEqualTo(PayslipFields.KEYS.size());
        assertThat(APPROVED.keySet()).containsExactlyElementsOf(PayslipFields.KEYS);
        for (var e : APPROVED.entrySet()) {
            assertThat(root.path("fields").path(e.getKey()).path("ms").asText()).as(e.getKey() + " ms").isEqualTo(e.getValue()[0]);
            assertThat(root.path("fields").path(e.getKey()).path("en").asText()).as(e.getKey() + " en").isEqualTo(e.getValue()[1]);
        }
    }

    @Test
    void migratingAFreshDatabaseReleasesTheGlossaryAndKeepsTheRegistryProtections() throws Exception {
        String db = "v14_fresh_check";
        OWNER_JDBC.execute("CREATE DATABASE " + db);
        String url = POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/" + db);
        DriverManagerDataSource owner = new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword());
        // Target 14: this test is about the glossary release; migrations after V14 are exercised by their own tests.
        var result = Flyway.configure().dataSource(owner).locations("classpath:db/migration").target(org.flywaydb.core.api.MigrationVersion.fromVersion("14")).load().migrate();
        assertThat(result.migrationsExecuted).isEqualTo(14);
        JdbcTemplate fresh = new JdbcTemplate(owner);
        assertThat(fresh.queryForObject("select max(version::int) from flyway_schema_history where success", Integer.class)).isEqualTo(14);

        // Exactly one release, with the recorded reviewer, time and checksum.
        assertThat(fresh.queryForObject("select count(*) from payslip_glossary_version", Integer.class)).isEqualTo(1);
        Map<String, Object> row = fresh.queryForMap("select version_id, resource_path, resource_checksum, reviewer_identity, reviewed_at, released from payslip_glossary_version");
        assertThat(row.get("version_id")).isEqualTo(VERSION);
        assertThat(row.get("resource_path")).isEqualTo("payslip-glossary/" + VERSION + ".json");
        assertThat(row.get("resource_checksum")).isEqualTo(FINAL_SHA256);
        assertThat(row.get("reviewer_identity")).isEqualTo("PROJECT_OWNER_SELF_REVIEW");
        assertThat(((java.sql.Timestamp) row.get("reviewed_at")).toInstant()).isEqualTo(REVIEWED_AT);
        assertThat(row.get("released")).isEqualTo(true);

        // Append-only: even the owner cannot change or remove a release (a correction needs a new version and a new migration).
        assertThrows(DataAccessException.class, () -> fresh.update("update payslip_glossary_version set released = false"));
        assertThrows(DataAccessException.class, () -> fresh.update("update payslip_glossary_version set resource_checksum = repeat('0', 64)"));
        assertThrows(DataAccessException.class, () -> fresh.update("delete from payslip_glossary_version"));
        // The registry's own rules still hold: a malformed checksum or version id, or a resource path that is not the version's, is refused.
        assertThrows(DataAccessException.class, () -> fresh.update("insert into payslip_glossary_version values ('PSG-X', 'payslip-glossary/PSG-X.json', 'nothex', 'r', now(), true)"));
        assertThrows(DataAccessException.class, () -> fresh.update("insert into payslip_glossary_version values ('BAD', 'payslip-glossary/BAD.json', repeat('a', 64), 'r', now(), true)"));
        assertThrows(DataAccessException.class, () -> fresh.update("insert into payslip_glossary_version values ('PSG-Y', 'elsewhere.json', repeat('a', 64), 'r', now(), true)"));

        // Runtime privileges: the application role may read the registry and nothing else.
        DriverManagerDataSource runtime = new DriverManagerDataSource(url, RUNTIME_ROLE, RUNTIME_PASSWORD);
        JdbcTemplate app = new JdbcTemplate(runtime);
        assertThat(app.queryForObject("select count(*) from payslip_glossary_version where released", Integer.class)).isEqualTo(1);
        assertThrows(DataAccessException.class, () -> app.update("insert into payslip_glossary_version values ('PSG-Z', 'payslip-glossary/PSG-Z.json', repeat('a', 64), 'r', now(), true)"));
        assertThrows(DataAccessException.class, () -> app.update("update payslip_glossary_version set released = false"));
        assertThrows(DataAccessException.class, () -> app.update("delete from payslip_glossary_version"));
        assertThat(app.queryForObject("select has_table_privilege('hrpayroll_app', 'payslip_glossary_version', 'INSERT, UPDATE, DELETE, TRUNCATE')", Boolean.class)).isFalse();
        assertThat(app.queryForObject("select has_table_privilege('hrpayroll_app', 'payslip_glossary_version', 'SELECT')", Boolean.class)).isTrue();
    }

    @Test
    void theReleaseVerifiesAndDefinesAll31FieldsInBothLanguages() throws Exception {
        // Apply the very migration file to the application's database (the registry is truncated before each test).
        String sql = new String(resource(V14_FILE), StandardCharsets.UTF_8);
        OWNER_JDBC.execute(sql);
        assertThat(glossaries.status().released()).isTrue();
        assertThat(glossaries.status().verified()).isTrue();
        assertThat(glossaries.status().versionId()).isEqualTo(VERSION);
        assertThat(glossaries.status().reviewedAt()).isEqualTo(REVIEWED_AT);
        Glossary g = glossaries.newestReleased().orElseThrow();
        assertThat(g.versionId()).isEqualTo(VERSION);
        assertThat(g.checksum()).isEqualTo(FINAL_SHA256);
        assertThat(g.labels()).hasSize(31);
        for (String key : PayslipFields.KEYS) {
            assertThat(g.label(key).ms()).as(key + " ms").isNotBlank().isEqualTo(APPROVED.get(key)[0]);
            assertThat(g.label(key).en()).as(key + " en").isNotBlank().isEqualTo(APPROVED.get(key)[1]);
        }
        assertThat(glossaries.released(VERSION)).isPresent();
        Timestamp at = OWNER_JDBC.queryForObject("select reviewed_at from payslip_glossary_version where version_id = ?", Timestamp.class, VERSION);
        assertThat(at.toInstant()).isEqualTo(REVIEWED_AT);
        assertThat(OWNER_JDBC.queryForObject("select reviewer_identity from payslip_glossary_version", String.class)).isEqualTo("PROJECT_OWNER_SELF_REVIEW");
    }

    @Test
    void theCanonicalMigrationHashIgnoresOnlyTheLineEndingStyle() throws Exception {
        String text = "CREATE TABLE t (\n    id int PRIMARY KEY\n);\n-- comment\n";
        byte[] lf = text.getBytes(StandardCharsets.UTF_8);
        byte[] crlf = text.replace("\n", "\r\n").getBytes(StandardCharsets.UTF_8);
        assertThat(crlf).isNotEqualTo(lf);                                          // the raw bytes differ (this is what broke CI)
        assertThat(sha(crlf)).isNotEqualTo(sha(lf));
        assertThat(canonicalSha(crlf)).isEqualTo(canonicalSha(lf));                 // the canonical hash does not
        // Any real content change still changes it: a word, whitespace inside a line, a lone CR (not part of a CRLF pair), or a missing final newline.
        assertThat(canonicalSha(text.replace("int", "bigint").getBytes(StandardCharsets.UTF_8))).isNotEqualTo(canonicalSha(lf));
        assertThat(canonicalSha(text.replace("    id", "   id").getBytes(StandardCharsets.UTF_8))).isNotEqualTo(canonicalSha(lf));
        assertThat(canonicalSha(text.replace("CREATE TABLE", "CREATE\rTABLE").getBytes(StandardCharsets.UTF_8))).isNotEqualTo(canonicalSha(lf));
        assertThat(canonicalSha(text.stripTrailing().getBytes(StandardCharsets.UTF_8))).isNotEqualTo(canonicalSha(lf));
        // Mixed endings normalise to the same canonical form as pure LF.
        assertThat(canonicalSha("a\r\nb\nc\r\n".getBytes(StandardCharsets.UTF_8))).isEqualTo(canonicalSha("a\nb\nc\n".getBytes(StandardCharsets.UTF_8)));
    }
}
