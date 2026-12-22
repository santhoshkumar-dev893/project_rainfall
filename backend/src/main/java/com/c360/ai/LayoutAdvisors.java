package com.c360.ai;

import com.c360.config.AiProperties;
import com.c360.zoho.ZohoHttp;
import java.net.URI;
import java.time.Clock;
import org.springframework.web.client.RestClient;

/** Chooses the advisor from the settings: the QuickML one only when AI is enabled and every needed setting is present. */
public final class LayoutAdvisors {
    private LayoutAdvisors() {}

    private static final int CONNECT_TIMEOUT_MS = 2000;

    /**
     * accountsUrl is where the refresh token is exchanged (ZOHO_ACCOUNTS_URL); it must be https too, because the
     * client secret and the refresh token travel to it. Anything missing or unusable gives {@link NoAdvisor}.
     */
    public static LayoutAdvisor create(AiProperties ai, String accountsUrl, RestClient.Builder builder) {
        if (ai == null || !ai.complete() || !httpsBase(accountsUrl)) return new NoAdvisor();
        var url = ai.endpoint();
        var accounts = ZohoHttp.client(builder.clone(), accountsUrl.trim(), CONNECT_TIMEOUT_MS, ai.timeoutMs());
        var token = new QuickMlTokenSource(accounts, ai.clientId(), ai.clientSecret(), ai.refreshToken(), Clock.systemUTC());
        var http = ZohoHttp.client(builder.clone(), url.toString(), CONNECT_TIMEOUT_MS, ai.timeoutMs());
        return new QuickMlAdvisor(http, url, ai.endpointKey(), ai.catalystOrg(), ai.environment(), token);
    }

    private static boolean httpsBase(String url) {
        if (url == null || url.isBlank()) return false;
        try {
            var u = URI.create(url.trim());
            return "https".equalsIgnoreCase(u.getScheme()) && u.getHost() != null && u.getUserInfo() == null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
