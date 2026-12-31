package com.portfolio.hrpayroll.hostedauth;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.http.ResponseCookie;

/**
 * The session cookies of one browser. Every sign-in gets a cookie with its own random name, so a late answer can never overwrite
 * another sign-in's cookie, and the server decides which one counts: the sign-in that STARTED last (login transaction time, then
 * session time, then id). Only that one is ever resolved; if it is dead the request is anonymous, with no fallback to an older one.
 *
 * <p>A MARKER is a cookie of the same family that authenticates nothing: a server-signed time which outranks every sign-in started
 * up to then (after a sign-out, or a sign-in that was consumed and then failed). No schema is needed for it. The time is always a
 * sign-in's start taken from what the request itself presented, NEVER the clock at answering time: a delayed old Sign out must not
 * outrank a sign-in made after it was sent.
 */
public final class SessionCookies {
    public static final String PREFIX = "__Host-hrp_session_";
    /** A marker dated further ahead than this is not believed. */
    static final Duration MARKER_SKEW = Duration.ofSeconds(60);
    /** Expiry headers per response: enough to drain an accumulation, small enough for the server's response header limit. */
    static final int MAX_PRUNED = 20;

    private static final Pattern NAME = Pattern.compile(Pattern.quote(PREFIX) + "[A-Za-z0-9_-]{16}");
    private static final String MARKER_VERSION = "m1.";
    private static final Pattern MARKER = Pattern.compile("m1\\.([0-9]{1,18})\\.([A-Za-z0-9_-]{43})");
    /** Keeps marker signatures apart from the CSRF tokens made with the same server key (those sign a bare UUID). */
    private static final String MARKER_DOMAIN = "hrp-session-marker:v1:";
    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * What the presented cookies amount to.
     *
     * @param newest the one value to resolve, or null if there is none to resolve (nothing verified, a marker on top, or a repeated name)
     * @param older  names of VERIFIED cookies strictly older than the newest, oldest first; the only ones that may ever be expired
     */
    record Selection(String newest, List<String> older) {
        static final Selection NONE = new Selection(null, List.of());
    }

    private SessionCookies() {}

    static ResponseCookie session(String rawValue) {
        return HostedAuthEndpoints.cookie(newName(), rawValue, "Strict", SessionStore.ABSOLUTE);
    }

    static ResponseCookie marker(byte[] key, Instant at) {
        return HostedAuthEndpoints.cookie(newName(), markerValue(key, at), "Strict", SessionStore.ABSOLUTE);
    }

    /** The one binder cookie value, or null. */
    static String binder(HttpServletRequest request) {
        Cookie[] all = request.getCookies();
        if (all == null) return null;
        List<String> values = java.util.Arrays.stream(all).filter(c -> HostedAuthEndpoints.BINDER_COOKIE.equals(c.getName())).map(Cookie::getValue).toList();
        return values.size() == 1 ? values.get(0) : null;
    }

    /**
     * The marker a sign-out answers with: stamped with the latest sign-in start among what this request presented (known sessions, genuine
     * markers, and the transaction its binder cookie names, used or not; the last covers a sign-in still exchanging its code). Empty if it
     * presented none of these.
     */
    static Optional<ResponseCookie> signOutMarker(HttpServletRequest request, SessionStore sessions, byte[] key) {
        List<Instant> starts = new ArrayList<>();
        Instant latestBelieved = null;
        Cookie[] all = request.getCookies();
        if (all != null) {
            for (Cookie c : all) {
                if (!NAME.matcher(c.getName()).matches() || !c.getValue().startsWith(MARKER_VERSION)) continue;
                Instant at = markerTime(key, c.getValue());
                if (at == null) continue;
                if (latestBelieved == null) latestBelieved = sessions.now().plus(MARKER_SKEW);
                if (!at.isAfter(latestBelieved)) starts.add(at);
            }
        }
        List<String> values = sessionValues(request);
        if (!values.isEmpty()) sessions.rank(values).stream().findFirst().ifPresent(r -> starts.add(r.startedAt()));
        String binder = binder(request);
        if (binder != null) sessions.startedAtForBinder(binder).ifPresent(starts::add);
        return starts.stream().max(Comparator.naturalOrder()).map(at -> marker(key, at));
    }

    static ResponseCookie expired(String name) {
        return HostedAuthEndpoints.cookie(name, "", "Strict", Duration.ZERO);
    }

    static String newName() {
        byte[] b = new byte[12];
        RANDOM.nextBytes(b);
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    static String markerValue(byte[] key, Instant at) {
        long micros = ChronoUnit.MICROS.between(Instant.EPOCH, at);
        return MARKER_VERSION + micros + "." + sign(key, Long.toString(micros));
    }

    /** The signed time of a genuine marker, or null. */
    static Instant markerTime(byte[] key, String value) {
        var m = MARKER.matcher(value);
        if (!m.matches()) return null;
        if (!MessageDigest.isEqual(sign(key, m.group(1)).getBytes(StandardCharsets.US_ASCII), m.group(2).getBytes(StandardCharsets.US_ASCII))) return null;
        return Instant.EPOCH.plus(Long.parseLong(m.group(1)), ChronoUnit.MICROS);
    }

    /** The values presented under the family's names, or null if a name is repeated (the request is then anonymous). */
    private static Map<String, String> presented(HttpServletRequest request) {
        Map<String, String> found = new LinkedHashMap<>();
        Cookie[] all = request.getCookies();
        if (all == null) return found;
        for (Cookie c : all) {
            if (NAME.matcher(c.getName()).matches() && found.put(c.getName(), c.getValue()) != null) return null;
        }
        return found;
    }

    /** Every presented value that is not a marker: what a sign-out revokes (unknown values match nothing). */
    static List<String> sessionValues(HttpServletRequest request) {
        Cookie[] all = request.getCookies();
        List<String> values = new ArrayList<>();
        if (all == null) return values;
        for (Cookie c : all) {
            if (NAME.matcher(c.getName()).matches() && !c.getValue().startsWith(MARKER_VERSION) && !values.contains(c.getValue())) values.add(c.getValue());
        }
        return values;
    }

    static Selection select(HttpServletRequest request, SessionStore sessions, byte[] key) {
        Map<String, String> cookies = presented(request);
        if (cookies == null || cookies.isEmpty()) return Selection.NONE;
        Map<String, Instant> markers = new LinkedHashMap<>();
        Map<String, String> hashes = new LinkedHashMap<>();       // cookie name -> token hash
        List<String> values = new ArrayList<>();
        Instant latestBelieved = null;
        for (var e : cookies.entrySet()) {
            if (e.getValue().startsWith(MARKER_VERSION)) {
                Instant at = markerTime(key, e.getValue());
                if (at == null) continue;
                if (latestBelieved == null) latestBelieved = sessions.now().plus(MARKER_SKEW);
                if (!at.isAfter(latestBelieved)) markers.put(e.getKey(), at);
            } else {
                hashes.put(e.getKey(), OpaqueValue.hash(e.getValue()));
                values.add(e.getValue());
            }
        }
        List<SessionStore.Ranked> known = values.isEmpty() ? List.of() : sessions.rank(values);   // newest first, dead ones included

        var newestMarker = markers.entrySet().stream().max(Map.Entry.<String, Instant>comparingByValue().thenComparing(Map.Entry.comparingByKey()));
        // A marker outranks a sign-in that started at or before its time.
        boolean markerWins = newestMarker.isPresent() && (known.isEmpty() || !newestMarker.get().getValue().isBefore(known.get(0).startedAt()));
        String newestName = markerWins ? newestMarker.get().getKey() : null;
        String newestHash = markerWins || known.isEmpty() ? null : known.get(0).tokenHash();
        if (newestName == null && newestHash == null) return Selection.NONE;

        record Older(String name, Instant at) {}
        List<Older> older = new ArrayList<>();
        markers.forEach((name, at) -> {
            if (!name.equals(newestName)) older.add(new Older(name, at));
        });
        for (SessionStore.Ranked r : known) {
            if (r.tokenHash().equals(newestHash)) continue;
            hashes.forEach((name, hash) -> {
                if (hash.equals(r.tokenHash())) older.add(new Older(name, r.startedAt()));
            });
        }
        older.sort(Comparator.comparing(Older::at));
        String newest = null;
        if (newestHash != null) {
            for (var e : hashes.entrySet()) {
                if (e.getValue().equals(newestHash)) newest = cookies.get(e.getKey());
            }
        }
        return new Selection(newest, older.stream().map(Older::name).toList());
    }

    private static String sign(byte[] key, String micros) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal((MARKER_DOMAIN + micros).getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
