package com.portfolio.hrpayroll.payroll.web;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The seam to the message queue used by the optional SQS delivery mode. A message is only a wake-up call: it names a record and carries
 * nothing else, so the database stays the source of truth and a lost, duplicated or late message can never change a result.
 */
public interface ExplanationQueue {
    /** Sends one message; returns the queue's message id. Throws on any failure (the relay records it and backs off). */
    String send(String body);

    /** Long-polls for up to {@code max} messages, waiting at most {@code waitSeconds}. */
    List<Message> receive(int max, int waitSeconds);

    /** Removes one received message. */
    void delete(String receiptHandle);

    /** Fails if the queue cannot be reached with the current credentials; called once at startup so a broken path is loud, not silent. */
    void verify();

    record Message(String messageId, String receiptHandle, String body) {}

    /** The whole payload: the format version and the record id. Nothing about the employee, the payslip or the amounts. */
    static String encode(UUID explanationId) {
        return "{\"v\":1,\"explanationId\":\"" + explanationId + "\"}";
    }

    /** Strict: exactly version 1 and one canonical UUID, no other field. Anything else is not a valid message. */
    static Optional<UUID> decode(String body) {
        try {
            JsonNode n = Codec.MAPPER.readTree(body);
            if (n == null || !n.isObject() || n.size() != 2 || !n.path("v").isInt() || n.path("v").intValue() != 1 || !n.path("explanationId").isString()) {
                return Optional.empty();
            }
            String text = n.path("explanationId").stringValue();
            UUID id = UUID.fromString(text);
            return id.toString().equals(text) ? Optional.of(id) : Optional.empty();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    final class Codec {
        private static final JsonMapper MAPPER = JsonMapper.builder().build();

        private Codec() {}
    }
}
