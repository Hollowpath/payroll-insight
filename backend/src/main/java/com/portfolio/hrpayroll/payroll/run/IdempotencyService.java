package com.portfolio.hrpayroll.payroll.run;

import com.portfolio.hrpayroll.common.ApiExceptions.ConflictException;
import com.portfolio.hrpayroll.common.ApiExceptions.ValidationFailedException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * Scoped idempotency (plan section 5.4). A record is keyed by the unique triple (actor, action scope, key): in that
 * scope a repeated request with the same request hash replays the stored status and body without re-executing, a
 * different hash is a 409, and the same text used by another actor or in another scope is a different, independent key.
 * It runs inside the caller's transaction, after the caller's row lock, so the record and the business change commit
 * together. Stored bodies are the non-sensitive run view only (no per-employee amounts).
 */
@Service
class IdempotencyService {
    static final int MAX_KEY = 80;
    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final Clock clock;

    IdempotencyService(JdbcClient jdbc, ObjectMapper mapper, Clock clock) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.clock = clock;
    }

    record Stored(int status, String body) {}

    /** Validates the header value; null (absent) is allowed where the endpoint treats the header as optional. */
    static String validKey(String key) {
        if (key == null) {
            return null;
        }
        if (key.isEmpty() || key.length() > MAX_KEY || !key.equals(key.strip())) {
            throw new ValidationFailedException("Idempotency-Key", "Use 1 to " + MAX_KEY + " characters without surrounding spaces.");
        }
        return key;
    }

    static String hash(String requestDescription) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(requestDescription.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The stored response for this (actor, scope, key) if the request hash matches; 409 if it does not; empty if none. */
    @Transactional(propagation = Propagation.MANDATORY)
    Optional<Stored> replay(UUID actor, String scope, String key, String requestHash) {
        return jdbc.sql("select request_hash, response_status, response_body::text from idempotency_record "
                        + "where actor_user_id = :a and action_scope = :s and idempotency_key = :k")
                .param("a", actor).param("s", scope).param("k", key)
                .query((rs, n) -> new Object[] {rs.getString(1), rs.getInt(2), rs.getString(3)})
                .optional()
                .map(row -> {
                    if (!requestHash.equals(row[0])) {
                        throw new ConflictException("This Idempotency-Key was already used for a different request.");
                    }
                    return new Stored((Integer) row[1], (String) row[2]);
                });
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void store(UUID actor, String scope, String key, String requestHash, int status, Object body) {
        jdbc.sql("insert into idempotency_record (id, actor_user_id, action_scope, idempotency_key, request_hash, "
                        + "response_status, response_body, created_at) values (:id, :a, :s, :k, :h, :st, cast(:b as jsonb), :t)")
                .param("id", UUID.randomUUID()).param("a", actor).param("s", scope).param("k", key).param("h", requestHash)
                .param("st", (short) status).param("b", mapper.writeValueAsString(body))
                .param("t", Timestamp.from(Instant.now(clock))).update();
    }

    <T> T read(Stored stored, Class<T> type) {
        return mapper.readValue(stored.body(), type);
    }
}
