package com.portfolio.hrpayroll.payroll.document;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The bundled payslip fonts: Noto Sans Regular and Bold (version 2.015, SIL Open Font License 1.1) from the official Noto
 * project, shipped as application resources under {@code fonts/} with their licence and a record of source and hashes
 * ({@code fonts/SOURCES.txt}). They are read from the classpath only: no host-installed font is ever consulted. Each file is
 * checked against its recorded SHA-256 on first use, so a changed or damaged font fails closed (the job stays pending) instead
 * of rendering with something else.
 */
public final class PayslipFonts {
    private PayslipFonts() {}

    public static final String REGULAR_RESOURCE = "fonts/NotoSans-Regular.ttf";
    public static final String BOLD_RESOURCE = "fonts/NotoSans-Bold.ttf";
    /** SHA-256 of the files as published in NotoSans-v2.015 (unhinted/ttf); see fonts/SOURCES.txt. */
    public static final String REGULAR_SHA256 = "f3961a9cde016d41a4879aecda1474d3a36d6bf54fa0e4643de029cc2248b0e8";
    public static final String BOLD_SHA256 = "87cb2d84472a7d66da659ee47b6cdb9552326e8c128245231f191b6ac72529d9";

    private static final ConcurrentHashMap<String, byte[]> CACHE = new ConcurrentHashMap<>();

    /** A fresh copy on every call: the verified cached bytes are never handed out, so no caller can alter them. */
    public static byte[] regular() {
        return load(REGULAR_RESOURCE, REGULAR_SHA256).clone();
    }

    /** A fresh copy on every call (see {@link #regular()}). */
    public static byte[] bold() {
        return load(BOLD_RESOURCE, BOLD_SHA256).clone();
    }

    /** The verified bytes held in the cache. Private: only the accessors above use it, and they hand out copies. */
    private static byte[] load(String resource, String expectedSha256) {
        return CACHE.computeIfAbsent(resource + "|" + expectedSha256, (k) -> {
            try (InputStream in = PayslipFonts.class.getClassLoader().getResourceAsStream(resource)) {
                if (in == null) {
                    throw new IllegalStateException("The bundled payslip font " + resource + " is missing.");
                }
                byte[] bytes = in.readAllBytes();
                String actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                if (!actual.equals(expectedSha256)) {
                    throw new IllegalStateException("The bundled payslip font " + resource + " does not match its recorded checksum.");
                }
                return bytes;
            } catch (IOException | java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException("The bundled payslip font " + resource + " could not be read.", e);
            }
        });
    }
}
