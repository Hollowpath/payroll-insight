package com.portfolio.hrpayroll.payroll.document;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The reviewed bilingual payslip glossary (plan section 9). A version exists only as a classpath resource
 * {@code payslip-glossary/PSG-<version>.json} AND a {@code payslip_glossary_version} row recorded by an owner-controlled
 * forward-only migration with the reviewer's identity, review time and checksum. This class has no write path, designates no
 * reviewer and performs no translation. A version is usable only when its row is released, the resource exists, its SHA-256
 * equals the recorded checksum, and it defines both languages for every required field. Anything else means payslip
 * generation stays blocked.
 */
@Service
public class GlossaryService {
    private static final Logger log = LoggerFactory.getLogger(GlossaryService.class);

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;

    public GlossaryService(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /** A verified glossary: {@code labels.get(key)} is {ms, en}. */
    public record Glossary(String versionId, String checksum, Map<String, Label> labels) {
        public Label label(String key) {
            return labels.get(key);
        }
    }

    public record Label(String ms, String en) {}

    private record Row(String versionId, String path, String checksum) {}

    /**
     * What the Admin may see about the glossary: whether a release exists and verifies. It carries no reviewer identity,
     * checksum or label text, and it cannot change anything.
     */
    public record Status(boolean released, boolean verified, String versionId, java.time.Instant reviewedAt) {}

    public Status status() {
        return jdbc.sql("select version_id, resource_path, resource_checksum, reviewed_at from payslip_glossary_version where released "
                        + "order by reviewed_at desc, version_id desc limit 1")
                .query((rs, n) -> new Object[] {new Row(rs.getString(1), rs.getString(2), rs.getString(3)), rs.getTimestamp(4).toInstant()})
                .optional()
                .map((o) -> new Status(true, verify((Row) o[0]).isPresent(), ((Row) o[0]).versionId(), (java.time.Instant) o[1]))
                .orElse(new Status(false, false, null, null));
    }

    /** The newest released version that verifies, or empty (generation blocked). */
    public Optional<Glossary> newestReleased() {
        List<Row> rows = jdbc.sql("select version_id, resource_path, resource_checksum from payslip_glossary_version "
                        + "where released order by reviewed_at desc, version_id desc")
                .query((rs, n) -> new Row(rs.getString(1), rs.getString(2), rs.getString(3))).list();
        for (Row r : rows) {
            Optional<Glossary> g = verify(r);
            if (g.isPresent()) return g;
            log.error("Payslip glossary {} failed verification; payslip generation is blocked until it is corrected by a new release.", r.versionId());
            return Optional.empty(); // the newest release is the one in force: never fall back to an older one silently
        }
        return Optional.empty();
    }

    /** A specific released version (used to render with exactly the version a candidate attempt pinned). */
    public Optional<Glossary> released(String versionId) {
        return jdbc.sql("select version_id, resource_path, resource_checksum from payslip_glossary_version where released and version_id = :v")
                .param("v", versionId).query((rs, n) -> new Row(rs.getString(1), rs.getString(2), rs.getString(3))).optional()
                .flatMap(this::verify);
    }

    private Optional<Glossary> verify(Row row) {
        byte[] bytes;
        try (InputStream in = GlossaryService.class.getClassLoader().getResourceAsStream(row.path())) {
            if (in == null) return Optional.empty();
            bytes = in.readAllBytes();
        } catch (IOException e) {
            return Optional.empty();
        }
        String actual;
        try {
            actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        if (!actual.equals(row.checksum())) return Optional.empty();
        return parse(row.versionId(), actual, new String(bytes, StandardCharsets.UTF_8));
    }

    /** Parses and validates a resource: both labels non-blank for every required key, and no unknown key. */
    Optional<Glossary> parse(String versionId, String checksum, String text) {
        JsonNode root = mapper.readTree(text);
        if (!versionId.equals(root.path("version").asText()) || !root.path("fields").isObject()) return Optional.empty();
        Map<String, Label> labels = new HashMap<>();
        for (String key : PayslipFields.KEYS) {
            JsonNode f = root.path("fields").path(key);
            String ms = f.path("ms").asText().trim();
            String en = f.path("en").asText().trim();
            if (ms.isEmpty() || en.isEmpty()) return Optional.empty();
            labels.put(key, new Label(ms, en));
        }
        for (String name : root.path("fields").propertyNames()) {
            if (!PayslipFields.KEYS.contains(name)) return Optional.empty();
        }
        return Optional.of(new Glossary(versionId, checksum, Map.copyOf(labels)));
    }
}
