package com.portfolio.hrpayroll.hostedauth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * A random opaque value (state, binder cookie, session cookie) and its SHA-256 hash. Only the hash is ever stored; the raw
 * value exists in the browser and in the request that carries it. 256 bits of randomness make a plain hash sufficient (there
 * is nothing to brute-force), so no salt or key is needed.
 */
public final class OpaqueValue {
    private static final SecureRandom RANDOM = new SecureRandom();

    private OpaqueValue() {}

    public static String generate() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static String hash(String raw) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
