package com.portfolio.hrpayroll.security;

/**
 * How users sign in, as ONE value that everything mode-dependent reads: the hosted security chain's matcher, GET /api/auth/mode and
 * whether new employee accounts are passwordless. It is a bean, never a property, so a stray setting cannot flip one part of the
 * application and not the others. Exactly one is provided, by the active profile: LOCAL ({@link AuthModeConfig}) or HOSTED (the hosted configuration).
 */
public enum AuthMode {
    LOCAL, HOSTED;

    /** The value reported to the SPA. */
    public String wireValue() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
