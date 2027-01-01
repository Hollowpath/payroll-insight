package com.portfolio.hrpayroll.hostedauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The auth_time rule, without a database. The other claim checks are covered by HostedLoginFlowIT. */
class IdTokenValidatorTest {
    static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");
    static final Instant STARTED = NOW.minusSeconds(30);
    static final HostedAuthSettings SETTINGS = new HostedAuthSettings("https://idp.example.invalid/pool-1", "client", "synthetic-secret",
            URI.create("https://app.example.invalid/api/auth/hosted/callback"), URI.create("https://idp.example.invalid/oauth2/authorize"),
            URI.create("https://idp.example.invalid/oauth2/token"), new byte[32], Duration.ofSeconds(2), Duration.ofSeconds(60), new byte[32],
            "https://app.example.invalid", URI.create("https://idp.example.invalid/logout"), URI.create("https://app.example.invalid/signed-out"));
    static RSAKey key;
    static IdTokenValidator validator;

    @BeforeAll
    static void keys() throws Exception {
        key = new RSAKeyGenerator(2048).keyID("k1").generate();
        validator = new IdTokenValidator(SETTINGS, new ImmutableJWKSet<>(new JWKSet(key.toPublicJWK())), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    /** A token that is valid in every respect except whatever {@code authTime} says; null omits the claim. */
    static String token(Object authTime) throws Exception {
        JWTClaimsSet.Builder b = new JWTClaimsSet.Builder().issuer(SETTINGS.issuer()).audience("client").subject("sub-A").issueTime(Date.from(NOW))
                .expirationTime(Date.from(NOW.plusSeconds(300))).claim("nonce", "n-1").claim("token_use", "id");
        if (authTime != null) b.claim("auth_time", authTime);
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(), b.build());
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
    }

    static void refused(Object authTime, Instant startedAt) throws Exception {
        String token = token(authTime);
        assertThatThrownBy(() -> validator.validate(token, "n-1", startedAt)).as("auth_time %s, started %s", authTime, startedAt)
                .isInstanceOf(IdTokenValidator.InvalidIdTokenException.class);
    }

    @Test
    void anAuthTimeFromThisTransactionIsAcceptedWithinTheClockSkew() throws Exception {
        for (long at : new long[] {STARTED.getEpochSecond(), STARTED.getEpochSecond() - 60, NOW.getEpochSecond(), NOW.getEpochSecond() + 60}) {
            assertThat(validator.validate(token(at), "n-1", STARTED)).isEqualTo("sub-A");
        }
    }

    @Test
    void aMissingStaleFutureOrNonNumericAuthTimeIsRefused() throws Exception {
        refused(null, STARTED);
        refused(STARTED.getEpochSecond() - 61, STARTED);
        refused(NOW.getEpochSecond() + 61, STARTED);
        refused(Long.toString(NOW.getEpochSecond()), STARTED);
        refused(true, STARTED);
        refused(Long.MAX_VALUE, STARTED);
    }

    @Test
    void withoutTheTransactionsStartTheTokenIsRefusedRatherThanUnchecked() throws Exception {
        refused(NOW.getEpochSecond(), null);
    }
}
