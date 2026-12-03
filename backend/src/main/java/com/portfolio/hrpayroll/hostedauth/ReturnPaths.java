package com.portfolio.hrpayroll.hostedauth;

import java.util.Locale;

/** Accepts only same-origin relative paths for the post-login redirect; anything else becomes "/". */
public final class ReturnPaths {
    public static final String DEFAULT = "/";
    private static final int MAX_LENGTH = 300;

    private ReturnPaths() {}

    public static String sanitize(String candidate) {
        return isSafe(candidate) ? candidate : DEFAULT;
    }

    public static boolean isSafe(String p) {
        if (p == null || p.isEmpty() || p.length() > MAX_LENGTH || p.charAt(0) != '/') return false;
        if (p.startsWith("//")) return false;                       // protocol-relative: another origin
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '\\' || c == ':' || c > 0x7e) return false;   // controls, spaces, backslash, scheme, non-ASCII
        }
        String lower = p.toLowerCase(Locale.ROOT);
        if (lower.contains("%2f") || lower.contains("%5c") || lower.contains("%00") || lower.contains("%0a") || lower.contains("%0d")) return false;
        String path = p.split("[?#]", 2)[0];
        for (String segment : path.split("/", -1)) {
            String s = segment.toLowerCase(Locale.ROOT);
            if (s.equals("..") || s.equals(".") || s.equals("%2e") || s.equals("%2e%2e") || s.equals(".%2e") || s.equals("%2e.")) return false;
        }
        return true;
    }
}
