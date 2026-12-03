package com.portfolio.hrpayroll.hostedauth;

/** Best-effort revocation of a refresh token the application never uses. A failure never affects the sign-in. */
public interface RefreshTokenRevoker {
    RefreshTokenRevoker NONE = token -> false;

    /** @return true if the provider confirmed the revocation. Never throws; carries no provider text. */
    boolean revoke(String refreshToken);
}
