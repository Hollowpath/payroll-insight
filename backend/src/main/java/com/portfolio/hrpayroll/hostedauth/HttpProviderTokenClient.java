package com.portfolio.hrpayroll.hostedauth;

import com.nimbusds.jose.util.JSONObjectUtils;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Token request with client_secret_basic over HTTPS POST, bounded by one overall deadline (connect, response and body). No
 * retry: a retry could redeem a code twice. The response body, the request and every exception message stay out of logs.
 */
public class HttpProviderTokenClient implements ProviderTokenClient {
    private static final int MAX_BODY = 64 * 1024;
    private final HostedAuthSettings settings;
    private final HttpClient http;

    public HttpProviderTokenClient(HostedAuthSettings settings) {
        this.settings = settings;
        this.http = HttpClient.newBuilder().connectTimeout(settings.exchangeTimeout()).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @Override
    public ProviderTokens exchange(String code, String codeVerifier) throws ProviderException {
        String form = "grant_type=authorization_code&code=" + enc(code) + "&redirect_uri=" + enc(settings.redirectUri().toString())
                + "&code_verifier=" + enc(codeVerifier);
        String basic = Base64.getEncoder().encodeToString((enc(settings.clientId()) + ":" + enc(settings.clientSecret())).getBytes(StandardCharsets.UTF_8));
        HttpRequest request = HttpRequest.newBuilder(settings.tokenEndpoint()).timeout(settings.exchangeTimeout())
                .header("Content-Type", "application/x-www-form-urlencoded").header("Authorization", "Basic " + basic)
                .POST(HttpRequest.BodyPublishers.ofString(form)).build();
        try {
            byte[] body = http.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
                    .thenApplyAsync(r -> {
                        try (InputStream in = r.body()) {
                            if (r.statusCode() != 200) return null;
                            return in.readNBytes(MAX_BODY);
                        } catch (IOException e) {
                            return null;
                        }
                    })
                    .orTimeout(settings.exchangeTimeout().toMillis(), TimeUnit.MILLISECONDS).get();
            if (body == null) throw new ProviderException("token-endpoint-refused");
            Map<String, Object> json = JSONObjectUtils.parse(new String(body, StandardCharsets.UTF_8));
            String refresh = json.get("refresh_token") instanceof String r && !r.isBlank() ? r : null;
            String access = json.get("access_token") instanceof String a && !a.isBlank() ? a : null;
            if (json.get("id_token") instanceof String idToken && !idToken.isBlank()) return new ProviderTokens(idToken, refresh, access);   // the caller drops the access token unless this was a step-up
            throw new ProviderException("no-id-token");
        } catch (ProviderException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProviderException("interrupted");
        } catch (Exception e) {
            throw new ProviderException("exchange-failed");   // timeout, connection or parse failure: no cause is kept
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
