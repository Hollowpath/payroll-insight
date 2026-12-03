package com.portfolio.hrpayroll.hostedauth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * The only form in which a provider subject may appear in an audit summary or a log: a short SHA-256 fingerprint of the issuer and
 * subject. It lets two records be matched without exposing the subject. Also holds the shape rule for a subject.
 */
public final class SubjectFingerprint {
    private static final Pattern SUBJECT = Pattern.compile("[\\x21-\\x7E]{1,255}");   // OIDC `sub`: printable ASCII, at most 255 characters

    private SubjectFingerprint() {}

    public static boolean validSubject(String subject) {
        return subject != null && SUBJECT.matcher(subject).matches();
    }

    public static String of(String issuer, String subject) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest((issuer + "\n" + subject).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 6);        // 12 hex characters
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
