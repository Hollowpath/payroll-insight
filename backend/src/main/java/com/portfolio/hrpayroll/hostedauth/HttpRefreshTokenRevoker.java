package com.portfolio.hrpayroll.hostedauth;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

/**
 * POST to the provider's revocation endpoint with client_secret_basic, one attempt, one overall deadline, no redirects. The
 * endpoint must be on the same host as the token endpoint (https; plain http only for a loopback stub). The token travels only in
 * the request body; the response is never read beyond the status code.
 */
public class HttpRefreshTokenRevoker implements RefreshTokenRevoker {
    public static final Duration MAX_TIMEOUT = Duration.ofSeconds(5);
    private final HostedAuthSettings settings;
    private final URI endpoint;
    private final Duration timeout;
    private final HttpClient http;

    public HttpRefreshTokenRevoker(HostedAuthSettings settings, URI endpoint, Duration timeout) {
        boolean loopbackHttp = "http".equals(endpoint.getScheme()) && ("127.0.0.1".equals(endpoint.getHost()) || "localhost".equals(endpoint.getHost()));
        if (!("https".equals(endpoint.getScheme()) || loopbackHttp) || endpoint.getHost() == null
                || !endpoint.getHost().equalsIgnoreCase(settings.tokenEndpoint().getHost())) {
            throw new IllegalArgumentException("the revocation endpoint must be https on the token endpoint's host");
        }
        if (timeout == null || timeout.isNegative() || timeout.isZero() || timeout.compareTo(MAX_TIMEOUT) > 0) {
            throw new IllegalArgumentException("the revocation timeout must be positive and at most 5 seconds");
        }
        this.settings = settings;
        this.endpoint = endpoint;
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @Override
    public boolean revoke(String refreshToken) {
        try {
            String basic = Base64.getEncoder().encodeToString((enc(settings.clientId()) + ":" + enc(settings.clientSecret())).getBytes(StandardCharsets.UTF_8));
            HttpRequest request = HttpRequest.newBuilder(endpoint).timeout(timeout).header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Authorization", "Basic " + basic)
                    .POST(HttpRequest.BodyPublishers.ofString("token=" + enc(refreshToken) + "&client_id=" + enc(settings.clientId()))).build();
            Integer status = http.sendAsync(request, HttpResponse.BodyHandlers.discarding()).thenApply(HttpResponse::statusCode)
                    .orTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS).get();
            return status == 200;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;       // timeout or connection failure: nothing from the exception is kept
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
