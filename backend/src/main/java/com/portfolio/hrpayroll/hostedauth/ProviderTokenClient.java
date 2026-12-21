package com.portfolio.hrpayroll.hostedauth;

/**
 * Exchanges an authorization code. The ID token is validated; a refresh token, if the provider issues one, is held in memory only
 * so it can be revoked; the access token is kept only for a deliberate step-up sign-in (see StepUpTokens) and otherwise dropped at once.
 */
public interface ProviderTokenClient {
    /** @throws ProviderException on any failure; the exception carries no provider text, code, verifier or token. */
    ProviderTokens exchange(String code, String codeVerifier) throws ProviderException;

    /** In-memory only; toString never shows a token. {@code refreshToken} is null when the provider issued none. */
    record ProviderTokens(String idToken, String refreshToken, String accessToken) {
        public ProviderTokens(String idToken, String refreshToken) {
            this(idToken, refreshToken, null);
        }
        @Override public String toString() { return "ProviderTokens[<redacted>]"; }
    }

    final class ProviderException extends Exception {
        public ProviderException(String category) {
            super(category, null, false, false);
        }
    }
}
