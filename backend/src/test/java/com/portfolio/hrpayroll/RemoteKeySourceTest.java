package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKMatcher;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.portfolio.hrpayroll.hostedauth.RemoteKeySettings;
import com.portfolio.hrpayroll.hostedauth.RemoteKeySource;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Remote key loading, caching, rotation, rate-limiting and outage behaviour against a local stub (no database, no Spring). */
class RemoteKeySourceTest {
    static final String ISSUER = "https://idp.example.invalid/pool-1";
    static StubProvider stub;
    static RSAKey k1;
    static RSAKey k2;

    HostedAuthPersistenceIT.TestClock clock;
    RemoteKeySource source;

    @BeforeAll
    static void start() throws Exception {
        stub = new StubProvider(ISSUER, "client", "secret");
        k1 = new RSAKeyGenerator(2048).keyID("k1").generate();
        k2 = new RSAKeyGenerator(2048).keyID("k2").generate();
    }

    @AfterAll
    static void stop() {
        stub.close();
    }

    @BeforeEach
    void setUp() {
        stub.reset();
        stub.servedKeys = List.of(k1);
        clock = new HostedAuthPersistenceIT.TestClock();
        source = new RemoteKeySource(settings(), clock);
    }

    static RemoteKeySettings settings() {
        return new RemoteKeySettings(ISSUER, URI.create(stub.discoveryEndpoint()), URI.create(stub.jwksEndpoint()),
                Duration.ofSeconds(60), Duration.ofSeconds(300), Duration.ofSeconds(10), Duration.ofSeconds(2));
    }

    List<JWK> get(String kid) throws KeySourceException {
        return source.get(new JWKSelector(new JWKMatcher.Builder().keyID(kid).build()), null);
    }

    boolean has(String kid) throws KeySourceException {
        return !get(kid).isEmpty();
    }

    // ---- caching ----------------------------------------------------------------------------------------------------

    @Test
    void aKnownKeyIsServedFromTheCacheWithoutAnyNetworkCallEvenIfTheProviderIsDown() throws Exception {
        assertThat(has("k1")).isTrue();
        assertThat(stub.discoveryHits.get()).isEqualTo(1);
        assertThat(stub.jwksHits.get()).isEqualTo(1);
        stub.jwksStatus = 500;
        stub.discoveryStatus = 500;
        for (int i = 0; i < 50; i++) assertThat(has("k1")).isTrue();
        clock.advance(Duration.ofSeconds(60));                                   // still within the cache lifetime
        assertThat(has("k1")).isTrue();
        assertThat(stub.discoveryHits.get()).isEqualTo(1);
        assertThat(stub.jwksHits.get()).isEqualTo(1);
    }

    @Test
    void theCachedKeySetIsPublicOnly() throws Exception {
        assertThat(get("k1")).hasSize(1).allMatch(k -> !k.isPrivate());
    }

    // ---- rotation and unknown key ids -------------------------------------------------------------------------------

    @Test
    void rotationIsPickedUpThroughOneRefreshAndARemovedKeyStopsWorking() throws Exception {
        assertThat(has("k1")).isTrue();
        clock.advance(Duration.ofSeconds(11));                                   // past the refresh interval: the first fetch no longer blocks a refresh
        stub.servedKeys = List.of(k2);                                           // the provider rotated: k1 is gone
        assertThat(has("k2")).isTrue();                                          // unknown kid: one refresh finds it
        assertThat(stub.jwksHits.get()).isEqualTo(2);
        assertThat(has("k1")).isFalse();                                         // the refresh removed k1; the next refresh is rate-limited
        assertThat(stub.jwksHits.get()).isEqualTo(2);
        clock.advance(Duration.ofSeconds(11));
        assertThat(has("k1")).isFalse();                                         // allowed to refresh again: still not listed
        assertThat(stub.jwksHits.get()).isEqualTo(3);
        assertThat(has("k2")).isTrue();
        assertThat(stub.jwksHits.get()).isEqualTo(3);                            // k2 is served from the cache
    }

    @Test
    void anOverlappingRotationKeepsBothKeysUsable() throws Exception {
        assertThat(has("k1")).isTrue();
        clock.advance(Duration.ofSeconds(11));                                   // past the refresh interval: the first fetch no longer blocks a refresh
        stub.servedKeys = List.of(k1, k2);
        assertThat(has("k2")).isTrue();
        assertThat(has("k1")).isTrue();
        assertThat(stub.jwksHits.get()).isEqualTo(2);
    }

    @Test
    void repeatedOrRandomUnknownKeyIdsCauseAtMostOneRefreshPerInterval() throws Exception {
        assertThat(has("k1")).isTrue();
        for (int i = 0; i < 40; i++) assertThat(has("kid-" + UUID.randomUUID())).isFalse();
        assertThat(stub.jwksHits.get()).isEqualTo(1);                            // the fetch just made is current: nothing is refetched for forty unknown ids
        clock.advance(Duration.ofSeconds(11));                                   // past the refresh interval: the first fetch no longer blocks a refresh
        for (int i = 0; i < 40; i++) assertThat(has("kid-" + UUID.randomUUID())).isFalse();
        assertThat(stub.jwksHits.get()).isEqualTo(2);                            // after the interval: ONE refresh for all forty
        assertThat(has("k1")).isTrue();                                          // and the known key still works
        clock.advance(Duration.ofSeconds(10));
        for (int i = 0; i < 40; i++) assertThat(has("kid-" + UUID.randomUUID())).isFalse();
        assertThat(stub.jwksHits.get()).isEqualTo(3);                            // one more after the next interval, not forty
    }

    @Test
    void concurrentUnknownKeyIdsShareOneRefresh() throws Exception {
        assertThat(has("k1")).isTrue();
        clock.advance(Duration.ofSeconds(11));                                   // past the refresh interval: the first fetch no longer blocks a refresh
        stub.jwksDelayMillis = 400;                                              // hold the refresh open while the others arrive
        List<Boolean> results = HostedAuthPersistenceIT.runConcurrently(20, () -> has("kid-" + UUID.randomUUID()));
        assertThat(results).containsOnly(false);
        assertThat(stub.jwksHits.get()).isEqualTo(2);
        assertThat(stub.discoveryHits.get()).isEqualTo(2);
    }

    // ---- outage -----------------------------------------------------------------------------------------------------

    @Test
    void withNoCachedKeysAnOutageFailsClosedAndRetriesOnlyAfterTheInterval() throws Exception {
        stub.jwksStatus = 500;
        assertThatThrownBy(() -> get("k1")).isInstanceOf(KeySourceException.class);
        assertThatThrownBy(() -> get("k1")).isInstanceOf(KeySourceException.class);
        assertThat(stub.jwksHits.get()).isEqualTo(1);                            // the second call was rate-limited, no network
        stub.jwksStatus = 200;
        clock.advance(Duration.ofSeconds(10));
        assertThat(has("k1")).isTrue();                                          // recovered
    }

    @Test
    void withExpiredCachedKeysAnOutageUsesThemOnlyWithinTheStaleWindow() throws Exception {
        assertThat(has("k1")).isTrue();
        stub.jwksStatus = 503;
        clock.advance(Duration.ofSeconds(61));                                   // the cache has expired
        assertThat(has("k1")).isTrue();                                          // provider unreachable: stale-if-error
        assertThat(stub.jwksHits.get()).isEqualTo(2);                            // a refresh was attempted first
        clock.advance(Duration.ofSeconds(299));                                  // t = 360 s = ttl + maxStale: the edge of the window
        assertThat(has("k1")).isTrue();
        clock.advance(Duration.ofSeconds(1));                                    // t = 361 s: beyond ttl + maxStale
        assertThatThrownBy(() -> get("k1")).isInstanceOf(KeySourceException.class);
        stub.jwksStatus = 200;
        clock.advance(Duration.ofSeconds(10));
        assertThat(has("k1")).isTrue();                                          // recovery refreshes again
    }

    @Test
    void anUnreachableProviderNeverLegitimisesAnUnknownKeyId() throws Exception {
        assertThat(has("k1")).isTrue();
        stub.jwksStatus = 500;
        assertThat(has("kid-other")).isFalse();
        assertThat(has("k1")).isTrue();
    }

    @Test
    void aProviderThatAnswersWithoutTheKeyNeverLeavesAnExpiredKeyUsable() throws Exception {
        assertThat(has("k1")).isTrue();
        stub.servedKeys = List.of(k2);
        clock.advance(Duration.ofSeconds(61));
        assertThat(has("k1")).isFalse();                                         // the provider answered and k1 is not listed
        assertThat(has("k2")).isTrue();
    }

    @Test
    void aRedirectIsNeverFollowedAndCountsAsAnOutage() throws Exception {
        stub.jwksRedirectsToAttacker = true;
        assertThatThrownBy(() -> get("k1")).isInstanceOf(KeySourceException.class);
        assertThat(stub.attackerHits.get()).isZero();
    }

    @Test
    void aSlowProviderIsCutOffWithinTheFetchTimeout() {
        stub.jwksDelayMillis = 5000;
        long started = System.nanoTime();
        assertThatThrownBy(() -> get("k1")).isInstanceOf(KeySourceException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(3500));
        stub.jwksDelayMillis = 0;
    }

    // ---- discovery and response validation --------------------------------------------------------------------------

    @Test
    void discoveryMustNameTheConfiguredIssuerAndKeyLocation() throws Exception {
        stub.discoveryIssuer = "https://evil.example.invalid/pool-1";
        assertThatThrownBy(() -> get("k1")).isInstanceOf(KeySourceException.class);
        assertThat(stub.jwksHits.get()).isZero();                                // the key endpoint was never contacted
        stub.discoveryIssuer = ISSUER;
        stub.discoveryJwksUri = stub.attackerEndpoint();                         // discovery points the keys somewhere else
        clock.advance(Duration.ofSeconds(10));
        assertThatThrownBy(() -> get("k1")).isInstanceOf(KeySourceException.class);
        assertThat(stub.jwksHits.get()).isZero();
        assertThat(stub.attackerHits.get()).isZero();                            // never followed
        stub.discoveryJwksUri = null;
        clock.advance(Duration.ofSeconds(10));
        assertThat(has("k1")).isTrue();
    }

    @Test
    void aFailedDiscoveryCheckDropsTheCacheAndExpiredKeysAreNeverUsedAfterIt() throws Exception {
        assertThat(has("k1")).isTrue();
        clock.advance(Duration.ofSeconds(11));                                   // past the refresh interval: the first fetch no longer blocks a refresh
        stub.discoveryIssuer = "https://evil.example.invalid/pool-1";
        assertThatThrownBy(() -> get("kid-unknown")).isInstanceOf(KeySourceException.class);   // the refresh is refused and the cache dropped
        assertThatThrownBy(() -> get("k1")).isInstanceOf(KeySourceException.class);   // the cache was dropped, even within its lifetime
        clock.advance(Duration.ofSeconds(10));
        stub.discoveryIssuer = ISSUER;
        assertThat(has("k1")).isTrue();
        // And with an expired cache the stale window does not apply to an integrity failure.
        clock.advance(Duration.ofSeconds(61));
        stub.discoveryIssuer = "https://evil.example.invalid/pool-1";
        assertThatThrownBy(() -> get("k1")).isInstanceOf(KeySourceException.class);
    }

    @Test
    void garbageAndEmptyKeySetsFailClosed() throws Exception {
        stub.jwksBody = "this is not json";
        assertThatThrownBy(() -> get("k1")).isInstanceOf(KeySourceException.class);
        stub.jwksBody = "{\"keys\":[]}";
        clock.advance(Duration.ofSeconds(10));
        assertThatThrownBy(() -> get("k1")).isInstanceOf(KeySourceException.class);
        stub.jwksBody = null;
        clock.advance(Duration.ofSeconds(10));
        assertThat(has("k1")).isTrue();
    }

    @Test
    void settingsConstrainTheEndpointsAndTheTimeouts() {
        URI d = URI.create("https://idp.example.invalid/pool-1/.well-known/openid-configuration");
        URI k = URI.create("https://idp.example.invalid/pool-1/.well-known/jwks.json");
        Duration ttl = Duration.ofSeconds(60);
        new RemoteKeySettings(ISSUER, d, k, ttl, ttl, Duration.ofSeconds(10), Duration.ofSeconds(3));          // the expected shape is accepted
        List<Runnable> bad = List.of(
                () -> new RemoteKeySettings(ISSUER, URI.create("http://idp.example.invalid/pool-1/.well-known/openid-configuration"), k, ttl, ttl, Duration.ofSeconds(10), Duration.ofSeconds(3)),
                () -> new RemoteKeySettings(ISSUER, d, URI.create("https://evil.example.invalid/pool-1/.well-known/jwks.json"), ttl, ttl, Duration.ofSeconds(10), Duration.ofSeconds(3)),
                () -> new RemoteKeySettings(ISSUER, d, URI.create("https://idp.example.invalid/other-pool/jwks.json"), ttl, ttl, Duration.ofSeconds(10), Duration.ofSeconds(3)),
                () -> new RemoteKeySettings(ISSUER, d, URI.create("https://user:pw@idp.example.invalid/pool-1/jwks.json"), ttl, ttl, Duration.ofSeconds(10), Duration.ofSeconds(3)),
                () -> new RemoteKeySettings(ISSUER, d, k, Duration.ofHours(2), ttl, Duration.ofSeconds(10), Duration.ofSeconds(3)),
                () -> new RemoteKeySettings(ISSUER, d, k, ttl, Duration.ofHours(25), Duration.ofSeconds(10), Duration.ofSeconds(3)),
                () -> new RemoteKeySettings(ISSUER, d, k, ttl, ttl, Duration.ofSeconds(90), Duration.ofSeconds(3)),
                () -> new RemoteKeySettings(ISSUER, d, k, ttl, ttl, Duration.ofSeconds(10), Duration.ofSeconds(5)),
                () -> new RemoteKeySettings(ISSUER, d, k, ttl, ttl, Duration.ZERO, Duration.ofSeconds(3)));
        for (Runnable r : bad) assertThatThrownBy(r::run).isInstanceOf(IllegalArgumentException.class);
        // The refresh budget plus the maximum exchange timeout stays inside the session issuance deadline.
        assertThat(RemoteKeySettings.MAX_FETCH_TIMEOUT.plus(com.portfolio.hrpayroll.hostedauth.HostedAuthSettings.MAX_EXCHANGE_TIMEOUT))
                .isLessThan(com.portfolio.hrpayroll.hostedauth.SessionStore.ISSUE_DEADLINE);
    }
}
