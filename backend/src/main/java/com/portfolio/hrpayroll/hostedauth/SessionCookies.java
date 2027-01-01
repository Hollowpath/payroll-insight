package com.portfolio.hrpayroll.hostedauth;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.http.ResponseCookie;

/**
 * The cookies of one browser's sign-in. All are __Host-, Secure, Path=/; all but the marker are HttpOnly.
 *
 * <ul>
 *   <li>{@link #ATTEMPT} (A, Strict, NOT HttpOnly): a random value the application's script writes on each click of Sign in, before it
 *       navigates. Not a secret and worth nothing alone. The server reads it and never sets or expires it. A later click replaces it, so
 *       what this browser sends stops matching every session and pending sign-in of an earlier click, even if the later start never reaches the
 *       server. That is a refusal of the browser's requests, not a revocation: the earlier session stays live on the server.</li>
 *   <li>{@link #SECRET} (S, Strict): a random value written ONLY by an ordinary sign-in start. It names the browser's current sign-in.</li>
 *   <li>{@link #BINDER} (B, Lax, 10 minutes): derived from S under a server key, so it survives the return from the provider. Written by a
 *       sign-in start and a step-up start.</li>
 *   <li>A proof (P, Strict, one name per login transaction): a random value set ONLY by a successful callback.</li>
 * </ul>
 *
 * A request authenticates only with S, A and a matching P: the session is stored under a hash of (B, A, P), where the callback takes A
 * from the transaction's state and every later request takes it from the cookie. B (cancellation and grouping) does not involve A. S alone (which the person who
 * started a sign-in holds before anyone has authenticated) and P alone are worth nothing. A new start replaces S, so every earlier proof
 * stops matching, and a late callback can only add an inert cookie.
 */
public final class SessionCookies {
    public static final String SECRET = "__Host-hrp_session";
    public static final String BINDER = "__Host-hrp_tx";
    public static final String PROOF_PREFIX = "__Host-hrp_p_";
    /** Written by the SPA ({@code frontend/src/attempt.ts}), never by the server. */
    public static final String ATTEMPT = "__Host-hrp_attempt";
    private static final Pattern ATTEMPT_VALUE = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final Pattern STATE_VALUE = Pattern.compile("[A-Za-z0-9_-]{43}\\.([A-Za-z0-9_-]{43})");
    /** A little longer than a session, so the secret does not run out before the session a slow sign-in produced. */
    static final Duration SECRET_LIFETIME = SessionStore.ABSOLUTE.plus(LoginTransactionStore.LIFETIME);
    /** Expiry headers per response: far more than ordinary use leaves behind, small enough for the server's response header limit. */
    static final int MAX_EXPIRED = 10;
    /** Keeps binders apart from the CSRF tokens made with the same server key (those sign a bare UUID). */
    private static final String BINDER_DOMAIN = "binder:";

    private SessionCookies() {}

    public static String binderFor(byte[] key, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal((BINDER_DOMAIN + secret).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String proofName(UUID loginTransactionId) {
        return PROOF_PREFIX + loginTransactionId.toString().replace("-", "");
    }

    static ResponseCookie secret(String value) {
        return cookie(SECRET, value, "Strict", SECRET_LIFETIME);
    }

    static ResponseCookie binder(String value) {
        return cookie(BINDER, value, "Lax", LoginTransactionStore.LIFETIME);
    }

    static ResponseCookie proof(UUID loginTransactionId, String value) {
        return cookie(proofName(loginTransactionId), value, "Strict", SessionStore.ABSOLUTE);
    }

    static ResponseCookie expiredProof(String name) {
        return cookie(name, "", "Strict", Duration.ZERO);
    }

    private static ResponseCookie cookie(String name, String value, String sameSite, Duration maxAge) {
        return ResponseCookie.from(name, value).httpOnly(true).secure(true).path("/").sameSite(sameSite).maxAge(maxAge).build();
    }

    /** The one S value presented, or empty (also when there is more than one). */
    static Optional<String> presentedSecret(HttpServletRequest request) {
        return single(request, SECRET);
    }

    /** The one well-formed A presented, or empty (also when there is more than one): the request is then anonymous. There is no default. */
    static Optional<String> presentedAttempt(HttpServletRequest request) {
        return single(request, ATTEMPT).filter(v -> ATTEMPT_VALUE.matcher(v).matches());
    }

    /** The A a transaction's {@code state} carries (covered by the stored state hash), or empty if the state is not of that shape. */
    static Optional<String> attemptOfState(String state) {
        Matcher m = STATE_VALUE.matcher(state);
        return m.matches() ? Optional.of(m.group(1)) : Optional.empty();
    }

    private static Optional<String> single(HttpServletRequest request, String name) {
        List<String> values = new ArrayList<>();
        for (Cookie c : cookies(request)) {
            if (name.equals(c.getName())) values.add(c.getValue());
        }
        return values.size() == 1 ? Optional.of(values.get(0)) : Optional.empty();
    }

    /** The presented proofs by cookie name, or empty if a name is repeated (the request is then anonymous). */
    static Map<String, String> presentedProofs(HttpServletRequest request) {
        Map<String, String> found = new LinkedHashMap<>();
        for (Cookie c : cookies(request)) {
            if (c.getName().startsWith(PROOF_PREFIX) && found.put(c.getName(), c.getValue()) != null) return Map.of();
        }
        return found;
    }

    /** Expiry headers for the proofs this request presented. By name only, so a late answer cannot touch a proof set after it was sent. */
    static List<String> expirePresentedProofs(HttpServletRequest request) {
        return cookies(request).stream().map(Cookie::getName).filter(n -> n.startsWith(PROOF_PREFIX)).distinct().limit(MAX_EXPIRED)
                .map(n -> expiredProof(n).toString()).toList();
    }

    private static List<Cookie> cookies(HttpServletRequest request) {
        Cookie[] all = request.getCookies();
        return all == null ? List.of() : List.of(all);
    }
}
