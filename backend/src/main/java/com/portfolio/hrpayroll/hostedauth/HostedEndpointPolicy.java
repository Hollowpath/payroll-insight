package com.portfolio.hrpayroll.hostedauth;

import java.net.URI;
import java.util.Locale;

/**
 * What the hosted RUNTIME accepts as a provider or application address. The classes underneath ({@link HostedAuthSettings},
 * {@link RemoteKeySettings}, {@link HttpRefreshTokenRevoker}) tolerate plain http to a loopback address so that tests can talk to a
 * local stub; that is a test accommodation and must not be reachable from a real deployment. The running application therefore
 * wires {@link #STRICT}, which has no loopback exception and no configuration switch. The only other implementation lives in the test
 * sources, as an overriding bean, and is never part of the application jar.
 *
 * <p>A refusal names the setting and the rule, never the value.
 */
public interface HostedEndpointPolicy {
    /** Provider endpoints (authorize, token, revoke, logout, discovery, key set) and the issuer. */
    void requireProviderEndpoint(String setting, URI uri);

    /** The application's own origin and the addresses built on it. */
    void requireApplicationAddress(String setting, URI uri);

    HostedEndpointPolicy STRICT = new HostedEndpointPolicy() {
        @Override
        public void requireProviderEndpoint(String setting, URI uri) {
            requireHttps(setting, uri);
            if (isLoopback(uri.getHost())) throw new IllegalArgumentException(setting + " must not point at a loopback or local address");
        }

        @Override
        public void requireApplicationAddress(String setting, URI uri) {
            requireHttps(setting, uri);
        }

        private void requireHttps(String setting, URI uri) {
            if (uri == null || !"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getHost().isBlank()) {
                throw new IllegalArgumentException(setting + " must be an absolute https address");
            }
            if (uri.getUserInfo() != null || uri.getFragment() != null) {
                throw new IllegalArgumentException(setting + " must not contain credentials or a fragment");
            }
        }

        private boolean isLoopback(String host) {
            String h = host.toLowerCase(Locale.ROOT);
            return h.equals("localhost") || h.endsWith(".localhost") || h.startsWith("127.") || h.equals("[::1]") || h.equals("0.0.0.0")
                    || h.equals("::1");
        }
    };
}
