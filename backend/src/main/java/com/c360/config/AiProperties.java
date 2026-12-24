package com.c360.config;

import java.net.URI;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Settings for the optional AI layout suggestions (Catalyst QuickML). Values come from environment variables /
 * Catalyst secrets, never from source. The advisor is active only when {@link #enabled} is true and every setting
 * it needs is present ({@link #complete()}); otherwise nothing is ever sent.
 */
@ConfigurationProperties(prefix = "c360.ai")
public record AiProperties(
        boolean enabled,        // C360_AI_ENABLED, default false
        String quickmlUrl,      // C360_QUICKML_URL: the endpoint's generate URL; https only
        String endpointKey,     // C360_QUICKML_ENDPOINT_KEY (secret)
        String catalystOrg,     // C360_QUICKML_CATALYST_ORG
        String environment,     // C360_QUICKML_ENVIRONMENT: Development (default) or Production
        String clientId,        // C360_QUICKML_CLIENT_ID
        String clientSecret,    // C360_QUICKML_CLIENT_SECRET (secret)
        String refreshToken,    // C360_QUICKML_REFRESH_TOKEN (secret): a Self Client refresh token for the QuickML scope
        int timeoutMs,          // longest wait for the model; never more than MAX_TIMEOUT_MS
        int dailyCap,           // model calls per org per UTC day
        int breakerFailures,    // consecutive failures that pause all calls
        int breakerPauseSeconds) { // how long the pause lasts

    public static final int MAX_TIMEOUT_MS = 10_000;

    @ConstructorBinding
    public AiProperties {
        if (environment == null || environment.isBlank()) environment = "Development";
        if (timeoutMs <= 0) timeoutMs = 8_000;
        if (timeoutMs > MAX_TIMEOUT_MS) timeoutMs = MAX_TIMEOUT_MS;
        if (dailyCap <= 0) dailyCap = 20;
        if (breakerFailures <= 0) breakerFailures = 3;
        if (breakerPauseSeconds <= 0) breakerPauseSeconds = 600;
    }

    /** Everything off, for tests and as the default. */
    public static AiProperties off() {
        return new AiProperties(false, null, null, null, null, null, null, null, 0, 0, 0, 0);
    }

    /**
     * True when AI is enabled and every needed setting is present and usable: an https URL with a host and no
     * user info or fragment, a known environment, and all of key, org, client id, secret and refresh token.
     */
    public boolean complete() {
        return enabled && endpoint() != null && present(endpointKey) && present(catalystOrg) && present(clientId)
                && present(clientSecret) && present(refreshToken)
                && ("Development".equals(environment) || "Production".equals(environment));
    }

    /** The endpoint URL when it is acceptable, otherwise null. It comes from configuration, never from a request. */
    public URI endpoint() {
        if (!present(quickmlUrl)) return null;
        try {
            var u = new URI(quickmlUrl.trim());
            boolean ok = "https".equalsIgnoreCase(u.getScheme()) && u.getHost() != null && !u.getHost().isBlank()
                    && u.getUserInfo() == null && u.getFragment() == null && zohoHost(u.getHost());
            return ok ? u : null;
        } catch (java.net.URISyntaxException e) {
            return null;
        }
    }

    /** Zoho's own domains only: the endpoint key and the QuickML token must never be sent to another host. */
    private static final java.util.List<String> ZOHO_SUFFIXES = java.util.List.of(".zoho.com", ".zoho.in", ".zoho.eu",
            ".zoho.com.au", ".zoho.jp", ".zoho.sa", ".zohocloud.ca", ".zoho.com.cn");

    private static boolean zohoHost(String host) {
        var h = host.toLowerCase(java.util.Locale.ROOT);
        return ZOHO_SUFFIXES.stream().anyMatch(h::endsWith);
    }

    /** The secrets are left out, so a log line or an exception that prints the settings never shows them. */
    @Override public String toString() {
        return "AiProperties[enabled=" + enabled + ", quickmlHost=" + (endpoint() == null ? null : endpoint().getHost()) + ", environment=" + environment
                + ", timeoutMs=" + timeoutMs + ", dailyCap=" + dailyCap + ", endpointKey/clientSecret/refreshToken=<hidden>]";
    }

    private static boolean present(String s) { return s != null && !s.isBlank(); }
}
