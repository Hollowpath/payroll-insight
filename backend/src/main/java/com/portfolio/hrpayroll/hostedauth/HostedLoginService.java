package com.portfolio.hrpayroll.hostedauth;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The hosted login start and callback (design 12.2). Framework-free and not a bean: hosted startup stays disabled, and only a
 * test wires it. Order of the callback: the atomic one-time consume comes BEFORE any provider call; the exchange is bounded; the
 * ID token is validated before the identity link is resolved; and a session is issued only within the database's issuance
 * deadline after consumed_at. Logs carry only a fixed stage name, never a code, verifier, token, cookie or provider text.
 */
public class HostedLoginService {
    private static final Logger log = LoggerFactory.getLogger(HostedLoginService.class);

    /** {@code secretCookieValue} is null for a step-up, which keeps the browser's secret. */
    public record Started(URI authorizationUrl, String secretCookieValue, String binderCookieValue) {}

    public sealed interface Outcome permits SignedIn, NotAuthorized, Failed {}
    /**
     * Success: set the proof cookie of this transaction and redirect to the (validated, relative) return path. A step-up also names the
     * transaction whose proof it replaces (else null).
     */
    public record SignedIn(UUID transactionId, String proof, String returnPath, UUID replacedTransactionId) implements Outcome {}
    /** A valid identity with no active link: no session. The subject is deliberately NOT returned: the Admin finds it in the provider console. */
    public record NotAuthorized() implements Outcome {}
    public record Failed() implements Outcome {}

    private final HostedAuthSettings settings;
    private final LoginTransactionStore transactions;
    private final HostedSessions sessions;
    private final IdentityLinkStore links;
    private final ProviderTokenClient provider;
    private final IdTokenValidator validator;
    private StepUpTokens stepUpTokens;                     // null unless login-email changes are enabled
    private final RefreshTokenRevoker revoker;

    public HostedLoginService(HostedAuthSettings settings, LoginTransactionStore transactions, HostedSessions sessions,
                              IdentityLinkStore links, ProviderTokenClient provider, IdTokenValidator validator) {
        this(settings, transactions, sessions, links, provider, validator, RefreshTokenRevoker.NONE);
    }

    public HostedLoginService(HostedAuthSettings settings, LoginTransactionStore transactions, HostedSessions sessions,
                              IdentityLinkStore links, ProviderTokenClient provider, IdTokenValidator validator, RefreshTokenRevoker revoker) {
        this.revoker = revoker;
        this.settings = settings;
        this.transactions = transactions;
        this.sessions = sessions;
        this.links = links;
        this.provider = provider;
        this.validator = validator;
    }

    /** Enables the step-up sign-in's token hand-off (hosted wiring only). */
    public HostedLoginService withStepUp(StepUpTokens tokens) {
        this.stepUpTokens = tokens;
        return this;
    }

    /** The one return path a step-up sign-in uses. Returning here after an ORDINARY sign-in keeps no provider token; only a step-up transaction does. */
    public static final String STEP_UP_RETURN = "/account/email";
    static final String STEP_UP_SCOPE = "aws.cognito.signin.user.admin";

    /**
     * An ordinary sign-in: a forced fresh authentication (prompt=login), so an existing provider session alone never signs anyone in. It first
     * ends the browser's current sign-in (if {@code previousSecret} is not null), then gives the browser a new secret.
     */
    public Started start(String requestedReturnPath, String previousSecret, String attempt) {
        if (previousSecret != null) sessions.signOut(SessionCookies.binderFor(settings.csrfKey(), previousSecret));
        String secret = OpaqueValue.generate();
        String binder = SessionCookies.binderFor(settings.csrfKey(), secret);
        return authorize(transactions.start(ReturnPaths.sanitize(requestedReturnPath), binder, attempt), secret, false);
    }

    /**
     * An explicit step-up for a signed-in holder: bound to that account and session, with the extra scope that lets the holder confirm a new login
     * address with their own token. Like every sign-in it forces a fresh authentication; the callback accepts it only if the same account signs in
     * again (see {@link IdTokenValidator} for the auth_time rule).
     */
    public Started startStepUp(UUID accountId, UUID sessionId, String secret, String attempt) {
        String binder = SessionCookies.binderFor(settings.csrfKey(), secret);
        return authorize(transactions.startStepUp(STEP_UP_RETURN, accountId, sessionId, binder, attempt), null, true);
    }

    private Started authorize(LoginTransactionStore.Started tx, String secret, boolean stepUp) {
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(sha256(verifier(tx.id()).getBytes(StandardCharsets.US_ASCII)));
        String url = settings.authorizeEndpoint() + (settings.authorizeEndpoint().getQuery() == null ? "?" : "&")
                + "response_type=code&scope=openid" + (stepUp ? "%20" + STEP_UP_SCOPE : "") + "&client_id=" + enc(settings.clientId()) + "&redirect_uri=" + enc(settings.redirectUri().toString())
                + "&state=" + enc(tx.rawState()) + "&nonce=" + enc(tx.nonce()) + "&code_challenge=" + enc(challenge) + "&code_challenge_method=S256"
                + "&prompt=login";
        return new Started(URI.create(url), secret, tx.rawBinder());
    }

    /**
     * @param code               the values of the {@code code} parameter (exactly one is required)
     * @param state              the values of the {@code state} parameter (exactly one)
     * @param providerErrorSeen  whether the provider sent an {@code error} parameter instead of a code
     * @param binder             the values of the binder cookie (exactly one)
     */
    public Outcome callback(java.util.List<String> code, java.util.List<String> state, boolean providerErrorSeen, java.util.List<String> binder) {
        // 1. Shape checks that need no database.
        if (!exactlyOne(state) || !exactlyOne(binder) || (!providerErrorSeen && !exactlyOne(code))) return fail("malformed");
        Optional<String> attempt = SessionCookies.attemptOfState(state.get(0));
        if (attempt.isEmpty()) return fail("malformed");
        // 2. Atomic, one-time consume, committed before any provider call. A provider error burns the transaction, then fails.
        Optional<LoginTransactionStore.Consumed> tx = transactions.consume(state.get(0), binder.get(0));
        if (tx.isEmpty()) return fail("transaction");
        try {
            return providerErrorSeen ? fail("provider-error") : exchange(tx.get(), code.get(0), binder.get(0), attempt.get());
        } catch (RuntimeException e) {
            log.warn("hosted login callback failed");               // no exception object: its message could echo input
            return new Failed();
        }
    }

    private Outcome exchange(LoginTransactionStore.Consumed tx, String code, String binder, String attempt) {
        // 3. Bounded exchange with the client secret and the derived PKCE verifier. The ID token is validated; a refresh token, if
        //    any, is held in memory only and revoked (best effort) once the outcome is decided; the access token is dropped.
        ProviderTokenClient.ProviderTokens tokens;
        try {
            tokens = provider.exchange(code, verifier(tx.id()));
        } catch (ProviderTokenClient.ProviderException e) {
            return fail("exchange");
        }
        boolean[] retained = new boolean[1];
        try {
            return complete(tx, binder, attempt, tokens, retained);
        } finally {
            // After the session decision, so it can never delay or block issuance. Revoking a refresh token also ends the access tokens issued from it,
            // so a step-up's pair is NOT revoked here: StepUpTokens revokes it when the confirmation is done, expires or the session ends.
            if (!retained[0]) revokeQuietly(tokens.refreshToken());
        }
    }

    private Outcome complete(LoginTransactionStore.Consumed tx, String binder, String attempt, ProviderTokenClient.ProviderTokens tokens,
                             boolean[] retained) {
        // 4. Validate the ID token (signature from the configured provider's keys, issuer, audience, expiry, nonce, type) ...
        String subject;
        try {
            subject = validator.validate(tokens.idToken(), tx.nonce(), tx.startedAt());
        } catch (IdTokenValidator.InvalidIdTokenException e) {
            return fail("id-token");
        }
        // 5. ... then resolve the active link and account.
        Optional<UUID> link = links.findActive(settings.issuer(), subject);
        if (link.isEmpty()) {
            log.info("hosted login: no active link");
            return new NotAuthorized();
        }
        // 5b. A step-up must be the SAME account that asked for it, and must have produced the tokens it exists for.
        if (tx.stepUp()) {
            if (stepUpTokens == null) return fail("step-up-disabled");
            if (!links.accountOf(link.get()).filter(tx.stepUpAccountId()::equals).isPresent()) return fail("step-up-account");
            if (tokens.accessToken() == null || tokens.refreshToken() == null) return fail("step-up-token");
            // Early refusal (cheap); the authoritative check is repeated and locked inside the issuing transaction below.
            if (!sessions.isLive(tx.stepUpSessionId(), tx.stepUpAccountId())) return fail("step-up-session");
        }
        // 6. Issue the session only inside the deadline after consumed_at (checked in the statement, backed by V16's trigger).
        Optional<HostedSessions.Issued> issued;
        try {
            // session + SIGN_IN audit in one transaction; a step-up also re-checks (and locks) its initiating session in that same transaction
            issued = tx.stepUp() ? sessions.signInStepUp(tx.id(), link.get(), binder, attempt, tx.stepUpSessionId(), tx.stepUpAccountId())
                    : sessions.signIn(tx.id(), link.get(), binder, attempt);
        } catch (RuntimeException e) {
            return fail("session-guard");
        }
        if (issued.isEmpty()) return fail("session-refused");
        String path = ReturnPaths.sanitize(tx.returnPath());    // validated again after the round trip
        if (tx.stepUp()) {
            stepUpTokens.hold(issued.get().sessionId(), tx.stepUpAccountId(), tokens.accessToken(), tokens.refreshToken());
            retained[0] = true;
        }
        log.info("hosted login: session issued");
        return new SignedIn(tx.id(), issued.get().proof(), path, issued.get().replacedTransactionId());
    }

    /** The provider-issued refresh token is never used by the app, so it is revoked; a failure is logged without detail and ignored. */
    private void revokeQuietly(String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) return;
        boolean ok;
        try {
            ok = revoker.revoke(refreshToken);
        } catch (RuntimeException e) {
            ok = false;
        }
        log.info(ok ? "hosted login: refresh token revoked" : "hosted login: refresh token revocation failed");
    }

    /** The PKCE verifier is derived from the transaction id under the server key, so it is never stored. */
    String verifier(UUID transactionId) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(settings.pkceKey(), "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(transactionId.toString().getBytes(StandardCharsets.US_ASCII)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean exactlyOne(java.util.List<String> values) {
        return values != null && values.size() == 1 && values.get(0) != null && !values.get(0).isBlank() && values.get(0).length() <= 2048;
    }

    private static Failed fail(String stage) {
        log.info("hosted login failed: stage={}", stage);
        return new Failed();
    }

    private static byte[] sha256(byte[] in) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(in);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
