package com.portfolio.hrpayroll.hostedauth;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.DefaultJOSEObjectTypeVerifier;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;

/**
 * Validates an OIDC ID token: signature (RS256 only; "none" and HMAC are refused), issuer, a single audience equal to the client
 * id, expiry and issued-at (with a small skew, on the injected clock), the nonce, the "id" token-use marker, and a present
 * subject. The header type must be absent or JWT, so an "at+jwt" access token is refused. Every failure is the same exception
 * with no detail, because token contents must not reach logs.
 */
public class IdTokenValidator {
    public static final class InvalidIdTokenException extends Exception {
        public InvalidIdTokenException() {
            super("invalid id token", null, false, false);
        }
    }

    private final HostedAuthSettings settings;
    private final Clock clock;
    private final DefaultJWTProcessor<SecurityContext> processor = new DefaultJWTProcessor<>();

    public IdTokenValidator(HostedAuthSettings settings, JWKSource<SecurityContext> keys, Clock clock) {
        this.settings = settings;
        this.clock = clock;
        processor.setJWSTypeVerifier(new DefaultJOSEObjectTypeVerifier<>(JOSEObjectType.JWT, null));
        processor.setJWSKeySelector(new JWSVerificationKeySelector<>(JWSAlgorithm.RS256, keys));
        // Nimbus's default claims verifier checks exp/nbf against the SYSTEM clock; every claim is checked below on the injected
        // clock instead, so the processor is told to verify only the signature.
        processor.setJWTClaimsSetVerifier((claims, context) -> { });
    }

    /** @return the validated subject */
    public String validate(String idToken, String expectedNonce) throws InvalidIdTokenException {
        try {
            JWTClaimsSet c = processor.process(idToken, null);
            Instant now = clock.instant();
            boolean ok = settings.issuer().equals(c.getIssuer())
                    && c.getAudience() != null && c.getAudience().size() == 1 && settings.clientId().equals(c.getAudience().get(0))
                    && c.getExpirationTime() != null && c.getExpirationTime().toInstant().plus(settings.clockSkew()).isAfter(now)
                    && c.getIssueTime() != null && !c.getIssueTime().toInstant().minus(settings.clockSkew()).isAfter(now)
                    && "id".equals(c.getStringClaim("token_use"))
                    && constantTimeEquals(expectedNonce, c.getStringClaim("nonce"))
                    && c.getSubject() != null && !c.getSubject().isBlank() && c.getSubject().length() <= 255
                    && c.getSubject().equals(c.getSubject().strip());
            if (!ok) throw new InvalidIdTokenException();
            return c.getSubject();
        } catch (InvalidIdTokenException e) {
            throw e;
        } catch (Exception e) {
            throw new InvalidIdTokenException();
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        return a != null && b != null && MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

}
